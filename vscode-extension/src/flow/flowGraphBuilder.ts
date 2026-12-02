import { CstElement, CstNode } from 'java-parser';
import { StackSagaConstants } from '../constants/stackSagaConstants.js';
import { ExecutionRuntime, ExecutorCategory } from '../model/domainModel.js';
import {
  FlowEdge,
  FlowNode,
  HookChainItem,
  HookTransition,
  SagaFlowGraph,
  StepExecutionMode,
} from '../model/flowModels.js';
import {
  childNodes,
  findDescendants,
  firstChildNode,
  getAnnotationStringAttribute,
  getSourceSlice,
  getSpan,
  isCstNode,
  ParsedClass,
  ParsedFile,
  ParsedMethod,
} from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';
import {
  extractDomainEntityVersion,
  RawDomainEntity,
  resolveExecutorInterface,
} from '../scanner/stackSagaScanner.js';
import { scanAllSagaTemplateUsages } from '../scanner/sagaTemplateHelper.js';
import { validateDomainEntity } from '../validation/stackSagaDomainValidator.js';

interface TransitionInfo {
  targetQName: string | null;
  isComplete: boolean;
  isResumeTransition: boolean;
  isFailureTransition: boolean;
  compensateThisStep: boolean;
  eventName: string | null;
  conditionLabel: string | null;
  conditionParts: string[];
  switchExpression: string | null;
  executionMode: StepExecutionMode;
  filePath: string | null;
  lineNumber: number;
  textOffset: number;
}

interface ConditionContext {
  label: string | null;
  parts: string[];
  switchExpression: string | null;
  catchExName: string | null;
}

const STEP_TERMINAL_NAMES = new Set([
  'toNextExecutor',
  'resumeToNextExecutor',
  'complete',
  'resumeToComplete',
]);

const DEFAULT_HOOK_EXIT_METHODS = new Set([
  'toNextDefaultExecutor',
  'resumeToNextDefaultExecutor',
  'complete',
  'resumeToComplete',
]);

export class StackSagaFlowGraphBuilder {
  constructor(private readonly resolver: TypeResolver) {}

  public buildForDomainEntity(domainEntityQName: string): SagaFlowGraph | null {
    const entry = this.resolver.getClass(domainEntityQName);
    if (!entry) return null;

    const { parsedClass: domainClass, parsedFile: domainFile } = entry;
    const domainAnn = this.resolver.findAnnotation(
      domainClass.annotations,
      StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN,
      domainFile
    );
    const rawName = domainAnn ? getAnnotationStringAttribute(domainAnn, 'name') : null;
    const sagaName = rawName && rawName.trim() ? rawName.trim() : null;
    const version = domainAnn ? extractDomainEntityVersion(domainAnn) : null;

    const rawDomain: RawDomainEntity = {
      parsedClass: domainClass,
      parsedFile: domainFile,
      qualifiedName: domainEntityQName,
      sagaName,
      version,
      hasAnnotation: domainAnn !== undefined,
    };

    const issues = validateDomainEntity(rawDomain, this.resolver);
    if (issues.some((i) => i.severity === 'ERROR')) {
      return {
        domainEntityName: domainClass.name,
        domainEntityQName,
        sagaName,
        version,
        nodes: [],
        edges: [],
        validationIssues: issues,
      };
    }

    const nodes = new Map<string, FlowNode>();
    const edges: FlowEdge[] = [];
    const visitedExecutors = new Set<string>();
    let edgeSeq = 0;

    const startCalls = this.findStartWithCallsForDomain(domainEntityQName);
    const queue: { cls: ParsedClass; file: ParsedFile }[] = [];

    if (startCalls.length > 0) {
      startCalls.forEach((sc, idx) => {
        const startId = `start:${idx}:${sc.enclosingClass.qualifiedName}`;
        const label = sc.enclosingMethodName
          ? `${sc.enclosingClass.name}.${sc.enclosingMethodName}()`
          : sc.enclosingClass.name;

        nodes.set(startId, {
          id: startId,
          label,
          qualifiedName: sc.enclosingClass.qualifiedName,
          kind: 'START_ENTRY',
          runtime: null,
          executeFor: 'SagaTemplate.startWith',
          beanName: null,
          filePath: sc.filePath,
          lineNumber: sc.lineNumber,
          compensateOnSelfFailure: false,
          preHooks: [],
          postHooks: [],
        });

        if (sc.targetExecQName) {
          const targetEntry = this.resolver.getClass(sc.targetExecQName);
          if (targetEntry) {
            const targetId = executorNodeId(targetEntry.parsedClass.qualifiedName);
            edges.push({
              id: `e${++edgeSeq}`,
              sourceId: startId,
              targetId,
              eventName: 'STARTED',
              conditionLabel: null,
              conditionParts: [],
              switchExpression: null,
              executionMode: 'SYNC_CONTINUOUS',
              isPauseResumeTransition: false,
              isFailureTransition: false,
              compensateThisStep: false,
              filePath: sc.filePath,
              lineNumber: sc.lineNumber,
            });
            queue.push({ cls: targetEntry.parsedClass, file: targetEntry.parsedFile });
          }
        }
      });
    } else {
      // Fallback: queue pausable executors, else all primary executors for this DomainEntity
      const fallbackExecs = this.findFallbackExecutorsForDomain(domainEntityQName);
      for (const item of fallbackExecs) {
        queue.push(item);
      }
    }

    while (queue.length > 0) {
      const { cls: execClass, file: execFile } = queue.shift()!;
      const execId = executorNodeId(execClass.qualifiedName);
      if (visitedExecutors.has(execId)) continue;
      visitedExecutors.add(execId);

      const match = resolveExecutorInterface(execClass, this.resolver);
      if (!match || (match.category !== 'COMMAND' && match.category !== 'QUERY')) continue;

      const ann = this.resolver.findAnnotation(
        execClass.annotations,
        StackSagaConstants.SAGA_EXECUTOR_ANN,
        execFile
      );
      const beanName = ann ? (getAnnotationStringAttribute(ann, 'value')?.trim() || null) : null;
      const executeFor = ann ? (getAnnotationStringAttribute(ann, 'executeFor')?.trim() || null) : null;

      const preHooks =
        match.category === 'COMMAND'
          ? this.traceSubExecutorChain(
              execClass,
              execFile,
              StackSagaConstants.START_PRE_EXECUTOR_ANN,
              'toNextPreExecutor',
              'PRE'
            )
          : [];
      const postHooks =
        match.category === 'COMMAND'
          ? this.traceSubExecutorChain(
              execClass,
              execFile,
              StackSagaConstants.START_POST_EXECUTOR_ANN,
              'toNextPostExecutor',
              'POST'
            )
          : [];

      const doRevertMethod =
        match.category === 'COMMAND'
          ? execClass.methods.find((m) => m.name === 'doRevert')
          : undefined;

      nodes.set(execId, {
        id: execId,
        label: execClass.name,
        qualifiedName: execClass.qualifiedName,
        kind: match.category === 'COMMAND' ? 'COMMAND_EXECUTOR' : 'QUERY_EXECUTOR',
        runtime: match.runtime,
        executeFor,
        beanName,
        filePath: execFile.filePath,
        lineNumber: execClass.nameLineNumber,
        revertFilePath: doRevertMethod ? execFile.filePath : null,
        revertLineNumber: doRevertMethod ? doRevertMethod.lineNumber : null,
        compensateOnSelfFailure:
          match.category === 'COMMAND' && hasCompensateThisStepEnabled(execClass),
        preHooks,
        postHooks,
      });

      const transitions = this.extractDoProcessTransitions(execClass, execFile, match.category);
      for (const tr of transitions) {
        if (tr.isFailureTransition) {
          edges.push({
            id: `e${++edgeSeq}`,
            sourceId: execId,
            targetId: 'terminal:ROLLBACK',
            eventName: tr.eventName,
            conditionLabel: tr.conditionLabel,
            conditionParts: tr.conditionParts,
            switchExpression: tr.switchExpression,
            executionMode: tr.executionMode,
            isPauseResumeTransition: false,
            isFailureTransition: true,
            compensateThisStep: tr.compensateThisStep,
            filePath: tr.filePath,
            lineNumber: tr.lineNumber,
          });
        } else if (tr.isComplete) {
          const completeId = 'terminal:COMPLETED';
          if (!nodes.has(completeId)) {
            nodes.set(completeId, {
              id: completeId,
              label: 'COMPLETED',
              qualifiedName: null,
              kind: 'TERMINAL_COMPLETED',
              runtime: null,
              executeFor: 'Saga Terminal State',
              beanName: null,
              filePath: tr.filePath,
              lineNumber: tr.lineNumber,
              compensateOnSelfFailure: false,
              preHooks: [],
              postHooks: [],
            });
          }
          edges.push({
            id: `e${++edgeSeq}`,
            sourceId: execId,
            targetId: completeId,
            eventName: tr.eventName,
            conditionLabel: tr.conditionLabel,
            conditionParts: tr.conditionParts,
            switchExpression: tr.switchExpression,
            executionMode: tr.executionMode,
            isPauseResumeTransition: tr.isResumeTransition,
            isFailureTransition: false,
            compensateThisStep: false,
            filePath: tr.filePath,
            lineNumber: tr.lineNumber,
          });
        } else if (tr.targetQName) {
          const targetEntry = this.resolver.getClass(tr.targetQName);
          if (targetEntry) {
            const targetId = executorNodeId(targetEntry.parsedClass.qualifiedName);
            edges.push({
              id: `e${++edgeSeq}`,
              sourceId: execId,
              targetId,
              eventName: tr.eventName,
              conditionLabel: tr.conditionLabel,
              conditionParts: tr.conditionParts,
              switchExpression: tr.switchExpression,
              executionMode: tr.executionMode,
              isPauseResumeTransition: tr.isResumeTransition,
              isFailureTransition: false,
              compensateThisStep: false,
              filePath: tr.filePath,
              lineNumber: tr.lineNumber,
            });
            if (!visitedExecutors.has(targetId)) {
              queue.push({ cls: targetEntry.parsedClass, file: targetEntry.parsedFile });
            }
          }
        }
      }
    }

    return {
      domainEntityName: domainClass.name,
      domainEntityQName,
      sagaName,
      version,
      nodes: Array.from(nodes.values()),
      edges,
      validationIssues: issues,
    };
  }

  private findStartWithCallsForDomain(domainQName: string): {
    enclosingClass: ParsedClass;
    enclosingMethodName: string | null;
    targetExecQName: string | null;
    filePath: string;
    lineNumber: number;
  }[] {
    const { calls } = scanAllSagaTemplateUsages(this.resolver, domainQName);
    return calls
      .filter((c) => c.usageKind === 'INIT_START' && c.startExecutorQName !== null)
      .map((c) => ({
        enclosingClass: c.enclosingClass,
        enclosingMethodName: c.enclosingMethodName,
        targetExecQName: c.startExecutorQName,
        filePath: c.filePath,
        lineNumber: c.lineNumber,
      }));
  }

  private findFallbackExecutorsForDomain(
    domainQName: string
  ): { cls: ParsedClass; file: ParsedFile }[] {
    const pausable: { cls: ParsedClass; file: ParsedFile }[] = [];
    const allPrimary: { cls: ParsedClass; file: ParsedFile }[] = [];

    for (const { parsedClass, parsedFile } of this.resolver.getAllClasses()) {
      const match = resolveExecutorInterface(parsedClass, this.resolver);
      if (!match || match.domainEntityQName !== domainQName) continue;
      if (match.category !== 'COMMAND' && match.category !== 'QUERY') continue;
      allPrimary.push({ cls: parsedClass, file: parsedFile });
      const doProcess = parsedClass.methods.find((m) => m.name === 'doProcess');
      if (doProcess && doProcess.bodyText.includes('pauseUntilResume')) {
        pausable.push({ cls: parsedClass, file: parsedFile });
      }
    }

    return pausable.length > 0 ? pausable : allPrimary;
  }

  private extractDoProcessTransitions(
    execClass: ParsedClass,
    execFile: ParsedFile,
    category: ExecutorCategory
  ): TransitionInfo[] {
    const doProcess = execClass.methods.find((m) => m.name === 'doProcess');
    if (!doProcess || !doProcess.bodyCst) return [];

    const transitions: TransitionInfo[] = [];
    const text = execFile.sourceText;

    // 1. StepManager terminal method calls
    for (const call of findStepTerminalCalls(doProcess, execFile.sourceText, STEP_TERMINAL_NAMES)) {
      const isComplete = call.methodName === 'complete' || call.methodName === 'resumeToComplete';
      const isResume =
        call.methodName === 'resumeToNextExecutor' || call.methodName === 'resumeToComplete';
      const targetQName =
        !isComplete && call.firstClassArg
          ? this.resolver.resolveTypeName(call.firstClassArg, execFile, execClass.qualifiedName)
          : null;

      const cond = extractEnclosingCondition(call.offset, doProcess.bodyCst, text);
      transitions.push({
        targetQName,
        isComplete,
        isResumeTransition: isResume,
        isFailureTransition: false,
        compensateThisStep: false,
        eventName: call.eventName,
        conditionLabel: cond.label,
        conditionParts: cond.parts,
        switchExpression: cond.switchExpression,
        executionMode: call.executionMode,
        filePath: execFile.filePath,
        lineNumber: call.lineNumber,
        textOffset: call.offset,
      });
    }

    // 2. throw NonRetryableExecutorException statements
    for (const throwStmt of findDescendants(doProcess.bodyCst, 'throwStatement')) {
      const throwText = getSourceSlice(throwStmt, text);
      if (!throwText.includes('NonRetryableExecutorException')) continue;
      const span = getSpan(throwStmt);
      if (!span) continue;

      const eventMatch = throwText.match(/\.withEvent\s*\(\s*"([^"]*)"\s*\)/);
      const compMatch = throwText.match(/\.compensateThisStep\s*\(\s*true\s*\)/);
      const cond = extractEnclosingCondition(span.startOffset, doProcess.bodyCst, text);
      const eventParts = [
        cond.catchExName ? `catch (${cond.catchExName})` : null,
        eventMatch ? eventMatch[1] : null,
      ].filter((x): x is string => Boolean(x && x.trim()));

      transitions.push({
        targetQName: null,
        isComplete: false,
        isResumeTransition: false,
        isFailureTransition: true,
        compensateThisStep: category === 'COMMAND' && Boolean(compMatch),
        eventName: eventParts.length > 0 ? eventParts.join(' • ') : null,
        conditionLabel: cond.label,
        conditionParts: cond.parts,
        switchExpression: cond.switchExpression,
        executionMode: 'SYNC_CONTINUOUS',
        filePath: execFile.filePath,
        lineNumber: span.startLine,
        textOffset: span.startOffset,
      });
    }

    return transitions.sort((a, b) => a.textOffset - b.textOffset);
  }

  private traceSubExecutorChain(
    commandClass: ParsedClass,
    commandFile: ParsedFile,
    startAnnFqn: string,
    nextMethodName: string,
    category: ExecutorCategory
  ): HookChainItem[] {
    const doRevert = commandClass.methods.find((m) => m.name === 'doRevert');
    if (!doRevert) return [];
    const ann = this.resolver.findAnnotation(doRevert.annotations, startAnnFqn, commandFile);
    if (!ann || ann.classLiterals.length === 0) return [];

    const startHookQName = this.resolver.resolveTypeName(
      ann.classLiterals[0],
      commandFile,
      commandClass.qualifiedName
    );
    if (!startHookQName) return [];

    const hookNextMethods =
      category === 'PRE'
        ? new Set([nextMethodName, 'toNextPreExecutor', 'toNextBeforeExecutor', 'resumeToNextExecutor'])
        : new Set([nextMethodName, 'toNextPostExecutor', 'toNextAfterExecutor', 'resumeToNextExecutor']);
    const allHookTerminals = new Set([...hookNextMethods, ...DEFAULT_HOOK_EXIT_METHODS]);

    const items = new Map<string, HookChainItem>();
    const queue: string[] = [startHookQName];
    const queued = new Set<string>([startHookQName]);

    while (queue.length > 0) {
      const qName = queue.shift()!;
      const hookId = `${category}:${qName}`;
      if (items.has(hookId)) continue;

      const entry = this.resolver.getClass(qName);
      if (!entry) continue;
      const { parsedClass: hookClass, parsedFile: hookFile } = entry;

      const execAnn = this.resolver.findAnnotation(
        hookClass.annotations,
        StackSagaConstants.SAGA_EXECUTOR_ANN,
        hookFile
      );
      const executeFor = execAnn
        ? (getAnnotationStringAttribute(execAnn, 'executeFor')?.trim() || null)
        : null;
      const hookMatch = resolveExecutorInterface(hookClass, this.resolver);
      const hookRevertMethod = hookClass.methods.find((m) => m.name === 'doRevert');
      const transitions: HookTransition[] = [];

      if (hookRevertMethod && hookRevertMethod.bodyCst) {
        for (const call of findStepTerminalCalls(hookRevertMethod, hookFile.sourceText, allHookTerminals)) {
          const cond = extractEnclosingCondition(
            call.offset,
            hookRevertMethod.bodyCst,
            hookFile.sourceText
          );
          const isResume =
            call.methodName === 'resumeToNextExecutor' ||
            call.methodName === 'resumeToNextDefaultExecutor' ||
            call.methodName === 'resumeToComplete';

          if (DEFAULT_HOOK_EXIT_METHODS.has(call.methodName)) {
            transitions.push({
              targetHookId: null,
              isToDefaultExecutor: true,
              eventName: call.eventName,
              conditionLabel: cond.label,
              conditionParts: cond.parts,
              switchExpression: cond.switchExpression,
              executionMode: call.executionMode,
              isPauseResumeTransition: isResume,
              filePath: hookFile.filePath,
              lineNumber: call.lineNumber,
            });
          } else if (hookNextMethods.has(call.methodName) && call.firstClassArg) {
            const nextQName = this.resolver.resolveTypeName(
              call.firstClassArg,
              hookFile,
              hookClass.qualifiedName
            );
            if (nextQName) {
              const targetHookId = `${category}:${nextQName}`;
              transitions.push({
                targetHookId,
                isToDefaultExecutor: false,
                eventName: call.eventName,
                conditionLabel: cond.label,
                conditionParts: cond.parts,
                switchExpression: cond.switchExpression,
                executionMode: call.executionMode,
                isPauseResumeTransition: isResume,
                filePath: hookFile.filePath,
                lineNumber: call.lineNumber,
              });
              if (!queued.has(nextQName)) {
                queued.add(nextQName);
                queue.push(nextQName);
              }
            }
          }
        }
      }

      items.set(hookId, {
        id: hookId,
        className: hookClass.name,
        qualifiedName: qName,
        category,
        runtime: (hookMatch?.runtime as ExecutionRuntime | undefined) ?? null,
        executeFor,
        filePath: hookFile.filePath,
        lineNumber: hookClass.nameLineNumber,
        revertLineNumber: hookRevertMethod ? hookRevertMethod.lineNumber : null,
        transitions,
      });
    }

    return Array.from(items.values());
  }
}

function executorNodeId(qName: string): string {
  return `exec:${qName}`;
}

function hasCompensateThisStepEnabled(execClass: ParsedClass): boolean {
  const doProcess = execClass.methods.find((m) => m.name === 'doProcess');
  if (!doProcess) return false;
  return /\.compensateThisStep\s*\(\s*true\s*\)/.test(doProcess.bodyText);
}

interface StepTerminalCall {
  methodName: string;
  eventName: string | null;
  executionMode: StepExecutionMode;
  firstClassArg: string | null;
  offset: number;
  lineNumber: number;
}

function findStepTerminalCalls(
  method: ParsedMethod,
  sourceText: string,
  terminalNames: Set<string>
): StepTerminalCall[] {
  const results: StepTerminalCall[] = [];
  if (!method.bodyText) return results;

  const namesAlt = Array.from(terminalNames).join('|');
  const regex = new RegExp(`\\.\\s*(${namesAlt})\\s*\\(([^)]*)\\)`, 'g');
  let m: RegExpExecArray | null;

  while ((m = regex.exec(method.bodyText)) !== null) {
    const methodName = m[1];
    const argsText = m[2].trim();
    const absOffset = method.bodyStartOffset + m.index;
    const lineNumber = sourceText.slice(0, absOffset).split('\n').length;

    // Inspect preceding chain in the same statement (respecting nested lambda braces/parens)
    const stmtStart = findStatementStart(method.bodyText, m.index);
    const chainText = method.bodyText.slice(stmtStart, m.index + m[0].length);
    if (!chainText.includes('.success(') && !chainText.includes('stepManager')) {
      continue;
    }

    let eventName: string | null = null;
    const successMatch = chainText.match(/\.success\s*\(\s*([^)]+)\)/);
    if (successMatch) {
      const arg = successMatch[1].trim();
      if (arg.startsWith('"') && arg.endsWith('"') && arg.length >= 2) {
        eventName = arg.slice(1, -1);
      } else {
        eventName = arg;
      }
    }

    const isAsync = /\.asAsync\s*\(/.test(chainText);
    const isPaused = /\.pauseUntilResume\s*\(/.test(chainText);
    const executionMode: StepExecutionMode = isAsync
      ? 'ASYNC_PAUSED'
      : isPaused
        ? 'SYNC_PAUSED'
        : 'SYNC_CONTINUOUS';

    let firstClassArg: string | null = null;
    const clsMatch = argsText.match(/^([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class$/);
    if (clsMatch) {
      firstClassArg = clsMatch[1];
    }

    results.push({
      methodName,
      eventName,
      executionMode,
      firstClassArg,
      offset: absOffset,
      lineNumber,
    });
  }

  return results;
}

function findStatementStart(text: string, fromIdx: number): number {
  let parenDepth = 0;
  let braceDepth = 0;
  for (let i = fromIdx - 1; i >= 0; i--) {
    const ch = text[i];
    if (ch === ')') parenDepth++;
    else if (ch === '(') parenDepth = Math.max(0, parenDepth - 1);
    else if (ch === '}') braceDepth++;
    else if (ch === '{') {
      if (braceDepth > 0) {
        braceDepth--;
      } else if (parenDepth === 0) {
        return i + 1;
      }
    } else if (ch === ';' && parenDepth === 0 && braceDepth === 0) {
      return i + 1;
    }
  }
  return 0;
}

function compactText(raw: string): string {
  const normalized = raw.replace(/\s+/g, ' ').trim();
  return normalized.length > 72 ? normalized.slice(0, 69) + '...' : normalized;
}

function extractEnclosingCondition(
  targetOffset: number,
  rootNode: CstNode,
  sourceText: string
): ConditionContext {
  const parts: string[] = [];
  let switchExpression: string | null = null;
  let catchExName: string | null = null;

  const walk = (node: CstNode) => {
    const span = getSpan(node);
    if (!span || targetOffset < span.startOffset || targetOffset > span.endOffset) {
      return;
    }

    if (node.name === 'ifStatement') {
      const expr = firstChildNode(node, 'expression');
      const stmts = childNodes(node, 'statement');
      const thenStmt = stmts[0];
      const elseStmt = stmts[1];

      if (thenStmt && spanContains(thenStmt, targetOffset)) {
        if (expr) parts.push(compactText(getSourceSlice(expr, sourceText)));
      } else if (elseStmt && spanContains(elseStmt, targetOffset)) {
        const nestedIf = firstChildNode(elseStmt, 'ifStatement');
        if (!nestedIf) {
          parts.push('else');
        }
      }
    } else if (node.name === 'ternaryExpression') {
      const condExpr = firstChildNode(node, 'binaryExpression');
      const trueExpr = firstChildNode(node, 'expression');
      const falseExpr = childNodes(node, 'expression')[1];
      if (trueExpr && spanContains(trueExpr, targetOffset)) {
        if (condExpr) parts.push(compactText(getSourceSlice(condExpr, sourceText)));
      } else if (falseExpr && spanContains(falseExpr, targetOffset)) {
        parts.push('else');
      }
    } else if (node.name === 'switchStatement' || node.name === 'switchExpression') {
      const expr = firstChildNode(node, 'expression');
      if (expr && !switchExpression) {
        switchExpression = compactText(getSourceSlice(expr, sourceText));
      }
    } else if (node.name === 'switchRule') {
      const labelNode = firstChildNode(node, 'switchLabel');
      if (labelNode) {
        parts.push(formatSwitchLabel(labelNode, sourceText));
      }
    } else if (node.name === 'switchBlockStatementGroup') {
      const labels = childNodes(node, 'switchLabel');
      if (labels.length > 0) {
        parts.push(formatSwitchLabelsGroup(labels, sourceText));
      }
    } else if (node.name === 'catchClause') {
      const catchParam = firstChildNode(node, 'catchFormalParameter');
      const catchType = catchParam ? firstChildNode(catchParam, 'catchType') : undefined;
      if (catchType) {
        catchExName = getSourceSlice(catchType, sourceText).replace(/\s+/g, ' ').trim();
      }
    }

    for (const key of Object.keys(node.children)) {
      const arr = node.children[key];
      if (!arr) continue;
      for (const child of arr) {
        if (isCstNode(child)) {
          walk(child);
        }
      }
    }
  };

  walk(rootNode);

  if (parts.length === 0) {
    return { label: null, parts: [], switchExpression: null, catchExName };
  }
  return {
    label: parts.join(' && '),
    parts,
    switchExpression,
    catchExName,
  };
}

function spanContains(el: CstElement, offset: number): boolean {
  const span = getSpan(el);
  return span !== null && offset >= span.startOffset && offset <= span.endOffset;
}

function formatSwitchLabel(labelNode: CstNode, sourceText: string): string {
  const raw = getSourceSlice(labelNode, sourceText).replace(/\s+/g, ' ').trim();
  if (raw.startsWith('default')) return 'default';
  const cleaned = raw.replace(/^case\s+/, '').replace(/[:\->]+$/, '').trim();
  return `case ${cleaned}`;
}

function formatSwitchLabelsGroup(labels: CstNode[], sourceText: string): string {
  let hasDefault = false;
  const cases: string[] = [];
  for (const lbl of labels) {
    const raw = getSourceSlice(lbl, sourceText).replace(/\s+/g, ' ').trim();
    if (raw.startsWith('default')) {
      hasDefault = true;
    } else {
      const cleaned = raw.replace(/^case\s+/, '').replace(/:$/, '').trim();
      if (cleaned) cases.push(cleaned);
    }
  }
  if (hasDefault && cases.length === 0) return 'default';
  const base = `case ${cases.join(', ')}`;
  return hasDefault ? `${base}, default` : base;
}
