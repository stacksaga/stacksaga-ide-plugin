export interface SourceLocation {
  filePath: string;
  lineNumber: number; // 1-based
  column?: number; // 1-based
  endLineNumber?: number;
  endColumn?: number;
}

export type ValidationSeverity = 'ERROR' | 'WARNING';

export interface SagaValidationIssue {
  severity: ValidationSeverity;
  code: string;
  message: string;
  componentName: string;
  filePath: string | null;
  lineNumber: number;
  location?: SourceLocation;
}

export type ExecutorCategory = 'COMMAND' | 'QUERY' | 'PRE' | 'POST';

export type ExecutionRuntime = 'BLOCKING' | 'REACTIVE';

export interface ExecutorModel {
  className: string;
  qualifiedName: string;
  beanName: string | null;
  executeFor: string | null;
  category: ExecutorCategory;
  runtime: ExecutionRuntime;
  location: SourceLocation;
  preExecutors: ExecutorModel[];
  postExecutors: ExecutorModel[];
}

export interface ListenerModel {
  className: string;
  qualifiedName: string;
  runtime: ExecutionRuntime;
  location: SourceLocation;
}

export type TemplateUsageKind = 'INIT_START' | 'RESUME' | 'GET_STATE' | 'DECLARATION';

export interface SagaTemplateUsageModel {
  enclosingClassName: string;
  enclosingMethodName: string | null;
  usageKind: TemplateUsageKind;
  startExecutorName: string | null;
  filePath: string;
  lineNumber: number;
}

export interface DomainEntityModel {
  className: string;
  qualifiedName: string;
  sagaName: string | null;
  version: string | null;
  hasSagaDomainEntityAnnotation: boolean;
  location: SourceLocation;
  executors: ExecutorModel[];
  listeners: ListenerModel[];
  templateUsages: SagaTemplateUsageModel[];
  validationIssues: SagaValidationIssue[];
  errorCount: number;
  warningCount: number;
}
