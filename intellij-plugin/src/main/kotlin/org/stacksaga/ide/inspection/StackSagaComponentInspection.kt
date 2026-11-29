package org.stacksaga.ide.inspection

import com.intellij.codeInsight.AnnotationUtil
import com.intellij.codeInspection.AbstractBaseJavaLocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.AnnotatedElementsSearch
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.psi.ExecutorInterfaceMatch
import org.stacksaga.ide.psi.ListenerInterfaceMatch
import org.stacksaga.ide.psi.StackSagaPsiHelper

class StackSagaComponentInspection : AbstractBaseJavaLocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        return object : JavaElementVisitor() {
            override fun visitClass(aClass: PsiClass) {
                if (!StackSagaPsiHelper.isConcreteClass(aClass)) return

                if (StackSagaPsiHelper.isConcreteDomainEntity(aClass)) {
                    checkDomainEntity(aClass, holder)
                    return
                }

                StackSagaPsiHelper.resolveExecutorInterface(aClass)?.let { execMatch ->
                    checkExecutor(aClass, execMatch, holder)
                    return
                }

                StackSagaPsiHelper.resolveListenerInterface(aClass)?.let { listenerMatch ->
                    checkListener(aClass, listenerMatch, holder)
                }
            }
        }
    }

    private fun checkDomainEntity(psiClass: PsiClass, holder: ProblemsHolder) {
        val anchor = psiClass.nameIdentifier ?: psiClass
        val annotation = AnnotationUtil.findAnnotation(psiClass, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN)
        if (annotation == null) {
            holder.registerProblem(
                anchor,
                "DomainEntity subclass should be annotated with @SagaDomainEntity",
                ProblemHighlightType.WARNING,
                AddSagaDomainEntityAnnotationFix(psiClass.name ?: "DomainEntity")
            )
        } else {
            val nameAttr = annotation.findAttributeValue("name")
            val nameVal = AnnotationUtil.getStringAttributeValue(annotation, "name")?.trim()
            if (nameVal.isNullOrEmpty()) {
                holder.registerProblem(
                    nameAttr ?: annotation,
                    "@SagaDomainEntity(name) must not be blank",
                    ProblemHighlightType.GENERIC_ERROR
                )
            } else {
                checkDuplicateDomainEntityName(psiClass, nameVal, nameAttr ?: annotation, holder)
            }
        }

        if (psiClass.constructors.isNotEmpty() &&
            psiClass.constructors.none { it.parameterList.parametersCount == 0 } &&
            AnnotationUtil.findAnnotation(psiClass, "lombok.NoArgsConstructor") == null
        ) {
            holder.registerProblem(
                anchor,
                "DomainEntity implementation should declare a no-arg constructor for Jackson deserialization",
                ProblemHighlightType.WARNING,
                AddNoArgConstructorFix()
            )
        }

        checkNestedClassesForUnknownPropertyArchive(psiClass, holder)
    }

    private fun checkDuplicateDomainEntityName(
        currentClass: PsiClass,
        entityName: String,
        targetElement: PsiElement,
        holder: ProblemsHolder
    ) {
        val project = currentClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)
        val annClass = javaFacade.findClass(StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN, allScope) ?: return

        val duplicates = AnnotatedElementsSearch.searchPsiClasses(annClass, projectScope)
            .findAll()
            .filter { other ->
                other != currentClass &&
                    other.qualifiedName != currentClass.qualifiedName &&
                    AnnotationUtil.findAnnotation(other, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN)
                        ?.let { AnnotationUtil.getStringAttributeValue(it, "name")?.trim() } == entityName
            }

        if (duplicates.isNotEmpty()) {
            val otherNames = duplicates.mapNotNull { it.name }.joinToString(", ")
            holder.registerProblem(
                targetElement,
                "Duplicate @SagaDomainEntity name '$entityName' (also declared on: $otherNames)",
                ProblemHighlightType.GENERIC_ERROR
            )
        }
    }

    private fun checkNestedClassesForUnknownPropertyArchive(parentClass: PsiClass, holder: ProblemsHolder) {
        for (nested in parentClass.innerClasses) {
            checkNestedClassesForUnknownPropertyArchive(nested, holder)

            if (nested.isEnum || nested.isInterface || nested.isRecord || nested.isAnnotationType) continue
            // Non-static inner classes inherit via outer context per VersionValidator.isSubclassOf
            if (!nested.hasModifierProperty(PsiModifier.STATIC)) continue
            if (InheritanceUtil.isInheritor(nested, StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE)) continue

            holder.registerProblem(
                nested.nameIdentifier ?: nested,
                "Nested class '${nested.name}' inside DomainEntity must extend UnknownPropertyArchive (SS_0038)",
                ProblemHighlightType.GENERIC_ERROR,
                ExtendUnknownPropertyArchiveFix()
            )
        }
    }

    private fun checkExecutor(psiClass: PsiClass, match: ExecutorInterfaceMatch, holder: ProblemsHolder) {
        val anchor = psiClass.nameIdentifier ?: psiClass
        val executorAnn = AnnotationUtil.findAnnotation(psiClass, StackSagaConstants.SAGA_EXECUTOR_ANN)

        if (executorAnn == null) {
            val defaultName = psiClass.name?.replaceFirstChar { it.lowercase() } ?: "sagaExecutor"
            holder.registerProblem(
                anchor,
                "Saga Executor must be annotated with @SagaExecutor",
                ProblemHighlightType.GENERIC_ERROR,
                AddSagaExecutorAnnotationFix(defaultName)
            )
        } else {
            val valueAttr = executorAnn.findAttributeValue("value")
            val beanName = AnnotationUtil.getStringAttributeValue(executorAnn, "value")?.trim()
            if (beanName.isNullOrEmpty() || !StackSagaConstants.isValidExecutorName(beanName)) {
                holder.registerProblem(
                    valueAttr ?: executorAnn,
                    "Executor bean name '${beanName.orEmpty()}' is invalid; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$",
                    ProblemHighlightType.GENERIC_ERROR
                )
            } else {
                checkDuplicateExecutorName(psiClass, beanName, valueAttr ?: executorAnn, holder)
            }
        }

        if (match.category == ExecutorCategory.COMMAND) {
            checkSubExecutorAnnotations(psiClass, holder)
        }
    }

    private fun checkDuplicateExecutorName(
        currentClass: PsiClass,
        beanName: String,
        targetElement: PsiElement,
        holder: ProblemsHolder
    ) {
        val project = currentClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)
        val annClass = javaFacade.findClass(StackSagaConstants.SAGA_EXECUTOR_ANN, allScope) ?: return

        val duplicates = AnnotatedElementsSearch.searchPsiClasses(annClass, projectScope)
            .findAll()
            .filter { other ->
                other != currentClass &&
                    other.qualifiedName != currentClass.qualifiedName &&
                    AnnotationUtil.findAnnotation(other, StackSagaConstants.SAGA_EXECUTOR_ANN)
                        ?.let { AnnotationUtil.getStringAttributeValue(it, "value")?.trim() } == beanName
            }

        if (duplicates.isNotEmpty()) {
            val otherNames = duplicates.mapNotNull { it.name }.joinToString(", ")
            holder.registerProblem(
                targetElement,
                "Duplicate @SagaExecutor bean name '$beanName' (also used on: $otherNames)",
                ProblemHighlightType.GENERIC_ERROR
            )
        }
    }

    private fun checkSubExecutorAnnotations(commandClass: PsiClass, holder: ProblemsHolder) {
        val hostQName = commandClass.qualifiedName ?: return
        for (method in commandClass.findMethodsByName("doRevert", false)) {
            checkHookAnnotation(
                method = method,
                annFqn = StackSagaConstants.START_PRE_EXECUTOR_ANN,
                expectedCategory = ExecutorCategory.PRE,
                hostCommandClass = commandClass,
                hostQName = hostQName,
                holder = holder
            )
            checkHookAnnotation(
                method = method,
                annFqn = StackSagaConstants.START_POST_EXECUTOR_ANN,
                expectedCategory = ExecutorCategory.POST,
                hostCommandClass = commandClass,
                hostQName = hostQName,
                holder = holder
            )
        }
    }

    private fun checkHookAnnotation(
        method: PsiMethod,
        annFqn: String,
        expectedCategory: ExecutorCategory,
        hostCommandClass: PsiClass,
        hostQName: String,
        holder: ProblemsHolder
    ) {
        val ann = AnnotationUtil.findAnnotation(method, annFqn) ?: return
        val attrVal = ann.findAttributeValue("value") as? PsiClassObjectAccessExpression ?: return
        val targetClass = PsiUtil.resolveClassInClassTypeOnly(attrVal.operand.type) ?: return
        val targetMatch = StackSagaPsiHelper.resolveExecutorInterface(targetClass)

        if (targetMatch == null ||
            targetMatch.category != expectedCategory ||
            targetMatch.hostCommandClass?.qualifiedName != hostQName
        ) {
            val label = if (expectedCategory == ExecutorCategory.PRE) "PreExecutor" else "PostExecutor"
            val errorCode = if (expectedCategory == ExecutorCategory.PRE) "SS_0017" else "SS_0018"
            holder.registerProblem(
                attrVal,
                "${targetClass.name} must implement $label<${hostCommandClass.name}'s DomainEntity, ${hostCommandClass.name}> ($errorCode)",
                ProblemHighlightType.GENERIC_ERROR
            )
        }
    }

    private fun checkListener(psiClass: PsiClass, match: ListenerInterfaceMatch, holder: ProblemsHolder) {
        val targetDomainQName = match.domainEntityClass.qualifiedName ?: return
        val project = psiClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)

        val otherListeners = linkedSetOf<String>()
        for (fqn in listOf(StackSagaConstants.TX_EVENT_LISTENER, StackSagaConstants.REACTIVE_TX_EVENT_LISTENER)) {
            val iface = javaFacade.findClass(fqn, allScope) ?: continue
            ClassInheritorsSearch.search(iface, projectScope, true).forEach { candidate ->
                if (candidate == psiClass || candidate.qualifiedName == psiClass.qualifiedName) return@forEach
                val otherMatch = StackSagaPsiHelper.resolveListenerInterface(candidate) ?: return@forEach
                if (otherMatch.domainEntityClass.qualifiedName == targetDomainQName) {
                    otherListeners.add(candidate.name ?: candidate.qualifiedName ?: "Unknown")
                }
            }
        }

        if (otherListeners.isNotEmpty()) {
            holder.registerProblem(
                psiClass.nameIdentifier ?: psiClass,
                "Multiple transaction event listeners found for '${match.domainEntityClass.name}' (also: ${otherListeners.joinToString(", ")}). Only one listener is allowed per DomainEntity.",
                ProblemHighlightType.GENERIC_ERROR
            )
        }
    }
}
