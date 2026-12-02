import { ExecutionRuntime, ExecutorCategory, SagaValidationIssue } from './domainModel.js';

export type FlowNodeKind =
  | 'START_ENTRY'
  | 'COMMAND_EXECUTOR'
  | 'QUERY_EXECUTOR'
  | 'TERMINAL_COMPLETED';

export type StepExecutionMode =
  | 'SYNC_CONTINUOUS'
  | 'SYNC_PAUSED'
  | 'ASYNC_PAUSED';

export interface HookTransition {
  targetHookId: string | null;
  isToDefaultExecutor: boolean;
  eventName: string | null;
  conditionLabel: string | null;
  conditionParts: string[];
  switchExpression?: string | null;
  executionMode: StepExecutionMode;
  isPauseResumeTransition: boolean;
  filePath: string | null;
  lineNumber: number;
}

export interface HookChainItem {
  id: string; // "PRE:fqn" | "POST:fqn"
  className: string;
  qualifiedName: string;
  category: ExecutorCategory;
  runtime: ExecutionRuntime | null;
  executeFor: string | null;
  filePath: string | null;
  lineNumber: number;
  revertLineNumber?: number | null;
  transitions: HookTransition[];
}

export interface FlowNode {
  id: string; // "start:0:fqn" | "exec:fqn" | "terminal:COMPLETED"
  label: string;
  qualifiedName: string | null;
  kind: FlowNodeKind;
  runtime: ExecutionRuntime | null;
  executeFor: string | null;
  beanName: string | null;
  filePath: string | null;
  lineNumber: number;
  revertFilePath?: string | null;
  revertLineNumber?: number | null;
  compensateOnSelfFailure: boolean;
  preHooks: HookChainItem[];
  postHooks: HookChainItem[];
}

export interface FlowEdge {
  id: string;
  sourceId: string;
  targetId: string; // target node id, "terminal:COMPLETED", or "terminal:ROLLBACK"
  eventName: string | null;
  conditionLabel: string | null;
  conditionParts: string[];
  switchExpression?: string | null;
  executionMode: StepExecutionMode;
  isPauseResumeTransition: boolean;
  isFailureTransition: boolean;
  compensateThisStep: boolean;
  filePath: string | null;
  lineNumber: number;
}

export interface SagaFlowGraph {
  domainEntityName: string;
  domainEntityQName: string;
  sagaName: string | null;
  version: string | null;
  nodes: FlowNode[];
  edges: FlowEdge[];
  validationIssues: SagaValidationIssue[];
}
