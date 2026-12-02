export const StackSagaConstants = {
  DOMAIN_ENTITY_BASE: 'org.stacksaga.api.DomainEntity',
  UNKNOWN_PROPERTY_ARCHIVE: 'org.stacksaga.api.UnknownPropertyArchive',
  SAGA_DOMAIN_ENTITY_ANN: 'org.stacksaga.annotation.SagaDomainEntity',
  SAGA_DOMAIN_ENTITY_VERSION_ANN: 'org.stacksaga.annotation.SagaDomainEntityVersion',
  SAGA_EXECUTOR_ANN: 'org.stacksaga.annotation.SagaExecutor',
  START_PRE_EXECUTOR_ANN: 'org.stacksaga.annotation.StartPreExecutor',
  START_POST_EXECUTOR_ANN: 'org.stacksaga.annotation.StartPostExecutor',

  COMMAND_EXECUTOR: 'org.stacksaga.api.executor.CommandExecutor',
  REACTIVE_COMMAND_EXECUTOR: 'org.stacksaga.api.executor.ReactiveCommandExecutor',
  QUERY_EXECUTOR: 'org.stacksaga.api.executor.QueryExecutor',
  REACTIVE_QUERY_EXECUTOR: 'org.stacksaga.api.executor.ReactiveQueryExecutor',
  PRE_EXECUTOR: 'org.stacksaga.api.executor.PreExecutor',
  REACTIVE_PRE_EXECUTOR: 'org.stacksaga.api.executor.ReactivePreExecutor',
  POST_EXECUTOR: 'org.stacksaga.api.executor.PostExecutor',
  REACTIVE_POST_EXECUTOR: 'org.stacksaga.api.executor.ReactivePostExecutor',

  TX_EVENT_LISTENER: 'org.stacksaga.api.listener.TransactionEventListener',
  REACTIVE_TX_EVENT_LISTENER: 'org.stacksaga.api.listener.ReactiveTransactionEventListener',

  SAGA_TEMPLATE: 'org.stacksaga.core.SagaTemplate',
  NON_RETRYABLE_EXCEPTION: 'org.stacksaga.exception.execution.NonRetryableExecutorException',

  LOMBOK_NO_ARGS_CONSTRUCTOR: 'lombok.NoArgsConstructor',
} as const;

export const EXECUTOR_NAME_REGEX = /^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$/;
export const EXECUTOR_NAME_REGEX_UNKNOWN = /^UNKNOWN:\d+$/;

export function isValidExecutorName(name: string): boolean {
  if (!name) return false;
  if (name.toLowerCase() === 'initexecutordefault') return true;
  return EXECUTOR_NAME_REGEX_UNKNOWN.test(name) || EXECUTOR_NAME_REGEX.test(name);
}

export function isValidEventName(name: string): boolean {
  if (!name) return false;
  return EXECUTOR_NAME_REGEX_UNKNOWN.test(name) || EXECUTOR_NAME_REGEX.test(name);
}

export function isStepManagerApiClass(qualifiedName?: string | null): boolean {
  if (!qualifiedName || !qualifiedName.trim()) return false;
  if (qualifiedName.startsWith('org.stacksaga.api.step.')) return true;
  return qualifiedName.startsWith('org.stacksaga.api.') && qualifiedName.includes('StepManager');
}
