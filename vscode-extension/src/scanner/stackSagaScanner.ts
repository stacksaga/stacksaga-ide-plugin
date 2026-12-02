import { StackSagaConstants } from '../constants/stackSagaConstants.js';
import {
  DomainEntityModel,
  ExecutionRuntime,
  ExecutorCategory,
  ExecutorModel,
  ListenerModel,
  SagaTemplateUsageModel,
  SagaValidationIssue,
} from '../model/domainModel.js';
import {
  getAnnotationStringAttribute,
  ParsedAnnotation,
  ParsedClass,
  ParsedFile,
} from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';
import { scanAllSagaTemplateUsages } from './sagaTemplateHelper.js';

export const EXECUTOR_INTERFACE_SPECS: ReadonlyArray<{
  fqn: string;
  category: ExecutorCategory;
  runtime: ExecutionRuntime;
}> = [
  { fqn: StackSagaConstants.COMMAND_EXECUTOR, category: 'COMMAND', runtime: 'BLOCKING' },
  { fqn: StackSagaConstants.REACTIVE_COMMAND_EXECUTOR, category: 'COMMAND', runtime: 'REACTIVE' },
  { fqn: StackSagaConstants.QUERY_EXECUTOR, category: 'QUERY', runtime: 'BLOCKING' },
  { fqn: StackSagaConstants.REACTIVE_QUERY_EXECUTOR, category: 'QUERY', runtime: 'REACTIVE' },
  { fqn: StackSagaConstants.PRE_EXECUTOR, category: 'PRE', runtime: 'BLOCKING' },
  { fqn: StackSagaConstants.REACTIVE_PRE_EXECUTOR, category: 'PRE', runtime: 'REACTIVE' },
  { fqn: StackSagaConstants.POST_EXECUTOR, category: 'POST', runtime: 'BLOCKING' },
  { fqn: StackSagaConstants.REACTIVE_POST_EXECUTOR, category: 'POST', runtime: 'REACTIVE' },
];

export const LISTENER_INTERFACE_SPECS: ReadonlyArray<{
  fqn: string;
  runtime: ExecutionRuntime;
}> = [
  { fqn: StackSagaConstants.TX_EVENT_LISTENER, runtime: 'BLOCKING' },
  { fqn: StackSagaConstants.REACTIVE_TX_EVENT_LISTENER, runtime: 'REACTIVE' },
];

export interface ExecutorInterfaceMatch {
  category: ExecutorCategory;
  runtime: ExecutionRuntime;
  domainEntityQName: string;
  hostCommandQName: string | null;
}

export interface ListenerInterfaceMatch {
  runtime: ExecutionRuntime;
  domainEntityQName: string;
}

export interface RawDomainEntity {
  parsedClass: ParsedClass;
  parsedFile: ParsedFile;
  qualifiedName: string;
  sagaName: string | null;
  version: string | null;
  hasAnnotation: boolean;
}

export interface RawExecutor {
  parsedClass: ParsedClass;
  parsedFile: ParsedFile;
  qualifiedName: string;
  domainEntityQName: string;
  hostCommandQName: string | null;
  beanName: string | null;
  executeFor: string | null;
  category: ExecutorCategory;
  runtime: ExecutionRuntime;
}

export interface RawListener {
  parsedClass: ParsedClass;
  parsedFile: ParsedFile;
  qualifiedName: string;
  domainEntityQName: string;
  runtime: ExecutionRuntime;
}

export type DomainValidatorFn = (
  domain: RawDomainEntity,
  resolver: TypeResolver
) => SagaValidationIssue[];

export function resolveExecutorInterface(
  cls: ParsedClass,
  resolver: TypeResolver
): ExecutorInterfaceMatch | null {
  if (!resolver.isConcreteClass(cls)) return null;
  for (const spec of EXECUTOR_INTERFACE_SPECS) {
    if (!resolver.isInheritor(cls.qualifiedName, spec.fqn)) continue;
    const args = resolver.resolveSuperTypeArguments(cls.qualifiedName, spec.fqn);
    const domainEntityQName = args?.[0] ?? null;
    if (!domainEntityQName) continue;
    const hostCommandQName =
      spec.category === 'PRE' || spec.category === 'POST' ? (args?.[1] ?? null) : null;
    return {
      category: spec.category,
      runtime: spec.runtime,
      domainEntityQName,
      hostCommandQName,
    };
  }
  return null;
}

export function resolveListenerInterface(
  cls: ParsedClass,
  resolver: TypeResolver
): ListenerInterfaceMatch | null {
  if (!resolver.isConcreteClass(cls)) return null;
  for (const spec of LISTENER_INTERFACE_SPECS) {
    if (!resolver.isInheritor(cls.qualifiedName, spec.fqn)) continue;
    const args = resolver.resolveSuperTypeArguments(cls.qualifiedName, spec.fqn);
    const domainEntityQName = args?.[0] ?? null;
    if (!domainEntityQName) continue;
    return {
      runtime: spec.runtime,
      domainEntityQName,
    };
  }
  return null;
}

export function extractDomainEntityVersion(ann: ParsedAnnotation): string | null {
  const versionAnn = ann.nestedAnnotations['version'];
  if (!versionAnn) return null;
  const parseNum = (v: string | undefined): number | null => {
    if (!v) return null;
    const n = Number.parseInt(v.trim(), 10);
    return Number.isNaN(n) ? null : n;
  };
  const major = parseNum(versionAnn.attributes['major']);
  if (major === null) return null;
  const minor = parseNum(versionAnn.attributes['minor']) ?? 0;
  const patch = parseNum(versionAnn.attributes['patch']) ?? 0;
  return `${major}.${minor}.${patch}`;
}

export class StackSagaScanner {
  constructor(
    private readonly resolver: TypeResolver,
    private readonly validatorFn?: DomainValidatorFn
  ) {}

  public scan(): DomainEntityModel[] {
    const domainEntities = this.discoverDomainEntities();
    if (domainEntities.length === 0) return [];

    const domainByQName = new Map(domainEntities.map((d) => [d.qualifiedName, d]));
    const executors = this.discoverExecutors(domainByQName);
    const listeners = this.discoverListeners(domainByQName);
    const templateUsages = this.discoverSagaTemplateUsages(domainByQName);

    return domainEntities
      .sort((a, b) => a.parsedClass.name.localeCompare(b.parsedClass.name))
      .map((entity) => {
        const entityExecutors = executors.filter((e) => e.domainEntityQName === entity.qualifiedName);
        const primaryExecutors = entityExecutors.filter(
          (e) => e.category === 'COMMAND' || e.category === 'QUERY'
        );
        const preExecutors = entityExecutors.filter((e) => e.category === 'PRE');
        const postExecutors = entityExecutors.filter((e) => e.category === 'POST');

        const categoryOrder: Record<ExecutorCategory, number> = {
          COMMAND: 0,
          QUERY: 1,
          PRE: 2,
          POST: 3,
        };

        const executorModels = primaryExecutors
          .sort(
            (a, b) =>
              categoryOrder[a.category] - categoryOrder[b.category] ||
              a.parsedClass.name.localeCompare(b.parsedClass.name)
          )
          .map((primary) => {
            const attachedPre = this.collectAttachedSubExecutors(
              primary,
              StackSagaConstants.START_PRE_EXECUTOR_ANN,
              preExecutors
            ).map((h) => this.toExecutorModel(h));

            const attachedPost = this.collectAttachedSubExecutors(
              primary,
              StackSagaConstants.START_POST_EXECUTOR_ANN,
              postExecutors
            ).map((h) => this.toExecutorModel(h));

            return this.toExecutorModel(primary, attachedPre, attachedPost);
          });

        const entityListeners: ListenerModel[] = listeners
          .filter((l) => l.domainEntityQName === entity.qualifiedName)
          .sort((a, b) => a.parsedClass.name.localeCompare(b.parsedClass.name))
          .map((l) => ({
            className: l.parsedClass.name,
            qualifiedName: l.qualifiedName,
            runtime: l.runtime,
            location: {
              filePath: l.parsedClass.filePath,
              lineNumber: l.parsedClass.nameLineNumber,
              column: l.parsedClass.nameColumn,
            },
          }));

        const entityUsages = (templateUsages.get(entity.qualifiedName) ?? []).sort(
          (a, b) =>
            a.enclosingClassName.localeCompare(b.enclosingClassName) || a.lineNumber - b.lineNumber
        );

        const validationIssues = this.validatorFn
          ? this.validatorFn(entity, this.resolver)
          : [];

        return {
          className: entity.parsedClass.name,
          qualifiedName: entity.qualifiedName,
          sagaName: entity.sagaName,
          version: entity.version,
          hasSagaDomainEntityAnnotation: entity.hasAnnotation,
          location: {
            filePath: entity.parsedClass.filePath,
            lineNumber: entity.parsedClass.nameLineNumber,
            column: entity.parsedClass.nameColumn,
          },
          executors: executorModels,
          listeners: entityListeners,
          templateUsages: entityUsages,
          validationIssues,
          errorCount: validationIssues.filter((i) => i.severity === 'ERROR').length,
          warningCount: validationIssues.filter((i) => i.severity === 'WARNING').length,
        };
      });
  }

  public discoverDomainEntities(): RawDomainEntity[] {
    const result: RawDomainEntity[] = [];
    for (const { parsedClass, parsedFile } of this.resolver.getAllClasses()) {
      if (!this.resolver.isConcreteClass(parsedClass)) continue;
      if (!this.resolver.isInheritor(parsedClass.qualifiedName, StackSagaConstants.DOMAIN_ENTITY_BASE)) {
        continue;
      }

      const ann = this.resolver.findAnnotation(
        parsedClass.annotations,
        StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN,
        parsedFile
      );
      const rawName = ann ? getAnnotationStringAttribute(ann, 'name') : null;
      const sagaName = rawName && rawName.trim() ? rawName.trim() : null;
      const version = ann ? extractDomainEntityVersion(ann) : null;

      result.push({
        parsedClass,
        parsedFile,
        qualifiedName: parsedClass.qualifiedName,
        sagaName,
        version,
        hasAnnotation: ann !== undefined,
      });
    }
    return result;
  }

  public discoverExecutors(domainByQName: Map<string, RawDomainEntity>): RawExecutor[] {
    const discovered = new Map<string, RawExecutor>();
    for (const { parsedClass, parsedFile } of this.resolver.getAllClasses()) {
      if (discovered.has(parsedClass.qualifiedName)) continue;
      const match = resolveExecutorInterface(parsedClass, this.resolver);
      if (!match) continue;
      if (!domainByQName.has(match.domainEntityQName)) continue;

      const executorAnn = this.resolver.findAnnotation(
        parsedClass.annotations,
        StackSagaConstants.SAGA_EXECUTOR_ANN,
        parsedFile
      );
      const rawBean = executorAnn ? getAnnotationStringAttribute(executorAnn, 'value') : null;
      const rawExecFor = executorAnn ? getAnnotationStringAttribute(executorAnn, 'executeFor') : null;

      discovered.set(parsedClass.qualifiedName, {
        parsedClass,
        parsedFile,
        qualifiedName: parsedClass.qualifiedName,
        domainEntityQName: match.domainEntityQName,
        hostCommandQName: match.hostCommandQName,
        beanName: rawBean && rawBean.trim() ? rawBean.trim() : null,
        executeFor: rawExecFor && rawExecFor.trim() ? rawExecFor.trim() : null,
        category: match.category,
        runtime: match.runtime,
      });
    }
    return Array.from(discovered.values());
  }

  private collectAttachedSubExecutors(
    host: RawExecutor,
    annotationFqn: string,
    candidates: RawExecutor[]
  ): RawExecutor[] {
    const attached = new Map<string, RawExecutor>();
    const candidateByQName = new Map(candidates.map((c) => [c.qualifiedName, c]));

    const starterQName = this.findRevertStarterClassQName(host.parsedClass, host.parsedFile, annotationFqn);
    if (starterQName) {
      const queue: string[] = [starterQName];
      const visited = new Set<string>();
      while (queue.length > 0) {
        const currentQName = queue.shift()!;
        if (visited.has(currentQName)) continue;
        visited.add(currentQName);

        const currentExec = candidateByQName.get(currentQName);
        if (!currentExec) continue;
        attached.set(currentExec.qualifiedName, currentExec);

        // Follow hook-to-hook transition calls inside doRevert
        const nextHooks = this.findNextHookTargetsInDoRevert(currentExec.parsedClass, currentExec.parsedFile);
        for (const nextQName of nextHooks) {
          if (!visited.has(nextQName)) {
            queue.push(nextQName);
          }
        }
      }
    }

    // Also include any concrete PreExecutor/PostExecutor whose 2nd generic arg matches HostCommand
    candidates
      .filter((c) => c.hostCommandQName === host.qualifiedName)
      .sort((a, b) => a.parsedClass.name.localeCompare(b.parsedClass.name))
      .forEach((c) => {
        if (!attached.has(c.qualifiedName)) {
          attached.set(c.qualifiedName, c);
        }
      });

    return Array.from(attached.values());
  }

  private findRevertStarterClassQName(
    commandClass: ParsedClass,
    contextFile: ParsedFile,
    annotationFqn: string
  ): string | null {
    for (const method of commandClass.methods) {
      if (method.name !== 'doRevert') continue;
      const ann = this.resolver.findAnnotation(method.annotations, annotationFqn, contextFile);
      if (!ann || ann.classLiterals.length === 0) continue;
      const resolved = this.resolver.resolveTypeName(
        ann.classLiterals[0],
        contextFile,
        commandClass.qualifiedName
      );
      if (resolved) return resolved;
    }
    return null;
  }

  private findNextHookTargetsInDoRevert(hookClass: ParsedClass, contextFile: ParsedFile): string[] {
    const targets: string[] = [];
    const regex =
      /\b(?:toNextPreExecutor|toNextBeforeExecutor|toNextPostExecutor|toNextAfterExecutor|resumeToNextExecutor)\s*\(\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\b/g;
    for (const method of hookClass.methods) {
      if (method.name !== 'doRevert') continue;
      let match: RegExpExecArray | null;
      while ((match = regex.exec(method.bodyText)) !== null) {
        const resolved = this.resolver.resolveTypeName(match[1], contextFile, hookClass.qualifiedName);
        if (resolved) targets.push(resolved);
      }
    }
    return targets;
  }

  public discoverListeners(domainByQName: Map<string, RawDomainEntity>): RawListener[] {
    const discovered = new Map<string, RawListener>();
    for (const { parsedClass, parsedFile } of this.resolver.getAllClasses()) {
      if (discovered.has(parsedClass.qualifiedName)) continue;
      const match = resolveListenerInterface(parsedClass, this.resolver);
      if (!match) continue;
      if (!domainByQName.has(match.domainEntityQName)) continue;

      discovered.set(parsedClass.qualifiedName, {
        parsedClass,
        parsedFile,
        qualifiedName: parsedClass.qualifiedName,
        domainEntityQName: match.domainEntityQName,
        runtime: match.runtime,
      });
    }
    return Array.from(discovered.values());
  }

  public discoverSagaTemplateUsages(
    domainByQName: Map<string, RawDomainEntity>
  ): Map<string, SagaTemplateUsageModel[]> {
    const usagesByDomain = new Map<string, SagaTemplateUsageModel[]>();

    for (const domainQName of domainByQName.keys()) {
      const { calls, unusedDeclarations } = scanAllSagaTemplateUsages(this.resolver, domainQName);
      const list: SagaTemplateUsageModel[] = [];

      for (const c of calls) {
        const startExecutorName = c.startExecutorQName
          ? c.startExecutorQName.slice(c.startExecutorQName.lastIndexOf('.') + 1)
          : c.startExecutorRaw;
        list.push({
          enclosingClassName: c.enclosingClass.name,
          enclosingMethodName: c.enclosingMethodName,
          usageKind: c.usageKind,
          startExecutorName,
          filePath: c.filePath,
          lineNumber: c.lineNumber,
        });
      }

      if (calls.length === 0) {
        for (const decl of unusedDeclarations) {
          list.push({
            enclosingClassName: decl.enclosingClass.name,
            enclosingMethodName: null,
            usageKind: 'DECLARATION',
            startExecutorName: null,
            filePath: decl.filePath,
            lineNumber: decl.lineNumber,
          });
        }
      }

      if (list.length > 0) {
        usagesByDomain.set(domainQName, list);
      }
    }

    return usagesByDomain;
  }

  private toExecutorModel(
    raw: RawExecutor,
    preExecutors: ExecutorModel[] = [],
    postExecutors: ExecutorModel[] = []
  ): ExecutorModel {
    return {
      className: raw.parsedClass.name,
      qualifiedName: raw.qualifiedName,
      beanName: raw.beanName,
      executeFor: raw.executeFor,
      category: raw.category,
      runtime: raw.runtime,
      location: {
        filePath: raw.parsedClass.filePath,
        lineNumber: raw.parsedClass.nameLineNumber,
        column: raw.parsedClass.nameColumn,
      },
      preExecutors,
      postExecutors,
    };
  }
}
