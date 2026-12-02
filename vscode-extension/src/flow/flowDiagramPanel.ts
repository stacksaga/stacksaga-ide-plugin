import * as crypto from 'node:crypto';
import * as fs from 'node:fs/promises';
import * as path from 'node:path';
import * as vscode from 'vscode';
import { TypeResolver } from '../parser/typeResolver.js';
import { StackSagaFlowGraphBuilder } from './flowGraphBuilder.js';

export class FlowDiagramPanelManager implements vscode.Disposable {
  private readonly panels = new Map<string, vscode.WebviewPanel>();
  private readonly disposables: vscode.Disposable[] = [];

  constructor(
    private readonly extensionUri: vscode.Uri,
    private readonly getResolver: () => TypeResolver,
    private readonly refreshIndex?: () => Promise<void>
  ) {
    this.disposables.push(
      vscode.window.onDidChangeActiveColorTheme(() => {
        this.refreshAllOpenPanels();
      })
    );
  }

  public async openDiagram(domainEntityQName: string, domainName: string): Promise<void> {
    const existing = this.panels.get(domainEntityQName);
    if (existing) {
      existing.reveal(vscode.ViewColumn.Beside);
      await this.pushGraphToPanel(existing, domainEntityQName);
      return;
    }

    const panel = vscode.window.createWebviewPanel(
      'stacksaga.flowDiagram',
      `${domainName} Flow`,
      vscode.ViewColumn.Beside,
      {
        enableScripts: true,
        retainContextWhenHidden: true,
      }
    );

    panel.iconPath = vscode.Uri.joinPath(
      this.extensionUri,
      'media',
      'icons',
      'flow-diagram.svg'
    );

    this.panels.set(domainEntityQName, panel);

    panel.onDidDispose(() => {
      this.panels.delete(domainEntityQName);
    });

    panel.webview.onDidReceiveMessage(async (msg: {
      type?: string;
      requestId?: number;
      filePath?: string;
      lineNumber?: number;
      content?: string;
      fileName?: string;
    }) => {
      if (!msg || !msg.type) return;

      if (msg.type === 'ready') {
        await this.pushGraphToPanel(panel, domainEntityQName, msg.requestId);
      } else if (msg.type === 'refresh') {
        if (this.refreshIndex) {
          await this.refreshIndex();
        }
        await this.pushGraphToPanel(panel, domainEntityQName, msg.requestId);
      } else if (msg.type === 'navigate' && msg.filePath) {
        await this.navigateToSource(msg.filePath, msg.lineNumber ?? 1);
      } else if (msg.type === 'saveSvg' && msg.content) {
        await this.saveExportedFile(
          msg.content,
          msg.fileName ?? `${domainName}-flow.svg`,
          { 'SVG Image': ['svg'] }
        );
      } else if (msg.type === 'saveHtml' && msg.content) {
        await this.saveExportedFile(
          msg.content,
          msg.fileName ?? `${domainName}-flow.html`,
          { 'HTML Document': ['html'] }
        );
      }
    });

    panel.webview.html = await this.buildWebviewHtml(panel.webview);
  }

  public async refreshAllOpenPanels(): Promise<void> {
    for (const [domainQName, panel] of this.panels.entries()) {
      await this.pushGraphToPanel(panel, domainQName);
    }
  }

  private async pushGraphToPanel(
    panel: vscode.WebviewPanel,
    domainEntityQName: string,
    requestId?: number
  ): Promise<void> {
    const builder = new StackSagaFlowGraphBuilder(this.getResolver());
    const graph = builder.buildForDomainEntity(domainEntityQName);
    if (!graph) return;

    const themeKind = vscode.window.activeColorTheme.kind;
    const isLightTheme =
      themeKind === vscode.ColorThemeKind.Light ||
      themeKind === vscode.ColorThemeKind.HighContrastLight;

    await panel.webview.postMessage({
      type: 'renderGraph',
      requestId,
      payload: {
        isLightTheme,
        graph,
      },
    });
  }

  private async navigateToSource(filePath: string, lineNumber: number): Promise<void> {
    try {
      const uri = vscode.Uri.file(filePath);
      const doc = await vscode.workspace.openTextDocument(uri);
      const lineIdx = Math.max(0, lineNumber - 1);
      const pos = new vscode.Position(lineIdx, 0);
      const editor = await vscode.window.showTextDocument(doc, {
        viewColumn: vscode.ViewColumn.One,
        preserveFocus: false,
        selection: new vscode.Range(pos, pos),
      });
      editor.revealRange(new vscode.Range(pos, pos), vscode.TextEditorRevealType.InCenter);
    } catch (err) {
      void vscode.window.showErrorMessage(`StackSaga: Failed to open ${filePath}: ${String(err)}`);
    }
  }

  private async saveExportedFile(
    content: string,
    defaultFileName: string,
    filters: Record<string, string[]>
  ): Promise<void> {
    const workspaceRoot = vscode.workspace.workspaceFolders?.[0]?.uri.fsPath ?? '';
    const defaultUri = workspaceRoot
      ? vscode.Uri.file(path.join(workspaceRoot, defaultFileName))
      : vscode.Uri.file(defaultFileName);

    const targetUri = await vscode.window.showSaveDialog({
      defaultUri,
      filters,
    });
    if (!targetUri) return;

    await vscode.workspace.fs.writeFile(targetUri, Buffer.from(content, 'utf8'));
    const choice = await vscode.window.showInformationMessage(
      `Exported ${path.basename(targetUri.fsPath)}`,
      'Open File'
    );
    if (choice === 'Open File') {
      const doc = await vscode.workspace.openTextDocument(targetUri);
      await vscode.window.showTextDocument(doc);
    }
  }

  private async buildWebviewHtml(webview: vscode.Webview): Promise<string> {
    const htmlPath = vscode.Uri.joinPath(
      this.extensionUri,
      'dist',
      'flow-ui',
      'flow-diagram.html'
    ).fsPath;
    let html = await fs.readFile(htmlPath, 'utf8');

    const nonce = crypto.randomBytes(16).toString('base64');
    const cspMeta = `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src ${webview.cspSource} 'nonce-${nonce}'; script-src 'nonce-${nonce}'; img-src ${webview.cspSource} data:;">`;

    // Attach nonce to inline <style> and <script> tags
    html = html.replace(/<style\b([^>]*)>/gi, `<style nonce="${nonce}"$1>`);
    html = html.replace(/<script\b([^>]*)>/gi, `<script nonce="${nonce}"$1>`);

    if (html.includes('<head>')) {
      html = html.replace('<head>', `<head>\n  ${cspMeta}`);
    } else {
      html = `${cspMeta}\n${html}`;
    }

    const bridgeScript = `
<script nonce="${nonce}">
(function() {
  const vscode = acquireVsCodeApi();
  const pendingRefresh = new Map();
  let seq = 0;

  function updateRefreshTooltip() {
    const btn = document.getElementById('btnRefresh');
    if (btn) {
      const now = new Date();
      const hh = String(now.getHours()).padStart(2, '0');
      const mm = String(now.getMinutes()).padStart(2, '0');
      const ss = String(now.getSeconds()).padStart(2, '0');
      btn.title = 'Rescan code and update diagram (Updated at ' + hh + ':' + mm + ':' + ss + ')';
    }
  }

  window.__stackSagaBridge = {
    navigate: function(filePath, lineNumber) {
      vscode.postMessage({ type: 'navigate', filePath, lineNumber });
    },
    saveSvg: function(svgText, fileName) {
      vscode.postMessage({ type: 'saveSvg', content: svgText, fileName });
    },
    saveHtml: function(htmlText, fileName) {
      vscode.postMessage({ type: 'saveHtml', content: htmlText, fileName });
    },
    setCursor: function() {},
    notifyRendered: function() {},
    refresh: function() {
      return new Promise(function(resolve) {
        const requestId = ++seq;
        pendingRefresh.set(requestId, resolve);
        vscode.postMessage({ type: 'refresh', requestId });
      });
    }
  };

  window.addEventListener('message', function(event) {
    const msg = event.data;
    if (!msg) return;
    if (msg.type === 'renderGraph') {
      if (typeof window.renderStackSagaFlow === 'function') {
        window.renderStackSagaFlow(msg.payload);
        updateRefreshTooltip();
      }
      if (msg.requestId && pendingRefresh.has(msg.requestId)) {
        const res = pendingRefresh.get(msg.requestId);
        pendingRefresh.delete(msg.requestId);
        res(msg.payload);
      }
    }
  });

  vscode.postMessage({ type: 'ready' });
})();
</script>`;

    if (html.includes('</body>')) {
      html = html.replace('</body>', `${bridgeScript}\n</body>`);
    } else {
      html = `${html}\n${bridgeScript}`;
    }

    return html;
  }

  public dispose(): void {
    for (const panel of this.panels.values()) {
      panel.dispose();
    }
    this.panels.clear();
    for (const d of this.disposables) {
      d.dispose();
    }
  }
}
