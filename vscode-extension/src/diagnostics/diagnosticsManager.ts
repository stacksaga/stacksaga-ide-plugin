import * as vscode from 'vscode';
import { DomainEntityModel, SagaValidationIssue } from '../model/domainModel.js';
import { normalizeFsPath } from '../parser/workspaceIndex.js';

export class DiagnosticsManager implements vscode.Disposable {
  private readonly collection: vscode.DiagnosticCollection;

  constructor() {
    this.collection = vscode.languages.createDiagnosticCollection('stacksaga');
  }

  public updateFromDomains(domains: DomainEntityModel[]): void {
    this.collection.clear();

    const byFile = new Map<string, { fsPath: string; diagnostics: vscode.Diagnostic[] }>();

    for (const domain of domains) {
      for (const issue of domain.validationIssues) {
        if (!issue.filePath) continue;
        const norm = normalizeFsPath(issue.filePath);
        let bucket = byFile.get(norm);
        if (!bucket) {
          bucket = { fsPath: issue.filePath, diagnostics: [] };
          byFile.set(norm, bucket);
        }
        bucket.diagnostics.push(this.toDiagnostic(issue));
      }
    }

    for (const { fsPath, diagnostics } of byFile.values()) {
      this.collection.set(vscode.Uri.file(fsPath), diagnostics);
    }
  }

  private toDiagnostic(issue: SagaValidationIssue): vscode.Diagnostic {
    const lineIdx = Math.max(0, issue.lineNumber - 1);
    const colIdx = Math.max(0, (issue.location?.column ?? 1) - 1);
    const range = new vscode.Range(lineIdx, colIdx, lineIdx, colIdx + 80);
    const severity =
      issue.severity === 'ERROR'
        ? vscode.DiagnosticSeverity.Error
        : vscode.DiagnosticSeverity.Warning;

    const diag = new vscode.Diagnostic(range, issue.message, severity);
    diag.code = issue.code;
    diag.source = 'StackSaga';
    return diag;
  }

  public dispose(): void {
    this.collection.dispose();
  }
}
