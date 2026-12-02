import * as vscode from 'vscode';
import { TypeResolver } from '../parser/typeResolver.js';
import { normalizeFsPath } from '../parser/workspaceIndex.js';

const TARGET_PATTERN =
  /\b(?:toNextExecutor|resumeToNextExecutor|toNextPreExecutor|toNextPostExecutor|toNextBeforeExecutor|toNextAfterExecutor|startWith)\s*\(\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\b|@(?:StartPreExecutor|StartPostExecutor)\s*\(\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\s*\)/g;

export class StackSagaDefinitionProvider implements vscode.DefinitionProvider {
  constructor(private readonly getResolver: () => TypeResolver) {}

  public provideDefinition(
    document: vscode.TextDocument,
    position: vscode.Position
  ): vscode.Location | null {
    const lineText = document.lineAt(position.line).text;
    const resolver = this.getResolver();
    const normPath = normalizeFsPath(document.fileName);
    const parsedFile = resolver
      .getAllFiles()
      .find((f) => normalizeFsPath(f.filePath) === normPath);
    if (!parsedFile) return null;

    TARGET_PATTERN.lastIndex = 0;
    let match: RegExpExecArray | null;
    while ((match = TARGET_PATTERN.exec(lineText)) !== null) {
      const rawName = match[1] ?? match[2];
      if (!rawName) continue;
      const startCol = match.index;
      const endCol = match.index + match[0].length;
      if (position.character < startCol || position.character > endCol) continue;

      const enclosingQName = parsedFile.classes[0]?.qualifiedName ?? null;
      const targetQName = resolver.resolveTypeName(rawName, parsedFile, enclosingQName);
      if (!targetQName) continue;

      const targetEntry = resolver.getClass(targetQName);
      if (!targetEntry) continue;

      const targetLine = Math.max(0, targetEntry.parsedClass.nameLineNumber - 1);
      const targetCol = Math.max(0, targetEntry.parsedClass.nameColumn - 1);
      return new vscode.Location(
        vscode.Uri.file(targetEntry.parsedFile.filePath),
        new vscode.Range(targetLine, targetCol, targetLine, targetCol)
      );
    }

    return null;
  }
}
