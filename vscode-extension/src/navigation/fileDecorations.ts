import * as vscode from 'vscode';
import { StackSagaConstants } from '../constants/stackSagaConstants.js';
import { ParsedClass } from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';
import { normalizeFsPath } from '../parser/workspaceIndex.js';
import {
  resolveExecutorInterface,
  resolveListenerInterface,
} from '../scanner/stackSagaScanner.js';

export class StackSagaFileDecorationProvider implements vscode.FileDecorationProvider {
  private readonly _onDidChangeFileDecorations = new vscode.EventEmitter<
    vscode.Uri | vscode.Uri[] | undefined
  >();
  public readonly onDidChangeFileDecorations = this._onDidChangeFileDecorations.event;

  constructor(private readonly getResolver: () => TypeResolver) {}

  public refresh(): void {
    this._onDidChangeFileDecorations.fire(undefined);
  }

  public provideFileDecoration(uri: vscode.Uri): vscode.FileDecoration | undefined {
    if (uri.scheme !== 'file' || !uri.fsPath.endsWith('.java')) return undefined;

    const enabled = vscode.workspace
      .getConfiguration('stacksaga')
      .get<boolean>('enableFileBadges', true);
    if (!enabled) return undefined;

    const resolver = this.getResolver();
    const normPath = normalizeFsPath(uri.fsPath);
    const parsedFile = resolver
      .getAllFiles()
      .find((f) => normalizeFsPath(f.filePath) === normPath);
    if (!parsedFile || parsedFile.classes.length === 0) return undefined;

    for (const cls of parsedFile.classes) {
      const dec = this.classifyClass(cls, resolver);
      if (dec) return dec;
    }

    return undefined;
  }

  private classifyClass(
    cls: ParsedClass,
    resolver: TypeResolver
  ): vscode.FileDecoration | undefined {
    if (
      resolver.isConcreteClass(cls) &&
      resolver.isInheritor(cls.qualifiedName, StackSagaConstants.DOMAIN_ENTITY_BASE)
    ) {
      return new vscode.FileDecoration(
        'DE',
        'StackSaga DomainEntity',
        new vscode.ThemeColor('charts.purple')
      );
    }

    const execMatch = resolveExecutorInterface(cls, resolver);
    if (execMatch) {
      switch (execMatch.category) {
        case 'COMMAND':
          return new vscode.FileDecoration(
            'CE',
            `StackSaga CommandExecutor (${execMatch.runtime})`,
            new vscode.ThemeColor('charts.green')
          );
        case 'QUERY':
          return new vscode.FileDecoration(
            'QE',
            `StackSaga QueryExecutor (${execMatch.runtime})`,
            new vscode.ThemeColor('charts.blue')
          );
        case 'PRE':
          return new vscode.FileDecoration(
            'PR',
            `StackSaga PreExecutor (${execMatch.runtime})`,
            new vscode.ThemeColor('charts.yellow')
          );
        case 'POST':
          return new vscode.FileDecoration(
            'PO',
            `StackSaga PostExecutor (${execMatch.runtime})`,
            new vscode.ThemeColor('charts.orange')
          );
      }
    }

    const listenerMatch = resolveListenerInterface(cls, resolver);
    if (listenerMatch) {
      return new vscode.FileDecoration(
        'TL',
        `StackSaga TransactionEventListener (${listenerMatch.runtime})`,
        new vscode.ThemeColor('charts.blue')
      );
    }

    return undefined;
  }
}
