package org.stacksaga.ide

object StackSagaConstants {
    const val DOMAIN_ENTITY_BASE = "org.stacksaga.api.DomainEntity"
    const val UNKNOWN_PROPERTY_ARCHIVE = "org.stacksaga.api.UnknownPropertyArchive"
    const val SAGA_DOMAIN_ENTITY_ANN = "org.stacksaga.annotation.SagaDomainEntity"
    const val SAGA_DOMAIN_ENTITY_VERSION_ANN = "org.stacksaga.annotation.SagaDomainEntityVersion"
    const val SAGA_EXECUTOR_ANN = "org.stacksaga.annotation.SagaExecutor"
    const val START_PRE_EXECUTOR_ANN = "org.stacksaga.annotation.StartPreExecutor"
    const val START_POST_EXECUTOR_ANN = "org.stacksaga.annotation.StartPostExecutor"

    const val COMMAND_EXECUTOR = "org.stacksaga.api.executor.CommandExecutor"
    const val REACTIVE_COMMAND_EXECUTOR = "org.stacksaga.api.executor.ReactiveCommandExecutor"
    const val QUERY_EXECUTOR = "org.stacksaga.api.executor.QueryExecutor"
    const val REACTIVE_QUERY_EXECUTOR = "org.stacksaga.api.executor.ReactiveQueryExecutor"
    const val PRE_EXECUTOR = "org.stacksaga.api.executor.PreExecutor"
    const val REACTIVE_PRE_EXECUTOR = "org.stacksaga.api.executor.ReactivePreExecutor"
    const val POST_EXECUTOR = "org.stacksaga.api.executor.PostExecutor"
    const val REACTIVE_POST_EXECUTOR = "org.stacksaga.api.executor.ReactivePostExecutor"

    const val TX_EVENT_LISTENER = "org.stacksaga.api.listener.TransactionEventListener"
    const val REACTIVE_TX_EVENT_LISTENER = "org.stacksaga.api.listener.ReactiveTransactionEventListener"

    const val SAGA_TEMPLATE = "org.stacksaga.core.SagaTemplate"
    const val NON_RETRYABLE_EXCEPTION = "org.stacksaga.exception.execution.NonRetryableExecutorException"

    private val EXECUTOR_NAME_REGEX = Regex("^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$")
    private val EXECUTOR_NAME_REGEX_UNKNOWN = Regex("^UNKNOWN:\\d+$")

    fun isValidExecutorName(name: String): Boolean {
        if (name.equals("INITExecutorDefault", ignoreCase = true)) return true
        return EXECUTOR_NAME_REGEX_UNKNOWN.matches(name) || EXECUTOR_NAME_REGEX.matches(name)
    }

    fun isValidEventName(name: String): Boolean {
        return EXECUTOR_NAME_REGEX_UNKNOWN.matches(name) || EXECUTOR_NAME_REGEX.matches(name)
    }

    fun isStepManagerApiClass(qualifiedName: String?): Boolean {
        if (qualifiedName.isNullOrBlank()) return false
        if (qualifiedName.startsWith("org.stacksaga.api.step.")) return true
        return qualifiedName.startsWith("org.stacksaga.api.") && qualifiedName.contains("StepManager")
    }
}
