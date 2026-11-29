package org.stacksaga.ide.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.ex.FileEditorOpenMode
import com.intellij.openapi.fileEditor.ex.FileEditorOpenRequest
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.WindowManager
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import org.stacksaga.ide.flow.ui.StackSagaFlowVirtualFile
import org.stacksaga.ide.icons.StackSagaIcons
import org.stacksaga.ide.model.DomainEntityModel
import org.stacksaga.ide.model.ExecutorModel
import org.stacksaga.ide.model.SagaValidationIssue
import org.stacksaga.ide.model.ValidationSeverity
import org.stacksaga.ide.service.StackSagaProjectService
import java.awt.Component
import java.awt.Cursor
import java.awt.Frame
import java.awt.event.ActionEvent
import java.awt.event.ContainerAdapter
import java.awt.event.ContainerEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** Applies a hand cursor to interactive toolbar buttons without changing separator or empty toolbar areas. */
internal fun installHandCursorOnToolbarButtons(toolbarComponent: JComponent) {
    val applyTo: (Component) -> Unit = { comp ->
        if (comp is AbstractButton || comp.javaClass.simpleName.contains("ActionButton")) {
            comp.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
    }
    toolbarComponent.components.forEach(applyTo)
    toolbarComponent.addContainerListener(object : ContainerAdapter() {
        override fun componentAdded(e: ContainerEvent) {
            applyTo(e.child)
        }
    })
}

class StackSagaExplorerPanel(private val project: Project) :
    SimpleToolWindowPanel(true, true), Disposable {

    private val rootNode = DefaultMutableTreeNode("StackSaga")
    private val treeModel = DefaultTreeModel(rootNode)
    internal val tree = Tree(treeModel)
    private val projectService = StackSagaProjectService.getInstance(project)
    private val listener: (List<DomainEntityModel>) -> Unit = { models -> updateTree(models) }

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        // Prevent Swing from hijacking double-clicks on non-leaf navigable nodes (e.g. CommandExecutor with hooks).
        tree.toggleClickCount = 0
        tree.cellRenderer = StackSagaTreeCellRenderer()
        tree.emptyText.text = "No @SagaDomainEntity classes found in project"

        TreeSpeedSearch.installOn(tree, false) { path ->
            val node = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? StackSagaTreeNode
            when (node) {
                is StackSagaTreeNode.DomainEntityNode -> "${node.model.className} ${node.model.sagaName.orEmpty()}"
                is StackSagaTreeNode.FlowDiagramNode -> "Open Flow Diagram ${node.domainEntityName}"
                is StackSagaTreeNode.ValidationIssueNode -> "${node.issue.code} ${node.issue.componentName} ${node.issue.message}"
                is StackSagaTreeNode.ExecutorNode -> "${node.model.className} ${node.model.executeFor.orEmpty()}"
                is StackSagaTreeNode.ListenerNode -> node.model.className
                is StackSagaTreeNode.TemplateUsageNode -> "${node.model.enclosingClassName} ${node.model.startExecutorName.orEmpty()}"
                is StackSagaTreeNode.GroupNode -> node.title
                null -> ""
            }
        }

        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val path = tree.getPathForLocation(event.x, event.y) ?: return false
                tree.selectionPath = path
                return activatePath(path)
            }
        }.installOn(tree)

        val activateSelectedAction = object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                activatePath(tree.selectionPath)
            }
        }
        val navigateActionKey = "stacksaga.explorer.activateNode"
        val whenFocusedMap = tree.getInputMap(JComponent.WHEN_FOCUSED)
        whenFocusedMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), navigateActionKey)
        whenFocusedMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_F4, 0), navigateActionKey)
        tree.actionMap.put(navigateActionKey, activateSelectedAction)

        PopupHandler.installPopupMenu(
            tree,
            createContextMenuGroup(),
            "StackSagaExplorerPopup"
        )

        tree.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val path = tree.getPathForLocation(e.x, e.y)
                val node = (path?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? StackSagaTreeNode
                val clickable = node is StackSagaTreeNode.FlowDiagramNode || node?.pointer != null
                tree.cursor = if (clickable) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            }
        })

        toolbar = createToolbar().component
        setContent(ScrollPaneFactory.createScrollPane(tree))

        projectService.addListener(listener)
        if (projectService.cachedModels.isNotEmpty()) {
            updateTree(projectService.cachedModels)
        }
        projectService.refreshNow()
    }

    private fun createToolbar(): ActionToolbar {
        val group = DefaultActionGroup().apply {
            add(object : AnAction("Open Flow Diagram", "Open interactive Saga Flow Diagram in a new editor tab", StackSagaIcons.FlowDiagram), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    openSelectedOrFirstFlowDiagram()
                }
            })
            addSeparator()
            add(object : AnAction("Refresh", "Rescan StackSaga components", AllIcons.Actions.Refresh), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    projectService.refreshNow()
                }
            })
            add(object : AnAction("Expand All", "Expand all tree nodes", AllIcons.Actions.Expandall), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    TreeUtil.expandAll(tree)
                }
            })
            add(object : AnAction("Collapse All", "Collapse all tree nodes", AllIcons.Actions.Collapseall), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    TreeUtil.collapseAll(tree, 0)
                }
            })
        }
        return ActionManager.getInstance().createActionToolbar("StackSagaExplorerToolbar", group, true).apply {
            targetComponent = this@StackSagaExplorerPanel
            installHandCursorOnToolbarButtons(component)
        }
    }

    internal fun updateTree(models: List<DomainEntityModel>) {
        rootNode.removeAllChildren()
        for (entity in models) {
            val entityTreeNode = DefaultMutableTreeNode(StackSagaTreeNode.DomainEntityNode(entity))
            val errorsByComponent = entity.validationIssues
                .filter { it.severity == ValidationSeverity.ERROR }
                .groupBy { it.componentName }

            entityTreeNode.add(
                DefaultMutableTreeNode(
                    StackSagaTreeNode.FlowDiagramNode(
                        domainEntityName = entity.className,
                        domainEntityQName = entity.qualifiedName,
                        errorCount = entity.errorCount
                    )
                )
            )

            if (entity.validationIssues.isNotEmpty()) {
                val issuesGroup = DefaultMutableTreeNode(
                    StackSagaTreeNode.GroupNode(
                        title = "Validation Issues",
                        count = entity.validationIssues.size,
                        kind = StackSagaTreeNode.GroupKind.VALIDATION_ISSUES,
                        hasErrors = entity.errorCount > 0
                    )
                )
                entity.validationIssues.forEach { issue ->
                    issuesGroup.add(DefaultMutableTreeNode(StackSagaTreeNode.ValidationIssueNode(issue)))
                }
                entityTreeNode.add(issuesGroup)
            }

            if (entity.templateUsages.isNotEmpty()) {
                val usagesGroup = DefaultMutableTreeNode(
                    StackSagaTreeNode.GroupNode(
                        title = "SagaTemplate Usages",
                        count = entity.templateUsages.size,
                        kind = StackSagaTreeNode.GroupKind.TEMPLATE_USAGES
                    )
                )
                entity.templateUsages.forEach { usage ->
                    usagesGroup.add(DefaultMutableTreeNode(StackSagaTreeNode.TemplateUsageNode(usage)))
                }
                entityTreeNode.add(usagesGroup)
            }

            if (entity.executors.isNotEmpty()) {
                val executorsGroup = DefaultMutableTreeNode(
                    StackSagaTreeNode.GroupNode(
                        title = "Executors",
                        count = entity.executors.size,
                        kind = StackSagaTreeNode.GroupKind.EXECUTORS
                    )
                )
                entity.executors.forEach { executor ->
                    executorsGroup.add(buildExecutorTreeNode(executor, errorsByComponent))
                }
                entityTreeNode.add(executorsGroup)
            }

            if (entity.listeners.isNotEmpty()) {
                val listenersGroup = DefaultMutableTreeNode(
                    StackSagaTreeNode.GroupNode(
                        title = "Listeners",
                        count = entity.listeners.size,
                        kind = StackSagaTreeNode.GroupKind.LISTENERS
                    )
                )
                entity.listeners.forEach { l ->
                    val compErrors = errorsByComponent[l.className].orEmpty()
                    val summary = compErrors.firstOrNull()?.code
                    listenersGroup.add(
                        DefaultMutableTreeNode(
                            StackSagaTreeNode.ListenerNode(
                                model = l,
                                hasError = compErrors.isNotEmpty(),
                                issueSummary = if (compErrors.size > 1) "${compErrors.size} errors" else summary
                            )
                        )
                    )
                }
                entityTreeNode.add(listenersGroup)
            }

            rootNode.add(entityTreeNode)
        }
        treeModel.reload()
        TreeUtil.expand(tree, 2)
    }

    private fun buildExecutorTreeNode(
        executor: ExecutorModel,
        errorsByComponent: Map<String, List<SagaValidationIssue>>
    ): DefaultMutableTreeNode {
        fun nodeFor(m: ExecutorModel): DefaultMutableTreeNode {
            val compErrors = errorsByComponent[m.className].orEmpty()
            val summary = when {
                compErrors.size > 1 -> "${compErrors.size} errors"
                compErrors.size == 1 -> compErrors.first().code
                else -> null
            }
            return DefaultMutableTreeNode(
                StackSagaTreeNode.ExecutorNode(
                    model = m,
                    hasError = compErrors.isNotEmpty(),
                    issueSummary = summary
                )
            )
        }

        val node = nodeFor(executor)
        executor.preExecutors.forEach { pre -> node.add(nodeFor(pre)) }
        executor.postExecutors.forEach { post -> node.add(nodeFor(post)) }
        return node
    }

    private fun createContextMenuGroup(): ActionGroup {
        return DefaultActionGroup().apply {
            add(object : AnAction("Jump to Source", "Navigate to this StackSaga class or line", AllIcons.Actions.EditSource), DumbAware {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

                override fun update(e: AnActionEvent) {
                    val path = tree.selectionPath
                    val treeNode = path?.lastPathComponent as? DefaultMutableTreeNode
                    val stackSagaNode = treeNode?.userObject as? StackSagaTreeNode
                    e.presentation.isEnabledAndVisible = stackSagaNode?.pointer != null
                }

                override fun actionPerformed(e: AnActionEvent) {
                    activatePath(tree.selectionPath)
                }
            })
            add(object : AnAction("Open Flow Diagram", "Open interactive Saga Flow Diagram", StackSagaIcons.FlowDiagram), DumbAware {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

                override fun update(e: AnActionEvent) {
                    val treeNode = tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode
                    val stackSagaNode = treeNode?.userObject as? StackSagaTreeNode
                    e.presentation.isEnabledAndVisible = stackSagaNode is StackSagaTreeNode.FlowDiagramNode ||
                        stackSagaNode is StackSagaTreeNode.DomainEntityNode
                }

                override fun actionPerformed(e: AnActionEvent) {
                    openSelectedOrFirstFlowDiagram()
                }
            })
            addSeparator()
            add(object : AnAction("Expand / Collapse Sub-items", "Toggle sub-items for this node", AllIcons.Actions.Expandall), DumbAware {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

                override fun update(e: AnActionEvent) {
                    val path = tree.selectionPath
                    val treeNode = path?.lastPathComponent as? DefaultMutableTreeNode
                    val hasChildren = path != null && treeNode != null && !treeNode.isLeaf
                    e.presentation.isEnabledAndVisible = hasChildren
                    if (hasChildren) {
                        e.presentation.text = if (tree.isExpanded(path)) "Collapse Sub-items" else "Expand Sub-items"
                    }
                }

                override fun actionPerformed(e: AnActionEvent) {
                    val path = tree.selectionPath ?: return
                    if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                }
            })
        }
    }

    internal fun activatePath(path: TreePath?): Boolean {
        val selectedNode = path?.lastPathComponent as? DefaultMutableTreeNode ?: return false
        val stackSagaNode = selectedNode.userObject as? StackSagaTreeNode ?: return false
        if (stackSagaNode is StackSagaTreeNode.FlowDiagramNode) {
            openFlowDiagram(stackSagaNode.domainEntityName, stackSagaNode.domainEntityQName)
            return true
        }
        val element: PsiElement? = stackSagaNode.pointer?.element
        if (element != null) {
            val navigatable = element as? Navigatable
            if (navigatable != null && navigatable.canNavigate()) {
                navigatable.navigate(true)
            }
            return true
        }
        if (stackSagaNode is StackSagaTreeNode.GroupNode && !selectedNode.isLeaf) {
            if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
            return true
        }
        return false
    }

    private fun openSelectedOrFirstFlowDiagram() {
        var current = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        while (current != null) {
            when (val userObj = current.userObject) {
                is StackSagaTreeNode.DomainEntityNode -> {
                    openFlowDiagram(userObj.model.className, userObj.model.qualifiedName)
                    return
                }
                is StackSagaTreeNode.FlowDiagramNode -> {
                    openFlowDiagram(userObj.domainEntityName, userObj.domainEntityQName)
                    return
                }
            }
            current = current.parent as? DefaultMutableTreeNode
        }
        val first = projectService.cachedModels.firstOrNull() ?: return
        openFlowDiagram(first.className, first.qualifiedName)
    }

    private fun openFlowDiagram(domainName: String, domainQName: String) {
        val vf = StackSagaFlowVirtualFile(domainName, domainQName)
        val manager = FileEditorManagerEx.getInstanceEx(project)
        val request = FileEditorOpenRequest(
            openMode = FileEditorOpenMode.NEW_WINDOW,
            selectAsCurrent = true,
            reuseOpen = true,
            requestFocus = true
        )
        val composite = manager.openFile(vf, request)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val mainFrame = WindowManager.getInstance().getFrame(project)
            val comp = composite.allEditors.firstOrNull()?.component
                ?: manager.getAllEditors(vf).firstOrNull()?.component
                ?: return@invokeLater
            val window = SwingUtilities.getWindowAncestor(comp)
            if (window is Frame && window !== mainFrame) {
                window.extendedState = window.extendedState or Frame.MAXIMIZED_BOTH
                window.toFront()
                window.requestFocus()
            }
        }
    }

    override fun dispose() {
        projectService.removeListener(listener)
    }
}
