import * as vscode from 'vscode';
import { StackSagaConstants } from '../constants/stackSagaConstants.js';

export class StackSagaQuickFixProvider implements vscode.CodeActionProvider {
  public static readonly providedCodeActionKinds = [vscode.CodeActionKind.QuickFix];

  public provideCodeActions(
    document: vscode.TextDocument,
    _range: vscode.Range | vscode.Selection,
    context: vscode.CodeActionContext
  ): vscode.CodeAction[] {
    const actions: vscode.CodeAction[] = [];

    for (const diag of context.diagnostics) {
      if (diag.source !== 'StackSaga') continue;
      const code = typeof diag.code === 'string' ? diag.code : '';

      if (code === 'MISSING_DOMAIN_ENTITY_ANN' || code === 'MISSING_DOMAIN_ANNOTATION') {
        const action = this.createAddDomainAnnotationFix(document, diag);
        if (action) actions.push(action);
      } else if (code === 'MISSING_NO_ARG_CTOR' || code === 'MISSING_NOARG_CONSTRUCTOR') {
        const action = this.createAddNoArgConstructorFix(document, diag);
        if (action) actions.push(action);
      } else if (code === 'SS_0038') {
        const action = this.createExtendUnknownPropertyArchiveFix(document, diag);
        if (action) actions.push(action);
      } else if (code === 'MISSING_EXECUTOR_ANN' || code === 'MISSING_SAGA_EXECUTOR') {
        const action = this.createAddExecutorAnnotationFix(document, diag);
        if (action) actions.push(action);
      }
    }

    return actions;
  }

  private createAddDomainAnnotationFix(
    document: vscode.TextDocument,
    diag: vscode.Diagnostic
  ): vscode.CodeAction | null {
    const text = document.getText();
    const lineIdx = diag.range.start.line;
    const lineText = document.lineAt(lineIdx).text;
    const classMatch = lineText.match(/\bclass\s+([A-Za-z_][A-Za-z0-9_]*)/);
    const className = classMatch ? classMatch[1] : 'DomainEntity';

    const edit = new vscode.WorkspaceEdit();
    addImportIfMissing(edit, document, text, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN);
    addImportIfMissing(edit, document, text, StackSagaConstants.SAGA_DOMAIN_ENTITY_VERSION_ANN);

    const indent = lineText.match(/^\s*/)?.[0] ?? '';
    const annText = `${indent}@SagaDomainEntity(\n${indent}    version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),\n${indent}    name = "${className}"\n${indent})\n`;
    edit.insert(document.uri, new vscode.Position(lineIdx, 0), annText);

    const action = new vscode.CodeAction('Add @SagaDomainEntity annotation', vscode.CodeActionKind.QuickFix);
    action.edit = edit;
    action.diagnostics = [diag];
    action.isPreferred = true;
    return action;
  }

  private createAddNoArgConstructorFix(
    document: vscode.TextDocument,
    diag: vscode.Diagnostic
  ): vscode.CodeAction | null {
    const text = document.getText();
    const lineIdx = diag.range.start.line;
    const lineText = document.lineAt(lineIdx).text;
    const classMatch = lineText.match(/\bclass\s+([A-Za-z_][A-Za-z0-9_]*)/);
    if (!classMatch) return null;
    const className = classMatch[1];

    const startOffset = document.offsetAt(new vscode.Position(lineIdx, 0));
    const braceRelIdx = text.indexOf('{', startOffset);
    if (braceRelIdx === -1) return null;
    const bracePos = document.positionAt(braceRelIdx + 1);
    const indent = (lineText.match(/^\s*/)?.[0] ?? '') + '    ';

    const edit = new vscode.WorkspaceEdit();
    edit.insert(document.uri, bracePos, `\n${indent}public ${className}() {}\n`);

    const action = new vscode.CodeAction(`Add public no-arg constructor`, vscode.CodeActionKind.QuickFix);
    action.edit = edit;
    action.diagnostics = [diag];
    action.isPreferred = true;
    return action;
  }

  private createExtendUnknownPropertyArchiveFix(
    document: vscode.TextDocument,
    diag: vscode.Diagnostic
  ): vscode.CodeAction | null {
    const text = document.getText();
    const lineIdx = diag.range.start.line;
    const lineText = document.lineAt(lineIdx).text;
    const classMatch = lineText.match(/\bclass\s+([A-Za-z_][A-Za-z0-9_]*)/);
    if (!classMatch) return null;

    const edit = new vscode.WorkspaceEdit();
    addImportIfMissing(edit, document, text, StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE);

    const insertCol = (classMatch.index ?? 0) + classMatch[0].length;
    edit.insert(document.uri, new vscode.Position(lineIdx, insertCol), ' extends UnknownPropertyArchive');

    const action = new vscode.CodeAction('Extend UnknownPropertyArchive', vscode.CodeActionKind.QuickFix);
    action.edit = edit;
    action.diagnostics = [diag];
    action.isPreferred = true;
    return action;
  }

  private createAddExecutorAnnotationFix(
    document: vscode.TextDocument,
    diag: vscode.Diagnostic
  ): vscode.CodeAction | null {
    const text = document.getText();
    const lineIdx = diag.range.start.line;
    const lineText = document.lineAt(lineIdx).text;
    const classMatch = lineText.match(/\bclass\s+([A-Za-z_][A-Za-z0-9_]*)/);
    const className = classMatch ? classMatch[1] : 'executor';
    const beanName = className.charAt(0).toLowerCase() + className.slice(1);

    const edit = new vscode.WorkspaceEdit();
    addImportIfMissing(edit, document, text, StackSagaConstants.SAGA_EXECUTOR_ANN);

    const indent = lineText.match(/^\s*/)?.[0] ?? '';
    const annText = `${indent}@SagaExecutor(executeFor = "service-name", value = "${beanName}")\n`;
    edit.insert(document.uri, new vscode.Position(lineIdx, 0), annText);

    const action = new vscode.CodeAction('Add @SagaExecutor annotation', vscode.CodeActionKind.QuickFix);
    action.edit = edit;
    action.diagnostics = [diag];
    action.isPreferred = true;
    return action;
  }
}

function addImportIfMissing(
  edit: vscode.WorkspaceEdit,
  document: vscode.TextDocument,
  text: string,
  fqn: string
): void {
  if (text.includes(`import ${fqn};`)) return;
  const pkgMatch = text.match(/^package\s+[^;]+;\s*\r?\n/m);
  if (pkgMatch && pkgMatch.index !== undefined) {
    const pos = document.positionAt(pkgMatch.index + pkgMatch[0].length);
    edit.insert(document.uri, pos, `import ${fqn};\n`);
  } else {
    edit.insert(document.uri, new vscode.Position(0, 0), `import ${fqn};\n`);
  }
}
