import * as vscode from 'vscode';
import { DomainEntityModel, ExecutorModel, SourceLocation } from '../model/domainModel.js';
import { ParsedClass, ParsedFile } from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';
import { normalizeFsPath } from '../parser/workspaceIndex.js';
import {
  resolveExecutorInterface,
  resolveListenerInterface,
} from '../scanner/stackSagaScanner.js';

export interface QuickPickNavItem extends vscode.QuickPickItem {
  location: SourceLocation;
}

export function formatSingleLineSnippet(raw: string): string {
  const collapsed = raw.replace(/\s+/g, ' ').replace(/\s+\./g, '.').trim();
  return collapsed.length > 110 ? collapsed.slice(0, 107) + '...' : collapsed;
}

export class StackSagaCodeLensProvider implements vscode.CodeLensProvider {
  private readonly _onDidChangeCodeLenses = new vscode.EventEmitter<void>();
  public readonly onDidChangeCodeLenses = this._onDidChangeCodeLenses.event;

  constructor(
    private readonly getResolver: () => TypeResolver,
    private readonly getDomains: () => DomainEntityModel[]
  ) {}

  public refresh(): void {
    this._onDidChangeCodeLenses.fire();
  }

  public provideCodeLenses(document: vscode.TextDocument): vscode.CodeLens[] {
    const enabled = vscode.workspace
      .getConfiguration('stacksaga')
      .get<boolean>('enableCodeLens', true);
    if (!enabled) return [];

    const resolver = this.getResolver();
    const targetNorm = normalizeFsPath(document.fileName);
    const parsedFile = resolver
      .getAllFiles()
      .find((f) => normalizeFsPath(f.filePath) === targetNorm);
    if (!parsedFile) return [];

    const domains = this.getDomains();
    const lenses: vscode.CodeLens[] = [];

    for (const cls of parsedFile.classes) {
      this.collectClassLenses(cls, parsedFile, resolver, domains, lenses);
    }

    return lenses;
  }

  private collectClassLenses(
    cls: ParsedClass,
    file: ParsedFile,
    resolver: TypeResolver,
    domains: DomainEntityModel[],
    lenses: vscode.CodeLens[]
  ): void {
    const range = new vscode.Range(
      Math.max(0, cls.nameLineNumber - 1),
      0,
      Math.max(0, cls.nameLineNumber - 1),
      0
    );

    const matchingDomain = domains.find((d) => d.qualifiedName === cls.qualifiedName);
    if (matchingDomain) {
      lenses.push(
        new vscode.CodeLens(range, {
          title: 'StackSaga: Open Flow Diagram',
          command: 'stacksaga.openFlowDiagram',
          arguments: [matchingDomain],
        })
      );

      const navItems = this.buildDomainComponentQuickPickItems(matchingDomain);
      if (navItems.length > 0) {
        lenses.push(
          new vscode.CodeLens(range, {
            title: `StackSaga: Navigate Components (${navItems.length})`,
            command: 'stacksaga.showQuickPick',
            arguments: [`Components of ${matchingDomain.className}`, navItems],
          })
        );
      }
    }

    const execMatch = resolveExecutorInterface(cls, resolver);
    if (execMatch) {
      const domainEntry = resolver.getClass(execMatch.domainEntityQName);
      if (domainEntry) {
        lenses.push(
          new vscode.CodeLens(range, {
            title: `StackSaga: -> DomainEntity (${domainEntry.parsedClass.name})`,
            command: 'stacksaga.jumpToSource',
            arguments: [
              {
                filePath: domainEntry.parsedFile.filePath,
                lineNumber: domainEntry.parsedClass.nameLineNumber,
              },
            ],
          })
        );
      }

      if ((execMatch.category === 'PRE' || execMatch.category === 'POST') && execMatch.hostCommandQName) {
        const hostEntry = resolver.getClass(execMatch.hostCommandQName);
        if (hostEntry) {
          const doRevert = hostEntry.parsedClass.methods.find((m) => m.name === 'doRevert');
          lenses.push(
            new vscode.CodeLens(range, {
              title: `StackSaga: -> Host doRevert (${hostEntry.parsedClass.name})`,
              command: 'stacksaga.jumpToSource',
              arguments: [
                {
                  filePath: hostEntry.parsedFile.filePath,
                  lineNumber: doRevert ? doRevert.lineNumber : hostEntry.parsedClass.nameLineNumber,
                },
              ],
            })
          );
        }
      }

      const callerItems = this.findCallersQuickPickItems(cls, resolver, domains);
      if (callerItems.length > 0) {
        lenses.push(
          new vscode.CodeLens(range, {
            title: `StackSaga: Callers & Hooks (${callerItems.length})`,
            command: 'stacksaga.showQuickPick',
            arguments: [`Callers & Hooks for ${cls.name}`, callerItems],
          })
        );
      }
    }

    const listenerMatch = resolveListenerInterface(cls, resolver);
    if (listenerMatch) {
      const domain = domains.find((d) => d.qualifiedName === listenerMatch.domainEntityQName);
      if (domain) {
        const items: QuickPickNavItem[] = [
          {
            label: `$(symbol-class) ${domain.className}`,
            description: 'DomainEntity',
            location: domain.location,
          },
          ...domain.executors.map((e) => ({
            label: `$(zap) ${e.className}`,
            description: `${e.category}${e.executeFor ? ` (${e.executeFor})` : ''}`,
            location: e.location,
          })),
        ];
        lenses.push(
          new vscode.CodeLens(range, {
            title: `StackSaga: -> DomainEntity & Executors (${items.length})`,
            command: 'stacksaga.showQuickPick',
            arguments: [`Components for ${domain.className}`, items],
          })
        );
      }
    }

    // Inline lenses on transition calls & hook annotations
    this.collectTransitionCallLenses(cls, file, resolver, lenses);

    for (const nested of cls.nestedClasses) {
      this.collectClassLenses(nested, file, resolver, domains, lenses);
    }
  }

  private collectTransitionCallLenses(
    cls: ParsedClass,
    file: ParsedFile,
    resolver: TypeResolver,
    lenses: vscode.CodeLens[]
  ): void {
    const methodRegex =
      /\b(toNextExecutor|resumeToNextExecutor|toNextPreExecutor|toNextPostExecutor|toNextBeforeExecutor|toNextAfterExecutor|startWith)\s*\(\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\b/g;

    for (const method of cls.methods) {
      const baseLine =
        method.bodyStartOffset > 0
          ? file.sourceText.slice(0, method.bodyStartOffset).split('\n').length
          : method.lineNumber;

      let m: RegExpExecArray | null;
      while ((m = methodRegex.exec(method.bodyText)) !== null) {
        const targetQName = resolver.resolveTypeName(m[2], file, cls.qualifiedName);
        const targetEntry = targetQName ? resolver.getClass(targetQName) : undefined;
        if (!targetEntry) continue;

        const lineOffset = method.bodyText.slice(0, m.index).split('\n').length - 1;
        const lineIdx = Math.max(0, baseLine + lineOffset - 1);
        const r = new vscode.Range(lineIdx, 0, lineIdx, 0);

        lenses.push(
          new vscode.CodeLens(r, {
            title: `StackSaga: -> ${targetEntry.parsedClass.name}`,
            command: 'stacksaga.jumpToSource',
            arguments: [
              {
                filePath: targetEntry.parsedFile.filePath,
                lineNumber: targetEntry.parsedClass.nameLineNumber,
              },
            ],
          })
        );
      }

      // Hook annotations on doRevert
      if (method.name === 'doRevert') {
        for (const ann of method.annotations) {
          if (ann.classLiterals.length === 0) continue;
          const targetQName = resolver.resolveTypeName(
            ann.classLiterals[0],
            file,
            cls.qualifiedName
          );
          const targetEntry = targetQName ? resolver.getClass(targetQName) : undefined;
          if (!targetEntry) continue;

          const lineIdx = Math.max(0, ann.lineNumber - 1);
          lenses.push(
            new vscode.CodeLens(new vscode.Range(lineIdx, 0, lineIdx, 0), {
              title: `StackSaga: -> ${targetEntry.parsedClass.name}`,
              command: 'stacksaga.jumpToSource',
              arguments: [
                {
                  filePath: targetEntry.parsedFile.filePath,
                  lineNumber: targetEntry.parsedClass.nameLineNumber,
                },
              ],
            })
          );
        }
      }
    }
  }

  private buildDomainComponentQuickPickItems(domain: DomainEntityModel): QuickPickNavItem[] {
    const items: QuickPickNavItem[] = [];
    const addExec = (e: ExecutorModel) => {
      items.push({
        label: `[${e.category}] ${e.className}`,
        description: e.executeFor ?? undefined,
        location: e.location,
      });
      for (const h of e.preExecutors) addExec(h);
      for (const h of e.postExecutors) addExec(h);
    };

    for (const e of domain.executors) addExec(e);
    for (const l of domain.listeners) {
      items.push({
        label: `[LISTENER] ${l.className}`,
        description: l.runtime,
        location: l.location,
      });
    }
    for (const u of domain.templateUsages) {
      items.push({
        label: `[TEMPLATE] ${u.enclosingClassName}${u.enclosingMethodName ? `.${u.enclosingMethodName}()` : ''}`,
        description: u.usageKind,
        location: { filePath: u.filePath, lineNumber: u.lineNumber },
      });
    }
    return items;
  }

  private findCallersQuickPickItems(
    targetClass: ParsedClass,
    resolver: TypeResolver,
    domains: DomainEntityModel[]
  ): QuickPickNavItem[] {
    const items: QuickPickNavItem[] = [];
    const targetQName = targetClass.qualifiedName;
    const refRegex =
      /([A-Za-z0-9_$.\s\n]*\b(?:toNextExecutor|resumeToNextExecutor|toNextPreExecutor|toNextPostExecutor|toNextBeforeExecutor|toNextAfterExecutor|startWith)\s*\(\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\s*\))/g;

    for (const { parsedClass: ownerCls, parsedFile: ownerFile } of resolver.getAllClasses()) {
      for (const method of ownerCls.methods) {
        const baseLine =
          method.bodyStartOffset > 0
            ? ownerFile.sourceText.slice(0, method.bodyStartOffset).split('\n').length
            : method.lineNumber;

        let m: RegExpExecArray | null;
        while ((m = refRegex.exec(method.bodyText)) !== null) {
          const resolved = resolver.resolveTypeName(m[2], ownerFile, ownerCls.qualifiedName);
          if (resolved !== targetQName) continue;

          const lineOffset = method.bodyText.slice(0, m.index).split('\n').length - 1;
          const lineNumber = baseLine + lineOffset;
          const snippet = formatSingleLineSnippet(m[1]);
          items.push({
            label: snippet,
            description: `(in ${ownerCls.name}.${method.name}())`,
            location: { filePath: ownerFile.filePath, lineNumber },
          });
        }
      }
    }

    // Also include attached pre/post hooks if targetClass is a primary executor
    for (const d of domains) {
      const execModel = d.executors.find((e) => e.qualifiedName === targetQName);
      if (execModel) {
        for (const h of [...execModel.preExecutors, ...execModel.postExecutors]) {
          items.push({
            label: `[${h.category}] ${h.className}`,
            description: h.executeFor ? `(${h.executeFor})` : 'Hook',
            location: h.location,
          });
        }
      }
    }

    return items;
  }
}
