package org.stacksaga.ide.icons

import com.intellij.openapi.util.IconLoader
import org.stacksaga.ide.model.ExecutorCategory
import javax.swing.Icon

object StackSagaIcons {
    @JvmField
    val ToolWindow: Icon = IconLoader.getIcon("/icons/stacksaga-toolwindow.svg", StackSagaIcons::class.java)

    @JvmField
    val DomainEntity: Icon = IconLoader.getIcon("/icons/domain-entity.svg", StackSagaIcons::class.java)

    @JvmField
    val CommandExecutor: Icon = IconLoader.getIcon("/icons/command-executor.svg", StackSagaIcons::class.java)

    @JvmField
    val QueryExecutor: Icon = IconLoader.getIcon("/icons/query-executor.svg", StackSagaIcons::class.java)

    @JvmField
    val PreExecutor: Icon = IconLoader.getIcon("/icons/pre-executor.svg", StackSagaIcons::class.java)

    @JvmField
    val PostExecutor: Icon = IconLoader.getIcon("/icons/post-executor.svg", StackSagaIcons::class.java)

    @JvmField
    val Listener: Icon = IconLoader.getIcon("/icons/listener.svg", StackSagaIcons::class.java)

    @JvmField
    val SagaTemplate: Icon = IconLoader.getIcon("/icons/saga-template.svg", StackSagaIcons::class.java)

    @JvmField
    val FlowDiagram: Icon = IconLoader.getIcon("/icons/flow-diagram.svg", StackSagaIcons::class.java)

    fun forExecutorCategory(category: ExecutorCategory): Icon = when (category) {
        ExecutorCategory.COMMAND -> CommandExecutor
        ExecutorCategory.QUERY -> QueryExecutor
        ExecutorCategory.PRE -> PreExecutor
        ExecutorCategory.POST -> PostExecutor
    }
}
