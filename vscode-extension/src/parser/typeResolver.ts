import { StackSagaConstants } from '../constants/stackSagaConstants.js';
import {
  flattenClasses,
  ParsedAnnotation,
  ParsedClass,
  ParsedFile,
  ParsedTypeRef,
} from './javaAstParser.js';

const KNOWN_STACKSAGA_FQNS: string[] = [
  StackSagaConstants.DOMAIN_ENTITY_BASE,
  StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE,
  StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN,
  StackSagaConstants.SAGA_DOMAIN_ENTITY_VERSION_ANN,
  StackSagaConstants.SAGA_EXECUTOR_ANN,
  StackSagaConstants.START_PRE_EXECUTOR_ANN,
  StackSagaConstants.START_POST_EXECUTOR_ANN,
  StackSagaConstants.COMMAND_EXECUTOR,
  StackSagaConstants.REACTIVE_COMMAND_EXECUTOR,
  StackSagaConstants.QUERY_EXECUTOR,
  StackSagaConstants.REACTIVE_QUERY_EXECUTOR,
  StackSagaConstants.PRE_EXECUTOR,
  StackSagaConstants.REACTIVE_PRE_EXECUTOR,
  StackSagaConstants.POST_EXECUTOR,
  StackSagaConstants.REACTIVE_POST_EXECUTOR,
  StackSagaConstants.TX_EVENT_LISTENER,
  StackSagaConstants.REACTIVE_TX_EVENT_LISTENER,
  StackSagaConstants.SAGA_TEMPLATE,
  StackSagaConstants.NON_RETRYABLE_EXCEPTION,
  StackSagaConstants.LOMBOK_NO_ARGS_CONSTRUCTOR,
  'org.stacksaga.api.ProcessStepManager',
  'org.stacksaga.api.RevertStepManager',
  'org.stacksaga.api.PreStepManager',
  'org.stacksaga.api.PostStepManager',
  'org.stacksaga.api.step.ProcessStepManager',
  'org.stacksaga.api.step.RevertStepManager',
  'org.stacksaga.api.step.PreStepManager',
  'org.stacksaga.api.step.PostStepManager',
];

const KNOWN_BY_SIMPLE_NAME = new Map<string, string>();
for (const fqn of KNOWN_STACKSAGA_FQNS) {
  const simple = fqn.slice(fqn.lastIndexOf('.') + 1);
  if (!KNOWN_BY_SIMPLE_NAME.has(simple)) {
    KNOWN_BY_SIMPLE_NAME.set(simple, fqn);
  }
}

const JAVA_LANG_TYPES = new Set([
  'Object',
  'String',
  'Integer',
  'Long',
  'Double',
  'Float',
  'Boolean',
  'Byte',
  'Short',
  'Character',
  'Void',
  'Number',
  'Exception',
  'RuntimeException',
  'Throwable',
  'Error',
  'Class',
  'Enum',
  'Record',
]);

export interface IndexedClassEntry {
  parsedClass: ParsedClass;
  parsedFile: ParsedFile;
}

export class TypeResolver {
  private readonly classesByQName = new Map<string, IndexedClassEntry>();
  private readonly filesByPath = new Map<string, ParsedFile>();

  constructor(files: Iterable<ParsedFile>) {
    for (const file of files) {
      this.filesByPath.set(file.filePath, file);
      for (const cls of flattenClasses(file.classes)) {
        this.classesByQName.set(cls.qualifiedName, { parsedClass: cls, parsedFile: file });
      }
    }
  }

  public getAllClasses(): IndexedClassEntry[] {
    return Array.from(this.classesByQName.values());
  }

  public getAllFiles(): ParsedFile[] {
    return Array.from(this.filesByPath.values());
  }

  public getClass(qualifiedName: string): IndexedClassEntry | undefined {
    return this.classesByQName.get(qualifiedName);
  }

  public isConcreteClass(cls: ParsedClass): boolean {
    return (
      cls.kind === 'class' &&
      !cls.isAbstract
    );
  }

  public resolveTypeName(
    rawTypeName: string,
    contextFile: ParsedFile,
    enclosingClassQName?: string | null
  ): string | null {
    const cleaned = rawTypeName.replace(/<.*>$/, '').replace(/\[\]$/, '').trim();
    if (!cleaned) return null;

    // 1. Already qualified?
    if (cleaned.includes('.')) {
      if (this.classesByQName.has(cleaned) || KNOWN_STACKSAGA_FQNS.includes(cleaned)) {
        return cleaned;
      }
      // Could be Outer.Inner in same package or imported Outer
      const firstSeg = cleaned.slice(0, cleaned.indexOf('.'));
      const rest = cleaned.slice(cleaned.indexOf('.') + 1);
      const resolvedOuter = this.resolveTypeName(firstSeg, contextFile, enclosingClassQName);
      if (resolvedOuter) {
        const candidate = `${resolvedOuter}.${rest}`;
        if (this.classesByQName.has(candidate)) return candidate;
      }
      if (contextFile.packageName) {
        const pkgCandidate = `${contextFile.packageName}.${cleaned}`;
        if (this.classesByQName.has(pkgCandidate)) return pkgCandidate;
      }
      return cleaned;
    }

    // 2. Nested class inside enclosing class
    if (enclosingClassQName) {
      const nestedCandidate = `${enclosingClassQName}.${cleaned}`;
      if (this.classesByQName.has(nestedCandidate)) return nestedCandidate;
    }

    // 3. Nested or top-level class in same file
    for (const topCls of contextFile.classes) {
      if (topCls.name === cleaned) return topCls.qualifiedName;
      for (const nested of flattenClasses(topCls.nestedClasses)) {
        if (nested.name === cleaned) return nested.qualifiedName;
      }
    }

    // 4. Explicit non-wildcard imports
    for (const imp of contextFile.imports) {
      if (!imp.isWildcard && !imp.isStatic) {
        const simple = imp.fqn.slice(imp.fqn.lastIndexOf('.') + 1);
        if (simple === cleaned) {
          return imp.fqn;
        }
      }
    }

    // 5. Same package in indexed classes
    if (contextFile.packageName) {
      const samePkg = `${contextFile.packageName}.${cleaned}`;
      if (this.classesByQName.has(samePkg)) {
        return samePkg;
      }
    }

    // 6. Wildcard imports against indexed classes & known StackSaga FQNs
    for (const imp of contextFile.imports) {
      if (imp.isWildcard && !imp.isStatic) {
        const candidate = `${imp.fqn}.${cleaned}`;
        if (this.classesByQName.has(candidate) || KNOWN_STACKSAGA_FQNS.includes(candidate)) {
          return candidate;
        }
      }
    }

    // 7. java.lang
    if (JAVA_LANG_TYPES.has(cleaned)) {
      return `java.lang.${cleaned}`;
    }

    // 8. Top-level class with default package
    if (this.classesByQName.has(cleaned)) {
      return cleaned;
    }

    return null;
  }

  public resolveAnnotationFqn(ann: ParsedAnnotation, contextFile: ParsedFile): string | null {
    const resolved = this.resolveTypeName(ann.name, contextFile);
    if (resolved) return resolved;
    return KNOWN_BY_SIMPLE_NAME.get(ann.name) ?? null;
  }

  public findAnnotation(
    annotations: ParsedAnnotation[],
    targetFqn: string,
    contextFile: ParsedFile
  ): ParsedAnnotation | undefined {
    const targetSimple = targetFqn.slice(targetFqn.lastIndexOf('.') + 1);
    for (const ann of annotations) {
      if (ann.name === targetFqn) return ann;
      const resolved = this.resolveTypeName(ann.name, contextFile);
      if (resolved === targetFqn) return ann;
      // Fallback if import is wildcard or missing in test snippet
      if (ann.name === targetSimple && resolved === null) {
        const hasWildcard = contextFile.imports.some(
          (i) => i.isWildcard && targetFqn.startsWith(i.fqn + '.')
        );
        if (hasWildcard) return ann;
      }
    }
    return undefined;
  }

  public isInheritor(classQName: string, targetBaseQName: string): boolean {
    if (classQName === targetBaseQName) return true;
    const visited = new Set<string>();
    const queue: string[] = [classQName];

    while (queue.length > 0) {
      const current = queue.shift()!;
      if (visited.has(current)) continue;
      visited.add(current);

      if (current === targetBaseQName) return true;

      const entry = this.classesByQName.get(current);
      if (!entry) continue;

      const { parsedClass, parsedFile } = entry;
      if (parsedClass.superClass) {
        const superQ = this.resolveTypeName(
          parsedClass.superClass.baseName,
          parsedFile,
          parsedClass.qualifiedName
        );
        if (superQ) {
          if (superQ === targetBaseQName) return true;
          queue.push(superQ);
        }
      }
      for (const iface of parsedClass.interfaces) {
        const ifaceQ = this.resolveTypeName(
          iface.baseName,
          parsedFile,
          parsedClass.qualifiedName
        );
        if (ifaceQ) {
          if (ifaceQ === targetBaseQName) return true;
          queue.push(ifaceQ);
        }
      }
    }
    return false;
  }

  public resolveSuperTypeArguments(
    classQName: string,
    targetBaseQName: string
  ): (string | null)[] | null {
    const visited = new Set<string>();
    const queue: { qName: string; typeArgsMap: Map<string, string | null> }[] = [
      { qName: classQName, typeArgsMap: new Map() },
    ];

    while (queue.length > 0) {
      const { qName } = queue.shift()!;
      if (visited.has(qName)) continue;
      visited.add(qName);

      const entry = this.classesByQName.get(qName);
      if (!entry) continue;
      const { parsedClass, parsedFile } = entry;

      const directRefs: ParsedTypeRef[] = [];
      if (parsedClass.superClass) directRefs.push(parsedClass.superClass);
      directRefs.push(...parsedClass.interfaces);

      for (const ref of directRefs) {
        const resolvedBase = this.resolveTypeName(ref.baseName, parsedFile, parsedClass.qualifiedName);
        if (!resolvedBase) continue;

        if (resolvedBase === targetBaseQName) {
          return ref.typeArguments.map((arg) =>
            this.resolveTypeName(arg.baseName, parsedFile, parsedClass.qualifiedName)
          );
        }

        queue.push({ qName: resolvedBase, typeArgsMap: new Map() });
      }
    }

    return null;
  }
}
