import * as fs from 'node:fs/promises';
import * as path from 'node:path';
import * as vscode from 'vscode';
import { ParsedFile, parseJavaFile } from './javaAstParser.js';
import { TypeResolver } from './typeResolver.js';

export function normalizeFsPath(fsPath: string): string {
  const resolved = path.resolve(fsPath);
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved;
}

export class WorkspaceJavaIndex {
  private readonly files = new Map<string, ParsedFile>();
  private readonly rawPaths = new Map<string, string>(); // normalized -> original fsPath
  private typeResolver: TypeResolver = new TypeResolver([]);

  public async rebuildFromWorkspace(): Promise<void> {
    this.files.clear();
    this.rawPaths.clear();

    const uris = await vscode.workspace.findFiles(
      '**/*.java',
      '{**/target/**,**/build/**,**/.git/**,**/node_modules/**}'
    );

    const dirtyDocs = new Map<string, string>();
    for (const doc of vscode.workspace.textDocuments) {
      if (doc.uri.scheme === 'file' && doc.fileName.endsWith('.java')) {
        dirtyDocs.set(normalizeFsPath(doc.fileName), doc.getText());
      }
    }

    await Promise.all(
      uris.map(async (uri) => {
        const fsPath = uri.fsPath;
        const norm = normalizeFsPath(fsPath);
        try {
          const text = dirtyDocs.get(norm) ?? (await fs.readFile(fsPath, 'utf8'));
          this.files.set(norm, parseJavaFile(fsPath, text));
          this.rawPaths.set(norm, fsPath);
        } catch {
          // Ignore unreadable files
        }
      })
    );

    // Also include any unsaved open Java documents not yet matched
    for (const doc of vscode.workspace.textDocuments) {
      if (doc.uri.scheme === 'file' && doc.fileName.endsWith('.java')) {
        const norm = normalizeFsPath(doc.fileName);
        if (!this.files.has(norm)) {
          this.files.set(norm, parseJavaFile(doc.fileName, doc.getText()));
          this.rawPaths.set(norm, doc.fileName);
        }
      }
    }

    this.rebuildResolver();
  }

  public updateFile(fsPath: string, sourceText: string): void {
    const norm = normalizeFsPath(fsPath);
    this.files.set(norm, parseJavaFile(fsPath, sourceText));
    this.rawPaths.set(norm, fsPath);
    this.rebuildResolver();
  }

  public async reloadFileFromDisk(fsPath: string): Promise<void> {
    const norm = normalizeFsPath(fsPath);
    try {
      const text = await fs.readFile(fsPath, 'utf8');
      this.files.set(norm, parseJavaFile(fsPath, text));
      this.rawPaths.set(norm, fsPath);
    } catch {
      this.files.delete(norm);
      this.rawPaths.delete(norm);
    }
    this.rebuildResolver();
  }

  public removeFile(fsPath: string): void {
    const norm = normalizeFsPath(fsPath);
    this.files.delete(norm);
    this.rawPaths.delete(norm);
    this.rebuildResolver();
  }

  public setInMemoryFiles(entries: { filePath: string; sourceText: string }[]): void {
    this.files.clear();
    this.rawPaths.clear();
    for (const entry of entries) {
      const norm = normalizeFsPath(entry.filePath);
      this.files.set(norm, parseJavaFile(entry.filePath, entry.sourceText));
      this.rawPaths.set(norm, entry.filePath);
    }
    this.rebuildResolver();
  }

  public getTypeResolver(): TypeResolver {
    return this.typeResolver;
  }

  public getParsedFile(fsPath: string): ParsedFile | undefined {
    return this.files.get(normalizeFsPath(fsPath));
  }

  public getAllParsedFiles(): ParsedFile[] {
    return Array.from(this.files.values());
  }

  private rebuildResolver(): void {
    this.typeResolver = new TypeResolver(this.files.values());
  }
}
