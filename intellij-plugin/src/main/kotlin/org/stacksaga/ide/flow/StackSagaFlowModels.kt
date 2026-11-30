package org.stacksaga.ide.flow

import org.stacksaga.ide.model.ExecutionRuntime
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.model.SagaValidationIssue

enum class FlowNodeKind {
    START_ENTRY,
    COMMAND_EXECUTOR,
    QUERY_EXECUTOR,
    TERMINAL_COMPLETED
}

enum class StepExecutionMode {
    SYNC_CONTINUOUS,
    SYNC_PAUSED,
    ASYNC_PAUSED
}

data class HookTransition(
    val targetHookId: String? = null,
    val isToDefaultExecutor: Boolean = false,
    val eventName: String? = null,
    val conditionLabel: String? = null,
    val conditionParts: List<String> = emptyList(),
    val switchExpression: String? = null,
    val executionMode: StepExecutionMode = StepExecutionMode.SYNC_CONTINUOUS,
    val isPauseResumeTransition: Boolean = false,
    val filePath: String? = null,
    val lineNumber: Int = 1
)

data class HookChainItem(
    val id: String,
    val className: String,
    val qualifiedName: String,
    val category: ExecutorCategory,
    val runtime: ExecutionRuntime? = null,
    val executeFor: String?,
    val filePath: String?,
    val lineNumber: Int,
    val revertLineNumber: Int? = null,
    val transitions: List<HookTransition> = emptyList()
)

data class FlowNode(
    val id: String,
    val label: String,
    val qualifiedName: String?,
    val kind: FlowNodeKind,
    val runtime: ExecutionRuntime?,
    val executeFor: String?,
    val beanName: String?,
    val filePath: String?,
    val lineNumber: Int,
    val revertFilePath: String? = null,
    val revertLineNumber: Int? = null,
    val compensateOnSelfFailure: Boolean = false,
    val preHooks: List<HookChainItem> = emptyList(),
    val postHooks: List<HookChainItem> = emptyList()
)

data class FlowEdge(
    val id: String,
    val sourceId: String,
    val targetId: String,
    val eventName: String?,
    val conditionLabel: String?,
    val conditionParts: List<String> = emptyList(),
    val switchExpression: String? = null,
    val executionMode: StepExecutionMode,
    val isPauseResumeTransition: Boolean,
    val isFailureTransition: Boolean = false,
    val compensateThisStep: Boolean = false,
    val filePath: String?,
    val lineNumber: Int
)

data class SagaFlowGraph(
    val domainEntityName: String,
    val domainEntityQName: String,
    val sagaName: String?,
    val version: String?,
    val nodes: List<FlowNode>,
    val edges: List<FlowEdge>,
    val validationIssues: List<SagaValidationIssue> = emptyList()
)
