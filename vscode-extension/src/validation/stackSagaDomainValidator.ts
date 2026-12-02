import { CstNode } from 'java-parser';
import {
  isValidEventName,
  isValidExecutorName,
  StackSagaConstants,
} from '../constants/stackSagaConstants.js';
import {
  ExecutorCategory,
  SagaValidationIssue,
  ValidationSeverity,
} from '../model/domainModel.js';
import {
  childNodes,
  findDescendants,
  firstChildNode,
  getAnnotationStringAttribute,
  getSourceSlice,
  getSpan,
  ParsedClass,
  ParsedFile,
  ParsedMethod,
} from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';
import {
  ExecutorInterfaceMatch,
  RawDomainEntity,
  resolveExecutorInterface,
  resolveListenerInterface,
} from '../scanner/stackSagaScanner.js';
import { scanAllSagaTemplateUsages } from '../scanner/sagaTemplateHelper.js';

const STEP_TERMINAL_METHODS = new Set([
  'toNextExecutor',
  'resumeToNextExecutor',
  'complete',
  'resumeToComplete',
]);

const REVERT_TERMINAL_METHODS = new Set([
  'resumeToNextDefaultExecutor',
  'toNextDefaultExecutor',
  'toNextPreExecutor',
  'toNextPostExecutor',
  'toNextBeforeExecutor',
  'toNextAfterExecutor',
  'resumeToNextExecutor',
  'complete',
  'resumeToComplete',
]);

const HOOK_NEXT_METHODS = new Set([
  'toNextPreExecutor',
  'toNextPostExecutor',
  'toNextBeforeExecutor',
  'toNextAfterExecutor',
  'resumeToNextExecutor',
]);

export function validateDomainEntity(
  domain: RawDomainEntity,
  resolver: TypeResolver
): SagaValidationIssue[] {
  const domainQName = domain.qualifiedName;
  const domainName = domain.parsedClass.name;
  const issues: SagaValidationIssue[] = [];
  const seenKeys = new Set<string>();

  const addIssue = (
    severity: ValidationSeverity,
    code: string,
    message: string,
    componentName: string,
    filePath: string | null,
    lineNumber: number,
    column = 1
  ) => {
    const key = `${code}|${componentName}|${filePath ?? ''}|${lineNumber}|${message}`;
    if (seenKeys.has(key)) return;
    seenKeys.add(key);
    issues.push({
      severity,
      code,
      message,
      componentName,
      filePath,
      lineNumber,
      location: filePath ? { filePath, lineNumber, column } : undefined,
    });
  };

  // 1. DomainEntity class checks + syntax errors on domain file
  collectFileSyntaxErrors(domain.parsedFile, domainName, addIssue);
  validateDomainEntityClass(domain.parsedClass, domain.parsedFile, domainName, resolver, addIssue);

  // 2. Project-wide @SagaExecutor bean names index
  const executorNamesIndex = buildExecutorBeanNameIndex(resolver);

  // 3. Collect all Executors belonging to this DomainEntity
  const domainExecutors: { cls: ParsedClass; file: ParsedFile; match: ExecutorInterfaceMatch }[] = [];
  for (const { parsedClass, parsedFile } of resolver.getAllClasses()) {
    const match = resolveExecutorInterface(parsedClass, resolver);
    if (!match || match.domainEntityQName !== domainQName) continue;
    domainExecutors.push({ cls: parsedClass, file: parsedFile, match });
  }

  for (const { cls, file, match } of domainExecutors) {
    const execName = cls.name;
    collectFileSyntaxErrors(file, execName, addIssue);
    validateExecutorAnnotationAndName(cls, file, execName, executorNamesIndex, resolver, addIssue);

    if (match.category === 'COMMAND' || match.category === 'QUERY') {
      validatePrimaryExecutor(cls, file, execName, domainQName, resolver, addIssue);
    }
    if (match.category === 'COMMAND') {
      validateCommandRevertAndHooks(cls, file, execName, resolver, addIssue);
    }
    if (match.category === 'PRE' || match.category === 'POST') {
      validateSubExecutorRevert(cls, file, execName, match.category, domainQName, match.hostCommandQName, resolver, addIssue);
    }
  }

  // 4. Listeners
  validateListenersForDomain(domainQName, domainName, resolver, addIssue);

  // 5. SagaTemplate.init(...).startWith(...) entry points
  validateStartCallsForDomain(domainQName, domainName, resolver, addIssue);

  const severityOrder: Record<ValidationSeverity, number> = { ERROR: 0, WARNING: 1 };
  return issues.sort(
    (a, b) =>
      severityOrder[a.severity] - severityOrder[b.severity] ||
      a.componentName.localeCompare(b.componentName) ||
      a.lineNumber - b.lineNumber
  );
}

function collectFileSyntaxErrors(
  file: ParsedFile,
  componentName: string,
  addIssue: AddIssueFn
): void {
  for (const err of file.syntaxErrors) {
    addIssue(
      'ERROR',
      'COMPILE_ERROR',
      `Syntax error in '${componentName}': ${err.message}`,
      componentName,
      file.filePath,
      err.lineNumber,
      err.column
    );
  }
}

type AddIssueFn = (
  severity: ValidationSeverity,
  code: string,
  message: string,
  componentName: string,
  filePath: string | null,
  lineNumber: number,
  column?: number
) => void;

function validateDomainEntityClass(
  domainClass: ParsedClass,
  domainFile: ParsedFile,
  domainName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const ann = resolver.findAnnotation(
    domainClass.annotations,
    StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN,
    domainFile
  );

  if (!ann) {
    addIssue(
      'WARNING',
      'MISSING_DOMAIN_ENTITY_ANN',
      'DomainEntity subclass should be annotated with @SagaDomainEntity',
      domainName,
      domainClass.filePath,
      domainClass.nameLineNumber,
      domainClass.nameColumn
    );
  } else {
    const sagaName = getAnnotationStringAttribute(ann, 'name')?.trim() ?? '';
    if (!sagaName) {
      addIssue(
        'ERROR',
        'BLANK_DOMAIN_NAME',
        '@SagaDomainEntity(name) must not be blank',
        domainName,
        domainClass.filePath,
        ann.lineNumber,
        ann.column
      );
    } else {
      const dupNames: string[] = [];
      for (const { parsedClass: other, parsedFile: otherFile } of resolver.getAllClasses()) {
        if (other.qualifiedName === domainClass.qualifiedName) continue;
        const otherAnn = resolver.findAnnotation(
          other.annotations,
          StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN,
          otherFile
        );
        const otherName = otherAnn ? getAnnotationStringAttribute(otherAnn, 'name')?.trim() : null;
        if (otherName === sagaName) {
          dupNames.push(other.name);
        }
      }
      if (dupNames.length > 0) {
        addIssue(
          'ERROR',
          'DUPLICATE_DOMAIN_NAME',
          `Duplicate @SagaDomainEntity name '${sagaName}' (also declared on: ${dupNames.join(', ')})`,
          domainName,
          domainClass.filePath,
          ann.lineNumber,
          ann.column
        );
      }
    }
  }

  const hasLombokNoArgs =
    resolver.findAnnotation(
      domainClass.annotations,
      StackSagaConstants.LOMBOK_NO_ARGS_CONSTRUCTOR,
      domainFile
    ) !== undefined;
  if (
    domainClass.constructors.length > 0 &&
    !domainClass.constructors.some((c) => c.parameters.length === 0) &&
    !hasLombokNoArgs
  ) {
    addIssue(
      'WARNING',
      'MISSING_NO_ARG_CTOR',
      'DomainEntity should declare a no-arg constructor for serialization',
      domainName,
      domainClass.filePath,
      domainClass.nameLineNumber,
      domainClass.nameColumn
    );
  }

  checkNestedUnknownPropertyArchive(domainClass, domainName, resolver, addIssue);
}

function checkNestedUnknownPropertyArchive(
  parentClass: ParsedClass,
  domainName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  for (const nested of parentClass.nestedClasses) {
    checkNestedUnknownPropertyArchive(nested, domainName, resolver, addIssue);
    if (nested.kind !== 'class') continue;
    if (!nested.isStatic) continue;
    if (resolver.isInheritor(nested.qualifiedName, StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE)) {
      continue;
    }
    addIssue(
      'ERROR',
      'SS_0038',
      `Nested class '${nested.name}' inside DomainEntity must extend UnknownPropertyArchive (SS_0038)`,
      domainName,
      nested.filePath,
      nested.nameLineNumber,
      nested.nameColumn
    );
  }
}

function buildExecutorBeanNameIndex(resolver: TypeResolver): Map<string, ParsedClass[]> {
  const grouped = new Map<string, ParsedClass[]>();
  for (const { parsedClass, parsedFile } of resolver.getAllClasses()) {
    if (!resolver.isConcreteClass(parsedClass)) continue;
    const ann = resolver.findAnnotation(
      parsedClass.annotations,
      StackSagaConstants.SAGA_EXECUTOR_ANN,
      parsedFile
    );
    if (!ann) continue;
    const beanName = getAnnotationStringAttribute(ann, 'value')?.trim();
    if (!beanName) continue;
    const list = grouped.get(beanName) ?? [];
    list.push(parsedClass);
    grouped.set(beanName, list);
  }
  return grouped;
}

function validateExecutorAnnotationAndName(
  execClass: ParsedClass,
  execFile: ParsedFile,
  execName: string,
  executorNamesIndex: Map<string, ParsedClass[]>,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const ann = resolver.findAnnotation(execClass.annotations, StackSagaConstants.SAGA_EXECUTOR_ANN, execFile);
  if (!ann) {
    addIssue(
      'ERROR',
      'MISSING_EXECUTOR_ANN',
      `Executor '${execName}' must be annotated with @SagaExecutor`,
      execName,
      execClass.filePath,
      execClass.nameLineNumber,
      execClass.nameColumn
    );
    return;
  }

  const beanName = getAnnotationStringAttribute(ann, 'value')?.trim() ?? '';
  if (!beanName || !isValidExecutorName(beanName)) {
    addIssue(
      'ERROR',
      'INVALID_EXECUTOR_NAME',
      `Executor bean name '${beanName}' on '${execName}' is invalid; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$`,
      execName,
      execClass.filePath,
      ann.lineNumber,
      ann.column
    );
    return;
  }

  const others = (executorNamesIndex.get(beanName) ?? [])
    .filter((o) => o.qualifiedName !== execClass.qualifiedName)
    .map((o) => o.name);
  if (others.length > 0) {
    addIssue(
      'ERROR',
      'DUPLICATE_EXECUTOR_NAME',
      `Duplicate @SagaExecutor name '${beanName}' on '${execName}' (also used on: ${others.join(', ')})`,
      execName,
      execClass.filePath,
      ann.lineNumber,
      ann.column
    );
  }
}

function validatePrimaryExecutor(
  execClass: ParsedClass,
  execFile: ParsedFile,
  execName: string,
  domainQName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const doProcess = execClass.methods.find((m) => m.name === 'doProcess');
  if (!doProcess || !doProcess.bodyCst) {
    addIssue(
      'ERROR',
      'MISSING_DO_PROCESS',
      `Executor '${execName}' must implement doProcess(...) with a valid ProcessStepManager transition`,
      execName,
      execClass.filePath,
      execClass.nameLineNumber,
      execClass.nameColumn
    );
    return;
  }

  // 1. Check return null statements
  const hasNullReturn = collectNullReturns(
    doProcess,
    execFile,
    'NULL_RETURN_IN_DOPROCESS',
    `doProcess() in '${execName}' must not return null; every branch must return a ProcessStepManager transition`,
    execName,
    addIssue
  );

  // 2. Check step calls, event names, transition targets, entity mutations
  let transitionCount = 0;
  const stepCalls = extractMethodCallsInBody(doProcess.bodyCst, execFile.sourceText);
  const domainParamNames = getDomainParamNames(doProcess, execClass, execFile, domainQName, resolver);

  for (const call of stepCalls) {
    if (call.methodName === 'success' && call.firstStringArg !== null) {
      if (!call.firstStringArg.trim() || !isValidEventName(call.firstStringArg)) {
        addIssue(
          'ERROR',
          'INVALID_EVENT_NAME',
          `Invalid event name '${call.firstStringArg}' in '${execName}'; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$`,
          execName,
          execFile.filePath,
          call.lineNumber
        );
      }
    }

    if (STEP_TERMINAL_METHODS.has(call.methodName)) {
      transitionCount++;
      if (call.methodName === 'toNextExecutor' || call.methodName === 'resumeToNextExecutor') {
        if (call.firstClassArg) {
          const targetQName = resolver.resolveTypeName(
            call.firstClassArg,
            execFile,
            execClass.qualifiedName
          );
          const targetEntry = targetQName ? resolver.getClass(targetQName) : undefined;
          if (!targetEntry) {
            addIssue(
              'ERROR',
              'UNRESOLVED_EXECUTOR',
              `Cannot resolve target executor '${call.firstClassArg}' in '${execName}'`,
              execName,
              execFile.filePath,
              call.lineNumber
            );
          } else {
            const targetMatch = resolveExecutorInterface(targetEntry.parsedClass, resolver);
            const validDomain =
              targetMatch !== null &&
              targetMatch.domainEntityQName === domainQName &&
              (targetMatch.category === 'COMMAND' || targetMatch.category === 'QUERY');
            if (!validDomain) {
              addIssue(
                'ERROR',
                'INVALID_TRANSITION_TARGET',
                `'${targetEntry.parsedClass.name}' is not a Command/QueryExecutor for this DomainEntity`,
                execName,
                execFile.filePath,
                call.lineNumber
              );
            }
          }
        }
      }
    }

    // Entity mutation inside invoker(...) / reactiveInvoker(...)
    if (call.methodName === 'invoker' || call.methodName === 'reactiveInvoker') {
      checkEntitySetterCallsInText(
        call.fullText,
        call.lineNumber,
        domainParamNames,
        `${call.methodName}(...) closure in '${execName}'`,
        execName,
        execFile.filePath,
        addIssue
      );
    }
  }

  const hasNonRetryableThrow = hasNonRetryableThrowInCst(doProcess.bodyCst, execFile.sourceText);

  if (transitionCount === 0 && !hasNullReturn && !hasNonRetryableThrow) {
    addIssue(
      'ERROR',
      'NO_TRANSITION_IN_DOPROCESS',
      `doProcess() in '${execName}' has no ProcessStepManager transition (.toNextExecutor(...) or .complete())`,
      execName,
      execFile.filePath,
      doProcess.lineNumber
    );
  }
}

function validateCommandRevertAndHooks(
  execClass: ParsedClass,
  execFile: ParsedFile,
  execName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const hostQName = execClass.qualifiedName;
  for (const doRevert of execClass.methods) {
    if (doRevert.name !== 'doRevert') continue;
    checkHookStartAnnotation(
      doRevert,
      StackSagaConstants.START_PRE_EXECUTOR_ANN,
      'PRE',
      execClass,
      execFile,
      execName,
      hostQName,
      resolver,
      addIssue
    );
    checkHookStartAnnotation(
      doRevert,
      StackSagaConstants.START_POST_EXECUTOR_ANN,
      'POST',
      execClass,
      execFile,
      execName,
      hostQName,
      resolver,
      addIssue
    );
    validateRevertMethodBody(doRevert, execClass, execFile, execName, 'RevertStepManager', null, resolver, addIssue);
  }
}

function validateSubExecutorRevert(
  hookClass: ParsedClass,
  hookFile: ParsedFile,
  hookName: string,
  category: ExecutorCategory,
  domainQName: string,
  hostCommandQName: string | null,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const stepName = category === 'PRE' ? 'PreStepManager' : 'PostStepManager';
  for (const doRevert of hookClass.methods) {
    if (doRevert.name !== 'doRevert') continue;
    validateRevertMethodBody(
      doRevert,
      hookClass,
      hookFile,
      hookName,
      stepName,
      { category, domainQName, hostCommandQName },
      resolver,
      addIssue
    );
  }
}

function validateRevertMethodBody(
  doRevert: ParsedMethod,
  ownerClass: ParsedClass,
  ownerFile: ParsedFile,
  componentName: string,
  expectedStepName: string,
  hookCheck: { category: ExecutorCategory; domainQName: string; hostCommandQName: string | null } | null,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const hasNullReturn = collectNullReturns(
    doRevert,
    ownerFile,
    'NULL_RETURN_IN_DOREVERT',
    `doRevert() in '${componentName}' must not return null; every branch must return a ${expectedStepName} transition`,
    componentName,
    addIssue
  );

  if (!doRevert.bodyCst) return;

  const domainParamNames = getDomainParamNames(
    doRevert,
    ownerClass,
    ownerFile,
    hookCheck?.domainQName ?? '',
    resolver
  );
  const calls = extractMethodCallsInBody(doRevert.bodyCst, ownerFile.sourceText);
  let transitionCount = 0;

  for (const call of calls) {
    if (call.methodName === 'success' && call.firstStringArg !== null) {
      if (!call.firstStringArg.trim() || !isValidEventName(call.firstStringArg)) {
        addIssue(
          'ERROR',
          'INVALID_EVENT_NAME',
          `Invalid event name '${call.firstStringArg}' in '${componentName}'; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$`,
          componentName,
          ownerFile.filePath,
          call.lineNumber
        );
      }
    }

    if (
      call.methodName === 'buildWith' &&
      call.fullText.includes('NonRetryableExecutorException')
    ) {
      addIssue(
        'ERROR',
        'NON_RETRYABLE_IN_REVERT',
        `NonRetryableExecutorException is forbidden inside doRevert() of '${componentName}'`,
        componentName,
        ownerFile.filePath,
        call.lineNumber
      );
    }

    if (REVERT_TERMINAL_METHODS.has(call.methodName)) {
      transitionCount++;
    }

    if (hookCheck && HOOK_NEXT_METHODS.has(call.methodName) && call.firstClassArg) {
      const targetQName = resolver.resolveTypeName(
        call.firstClassArg,
        ownerFile,
        ownerClass.qualifiedName
      );
      const targetEntry = targetQName ? resolver.getClass(targetQName) : undefined;
      if (!targetEntry) {
        addIssue(
          'ERROR',
          'UNRESOLVED_EXECUTOR',
          `Cannot resolve next hook '${call.firstClassArg}' in '${componentName}'`,
          componentName,
          ownerFile.filePath,
          call.lineNumber
        );
      } else {
        const targetMatch = resolveExecutorInterface(targetEntry.parsedClass, resolver);
        const expectedLabel = hookCheck.category === 'PRE' ? 'PreExecutor' : 'PostExecutor';
        const sameHost =
          !hookCheck.hostCommandQName ||
          targetMatch?.hostCommandQName === hookCheck.hostCommandQName;
        if (
          !targetMatch ||
          targetMatch.category !== hookCheck.category ||
          targetMatch.domainEntityQName !== hookCheck.domainQName ||
          !sameHost
        ) {
          const hostSimple = hookCheck.hostCommandQName
            ? hookCheck.hostCommandQName.slice(hookCheck.hostCommandQName.lastIndexOf('.') + 1)
            : 'this DomainEntity';
          addIssue(
            'ERROR',
            'INVALID_TRANSITION_TARGET',
            `'${targetEntry.parsedClass.name}' is not a valid ${expectedLabel} for ${hostSimple}`,
            componentName,
            ownerFile.filePath,
            call.lineNumber
          );
        }
      }
    }
  }

  // Check entity setter calls inside doRevert
  checkEntitySetterCallsInText(
    doRevert.bodyText,
    getBodyStartLine(ownerFile.sourceText, doRevert.bodyStartOffset),
    domainParamNames,
    `doRevert() in '${componentName}'`,
    componentName,
    ownerFile.filePath,
    addIssue
  );

  // Check throw NonRetryableExecutorException
  for (const throwStmt of findDescendants(doRevert.bodyCst, 'throwStatement')) {
    const text = getSourceSlice(throwStmt, ownerFile.sourceText);
    if (text.includes('NonRetryableExecutorException')) {
      const span = getSpan(throwStmt);
      addIssue(
        'ERROR',
        'NON_RETRYABLE_IN_REVERT',
        `NonRetryableExecutorException is forbidden inside doRevert() of '${componentName}'`,
        componentName,
        ownerFile.filePath,
        span?.startLine ?? doRevert.lineNumber
      );
    }
  }

  if (transitionCount === 0 && !hasNullReturn && isStepManagerReturnType(doRevert)) {
    addIssue(
      'ERROR',
      'NO_TRANSITION_IN_DOREVERT',
      `doRevert() in '${componentName}' has no ${expectedStepName} transition (e.g. .resumeToNextDefaultExecutor())`,
      componentName,
      ownerFile.filePath,
      doRevert.lineNumber
    );
  }
}

function checkHookStartAnnotation(
  method: ParsedMethod,
  annFqn: string,
  expectedCategory: ExecutorCategory,
  hostClass: ParsedClass,
  hostFile: ParsedFile,
  hostName: string,
  hostQName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const ann = resolver.findAnnotation(method.annotations, annFqn, hostFile);
  if (!ann || ann.classLiterals.length === 0) return;

  const rawTarget = ann.classLiterals[0];
  const targetQName = resolver.resolveTypeName(rawTarget, hostFile, hostClass.qualifiedName);
  const targetEntry = targetQName ? resolver.getClass(targetQName) : undefined;
  if (!targetEntry) {
    addIssue(
      'ERROR',
      'UNRESOLVED_EXECUTOR',
      `Cannot resolve hook class '${rawTarget}' on '${hostName}'`,
      hostName,
      hostFile.filePath,
      ann.lineNumber
    );
    return;
  }

  const targetMatch = resolveExecutorInterface(targetEntry.parsedClass, resolver);
  if (
    !targetMatch ||
    targetMatch.category !== expectedCategory ||
    targetMatch.hostCommandQName !== hostQName
  ) {
    const label = expectedCategory === 'PRE' ? 'PreExecutor' : 'PostExecutor';
    const code = expectedCategory === 'PRE' ? 'SS_0017' : 'SS_0018';
    addIssue(
      'ERROR',
      code,
      `${targetEntry.parsedClass.name} must implement ${label}<${hostClass.name}'s DomainEntity, ${hostClass.name}> (${code})`,
      hostName,
      hostFile.filePath,
      ann.lineNumber
    );
  }
}

function validateListenersForDomain(
  domainQName: string,
  domainName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const listeners: { cls: ParsedClass; file: ParsedFile }[] = [];
  for (const { parsedClass, parsedFile } of resolver.getAllClasses()) {
    const match = resolveListenerInterface(parsedClass, resolver);
    if (match && match.domainEntityQName === domainQName) {
      listeners.push({ cls: parsedClass, file: parsedFile });
    }
  }

  if (listeners.length > 1) {
    const names = listeners.map((l) => l.cls.name).join(', ');
    for (const { cls, file } of listeners) {
      addIssue(
        'ERROR',
        'MULTIPLE_LISTENERS',
        `Multiple transaction event listeners found for '${domainName}' (${names}). Only one listener is allowed.`,
        cls.name,
        file.filePath,
        cls.nameLineNumber,
        cls.nameColumn
      );
    }
  }

  for (const { cls, file } of listeners) {
    collectFileSyntaxErrors(file, cls.name, addIssue);
    for (const method of cls.methods) {
      if (method.name !== 'onStateChanged') continue;
      const domainParams = getDomainParamNames(method, cls, file, domainQName, resolver);
      checkEntitySetterCallsInText(
        method.bodyText,
        getBodyStartLine(file.sourceText, method.bodyStartOffset),
        domainParams,
        `onStateChanged() in '${cls.name}'`,
        cls.name,
        file.filePath,
        addIssue
      );
    }
  }
}

function validateStartCallsForDomain(
  domainQName: string,
  domainName: string,
  resolver: TypeResolver,
  addIssue: AddIssueFn
): void {
  const { calls } = scanAllSagaTemplateUsages(resolver, domainQName);
  for (const call of calls) {
    if (call.usageKind !== 'INIT_START' || !call.startExecutorRaw) continue;
    const targetEntry = call.startExecutorQName
      ? resolver.getClass(call.startExecutorQName)
      : undefined;
    if (!targetEntry) {
      addIssue(
        'ERROR',
        'UNRESOLVED_EXECUTOR',
        `Cannot resolve startWith(...) executor '${call.startExecutorRaw}'`,
        call.enclosingClass.name,
        call.filePath,
        call.lineNumber
      );
    } else {
      const match = resolveExecutorInterface(targetEntry.parsedClass, resolver);
      const validStart =
        match !== null &&
        match.domainEntityQName === domainQName &&
        (match.category === 'COMMAND' || match.category === 'QUERY');
      if (!validStart) {
        addIssue(
          'ERROR',
          'INVALID_START_EXECUTOR',
          `startWith(${targetEntry.parsedClass.name}) must target a CommandExecutor or QueryExecutor for '${domainName}'`,
          call.enclosingClass.name,
          call.filePath,
          call.lineNumber
        );
      }
    }
  }
}

function collectNullReturns(
  method: ParsedMethod,
  file: ParsedFile,
  errorCode: string,
  message: string,
  componentName: string,
  addIssue: AddIssueFn
): boolean {
  if (!method.bodyCst) return false;
  let found = false;
  const isVoid = method.returnType?.baseName === 'void';
  const reportedLines = new Set<number>();

  for (const retNode of findDescendants(method.bodyCst, 'returnStatement')) {
    const expr = firstChildNode(retNode, 'expression');
    const span = getSpan(retNode);
    const line = span?.startLine ?? method.lineNumber;
    if (!expr) {
      if (!isVoid) {
        found = true;
        if (!reportedLines.has(line)) {
          reportedLines.add(line);
          addIssue('ERROR', errorCode, message, componentName, file.filePath, line);
        }
      }
      continue;
    }
    const text = getSourceSlice(expr, file.sourceText).trim();
    if (text === 'null') {
      found = true;
      if (!reportedLines.has(line)) {
        reportedLines.add(line);
        addIssue('ERROR', errorCode, message, componentName, file.filePath, line);
      }
    }
  }

  // Also check single-expression lambda `x -> null`
  for (const lambda of findDescendants(method.bodyCst, 'lambdaExpression')) {
    const lambdaBody = firstChildNode(lambda, 'lambdaBody');
    if (!lambdaBody) continue;
    const expr = firstChildNode(lambdaBody, 'expression');
    if (!expr) continue;
    if (getSourceSlice(expr, file.sourceText).trim() === 'null') {
      const span = getSpan(expr);
      const line = span?.startLine ?? method.lineNumber;
      found = true;
      if (!reportedLines.has(line)) {
        reportedLines.add(line);
        addIssue('ERROR', errorCode, message, componentName, file.filePath, line);
      }
    }
  }

  return found;
}

function hasNonRetryableThrowInCst(bodyCst: CstNode, sourceText: string): boolean {
  for (const throwStmt of findDescendants(bodyCst, 'throwStatement')) {
    const text = getSourceSlice(throwStmt, sourceText);
    if (text.includes('NonRetryableExecutorException')) {
      return true;
    }
  }
  return false;
}

function isStepManagerReturnType(method: ParsedMethod): boolean {
  if (!method.returnType) return false;
  const raw = method.returnType.rawText;
  return (
    raw.includes('StepManager') ||
    raw.includes('ProcessStepManager') ||
    raw.includes('RevertStepManager') ||
    raw.includes('PreStepManager') ||
    raw.includes('PostStepManager')
  );
}

interface ExtractedCall {
  methodName: string;
  firstStringArg: string | null;
  firstClassArg: string | null;
  fullText: string;
  lineNumber: number;
}

function extractMethodCallsInBody(bodyCst: CstNode, sourceText: string): ExtractedCall[] {
  const results: ExtractedCall[] = [];
  const text = getSourceSlice(bodyCst, sourceText);
  const span = getSpan(bodyCst);
  const baseLine = span?.startLine ?? 1;

  // Match method invocations: .methodName(args) or methodName(args)
  const callRegex = /([A-Za-z_][A-Za-z0-9_]*)\s*\(/g;
  let m: RegExpExecArray | null;
  while ((m = callRegex.exec(text)) !== null) {
    const methodName = m[1];
    // Skip control keywords
    if (
      methodName === 'if' ||
      methodName === 'for' ||
      methodName === 'while' ||
      methodName === 'switch' ||
      methodName === 'catch' ||
      methodName === 'synchronized'
    ) {
      continue;
    }
    const openParenIdx = m.index + m[0].length - 1;
    const closeParenIdx = findMatchingParen(text, openParenIdx);
    const argsText = closeParenIdx > openParenIdx ? text.slice(openParenIdx + 1, closeParenIdx) : '';
    const fullText = closeParenIdx > m.index ? text.slice(m.index, closeParenIdx + 1) : m[0];

    const lineOffset = text.slice(0, m.index).split('\n').length - 1;
    const lineNumber = baseLine + lineOffset;

    let firstStringArg: string | null = null;
    const strMatch = argsText.match(/^\s*"([^"]*)"/);
    if (strMatch) {
      firstStringArg = strMatch[1];
    }

    let firstClassArg: string | null = null;
    const clsMatch = argsText.match(/^\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\b/);
    if (clsMatch) {
      firstClassArg = clsMatch[1];
    }

    results.push({
      methodName,
      firstStringArg,
      firstClassArg,
      fullText,
      lineNumber,
    });
  }

  return results;
}

function findMatchingParen(text: string, openIdx: number): number {
  let depth = 0;
  let inString = false;
  let escaped = false;
  for (let i = openIdx; i < text.length; i++) {
    const ch = text[i];
    if (escaped) {
      escaped = false;
      continue;
    }
    if (ch === '\\') {
      escaped = true;
      continue;
    }
    if (ch === '"') {
      inString = !inString;
      continue;
    }
    if (inString) continue;
    if (ch === '(') depth++;
    else if (ch === ')') {
      depth--;
      if (depth === 0) return i;
    }
  }
  return -1;
}

function getDomainParamNames(
  method: ParsedMethod,
  ownerClass: ParsedClass,
  ownerFile: ParsedFile,
  domainQName: string,
  resolver: TypeResolver
): Set<string> {
  const names = new Set<string>();
  for (const p of method.parameters) {
    const resolved = resolver.resolveTypeName(p.type.baseName, ownerFile, ownerClass.qualifiedName);
    if (
      (domainQName && resolved === domainQName) ||
      (resolved && resolver.isInheritor(resolved, StackSagaConstants.DOMAIN_ENTITY_BASE))
    ) {
      names.add(p.name);
    }
  }
  return names;
}

function checkEntitySetterCallsInText(
  text: string,
  baseLine: number,
  domainParamNames: Set<string>,
  contextLabel: string,
  componentName: string,
  filePath: string,
  addIssue: AddIssueFn
): void {
  if (domainParamNames.size === 0 || !text) return;
  for (const paramName of domainParamNames) {
    const escaped = paramName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const setterRegex = new RegExp(`\\b${escaped}\\s*\\.\\s*set[A-Z][A-Za-z0-9_]*\\s*\\(([^)]+)\\)`, 'g');
    let m: RegExpExecArray | null;
    while ((m = setterRegex.exec(text)) !== null) {
      if (!m[1].trim()) continue;
      const lineOffset = text.slice(0, m.index).split('\n').length - 1;
      addIssue(
        'ERROR',
        'ENTITY_MUTATION',
        `DomainEntity state is read-only inside ${contextLabel}`,
        componentName,
        filePath,
        baseLine + lineOffset
      );
    }
  }
}

function getBodyStartLine(sourceText: string, bodyStartOffset: number): number {
  if (bodyStartOffset <= 0) return 1;
  return sourceText.slice(0, bodyStartOffset).split('\n').length;
}
