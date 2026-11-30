package org.stacksaga.ide.navigation

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.codeInsight.navigation.impl.PsiTargetPresentationRenderer
import com.intellij.psi.*
import com.intellij.psi.util.PsiTreeUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.icons.StackSagaIcons
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.psi.StackSagaPsiHelper
import org.stacksaga.ide.psi.StackSagaPsiScanner
import org.stacksaga.ide.service.StackSagaProjectService

/**
 * Provides StackSaga gutter icons and bidirectional navigation across Domain Entities,
 * Executors, Pre/Post Compensation Hooks, Listeners, and SagaTemplate call sites.
 */
class StackSagaLineMarkerProvider : RelatedItemLineMarkerProvider() {

    override fun collectNavigationMarkers(
        element: PsiElement,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>
    ) {
        if (element !is PsiIdentifier) return

        when (val parent = element.parent) {
            is PsiClass -> {
                if (parent.nameIdentifier == element) {
                    collectClassMarkers(element, parent, result)
                }
            }
            is PsiReferenceExpression -> {
                val callExpr = parent.parent as? PsiMethodCallExpression ?: return
                if (parent.referenceNameElement == element) {
                    collectMethodCallMarkers(element, callExpr, result)
                }
            }
            is PsiJavaCodeReferenceElement -> {
                val annotation = parent.parent as? PsiAnnotation ?: return
                if (parent.referenceNameElement == element) {
                    collectAnnotationMarkers(element, annotation, result)
                }
            }
        }
    }

    private fun collectClassMarkers(
        anchor: PsiIdentifier,
        psiClass: PsiClass,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>
    ) {
        if (StackSagaPsiHelper.isConcreteDomainEntity(psiClass)) {
            val targets = collectDomainEntityTargets(psiClass)
            if (targets.isNotEmpty()) {
                result.add(
                    NavigationGutterIconBuilder.create(StackSagaIcons.DomainEntity)
                        .setTargets(targets)
                        .setTargetRenderer { StackSagaNavigationTargetRenderer() }
                        .setPopupTitle("StackSaga Components for ${psiClass.name}")
                        .setTooltipText("Navigate to Executors, Listeners & SagaTemplate usages")
                        .createLineMarkerInfo(anchor)
                )
            }
            return
        }

        val executorMatch = StackSagaPsiHelper.resolveExecutorInterface(psiClass)
        if (executorMatch != null) {
            val icon = StackSagaIcons.forExecutorCategory(executorMatch.category)
            val targets = linkedSetOf<PsiElement>()
            targets.add(executorMatch.domainEntityClass)

            if (executorMatch.category == ExecutorCategory.PRE || executorMatch.category == ExecutorCategory.POST) {
                executorMatch.hostCommandClass?.let { host ->
                    targets.add(StackSagaPsiHelper.findDoRevertAnchor(host))
                }
            } else {
                targets.addAll(StackSagaPsiHelper.findAttachedHooks(psiClass))
            }
            targets.addAll(StackSagaPsiHelper.findExecutorCallers(psiClass))

            result.add(
                NavigationGutterIconBuilder.create(icon)
                    .setTargets(targets)
                    .setTargetRenderer { StackSagaNavigationTargetRenderer() }
                    .setPopupTitle("Navigate from ${psiClass.name}")
                    .setTooltipText("Navigate to DomainEntity (${executorMatch.domainEntityClass.name}) & related steps")
                    .createLineMarkerInfo(anchor)
            )
            return
        }

        val listenerMatch = StackSagaPsiHelper.resolveListenerInterface(psiClass)
        if (listenerMatch != null) {
            val targets = linkedSetOf<PsiElement>()
            targets.add(listenerMatch.domainEntityClass)
            targets.addAll(collectPrimaryExecutorsForDomain(listenerMatch.domainEntityClass))

            result.add(
                NavigationGutterIconBuilder.create(StackSagaIcons.Listener)
                    .setTargets(targets)
                    .setTargetRenderer { StackSagaNavigationTargetRenderer() }
                    .setPopupTitle("StackSaga Domain for ${psiClass.name}")
                    .setTooltipText("Navigate to ${listenerMatch.domainEntityClass.name} & Executors")
                    .createLineMarkerInfo(anchor)
            )
        }
    }

    private fun collectMethodCallMarkers(
        anchor: PsiIdentifier,
        callExpr: PsiMethodCallExpression,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>
    ) {
        val methodName = callExpr.methodExpression.referenceName ?: return

        if (methodName in StackSagaPsiHelper.TRANSITION_METHOD_NAMES && StackSagaPsiHelper.isStackSagaTransitionCall(callExpr)) {
            val targetClass = StackSagaPsiHelper.resolveClassLiteralArgument(callExpr) ?: return
            val icon = when (methodName) {
                "startWith" -> StackSagaIcons.SagaTemplate
                "toNextPreExecutor" -> StackSagaIcons.PreExecutor
                "toNextPostExecutor" -> StackSagaIcons.PostExecutor
                else -> StackSagaPsiHelper.resolveExecutorInterface(targetClass)
                    ?.let { StackSagaIcons.forExecutorCategory(it.category) }
                    ?: StackSagaIcons.CommandExecutor
            }
            result.add(
                NavigationGutterIconBuilder.create(icon)
                    .setTarget(targetClass)
                    .setTooltipText("Navigate to ${targetClass.name}")
                    .createLineMarkerInfo(anchor)
            )
            return
        }

        if (methodName == "resume") {
            val domainEntity = StackSagaPsiHelper.resolveSagaTemplateDomainEntity(callExpr) ?: return
            val pausableExecutors = StackSagaPsiHelper.findPausableExecutorsForDomain(domainEntity)
            val targets = linkedSetOf<PsiElement>().apply {
                addAll(pausableExecutors)
                add(domainEntity)
            }
            result.add(
                NavigationGutterIconBuilder.create(StackSagaIcons.SagaTemplate)
                    .setTargets(targets)
                    .setTargetRenderer { StackSagaNavigationTargetRenderer() }
                    .setPopupTitle("Pausable Executors for ${domainEntity.name}")
                    .setTooltipText("Navigate to pausable Executors / ${domainEntity.name}")
                    .createLineMarkerInfo(anchor)
            )
            return
        }

        if (methodName == "init" || methodName == "getCurrentState") {
            val domainEntity = StackSagaPsiHelper.resolveSagaTemplateDomainEntity(callExpr) ?: return
            result.add(
                NavigationGutterIconBuilder.create(StackSagaIcons.SagaTemplate)
                    .setTarget(domainEntity)
                    .setTooltipText("Navigate to DomainEntity ${domainEntity.name}")
                    .createLineMarkerInfo(anchor)
            )
        }
    }

    private fun collectAnnotationMarkers(
        anchor: PsiIdentifier,
        annotation: PsiAnnotation,
        result: MutableCollection<in RelatedItemLineMarkerInfo<*>>
    ) {
        val fqn = annotation.qualifiedName ?: return
        val icon = when (fqn) {
            StackSagaConstants.START_PRE_EXECUTOR_ANN -> StackSagaIcons.PreExecutor
            StackSagaConstants.START_POST_EXECUTOR_ANN -> StackSagaIcons.PostExecutor
            else -> return
        }
        val classAccess = annotation.findAttributeValue("value") as? PsiClassObjectAccessExpression ?: return
        val targetClass = com.intellij.psi.util.PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type) ?: return
        result.add(
            NavigationGutterIconBuilder.create(icon)
                .setTarget(targetClass)
                .setTooltipText("Navigate to ${targetClass.name}")
                .createLineMarkerInfo(anchor)
        )
    }

    private fun collectDomainEntityTargets(domainClass: PsiClass): List<PsiElement> {
        val qName = domainClass.qualifiedName ?: return emptyList()
        val model = StackSagaProjectService.getInstance(domainClass.project).cachedModels
            .firstOrNull { it.qualifiedName == qName }
            ?: StackSagaPsiScanner(domainClass.project).scan().firstOrNull { it.qualifiedName == qName }

        val targets = linkedSetOf<PsiElement>()
        if (model != null) {
            model.executors.forEach { exec ->
                exec.pointer.element?.let { targets.add(it) }
                exec.preExecutors.forEach { pre -> pre.pointer.element?.let { targets.add(it) } }
                exec.postExecutors.forEach { post -> post.pointer.element?.let { targets.add(it) } }
            }
            model.listeners.forEach { l -> l.pointer.element?.let { targets.add(it) } }
            model.templateUsages.forEach { u -> u.pointer.element?.let { targets.add(it) } }
        }
        return targets.toList()
    }

    private fun collectPrimaryExecutorsForDomain(domainClass: PsiClass): List<PsiElement> {
        val qName = domainClass.qualifiedName ?: return emptyList()
        val cached = StackSagaProjectService.getInstance(domainClass.project).cachedModels
            .firstOrNull { it.qualifiedName == qName }
        if (cached != null && cached.executors.isNotEmpty()) {
            return cached.executors.mapNotNull { it.pointer.element }
        }
        return StackSagaPsiHelper.findPausableExecutorsForDomain(domainClass)
    }

    internal class StackSagaNavigationTargetRenderer : PsiTargetPresentationRenderer<PsiElement>() {
        override fun getElementText(element: PsiElement): String {
            if (element is PsiMethodCallExpression || element is PsiAnnotation) {
                val formatted = formatSingleLineSnippet(element.text)
                if (formatted.isNotEmpty()) return formatted
            }
            return formatSingleLineSnippet(super.getElementText(element))
        }

        override fun getContainerText(element: PsiElement): String? {
            if (element is PsiMethodCallExpression || element is PsiAnnotation) {
                val ownerClass = PsiTreeUtil.getParentOfType(element, PsiClass::class.java)
                if (ownerClass != null) {
                    val ownerMethod = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java)
                    val location = if (ownerMethod != null) "${ownerClass.name}.${ownerMethod.name}()" else ownerClass.name
                    if (!location.isNullOrBlank()) return "(in $location)"
                }
            }
            return super.getContainerText(element)?.let { formatSingleLineSnippet(it) }
        }
    }

    internal companion object {
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val DOT_SPACE_REGEX = Regex("\\s+\\.")

        internal fun formatSingleLineSnippet(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val collapsed = raw
                .replace(MULTI_SPACE_REGEX, " ")
                .replace(DOT_SPACE_REGEX, ".")
                .trim()
            return if (collapsed.length > 110) collapsed.take(107) + "..." else collapsed
        }
    }
}
