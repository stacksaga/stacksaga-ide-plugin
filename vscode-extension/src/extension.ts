import * as vscode from 'vscode';
import { DiagnosticsManager } from './diagnostics/diagnosticsManager.js';
import { StackSagaQuickFixProvider } from './diagnostics/quickFixProvider.js';
import { FlowDiagramPanelManager } from './flow/flowDiagramPanel.js';
import { DomainEntityModel, SourceLocation } from './model/domainModel.js';
import {
  QuickPickNavItem,
  StackSagaCodeLensProvider,
} from './navigation/codeLensProvider.js';
import { StackSagaDefinitionProvider } from './navigation/definitionProvider.js';
import { StackSagaFileDecorationProvider } from './navigation/fileDecorations.js';
import { StackSagaGutterDecorations } from './navigation/gutterDecorations.js';
import { WorkspaceJavaIndex } from './parser/workspaceIndex.js';
import { StackSagaScanner } from './scanner/stackSagaScanner.js';
import { validateDomainEntity } from './validation/stackSagaDomainValidator.js';
import {
  StackSagaExplorerTreeProvider,
  StackSagaTreeItem,
} from './views/explorerTreeProvider.js';

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  const index = new WorkspaceJavaIndex();
  const diagnostics = new DiagnosticsManager();
  const treeProvider = new StackSagaExplorerTreeProvider(context.extensionUri);

  let currentDomains: DomainEntityModel[] = [];

  const codeLensProvider = new StackSagaCodeLensProvider(
    () => index.getTypeResolver(),
    () => currentDomains
  );
  const definitionProvider = new StackSagaDefinitionProvider(() => index.getTypeResolver());
  const gutterDecorations = new StackSagaGutterDecorations(
    context.extensionUri,
    () => index.getTypeResolver()
  );
  const fileDecorationProvider = new StackSagaFileDecorationProvider(() =>
    index.getTypeResolver()
  );

  const runFullScan = () => {
    const scanner = new StackSagaScanner(index.getTypeResolver(), validateDomainEntity);
    currentDomains = scanner.scan();
    treeProvider.setDomains(currentDomains);
    diagnostics.updateFromDomains(currentDomains);
    codeLensProvider.refresh();
    gutterDecorations.updateEditor(vscode.window.activeTextEditor);
    fileDecorationProvider.refresh();
  };

  const flowPanelManager = new FlowDiagramPanelManager(
    context.extensionUri,
    () => index.getTypeResolver(),
    async () => {
      await index.rebuildFromWorkspace();
      runFullScan();
    }
  );

  await index.rebuildFromWorkspace();
  runFullScan();

  // Register TreeView
  const treeView = vscode.window.createTreeView('stacksagaExplorer', {
    treeDataProvider: treeProvider,
    showCollapseAll: true,
  });

  // Register Language Providers for Java
  const javaSelector: vscode.DocumentSelector = { language: 'java', scheme: 'file' };
  context.subscriptions.push(
    treeView,
    diagnostics,
    flowPanelManager,
    gutterDecorations,
    vscode.languages.registerCodeActionsProvider(javaSelector, new StackSagaQuickFixProvider(), {
      providedCodeActionKinds: StackSagaQuickFixProvider.providedCodeActionKinds,
    }),
    vscode.languages.registerCodeLensProvider(javaSelector, codeLensProvider),
    vscode.languages.registerDefinitionProvider(javaSelector, definitionProvider),
    vscode.window.registerFileDecorationProvider(fileDecorationProvider)
  );

  // Register Commands
  context.subscriptions.push(
    vscode.commands.registerCommand('stacksaga.refreshExplorer', async () => {
      await index.rebuildFromWorkspace();
      runFullScan();
      await flowPanelManager.refreshAllOpenPanels();
    }),

    vscode.commands.registerCommand(
      'stacksaga.jumpToSource',
      async (arg?: SourceLocation | StackSagaTreeItem) => {
        const loc = extractLocation(arg);
        if (!loc) return;
        const doc = await vscode.workspace.openTextDocument(vscode.Uri.file(loc.filePath));
        const lineIdx = Math.max(0, loc.lineNumber - 1);
        const colIdx = Math.max(0, (loc.column ?? 1) - 1);
        const pos = new vscode.Position(lineIdx, colIdx);
        const editor = await vscode.window.showTextDocument(doc, {
          viewColumn: vscode.ViewColumn.One,
          preserveFocus: false,
          selection: new vscode.Range(pos, pos),
        });
        editor.revealRange(new vscode.Range(pos, pos), vscode.TextEditorRevealType.InCenter);
      }
    ),

    vscode.commands.registerCommand(
      'stacksaga.openFlowDiagram',
      async (arg?: DomainEntityModel | StackSagaTreeItem) => {
        let targetDomain: DomainEntityModel | undefined;
        if (arg && 'qualifiedName' in arg) {
          targetDomain = arg;
        } else if (arg && 'domain' in arg) {
          targetDomain = arg.domain;
        } else if (currentDomains.length === 1) {
          targetDomain = currentDomains[0];
        } else if (currentDomains.length > 1) {
          const picked = await vscode.window.showQuickPick(
            currentDomains.map((d) => ({
              label: d.className,
              description: d.sagaName ?? d.qualifiedName,
              domain: d,
            })),
            { placeHolder: 'Select a StackSaga DomainEntity to visualize' }
          );
          targetDomain = picked?.domain;
        }

        if (!targetDomain) {
          void vscode.window.showInformationMessage(
            'No @SagaDomainEntity classes found in workspace.'
          );
          return;
        }

        await flowPanelManager.openDiagram(targetDomain.qualifiedName, targetDomain.className);
      }
    ),

    vscode.commands.registerCommand(
      'stacksaga.showQuickPick',
      async (title: string, items: QuickPickNavItem[]) => {
        if (!items || items.length === 0) return;
        const picked = await vscode.window.showQuickPick(items, {
          title,
          matchOnDescription: true,
        });
        if (picked) {
          await vscode.commands.executeCommand('stacksaga.jumpToSource', picked.location);
        }
      }
    )
  );

  // Incremental live updates (debounced 300ms for active dirty buffers)
  let changeTimer: NodeJS.Timeout | undefined;
  context.subscriptions.push(
    vscode.workspace.onDidChangeTextDocument((event) => {
      if (event.document.uri.scheme !== 'file' || !event.document.fileName.endsWith('.java')) {
        return;
      }
      if (changeTimer) clearTimeout(changeTimer);
      changeTimer = setTimeout(() => {
        index.updateFile(event.document.fileName, event.document.getText());
        runFullScan();
      }, 300);
    }),

    vscode.workspace.onDidSaveTextDocument((doc) => {
      if (doc.uri.scheme !== 'file' || !doc.fileName.endsWith('.java')) return;
      index.updateFile(doc.fileName, doc.getText());
      runFullScan();
    }),

    vscode.workspace.onDidCreateFiles(async (event) => {
      let changed = false;
      for (const f of event.files) {
        if (f.fsPath.endsWith('.java')) {
          await index.reloadFileFromDisk(f.fsPath);
          changed = true;
        }
      }
      if (changed) runFullScan();
    }),

    vscode.workspace.onDidDeleteFiles((event) => {
      let changed = false;
      for (const f of event.files) {
        if (f.fsPath.endsWith('.java')) {
          index.removeFile(f.fsPath);
          changed = true;
        }
      }
      if (changed) runFullScan();
    }),

    vscode.workspace.onDidRenameFiles(async (event) => {
      let changed = false;
      for (const f of event.files) {
        if (f.oldUri.fsPath.endsWith('.java')) {
          index.removeFile(f.oldUri.fsPath);
          changed = true;
        }
        if (f.newUri.fsPath.endsWith('.java')) {
          await index.reloadFileFromDisk(f.newUri.fsPath);
          changed = true;
        }
      }
      if (changed) runFullScan();
    }),

    vscode.window.onDidChangeActiveTextEditor((editor) => {
      gutterDecorations.updateEditor(editor);
    }),

    vscode.workspace.onDidChangeConfiguration((e) => {
      if (e.affectsConfiguration('stacksaga')) {
        codeLensProvider.refresh();
        gutterDecorations.updateEditor(vscode.window.activeTextEditor);
        fileDecorationProvider.refresh();
      }
    })
  );
}

function extractLocation(arg?: SourceLocation | StackSagaTreeItem): SourceLocation | undefined {
  if (!arg) return undefined;
  if ('filePath' in arg && 'lineNumber' in arg) return arg;
  if ('kind' in arg) {
    if (arg.kind === 'domain') return arg.domain.location;
    if (arg.kind === 'executor') return arg.executor.location;
    if (arg.kind === 'listener') return arg.listener.location;
    if (arg.kind === 'templateUsage') {
      return { filePath: arg.usage.filePath, lineNumber: arg.usage.lineNumber };
    }
    if (arg.kind === 'validationIssue' && arg.issue.filePath) {
      return { filePath: arg.issue.filePath, lineNumber: arg.issue.lineNumber };
    }
  }
  return undefined;
}

export function deactivate(): void {}
