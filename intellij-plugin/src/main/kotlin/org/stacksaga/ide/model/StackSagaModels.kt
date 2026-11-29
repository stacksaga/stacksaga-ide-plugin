package org.stacksaga.ide.model

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer

enum class ValidationSeverity {
    ERROR,
    WARNING
}

data class SagaValidationIssue(
    val severity: ValidationSeverity,
    val code: String,
    val message: String,
    val componentName: String,
    val filePath: String?,
    val lineNumber: Int,
    val pointer: SmartPsiElementPointer<PsiElement>? = null
)

data class DomainEntityModel(
    val className: String,
    val qualifiedName: String,
    val sagaName: String?,
    val version: String?,
    val hasSagaDomainEntityAnnotation: Boolean,
    val pointer: SmartPsiElementPointer<PsiClass>,
    val executors: List<ExecutorModel>,
    val listeners: List<ListenerModel>,
    val templateUsages: List<SagaTemplateUsageModel>,
    val validationIssues: List<SagaValidationIssue> = emptyList()
) {
    val errorCount: Int get() = validationIssues.count { it.severity == ValidationSeverity.ERROR }
    val warningCount: Int get() = validationIssues.count { it.severity == ValidationSeverity.WARNING }
}

enum class ExecutorCategory {
    COMMAND,
    QUERY,
    PRE,
    POST
}

enum class ExecutionRuntime {
    BLOCKING,
    REACTIVE
}

data class ExecutorModel(
    val className: String,
    val qualifiedName: String,
    val beanName: String?,
    val executeFor: String?,
    val category: ExecutorCategory,
    val runtime: ExecutionRuntime,
    val pointer: SmartPsiElementPointer<PsiClass>,
    val preExecutors: List<ExecutorModel> = emptyList(),
    val postExecutors: List<ExecutorModel> = emptyList()
)

data class ListenerModel(
    val className: String,
    val qualifiedName: String,
    val runtime: ExecutionRuntime,
    val pointer: SmartPsiElementPointer<PsiClass>
)

enum class TemplateUsageKind(val label: String) {
    INIT_START("init"),
    RESUME("resume"),
    GET_STATE("getCurrentState"),
    DECLARATION("declaration")
}

data class SagaTemplateUsageModel(
    val enclosingClassName: String,
    val enclosingMethodName: String?,
    val usageKind: TemplateUsageKind,
    val startExecutorName: String?,
    val lineNumber: Int,
    val pointer: SmartPsiElementPointer<PsiElement>
)
