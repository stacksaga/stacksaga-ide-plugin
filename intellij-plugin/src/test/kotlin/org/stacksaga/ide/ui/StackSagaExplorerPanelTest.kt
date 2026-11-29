package org.stacksaga.ide.ui

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.testFramework.runInEdtAndWait
import org.stacksaga.ide.psi.StackSagaPsiScanner
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class StackSagaExplorerPanelTest : LightJavaCodeInsightFixtureTestCase() {

    fun testCommandExecutorWithSubItemsNavigatesOnDoubleClickInsteadOfExpanding() {
        myFixture.addClass("package org.stacksaga.api; public abstract class DomainEntity {}")
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface SagaDomainEntityVersion { int major(); int minor(); int patch(); }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface SagaDomainEntity { String name() default ""; SagaDomainEntityVersion version(); }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface SagaExecutor { String executeFor(); String value(); }
            """.trimIndent()
        )
        myFixture.addClass("package org.stacksaga.annotation; public @interface StartPreExecutor { Class<?> value(); }")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface CommandExecutor<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PreExecutor<DE extends DomainEntity, E> {}")

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                name = "OrderDomainEntity",
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0)
            )
            public class OrderDomainEntity extends DomainEntity {}
            """.trimIndent()
        )

        val cmdClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.api.executor.CommandExecutor;

            @SagaExecutor(executeFor = "payment-service", value = "makePayment")
            public class MakePaymentCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                @StartPreExecutor(AcquireTokenPreExecutor.class)
                public Object doRevert(Object ctx, Object mgr) { return null; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PreExecutor;

            @SagaExecutor(executeFor = "auth-service", value = "acquireToken")
            public class AcquireTokenPreExecutor implements PreExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        val models = StackSagaPsiScanner(project).scan()

        runInEdtAndWait {
            val panel = StackSagaExplorerPanel(project)
            Disposer.register(testRootDisposable, panel)
            panel.updateTree(models)

            val tree = panel.tree
            assertEquals("toggleClickCount should be 0 so row double-click navigates", 0, tree.toggleClickCount)

            tree.setSize(500, 600)
            tree.doLayout()

            val root = tree.model.root as DefaultMutableTreeNode
            val cmdPath = findPathMatching(root, TreePath(root)) { node ->
                (node.userObject as? StackSagaTreeNode.ExecutorNode)?.model?.className == "MakePaymentCommandExecutor"
            } ?: error("MakePaymentCommandExecutor tree node not found")

            val cmdTreeNode = cmdPath.lastPathComponent as DefaultMutableTreeNode
            assertFalse("CommandExecutor with PreExecutor should have sub-items", cmdTreeNode.isLeaf)

            val executorsGroupPath = cmdPath.parentPath
            tree.expandPath(executorsGroupPath)
            tree.collapsePath(cmdPath)
            assertFalse("Precondition: CommandExecutor sub-items initially collapsed", tree.isExpanded(cmdPath))

            val bounds = tree.getPathBounds(cmdPath) ?: error("Expected visible row bounds for CommandExecutor")
            val clickX = bounds.x + bounds.width / 2
            val clickY = bounds.y + bounds.height / 2
            val now = System.currentTimeMillis()

            for (clickCount in 1..2) {
                tree.dispatchEvent(MouseEvent(tree, MouseEvent.MOUSE_PRESSED, now + clickCount, 0, clickX, clickY, clickCount, false, MouseEvent.BUTTON1))
                tree.dispatchEvent(MouseEvent(tree, MouseEvent.MOUSE_RELEASED, now + clickCount, 0, clickX, clickY, clickCount, false, MouseEvent.BUTTON1))
                tree.dispatchEvent(MouseEvent(tree, MouseEvent.MOUSE_CLICKED, now + clickCount, 0, clickX, clickY, clickCount, false, MouseEvent.BUTTON1))
            }

            assertFalse(
                "Double-clicking CommandExecutor row should not expand sub-items",
                tree.isExpanded(cmdPath)
            )
            val editorManager = FileEditorManager.getInstance(project)
            assertTrue(
                "Double-clicking CommandExecutor should open MakePaymentCommandExecutor file",
                editorManager.openFiles.contains(cmdClass.containingFile.virtualFile)
            )

            // Verify registered Enter key binding also navigates without expanding sub-items
            editorManager.closeFile(cmdClass.containingFile.virtualFile)
            tree.selectionPath = cmdPath
            val enterActionKey = tree.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))
            assertNotNull("Enter key binding must be registered on explorer tree", enterActionKey)
            val enterAction = tree.actionMap.get(enterActionKey)
            assertNotNull("Enter action must be present in tree actionMap", enterAction)
            enterAction.actionPerformed(ActionEvent(tree, ActionEvent.ACTION_PERFORMED, "enter"))
            assertFalse("Pressing Enter on CommandExecutor should not expand sub-items", tree.isExpanded(cmdPath))
            assertTrue(
                "Pressing Enter on CommandExecutor should open MakePaymentCommandExecutor file",
                editorManager.openFiles.contains(cmdClass.containingFile.virtualFile)
            )

            val wasExpanded = tree.isExpanded(executorsGroupPath)
            assertTrue(panel.activatePath(executorsGroupPath))
            assertEquals(!wasExpanded, tree.isExpanded(executorsGroupPath))
        }
    }

    private fun findPathMatching(
        node: DefaultMutableTreeNode,
        path: TreePath,
        predicate: (DefaultMutableTreeNode) -> Boolean
    ): TreePath? {
        if (predicate(node)) return path
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            val match = findPathMatching(child, path.pathByAddingChild(child), predicate)
            if (match != null) return match
        }
        return null
    }
}
