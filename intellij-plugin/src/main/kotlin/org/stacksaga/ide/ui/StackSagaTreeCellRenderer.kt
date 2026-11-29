package org.stacksaga.ide.ui

import com.intellij.icons.AllIcons
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.LayeredIcon
import com.intellij.ui.SimpleTextAttributes
import org.stacksaga.ide.icons.StackSagaIcons
import org.stacksaga.ide.model.*
import javax.swing.Icon
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

sealed interface StackSagaTreeNode {
    val pointer: SmartPsiElementPointer<out PsiElement>?
        get() = null

    data class DomainEntityNode(val model: DomainEntityModel) : StackSagaTreeNode {
        override val pointer get() = model.pointer
    }

    data class FlowDiagramNode(
        val domainEntityName: String,
        val domainEntityQName: String,
        val errorCount: Int = 0
    ) : StackSagaTreeNode

    data class GroupNode(
        val title: String,
        val count: Int,
        val kind: GroupKind,
        val hasErrors: Boolean = false
    ) : StackSagaTreeNode

    enum class GroupKind { VALIDATION_ISSUES, TEMPLATE_USAGES, EXECUTORS, LISTENERS }

    data class ValidationIssueNode(val issue: SagaValidationIssue) : StackSagaTreeNode {
        override val pointer get() = issue.pointer
    }

    data class ExecutorNode(
        val model: ExecutorModel,
        val hasError: Boolean = false,
        val issueSummary: String? = null
    ) : StackSagaTreeNode {
        override val pointer get() = model.pointer
    }

    data class ListenerNode(
        val model: ListenerModel,
        val hasError: Boolean = false,
        val issueSummary: String? = null
    ) : StackSagaTreeNode {
        override val pointer get() = model.pointer
    }

    data class TemplateUsageNode(val model: SagaTemplateUsageModel) : StackSagaTreeNode {
        override val pointer get() = model.pointer
    }
}

class StackSagaTreeCellRenderer : ColoredTreeCellRenderer() {
    private fun withSeverityOverlay(base: Icon, hasError: Boolean, hasWarning: Boolean): Icon {
        return when {
            hasError -> LayeredIcon.layeredIcon(arrayOf(base, AllIcons.Nodes.ErrorMark))
            hasWarning -> LayeredIcon.layeredIcon(arrayOf(base, AllIcons.Nodes.WarningMark))
            else -> base
        }
    }

    override fun customizeCellRenderer(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean
    ) {
        val userObject = (value as? DefaultMutableTreeNode)?.userObject as? StackSagaTreeNode ?: return
        when (userObject) {
            is StackSagaTreeNode.DomainEntityNode -> {
                val m = userObject.model
                val errCount = m.errorCount
                val warnCount = m.warningCount
                icon = withSeverityOverlay(StackSagaIcons.DomainEntity, errCount > 0, warnCount > 0)
                append(m.className, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                val metaParts = buildList {
                    m.sagaName?.let { add("name=\"$it\"") }
                    m.version?.let { add("v$it") }
                    if (!m.hasSagaDomainEntityAnnotation) add("missing @SagaDomainEntity")
                }
                if (metaParts.isNotEmpty()) {
                    append("  (${metaParts.joinToString(", ")})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                if (errCount > 0) {
                    append("  [$errCount error${if (errCount == 1) "" else "s"}]", SimpleTextAttributes.ERROR_ATTRIBUTES)
                } else if (warnCount > 0) {
                    append("  [$warnCount warning${if (warnCount == 1) "" else "s"}]", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
                }
            }

            is StackSagaTreeNode.FlowDiagramNode -> {
                icon = withSeverityOverlay(StackSagaIcons.FlowDiagram, userObject.errorCount > 0, false)
                append("Open Flow Diagram", SimpleTextAttributes.LINK_ATTRIBUTES)
                if (userObject.errorCount > 0) {
                    append("  (blocked: ${userObject.errorCount} error${if (userObject.errorCount == 1) "" else "s"})", SimpleTextAttributes.ERROR_ATTRIBUTES)
                } else {
                    append("  (if/else & rollback graph)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }

            is StackSagaTreeNode.GroupNode -> {
                icon = when (userObject.kind) {
                    StackSagaTreeNode.GroupKind.VALIDATION_ISSUES ->
                        if (userObject.hasErrors) AllIcons.General.Error else AllIcons.General.Warning
                    StackSagaTreeNode.GroupKind.TEMPLATE_USAGES -> StackSagaIcons.SagaTemplate
                    StackSagaTreeNode.GroupKind.EXECUTORS -> AllIcons.Nodes.Folder
                    StackSagaTreeNode.GroupKind.LISTENERS -> StackSagaIcons.Listener
                }
                val attrs = if (userObject.kind == StackSagaTreeNode.GroupKind.VALIDATION_ISSUES && userObject.hasErrors) {
                    SimpleTextAttributes.ERROR_ATTRIBUTES
                } else {
                    SimpleTextAttributes.REGULAR_ATTRIBUTES
                }
                append(userObject.title, attrs)
                append(" (${userObject.count})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }

            is StackSagaTreeNode.ValidationIssueNode -> {
                val issue = userObject.issue
                icon = if (issue.severity == ValidationSeverity.ERROR) AllIcons.General.Error else AllIcons.General.Warning
                val msgAttrs = if (issue.severity == ValidationSeverity.ERROR) {
                    SimpleTextAttributes.ERROR_ATTRIBUTES
                } else {
                    SimpleTextAttributes.REGULAR_ATTRIBUTES
                }
                append("[${issue.code}] ", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                append(issue.message, msgAttrs)
                append("  (${issue.componentName}:${issue.lineNumber})", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }

            is StackSagaTreeNode.ExecutorNode -> {
                val m = userObject.model
                icon = withSeverityOverlay(StackSagaIcons.forExecutorCategory(m.category), userObject.hasError, false)
                val badge = buildString {
                    append("[")
                    append(
                        when (m.category) {
                            ExecutorCategory.COMMAND -> "CMD"
                            ExecutorCategory.QUERY -> "QRY"
                            ExecutorCategory.PRE -> "PRE"
                            ExecutorCategory.POST -> "POST"
                        }
                    )
                    if (m.runtime == ExecutionRuntime.REACTIVE) {
                        append(" | REACTIVE")
                    }
                    append("]")
                }
                append("$badge ", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                append(
                    m.className,
                    if (userObject.hasError) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES
                )
                m.executeFor?.let {
                    append("  ($it)", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                userObject.issueSummary?.let {
                    append("  [$it]", SimpleTextAttributes.ERROR_ATTRIBUTES)
                }
            }

            is StackSagaTreeNode.ListenerNode -> {
                val m = userObject.model
                icon = withSeverityOverlay(StackSagaIcons.Listener, userObject.hasError, false)
                if (m.runtime == ExecutionRuntime.REACTIVE) {
                    append("[REACTIVE] ", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                }
                append(
                    m.className,
                    if (userObject.hasError) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES
                )
                userObject.issueSummary?.let {
                    append("  [$it]", SimpleTextAttributes.ERROR_ATTRIBUTES)
                }
            }

            is StackSagaTreeNode.TemplateUsageNode -> {
                val m = userObject.model
                icon = StackSagaIcons.SagaTemplate
                val location = if (m.enclosingMethodName != null) {
                    "${m.enclosingClassName}.${m.enclosingMethodName}()"
                } else {
                    m.enclosingClassName
                }
                append(location, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                val targetInfo = if (m.usageKind == TemplateUsageKind.INIT_START && m.startExecutorName != null) {
                    " -> startWith(${m.startExecutorName})"
                } else {
                    " -> ${m.usageKind.label}()"
                }
                append(targetInfo, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append("  :${m.lineNumber}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
        }
    }
}
