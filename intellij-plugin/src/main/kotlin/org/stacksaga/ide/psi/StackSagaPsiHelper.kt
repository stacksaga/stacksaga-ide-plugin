package org.stacksaga.ide.psi

import com.intellij.codeInsight.AnnotationUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.model.ExecutionRuntime
import org.stacksaga.ide.model.ExecutorCategory

data class ExecutorInterfaceMatch(
    val category: ExecutorCategory,
    val runtime: ExecutionRuntime,
    val domainEntityClass: PsiClass,
    val hostCommandClass: PsiClass?
)

data class ListenerInterfaceMatch(
    val runtime: ExecutionRuntime,
    val domainEntityClass: PsiClass
)

data class NonRetryableThrowDetails(
    val eventName: String?,
    val compensateThisStep: Boolean
)

object StackSagaPsiHelper {

    private val EXECUTOR_INTERFACE_SPECS = listOf(
        Triple(StackSagaConstants.COMMAND_EXECUTOR, ExecutorCategory.COMMAND, ExecutionRuntime.BLOCKING),
        Triple(StackSagaConstants.REACTIVE_COMMAND_EXECUTOR, ExecutorCategory.COMMAND, ExecutionRuntime.REACTIVE),
        Triple(StackSagaConstants.QUERY_EXECUTOR, ExecutorCategory.QUERY, ExecutionRuntime.BLOCKING),
        Triple(StackSagaConstants.REACTIVE_QUERY_EXECUTOR, ExecutorCategory.QUERY, ExecutionRuntime.REACTIVE),
        Triple(StackSagaConstants.PRE_EXECUTOR, ExecutorCategory.PRE, ExecutionRuntime.BLOCKING),
        Triple(StackSagaConstants.REACTIVE_PRE_EXECUTOR, ExecutorCategory.PRE, ExecutionRuntime.REACTIVE),
        Triple(StackSagaConstants.POST_EXECUTOR, ExecutorCategory.POST, ExecutionRuntime.BLOCKING),
        Triple(StackSagaConstants.REACTIVE_POST_EXECUTOR, ExecutorCategory.POST, ExecutionRuntime.REACTIVE)
    )

    private val LISTENER_INTERFACE_SPECS = listOf(
        StackSagaConstants.TX_EVENT_LISTENER to ExecutionRuntime.BLOCKING,
        StackSagaConstants.REACTIVE_TX_EVENT_LISTENER to ExecutionRuntime.REACTIVE
    )

    fun isConcreteClass(psiClass: PsiClass): Boolean {
        return !psiClass.isInterface &&
            !psiClass.isAnnotationType &&
            !psiClass.isEnum &&
            !psiClass.hasModifierProperty(PsiModifier.ABSTRACT) &&
            psiClass !is PsiAnonymousClass
    }

    fun isConcreteDomainEntity(psiClass: PsiClass): Boolean {
        if (!isConcreteClass(psiClass)) return false
        return InheritanceUtil.isInheritor(psiClass, StackSagaConstants.DOMAIN_ENTITY_BASE)
    }

    fun resolveExecutorInterface(psiClass: PsiClass): ExecutorInterfaceMatch? {
        if (!isConcreteClass(psiClass)) return null
        val project = psiClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)

        for ((fqn, category, runtime) in EXECUTOR_INTERFACE_SPECS) {
            if (!InheritanceUtil.isInheritor(psiClass, fqn)) continue
            val iface = javaFacade.findClass(fqn, allScope) ?: continue
            val substitutor = TypeConversionUtil.getSuperClassSubstitutor(iface, psiClass, PsiSubstitutor.EMPTY)
            val domainEntity = resolveTypeArgClass(iface, substitutor, 0) ?: continue
            val hostCommand = if (category == ExecutorCategory.PRE || category == ExecutorCategory.POST) {
                resolveTypeArgClass(iface, substitutor, 1)
            } else {
                null
            }
            return ExecutorInterfaceMatch(category, runtime, domainEntity, hostCommand)
        }
        return null
    }

    fun resolveListenerInterface(psiClass: PsiClass): ListenerInterfaceMatch? {
        if (!isConcreteClass(psiClass)) return null
        val project = psiClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)

        for ((fqn, runtime) in LISTENER_INTERFACE_SPECS) {
            if (!InheritanceUtil.isInheritor(psiClass, fqn)) continue
            val iface = javaFacade.findClass(fqn, allScope) ?: continue
            val substitutor = TypeConversionUtil.getSuperClassSubstitutor(iface, psiClass, PsiSubstitutor.EMPTY)
            val domainEntity = resolveTypeArgClass(iface, substitutor, 0) ?: continue
            return ListenerInterfaceMatch(runtime, domainEntity)
        }
        return null
    }

    fun resolveTypeArgClass(targetInterface: PsiClass, substitutor: PsiSubstitutor, argIndex: Int): PsiClass? {
        val param = targetInterface.typeParameters.getOrNull(argIndex) ?: return null
        val substituted = substitutor.substitute(param) ?: return null
        return PsiUtil.resolveClassInClassTypeOnly(substituted)
    }

    fun findExecutorCallers(executorClass: PsiClass): List<PsiElement> {
        val project = executorClass.project
        val scope = GlobalSearchScope.projectScope(project)
        val callers = linkedSetOf<PsiElement>()

        ReferencesSearch.search(executorClass, scope).forEach { ref ->
            val element = ref.element
            val classLiteral = PsiTreeUtil.getParentOfType(element, PsiClassObjectAccessExpression::class.java) ?: return@forEach
            val call = PsiTreeUtil.getParentOfType(classLiteral, PsiMethodCallExpression::class.java)
            if (call != null) {
                val methodName = call.methodExpression.referenceName
                if (methodName in TRANSITION_METHOD_NAMES) {
                    callers.add(call)
                    return@forEach
                }
            }
            val annotation = PsiTreeUtil.getParentOfType(classLiteral, PsiAnnotation::class.java)
            if (annotation != null) {
                val fqn = annotation.qualifiedName
                if (fqn == StackSagaConstants.START_PRE_EXECUTOR_ANN || fqn == StackSagaConstants.START_POST_EXECUTOR_ANN) {
                    callers.add(annotation)
                }
            }
        }
        return callers.toList()
    }

    fun findPausableExecutorsForDomain(domainEntityClass: PsiClass): List<PsiClass> {
        val domainQName = domainEntityClass.qualifiedName ?: return emptyList()
        val project = domainEntityClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)
        val pausable = linkedSetOf<PsiClass>()
        val allForDomain = linkedSetOf<PsiClass>()

        for ((fqn, _, _) in EXECUTOR_INTERFACE_SPECS) {
            val iface = javaFacade.findClass(fqn, allScope) ?: continue
            ClassInheritorsSearch.search(iface, projectScope, true).forEach { candidate ->
                if (!isConcreteClass(candidate)) return@forEach
                val substitutor = TypeConversionUtil.getSuperClassSubstitutor(iface, candidate, PsiSubstitutor.EMPTY)
                val resolvedDomain = resolveTypeArgClass(iface, substitutor, 0) ?: return@forEach
                if (resolvedDomain.qualifiedName != domainQName) return@forEach
                allForDomain.add(candidate)
                if (usesPauseUntilResume(candidate)) {
                    pausable.add(candidate)
                }
            }
        }
        return if (pausable.isNotEmpty()) pausable.toList() else allForDomain.toList()
    }

    fun resolveClassLiteralArgument(callExpr: PsiMethodCallExpression): PsiClass? {
        val arg = callExpr.argumentList.expressions.firstOrNull() as? PsiClassObjectAccessExpression ?: return null
        return PsiUtil.resolveClassInClassTypeOnly(arg.operand.type)
    }

    fun resolveSagaTemplateDomainEntity(callExpr: PsiMethodCallExpression): PsiClass? {
        var current: PsiExpression? = callExpr.methodExpression.qualifierExpression
        while (current is PsiMethodCallExpression) {
            current = current.methodExpression.qualifierExpression
        }
        val refExpr = current as? PsiReferenceExpression ?: return null
        val target = refExpr.resolve() as? PsiVariable ?: return null
        val classType = target.type as? PsiClassType ?: return null
        if (classType.resolve()?.qualifiedName != StackSagaConstants.SAGA_TEMPLATE) return null
        return PsiUtil.resolveClassInClassTypeOnly(classType.parameters.firstOrNull())
    }

    fun isStackSagaTransitionCall(callExpr: PsiMethodCallExpression): Boolean {
        val method = callExpr.resolveMethod() ?: return false
        val containingQName = method.containingClass?.qualifiedName ?: return false
        return containingQName.startsWith("org.stacksaga.core.SagaTemplate") ||
            containingQName.startsWith("org.stacksaga.api.step.")
    }

    private fun usesPauseUntilResume(psiClass: PsiClass): Boolean {
        return PsiTreeUtil.findChildrenOfType(psiClass, PsiMethodCallExpression::class.java)
            .any { it.methodExpression.referenceName == "pauseUntilResume" }
    }

    fun findDoRevertAnchor(commandClass: PsiClass): PsiElement {
        return commandClass.findMethodsByName("doRevert", false).firstOrNull() ?: commandClass
    }

    fun findAttachedHooks(commandClass: PsiClass): List<PsiClass> {
        val hooks = linkedSetOf<PsiClass>()
        val doRevert = commandClass.findMethodsByName("doRevert", false).firstOrNull()
        if (doRevert != null) {
            for (annFqn in listOf(StackSagaConstants.START_PRE_EXECUTOR_ANN, StackSagaConstants.START_POST_EXECUTOR_ANN)) {
                val ann = AnnotationUtil.findAnnotation(doRevert, annFqn) ?: continue
                val classAccess = ann.findAttributeValue("value") as? PsiClassObjectAccessExpression ?: continue
                PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type)?.let { hooks.add(it) }
            }
        }
        val project = commandClass.project
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)
        val commandQName = commandClass.qualifiedName ?: return hooks.toList()

        for (hookFqn in listOf(
            StackSagaConstants.PRE_EXECUTOR,
            StackSagaConstants.REACTIVE_PRE_EXECUTOR,
            StackSagaConstants.POST_EXECUTOR,
            StackSagaConstants.REACTIVE_POST_EXECUTOR
        )) {
            val iface = javaFacade.findClass(hookFqn, allScope) ?: continue
            ClassInheritorsSearch.search(iface, projectScope, true).forEach { candidate ->
                if (!isConcreteClass(candidate)) return@forEach
                val substitutor = TypeConversionUtil.getSuperClassSubstitutor(iface, candidate, PsiSubstitutor.EMPTY)
                val host = resolveTypeArgClass(iface, substitutor, 1)
                if (host?.qualifiedName == commandQName) {
                    hooks.add(candidate)
                }
            }
        }
        return hooks.toList()
    }

    fun isStepManagerType(type: PsiType?): Boolean {
        if (type == null) return false
        val resolved = PsiUtil.resolveClassInClassTypeOnly(type) ?: return false
        val qName = resolved.qualifiedName ?: return false
        if (StackSagaConstants.isStepManagerApiClass(qName)) return true
        if (qName == "reactor.core.publisher.Mono") {
            val inner = (type as? PsiClassType)?.parameters?.firstOrNull() ?: return false
            return isStepManagerType(inner)
        }
        return false
    }

    fun extractNonRetryableThrowDetails(statement: PsiThrowStatement): NonRetryableThrowDetails? {
        val expr = statement.exception ?: return null
        val thrownClass = expr.type?.let { PsiUtil.resolveClassInClassTypeOnly(it) }
        var isNonRetryable = thrownClass != null &&
            InheritanceUtil.isInheritor(thrownClass, StackSagaConstants.NON_RETRYABLE_EXCEPTION)

        var eventName: String? = null
        var compensateThisStep = false

        var current: PsiExpression? = expr
        while (current is PsiMethodCallExpression) {
            when (current.methodExpression.referenceName) {
                "withEvent" -> {
                    val arg = current.argumentList.expressions.firstOrNull()
                    eventName = when (arg) {
                        is PsiLiteralExpression -> arg.value as? String ?: arg.text
                        is PsiReferenceExpression -> arg.referenceName ?: arg.text
                        else -> arg?.text
                    }
                }
                "compensateThisStep" -> {
                    if (current.argumentList.expressions.firstOrNull()?.text?.trim() == "true") {
                        compensateThisStep = true
                    }
                }
                "buildWith" -> {
                    val qualifierName = (current.methodExpression.qualifierExpression as? PsiReferenceExpression)?.referenceName
                    if (current.resolveMethod()?.containingClass?.qualifiedName == StackSagaConstants.NON_RETRYABLE_EXCEPTION ||
                        qualifierName == "NonRetryableExecutorException"
                    ) {
                        isNonRetryable = true
                    }
                }
            }
            current = current.methodExpression.qualifierExpression
        }

        if (!isNonRetryable && expr is PsiNewExpression) {
            val ref = expr.classReference
            if (ref?.qualifiedName == StackSagaConstants.NON_RETRYABLE_EXCEPTION ||
                ref?.referenceName == "NonRetryableExecutorException"
            ) {
                isNonRetryable = true
            }
        }

        if (!isNonRetryable) return null
        return NonRetryableThrowDetails(eventName = eventName, compensateThisStep = compensateThisStep)
    }

    val TRANSITION_METHOD_NAMES = setOf(
        "startWith",
        "toNextExecutor",
        "resumeToNextExecutor",
        "toNextPreExecutor",
        "toNextPostExecutor",
        "toNextBeforeExecutor",
        "toNextAfterExecutor"
    )
}
