import * as vscode from 'vscode';
import {
  DomainEntityModel,
  ExecutorModel,
  ListenerModel,
  SagaTemplateUsageModel,
  SagaValidationIssue,
  SourceLocation,
} from '../model/domainModel.js';

export type StackSagaTreeItem =
  | { kind: 'domain'; domain: DomainEntityModel }
  | { kind: 'flowDiagram'; domain: DomainEntityModel }
  | { kind: 'validationGroup'; domain: DomainEntityModel }
  | { kind: 'validationIssue'; issue: SagaValidationIssue }
  | { kind: 'templateGroup'; domain: DomainEntityModel }
  | { kind: 'templateUsage'; usage: SagaTemplateUsageModel }
  | { kind: 'executorsGroup'; domain: DomainEntityModel }
  | { kind: 'executor'; executor: ExecutorModel }
  | { kind: 'listenersGroup'; domain: DomainEntityModel }
  | { kind: 'listener'; listener: ListenerModel };

export class StackSagaExplorerTreeProvider
  implements vscode.TreeDataProvider<StackSagaTreeItem>
{
  private readonly _onDidChangeTreeData = new vscode.EventEmitter<
    StackSagaTreeItem | undefined | void
  >();
  public readonly onDidChangeTreeData = this._onDidChangeTreeData.event;

  private domains: DomainEntityModel[] = [];

  constructor(private readonly extensionUri: vscode.Uri) {}

  public setDomains(domains: DomainEntityModel[]): void {
    this.domains = domains;
    this._onDidChangeTreeData.fire();
  }

  public getDomains(): DomainEntityModel[] {
    return this.domains;
  }

  public getTreeItem(element: StackSagaTreeItem): vscode.TreeItem {
    switch (element.kind) {
      case 'domain': {
        const d = element.domain;
        const item = new vscode.TreeItem(
          d.className,
          vscode.TreeItemCollapsibleState.Expanded
        );
        const parts: string[] = [];
        if (d.sagaName) parts.push(`name="${d.sagaName}"`);
        if (d.version) parts.push(`v${d.version}`);
        if (d.errorCount > 0) parts.push(`(${d.errorCount} errors)`);
        else if (d.warningCount > 0) parts.push(`(${d.warningCount} warnings)`);
        item.description = parts.join(', ');
        item.tooltip = d.qualifiedName;
        item.iconPath = this.iconUri('domain-entity.svg');
        item.contextValue = 'domainEntity.hasLocation';
        item.command = jumpCommand(d.location);
        return item;
      }

      case 'flowDiagram': {
        const d = element.domain;
        const item = new vscode.TreeItem(
          'Open Flow Diagram',
          vscode.TreeItemCollapsibleState.None
        );
        item.description =
          d.errorCount > 0
            ? `(blocked: ${d.errorCount} error${d.errorCount === 1 ? '' : 's'})`
            : '(if/else & rollback graph)';
        item.iconPath = this.iconUri('flow-diagram.svg');
        item.contextValue = 'flowDiagram';
        item.command = {
          title: 'Open Flow Diagram',
          command: 'stacksaga.openFlowDiagram',
          arguments: [d],
        };
        return item;
      }

      case 'validationGroup': {
        const d = element.domain;
        const item = new vscode.TreeItem(
          `Validation Issues (${d.validationIssues.length})`,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.iconPath = new vscode.ThemeIcon(
          d.errorCount > 0 ? 'error' : 'warning',
          new vscode.ThemeColor(
            d.errorCount > 0 ? 'list.errorForeground' : 'list.warningForeground'
          )
        );
        return item;
      }

      case 'validationIssue': {
        const i = element.issue;
        const item = new vscode.TreeItem(
          `[${i.code}] ${i.message}`,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = `${i.componentName}:${i.lineNumber}`;
        item.tooltip = `${i.severity}: ${i.message}`;
        item.iconPath = new vscode.ThemeIcon(
          i.severity === 'ERROR' ? 'error' : 'warning',
          new vscode.ThemeColor(
            i.severity === 'ERROR' ? 'list.errorForeground' : 'list.warningForeground'
          )
        );
        if (i.filePath) {
          item.contextValue = 'hasLocation';
          item.command = jumpCommand({ filePath: i.filePath, lineNumber: i.lineNumber });
        }
        return item;
      }

      case 'templateGroup': {
        const d = element.domain;
        const item = new vscode.TreeItem(
          `SagaTemplate Usages (${d.templateUsages.length})`,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.iconPath = this.iconUri('saga-template.svg');
        return item;
      }

      case 'templateUsage': {
        const u = element.usage;
        const owner = u.enclosingMethodName
          ? `${u.enclosingClassName}.${u.enclosingMethodName}()`
          : u.enclosingClassName;
        let actionLabel = '';
        if (u.usageKind === 'INIT_START') {
          actionLabel = u.startExecutorName
            ? ` -> startWith(${u.startExecutorName})`
            : ' -> init(...)';
        } else if (u.usageKind === 'RESUME') {
          actionLabel = ' -> resume(...)';
        } else if (u.usageKind === 'GET_STATE') {
          actionLabel = ' -> getCurrentState(...)';
        } else {
          actionLabel = ' (field/var)';
        }
        const item = new vscode.TreeItem(
          `${owner}${actionLabel}`,
          vscode.TreeItemCollapsibleState.None
        );
        item.description = `:${u.lineNumber}`;
        item.iconPath = this.iconUri('saga-template.svg');
        item.contextValue = 'hasLocation';
        item.command = jumpCommand({ filePath: u.filePath, lineNumber: u.lineNumber });
        return item;
      }

      case 'executorsGroup': {
        const d = element.domain;
        const item = new vscode.TreeItem(
          `Executors (${d.executors.length})`,
          vscode.TreeItemCollapsibleState.Expanded
        );
        item.iconPath = this.iconUri('command-executor.svg');
        return item;
      }

      case 'executor': {
        const e = element.executor;
        const hasHooks = e.preExecutors.length > 0 || e.postExecutors.length > 0;
        const catTag =
          e.category === 'COMMAND'
            ? 'CMD'
            : e.category === 'QUERY'
              ? 'QRY'
              : e.category;
        const tag = e.runtime === 'REACTIVE' ? `[${catTag} | REACTIVE]` : `[${catTag}]`;
        const item = new vscode.TreeItem(
          `${tag} ${e.className}`,
          hasHooks
            ? vscode.TreeItemCollapsibleState.Collapsed
            : vscode.TreeItemCollapsibleState.None
        );
        item.description = e.executeFor ? `(${e.executeFor})` : '';
        item.tooltip = e.qualifiedName;
        const iconFile =
          e.category === 'COMMAND'
            ? 'command-executor.svg'
            : e.category === 'QUERY'
              ? 'query-executor.svg'
              : e.category === 'PRE'
                ? 'pre-executor.svg'
                : 'post-executor.svg';
        item.iconPath = this.iconUri(iconFile);
        item.contextValue = 'hasLocation';
        item.command = jumpCommand(e.location);
        return item;
      }

      case 'listenersGroup': {
        const d = element.domain;
        const item = new vscode.TreeItem(
          `Listeners (${d.listeners.length})`,
          vscode.TreeItemCollapsibleState.Collapsed
        );
        item.iconPath = this.iconUri('listener.svg');
        return item;
      }

      case 'listener': {
        const l = element.listener;
        const item = new vscode.TreeItem(
          `[${l.runtime}] ${l.className}`,
          vscode.TreeItemCollapsibleState.None
        );
        item.tooltip = l.qualifiedName;
        item.iconPath = this.iconUri('listener.svg');
        item.contextValue = 'hasLocation';
        item.command = jumpCommand(l.location);
        return item;
      }
    }
  }

  public getChildren(element?: StackSagaTreeItem): StackSagaTreeItem[] {
    if (!element) {
      return this.domains.map((domain) => ({ kind: 'domain', domain }));
    }

    switch (element.kind) {
      case 'domain': {
        const d = element.domain;
        const children: StackSagaTreeItem[] = [{ kind: 'flowDiagram', domain: d }];
        if (d.validationIssues.length > 0) {
          children.push({ kind: 'validationGroup', domain: d });
        }
        children.push({ kind: 'templateGroup', domain: d });
        children.push({ kind: 'executorsGroup', domain: d });
        children.push({ kind: 'listenersGroup', domain: d });
        return children;
      }

      case 'validationGroup':
        return element.domain.validationIssues.map((issue) => ({
          kind: 'validationIssue',
          issue,
        }));

      case 'templateGroup':
        return element.domain.templateUsages.map((usage) => ({
          kind: 'templateUsage',
          usage,
        }));

      case 'executorsGroup':
        return element.domain.executors.map((executor) => ({
          kind: 'executor',
          executor,
        }));

      case 'executor': {
        const e = element.executor;
        return [...e.preExecutors, ...e.postExecutors].map((hook) => ({
          kind: 'executor',
          executor: hook,
        }));
      }

      case 'listenersGroup':
        return element.domain.listeners.map((listener) => ({
          kind: 'listener',
          listener,
        }));

      default:
        return [];
    }
  }

  private iconUri(fileName: string): vscode.Uri {
    return vscode.Uri.joinPath(this.extensionUri, 'media', 'icons', fileName);
  }
}

function jumpCommand(location: SourceLocation): vscode.Command {
  return {
    title: 'Jump to Source',
    command: 'stacksaga.jumpToSource',
    arguments: [location],
  };
}
