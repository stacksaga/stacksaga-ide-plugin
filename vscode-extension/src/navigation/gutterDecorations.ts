import * as vscode from 'vscode';
import { ParsedClass, ParsedFile } from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';
import { normalizeFsPath } from '../parser/workspaceIndex.js';
import { StackSagaConstants } from '../constants/stackSagaConstants.js';
import {
  resolveExecutorInterface,
  resolveListenerInterface,
} from '../scanner/stackSagaScanner.js';

export class StackSagaGutterDecorations implements vscode.Disposable {
  private readonly decorationTypes = new Map<string, vscode.TextEditorDecorationType>();

  constructor(
    private readonly extensionUri: vscode.Uri,
    private readonly getResolver: () => TypeResolver
  ) {
    const iconFiles: Record<string, string> = {
      domain: 'domain-entity.svg',
      command: 'command-executor.svg',
      query: 'query-executor.svg',
      pre: 'pre-executor.svg',
      post: 'post-executor.svg',
      listener: 'listener.svg',
      template: 'saga-template.svg',
    };

    for (const [key, file] of Object.entries(iconFiles)) {
      this.decorationTypes.set(
        key,
        vscode.window.createTextEditorDecorationType({
          gutterIconPath: vscode.Uri.joinPath(this.extensionUri, 'media', 'icons', file),
          gutterIconSize: '16px',
        })
      );
    }
  }

  public updateEditor(editor: vscode.TextEditor | undefined): void {
    if (!editor || editor.document.languageId !== 'java') return;

    const enabled = vscode.workspace
      .getConfiguration('stacksaga')
      .get<boolean>('enableGutterIcons', true);

    if (!enabled) {
      for (const dt of this.decorationTypes.values()) {
        editor.setDecorations(dt, []);
      }
      return;
    }

    const resolver = this.getResolver();
    const normPath = normalizeFsPath(editor.document.fileName);
    const parsedFile = resolver
      .getAllFiles()
      .find((f) => normalizeFsPath(f.filePath) === normPath);

    const buckets = new Map<string, vscode.Range[]>();
    for (const key of this.decorationTypes.keys()) {
      buckets.set(key, []);
    }

    if (parsedFile) {
      for (const cls of parsedFile.classes) {
        this.collectRanges(cls, parsedFile, resolver, buckets);
      }
    }

    for (const [key, dt] of this.decorationTypes.entries()) {
      editor.setDecorations(dt, buckets.get(key) ?? []);
    }
  }

  private collectRanges(
    cls: ParsedClass,
    file: ParsedFile,
    resolver: TypeResolver,
    buckets: Map<string, vscode.Range[]>
  ): void {
    const lineIdx = Math.max(0, cls.nameLineNumber - 1);
    const range = new vscode.Range(lineIdx, 0, lineIdx, 0);

    if (resolver.isInheritor(cls.qualifiedName, StackSagaConstants.DOMAIN_ENTITY_BASE)) {
      buckets.get('domain')?.push(range);
    } else {
      const execMatch = resolveExecutorInterface(cls, resolver);
      if (execMatch) {
        const key = execMatch.category.toLowerCase();
        buckets.get(key)?.push(range);
      } else if (resolveListenerInterface(cls, resolver)) {
        buckets.get('listener')?.push(range);
      }
    }

    for (const field of cls.fields) {
      const baseQ = resolver.resolveTypeName(field.type.baseName, file, cls.qualifiedName);
      if (baseQ === StackSagaConstants.SAGA_TEMPLATE) {
        const fLine = Math.max(0, field.lineNumber - 1);
        buckets.get('template')?.push(new vscode.Range(fLine, 0, fLine, 0));
      }
    }

    for (const nested of cls.nestedClasses) {
      this.collectRanges(nested, file, resolver, buckets);
    }
  }

  public dispose(): void {
    for (const dt of this.decorationTypes.values()) {
      dt.dispose();
    }
    this.decorationTypes.clear();
  }
}
