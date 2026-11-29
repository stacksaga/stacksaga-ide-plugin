package org.stacksaga.ide.inspection

import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.openapi.project.Project
import com.intellij.psi.*
import com.intellij.psi.codeStyle.JavaCodeStyleManager
import org.stacksaga.ide.StackSagaConstants

class ExtendUnknownPropertyArchiveFix : LocalQuickFix {
    override fun getFamilyName(): String = "Extend UnknownPropertyArchive"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val psiClass = descriptor.psiElement.parent as? PsiClass ?: descriptor.psiElement as? PsiClass ?: return
        val extendsList = psiClass.extendsList ?: return
        val archiveClass = JavaPsiFacade.getInstance(project)
            .findClass(StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE, psiClass.resolveScope)
        val factory = JavaPsiFacade.getElementFactory(project)
        val ref = if (archiveClass != null) {
            factory.createClassReferenceElement(archiveClass)
        } else {
            factory.createReferenceFromText(StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE, psiClass)
        }
        if (extendsList.referenceElements.isEmpty()) {
            extendsList.add(ref)
        } else {
            extendsList.referenceElements.first().replace(ref)
        }
        JavaCodeStyleManager.getInstance(project).shortenClassReferences(psiClass)
    }
}

class AddSagaDomainEntityAnnotationFix(private val defaultName: String) : LocalQuickFix {
    override fun getFamilyName(): String = "Add @SagaDomainEntity annotation"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val psiClass = descriptor.psiElement.parent as? PsiClass ?: descriptor.psiElement as? PsiClass ?: return
        val modifierList = psiClass.modifierList ?: return
        val annotationText =
            "@${StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN}(" +
                "version = @${StackSagaConstants.SAGA_DOMAIN_ENTITY_VERSION_ANN}(major = 1, minor = 0, patch = 0), " +
                "name = \"$defaultName\")"
        val annotation = JavaPsiFacade.getElementFactory(project).createAnnotationFromText(annotationText, psiClass)
        modifierList.addBefore(annotation, modifierList.firstChild)
        JavaCodeStyleManager.getInstance(project).shortenClassReferences(psiClass)
    }
}

class AddNoArgConstructorFix : LocalQuickFix {
    override fun getFamilyName(): String = "Add public no-arg constructor"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val psiClass = descriptor.psiElement.parent as? PsiClass ?: descriptor.psiElement as? PsiClass ?: return
        val name = psiClass.name ?: return
        val constructor = JavaPsiFacade.getElementFactory(project).createConstructor(name)
        psiClass.addBefore(constructor, psiClass.constructors.firstOrNull())
    }
}

class AddSagaExecutorAnnotationFix(private val defaultBeanName: String) : LocalQuickFix {
    override fun getFamilyName(): String = "Add @SagaExecutor annotation"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val psiClass = descriptor.psiElement.parent as? PsiClass ?: descriptor.psiElement as? PsiClass ?: return
        val modifierList = psiClass.modifierList ?: return
        val annotationText = "@${StackSagaConstants.SAGA_EXECUTOR_ANN}(executeFor = \"service-name\", value = \"$defaultBeanName\")"
        val annotation = JavaPsiFacade.getElementFactory(project).createAnnotationFromText(annotationText, psiClass)
        modifierList.addBefore(annotation, modifierList.firstChild)
        JavaCodeStyleManager.getInstance(project).shortenClassReferences(psiClass)
    }
}
