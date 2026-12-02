import * as path from 'node:path';

export enum DiagnosticSeverity {
  Error = 0,
  Warning = 1,
  Information = 2,
  Hint = 3,
}

export enum CodeActionKind {
  QuickFix = 'quickfix',
}

export enum TreeItemCollapsibleState {
  None = 0,
  Collapsed = 1,
  Expanded = 2,
}

export enum ColorThemeKind {
  Light = 1,
  Dark = 2,
  HighContrast = 3,
  HighContrastLight = 4,
}

export class Position {
  constructor(public readonly line: number, public readonly character: number) {}
}

export class Range {
  public readonly start: Position;
  public readonly end: Position;
  constructor(startLine: number, startChar: number, endLine: number, endChar: number) {
    this.start = new Position(startLine, startChar);
    this.end = new Position(endLine, endChar);
  }
}

export class Location {
  constructor(public readonly uri: Uri, public readonly range: Range) {}
}

export class Uri {
  constructor(public readonly fsPath: string, public readonly scheme: string = 'file') {}
  static file(p: string): Uri {
    return new Uri(path.resolve(p), 'file');
  }
  static joinPath(base: Uri, ...segments: string[]): Uri {
    return new Uri(path.join(base.fsPath, ...segments), base.scheme);
  }
  toString(): string {
    return `${this.scheme}://${this.fsPath}`;
  }
}

export class Diagnostic {
  public code?: string;
  public source?: string;
  constructor(
    public range: Range,
    public message: string,
    public severity: DiagnosticSeverity = DiagnosticSeverity.Error
  ) {}
}

export class WorkspaceEdit {
  public readonly edits: { uri: Uri; range?: Range; text: string; type: 'insert' | 'replace' }[] = [];
  insert(uri: Uri, position: Position, newText: string): void {
    this.edits.push({ uri, range: new Range(position.line, position.character, position.line, position.character), text: newText, type: 'insert' });
  }
  replace(uri: Uri, range: Range, newText: string): void {
    this.edits.push({ uri, range, text: newText, type: 'replace' });
  }
}

export class CodeAction {
  public edit?: WorkspaceEdit;
  public diagnostics?: Diagnostic[];
  public isPreferred?: boolean;
  constructor(public title: string, public kind?: CodeActionKind) {}
}

export class CodeLens {
  constructor(public range: Range, public command?: { title: string; command: string; arguments?: unknown[] }) {}
}

export class TreeItem {
  public id?: string;
  public description?: string;
  public tooltip?: string;
  public contextValue?: string;
  public iconPath?: unknown;
  public command?: { title: string; command: string; arguments?: unknown[] };
  constructor(public label: string, public collapsibleState: TreeItemCollapsibleState = TreeItemCollapsibleState.None) {}
}

export class EventEmitter<T> {
  private listeners: ((e: T) => void)[] = [];
  public event = (listener: (e: T) => void) => {
    this.listeners.push(listener);
    return { dispose: () => {} };
  };
  fire(data: T): void {
    for (const l of this.listeners) l(data);
  }
  dispose(): void {}
}

export class ThemeIcon {
  constructor(public readonly id: string, public readonly color?: unknown) {}
}

export class ThemeColor {
  constructor(public readonly id: string) {}
}

export class FileDecoration {
  constructor(
    public badge?: string,
    public tooltip?: string,
    public color?: ThemeColor
  ) {}
}

export const workspace = {
  textDocuments: [] as { uri: Uri; fileName: string; getText: () => string; languageId: string }[],
  findFiles: async () => [] as Uri[],
  getConfiguration: () => ({
    get: (_key: string, defaultVal: unknown) => defaultVal,
  }),
};

export const window = {
  activeColorTheme: { kind: ColorThemeKind.Dark },
  showInformationMessage: async () => undefined,
  showWarningMessage: async () => undefined,
  showErrorMessage: async () => undefined,
  showQuickPick: async () => undefined,
  showSaveDialog: async () => undefined,
  createTextEditorDecorationType: () => ({ dispose: () => {} }),
};

export const languages = {
  createDiagnosticCollection: () => {
    const map = new Map<string, Diagnostic[]>();
    return {
      set: (uri: Uri, diags: Diagnostic[]) => map.set(uri.fsPath, diags),
      delete: (uri: Uri) => map.delete(uri.fsPath),
      clear: () => map.clear(),
      get: (uri: Uri) => map.get(uri.fsPath),
      dispose: () => {},
    };
  },
  getDiagnostics: () => [],
};
