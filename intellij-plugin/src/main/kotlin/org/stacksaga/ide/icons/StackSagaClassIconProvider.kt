package org.stacksaga.ide.icons

import com.intellij.ide.IconProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import org.stacksaga.ide.psi.StackSagaPsiHelper
import javax.swing.Icon

/**
 * Provides StackSaga icons for {@code DomainEntity} and Executor classes in Project View and editor tabs.
 */
class StackSagaClassIconProvider : IconProvider(), DumbAware {
    override fun getIcon(element: PsiElement, flags: Int): Icon? {
        val psiClass = when (element) {
            is PsiClass -> element
            is PsiJavaFile -> element.classes.singleOrNull()
            else -> null
        } ?: return null

        if (StackSagaPsiHelper.isConcreteDomainEntity(psiClass)) {
            return StackSagaIcons.DomainEntity
        }

        val executorMatch = StackSagaPsiHelper.resolveExecutorInterface(psiClass)
        if (executorMatch != null) {
            return StackSagaIcons.forExecutorCategory(executorMatch.category)
        }

        val listenerMatch = StackSagaPsiHelper.resolveListenerInterface(psiClass)
        if (listenerMatch != null) {
            return StackSagaIcons.Listener
        }

        return null
    }
}
