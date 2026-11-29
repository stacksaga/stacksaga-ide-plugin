package org.stacksaga.ide.psi

import com.intellij.codeInsight.AnnotationUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.model.*
import org.stacksaga.ide.validation.StackSagaDomainValidator

class StackSagaPsiScanner(private val project: Project) {

    private data class RawDomainEntity(
        val psiClass: PsiClass,
        val qualifiedName: String,
        val sagaName: String?,
        val version: String?,
        val hasAnnotation: Boolean
    )

    private data class RawExecutor(
        val psiClass: PsiClass,
        val qualifiedName: String,
        val domainEntityQName: String,
        val hostCommandQName: String?,
        val beanName: String?,
        val executeFor: String?,
        val category: ExecutorCategory,
        val runtime: ExecutionRuntime
    )

    private data class RawListener(
        val psiClass: PsiClass,
        val qualifiedName: String,
        val domainEntityQName: String,
        val runtime: ExecutionRuntime
    )

    fun scan(): List<DomainEntityModel> {
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)
        val pointerManager = SmartPointerManager.getInstance(project)

        val domainEntities = discoverDomainEntities(javaFacade, allScope, projectScope)
        if (domainEntities.isEmpty()) {
            return emptyList()
        }

        val domainByQName = domainEntities.associateBy { it.qualifiedName }
        val executors = discoverExecutors(javaFacade, allScope, projectScope, domainByQName)
        val listeners = discoverListeners(javaFacade, allScope, projectScope, domainByQName)
        val templateUsages = discoverSagaTemplateUsages(javaFacade, allScope, projectScope, domainByQName, pointerManager)

        return domainEntities
            .sortedBy { it.psiClass.name ?: it.qualifiedName }
            .map { entity ->
                val entityExecutors = executors.filter { it.domainEntityQName == entity.qualifiedName }
                val primaryExecutors = entityExecutors.filter {
                    it.category == ExecutorCategory.COMMAND || it.category == ExecutorCategory.QUERY
                }
                val preExecutors = entityExecutors.filter { it.category == ExecutorCategory.PRE }
                val postExecutors = entityExecutors.filter { it.category == ExecutorCategory.POST }

                val executorModels = primaryExecutors
                    .sortedWith(compareBy<RawExecutor> { it.category.ordinal }.thenBy { it.psiClass.name ?: "" })
                    .map { primary ->
                        val attachedPre = collectAttachedSubExecutors(
                            host = primary,
                            annotationFqn = StackSagaConstants.START_PRE_EXECUTOR_ANN,
                            candidates = preExecutors
                        ).map { it.toModel(pointerManager) }

                        val attachedPost = collectAttachedSubExecutors(
                            host = primary,
                            annotationFqn = StackSagaConstants.START_POST_EXECUTOR_ANN,
                            candidates = postExecutors
                        ).map { it.toModel(pointerManager) }

                        primary.toModel(pointerManager, attachedPre, attachedPost)
                    }

                val entityListeners = listeners
                    .filter { it.domainEntityQName == entity.qualifiedName }
                    .sortedBy { it.psiClass.name ?: "" }
                    .map {
                        ListenerModel(
                            className = it.psiClass.name ?: it.qualifiedName,
                            qualifiedName = it.qualifiedName,
                            runtime = it.runtime,
                            pointer = pointerManager.createSmartPsiElementPointer(it.psiClass)
                        )
                    }

                val entityUsages = templateUsages[entity.qualifiedName].orEmpty()
                    .sortedWith(compareBy<SagaTemplateUsageModel> { it.enclosingClassName }.thenBy { it.lineNumber })
                val validationIssues = StackSagaDomainValidator(project).validateDomain(entity.psiClass)

                DomainEntityModel(
                    className = entity.psiClass.name ?: entity.qualifiedName,
                    qualifiedName = entity.qualifiedName,
                    sagaName = entity.sagaName,
                    version = entity.version,
                    hasSagaDomainEntityAnnotation = entity.hasAnnotation,
                    pointer = pointerManager.createSmartPsiElementPointer(entity.psiClass),
                    executors = executorModels,
                    listeners = entityListeners,
                    templateUsages = entityUsages,
                    validationIssues = validationIssues
                )
            }
    }

    private fun discoverDomainEntities(
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope
    ): List<RawDomainEntity> {
        val baseClass = javaFacade.findClass(StackSagaConstants.DOMAIN_ENTITY_BASE, allScope) ?: return emptyList()
        val result = linkedMapOf<String, RawDomainEntity>()

        ClassInheritorsSearch.search(baseClass, projectScope, true).forEach { psiClass ->
            if (!isConcreteClass(psiClass)) return@forEach
            val qName = psiClass.qualifiedName ?: return@forEach
            val annotation = AnnotationUtil.findAnnotation(psiClass, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN)
            val sagaName = annotation?.let { AnnotationUtil.getStringAttributeValue(it, "name") }?.takeIf { it.isNotBlank() }
            val version = annotation?.let { extractDomainEntityVersion(it) }

            result[qName] = RawDomainEntity(
                psiClass = psiClass,
                qualifiedName = qName,
                sagaName = sagaName,
                version = version,
                hasAnnotation = annotation != null
            )
        }
        return result.values.toList()
    }

    private fun extractDomainEntityVersion(sagaDomainEntityAnn: PsiAnnotation): String? {
        val versionValue = sagaDomainEntityAnn.findDeclaredAttributeValue("version") as? PsiAnnotation ?: return null
        val major = evalIntAttribute(versionValue, "major") ?: return null
        val minor = evalIntAttribute(versionValue, "minor") ?: 0
        val patch = evalIntAttribute(versionValue, "patch") ?: 0
        return "$major.$minor.$patch"
    }

    private fun evalIntAttribute(annotation: PsiAnnotation, attributeName: String): Int? {
        val value = annotation.findAttributeValue(attributeName) ?: return null
        val evaluated = JavaPsiFacade.getInstance(project).constantEvaluationHelper.computeConstantExpression(value)
        return (evaluated as? Number)?.toInt()
    }

    private fun discoverExecutors(
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope,
        domainByQName: Map<String, RawDomainEntity>
    ): List<RawExecutor> {
        val specs = listOf(
            Triple(StackSagaConstants.COMMAND_EXECUTOR, ExecutorCategory.COMMAND, ExecutionRuntime.BLOCKING),
            Triple(StackSagaConstants.REACTIVE_COMMAND_EXECUTOR, ExecutorCategory.COMMAND, ExecutionRuntime.REACTIVE),
            Triple(StackSagaConstants.QUERY_EXECUTOR, ExecutorCategory.QUERY, ExecutionRuntime.BLOCKING),
            Triple(StackSagaConstants.REACTIVE_QUERY_EXECUTOR, ExecutorCategory.QUERY, ExecutionRuntime.REACTIVE),
            Triple(StackSagaConstants.PRE_EXECUTOR, ExecutorCategory.PRE, ExecutionRuntime.BLOCKING),
            Triple(StackSagaConstants.REACTIVE_PRE_EXECUTOR, ExecutorCategory.PRE, ExecutionRuntime.REACTIVE),
            Triple(StackSagaConstants.POST_EXECUTOR, ExecutorCategory.POST, ExecutionRuntime.BLOCKING),
            Triple(StackSagaConstants.REACTIVE_POST_EXECUTOR, ExecutorCategory.POST, ExecutionRuntime.REACTIVE)
        )

        val discovered = linkedMapOf<String, RawExecutor>()

        for ((interfaceFqn, category, runtime) in specs) {
            val targetInterface = javaFacade.findClass(interfaceFqn, allScope) ?: continue
            ClassInheritorsSearch.search(targetInterface, projectScope, true).forEach { psiClass ->
                if (!isConcreteClass(psiClass)) return@forEach
                val qName = psiClass.qualifiedName ?: return@forEach
                if (discovered.containsKey(qName)) return@forEach

                val substitutor = TypeConversionUtil.getSuperClassSubstitutor(targetInterface, psiClass, PsiSubstitutor.EMPTY)
                val domainQName = resolveTypeArgQualifiedName(targetInterface, substitutor, 0) ?: return@forEach
                if (!domainByQName.containsKey(domainQName)) return@forEach

                val hostCommandQName = if (category == ExecutorCategory.PRE || category == ExecutorCategory.POST) {
                    resolveTypeArgQualifiedName(targetInterface, substitutor, 1)
                } else {
                    null
                }

                val executorAnn = AnnotationUtil.findAnnotation(psiClass, StackSagaConstants.SAGA_EXECUTOR_ANN)
                val beanName = executorAnn?.let { AnnotationUtil.getStringAttributeValue(it, "value") }?.takeIf { it.isNotBlank() }
                val executeFor = executorAnn?.let { AnnotationUtil.getStringAttributeValue(it, "executeFor") }?.takeIf { it.isNotBlank() }

                discovered[qName] = RawExecutor(
                    psiClass = psiClass,
                    qualifiedName = qName,
                    domainEntityQName = domainQName,
                    hostCommandQName = hostCommandQName,
                    beanName = beanName,
                    executeFor = executeFor,
                    category = category,
                    runtime = runtime
                )
            }
        }
        return discovered.values.toList()
    }

    private fun collectAttachedSubExecutors(
        host: RawExecutor,
        annotationFqn: String,
        candidates: List<RawExecutor>
    ): List<RawExecutor> {
        val attached = linkedMapOf<String, RawExecutor>()
        val starterQName = findRevertStarterClassQName(host.psiClass, annotationFqn)
        if (starterQName != null) {
            candidates.firstOrNull { it.qualifiedName == starterQName }?.let {
                attached[it.qualifiedName] = it
            }
        }
        candidates
            .filter { it.hostCommandQName == host.qualifiedName }
            .sortedBy { it.psiClass.name ?: "" }
            .forEach { attached.putIfAbsent(it.qualifiedName, it) }

        return attached.values.toList()
    }

    private fun findRevertStarterClassQName(commandClass: PsiClass, annotationFqn: String): String? {
        for (method in commandClass.findMethodsByName("doRevert", false)) {
            val ann = AnnotationUtil.findAnnotation(method, annotationFqn) ?: continue
            val classAccess = ann.findAttributeValue("value") as? PsiClassObjectAccessExpression ?: continue
            val targetClass = PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type)
            if (targetClass?.qualifiedName != null) {
                return targetClass.qualifiedName
            }
        }
        return null
    }

    private fun discoverListeners(
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope,
        domainByQName: Map<String, RawDomainEntity>
    ): List<RawListener> {
        val specs = listOf(
            StackSagaConstants.TX_EVENT_LISTENER to ExecutionRuntime.BLOCKING,
            StackSagaConstants.REACTIVE_TX_EVENT_LISTENER to ExecutionRuntime.REACTIVE
        )

        val discovered = linkedMapOf<String, RawListener>()

        for ((interfaceFqn, runtime) in specs) {
            val targetInterface = javaFacade.findClass(interfaceFqn, allScope) ?: continue
            ClassInheritorsSearch.search(targetInterface, projectScope, true).forEach { psiClass ->
                if (!isConcreteClass(psiClass)) return@forEach
                val qName = psiClass.qualifiedName ?: return@forEach
                if (discovered.containsKey(qName)) return@forEach

                val substitutor = TypeConversionUtil.getSuperClassSubstitutor(targetInterface, psiClass, PsiSubstitutor.EMPTY)
                val domainQName = resolveTypeArgQualifiedName(targetInterface, substitutor, 0) ?: return@forEach
                if (!domainByQName.containsKey(domainQName)) return@forEach

                discovered[qName] = RawListener(
                    psiClass = psiClass,
                    qualifiedName = qName,
                    domainEntityQName = domainQName,
                    runtime = runtime
                )
            }
        }
        return discovered.values.toList()
    }

    private fun discoverSagaTemplateUsages(
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope,
        domainByQName: Map<String, RawDomainEntity>,
        pointerManager: SmartPointerManager
    ): Map<String, List<SagaTemplateUsageModel>> {
        val templateClass = javaFacade.findClass(StackSagaConstants.SAGA_TEMPLATE, allScope) ?: return emptyMap()
        val usagesByDomain = linkedMapOf<String, MutableList<SagaTemplateUsageModel>>()
        val seenPositions = hashSetOf<String>()

        ReferencesSearch.search(templateClass, projectScope).forEach { ref ->
            val refElement = ref.element
            val typeElement = PsiTreeUtil.getParentOfType(refElement, PsiTypeElement::class.java) ?: return@forEach
            val classType = typeElement.type as? PsiClassType ?: return@forEach
            val resolvedTypeClass = classType.resolve()
            if (resolvedTypeClass?.qualifiedName != StackSagaConstants.SAGA_TEMPLATE) return@forEach

            val domainArg = classType.parameters.firstOrNull()
            val domainClass = PsiUtil.resolveClassInClassTypeOnly(domainArg)
            val domainQName = domainClass?.qualifiedName ?: return@forEach
            if (!domainByQName.containsKey(domainQName)) return@forEach

            val variable = PsiTreeUtil.getParentOfType(typeElement, PsiVariable::class.java, false)
            if (variable != null && variable.typeElement == typeElement) {
                val searchScope = if (variable is PsiField) {
                    projectScope
                } else {
                    variable.containingFile?.let { GlobalSearchScope.fileScope(it) } ?: projectScope
                }

                var foundCallSite = false
                ReferencesSearch.search(variable, searchScope).forEach { varRef ->
                    val callExpr = PsiTreeUtil.getParentOfType(varRef.element, PsiMethodCallExpression::class.java)
                    if (callExpr != null && PsiTreeUtil.isAncestor(callExpr.methodExpression.qualifierExpression, varRef.element, false)) {
                        val methodName = callExpr.methodExpression.referenceName
                        val usageKind = when (methodName) {
                            "init" -> TemplateUsageKind.INIT_START
                            "resume" -> TemplateUsageKind.RESUME
                            "getCurrentState" -> TemplateUsageKind.GET_STATE
                            else -> null
                        }
                        if (usageKind != null) {
                            foundCallSite = true
                            val startExecutor = if (usageKind == TemplateUsageKind.INIT_START) {
                                extractStartWithExecutorName(callExpr)
                            } else {
                                null
                            }
                            addUsage(
                                target = callExpr,
                                domainQName = domainQName,
                                usageKind = usageKind,
                                startExecutorName = startExecutor,
                                usagesByDomain = usagesByDomain,
                                seenPositions = seenPositions,
                                pointerManager = pointerManager
                            )
                        }
                    }
                }

                if (!foundCallSite) {
                    addUsage(
                        target = variable,
                        domainQName = domainQName,
                        usageKind = TemplateUsageKind.DECLARATION,
                        startExecutorName = null,
                        usagesByDomain = usagesByDomain,
                        seenPositions = seenPositions,
                        pointerManager = pointerManager
                    )
                }
            }
        }

        return usagesByDomain
    }

    private fun extractStartWithExecutorName(initCall: PsiMethodCallExpression): String? {
        var current: PsiElement? = initCall
        while (current != null) {
            val parentRef = current.parent as? PsiReferenceExpression ?: break
            val outerCall = parentRef.parent as? PsiMethodCallExpression ?: break
            if (outerCall.methodExpression.referenceName == "startWith") {
                val arg = outerCall.argumentList.expressions.firstOrNull() as? PsiClassObjectAccessExpression
                return PsiUtil.resolveClassInClassTypeOnly(arg?.operand?.type)?.name
            }
            current = outerCall
        }
        return null
    }

    private fun addUsage(
        target: PsiElement,
        domainQName: String,
        usageKind: TemplateUsageKind,
        startExecutorName: String?,
        usagesByDomain: MutableMap<String, MutableList<SagaTemplateUsageModel>>,
        seenPositions: MutableSet<String>,
        pointerManager: SmartPointerManager
    ) {
        val file = target.containingFile ?: return
        val document = PsiDocumentManager.getInstance(project).getDocument(file)
        val line = document?.let { it.getLineNumber(target.textOffset) + 1 } ?: 1
        val key = "$domainQName|${file.virtualFile?.path ?: file.name}|$line|${usageKind.name}"
        if (!seenPositions.add(key)) return

        val enclosingClass = PsiTreeUtil.getParentOfType(target, PsiClass::class.java)?.name ?: file.name
        val enclosingMethod = PsiTreeUtil.getParentOfType(target, PsiMethod::class.java)?.name

        usagesByDomain.getOrPut(domainQName) { mutableListOf() }.add(
            SagaTemplateUsageModel(
                enclosingClassName = enclosingClass,
                enclosingMethodName = enclosingMethod,
                usageKind = usageKind,
                startExecutorName = startExecutorName,
                lineNumber = line,
                pointer = pointerManager.createSmartPsiElementPointer(target)
            )
        )
    }

    private fun resolveTypeArgQualifiedName(
        targetInterface: PsiClass,
        substitutor: PsiSubstitutor,
        argIndex: Int
    ): String? {
        val param = targetInterface.typeParameters.getOrNull(argIndex) ?: return null
        val substituted = substitutor.substitute(param) ?: return null
        return PsiUtil.resolveClassInClassTypeOnly(substituted)?.qualifiedName
    }

    private fun isConcreteClass(psiClass: PsiClass): Boolean {
        return !psiClass.isInterface &&
            !psiClass.isAnnotationType &&
            !psiClass.isEnum &&
            !psiClass.hasModifierProperty(PsiModifier.ABSTRACT) &&
            psiClass !is PsiAnonymousClass
    }

    private fun RawExecutor.toModel(
        pointerManager: SmartPointerManager,
        preExecutors: List<ExecutorModel> = emptyList(),
        postExecutors: List<ExecutorModel> = emptyList()
    ): ExecutorModel {
        return ExecutorModel(
            className = psiClass.name ?: qualifiedName,
            qualifiedName = qualifiedName,
            beanName = beanName,
            executeFor = executeFor,
            category = category,
            runtime = runtime,
            pointer = pointerManager.createSmartPsiElementPointer(psiClass),
            preExecutors = preExecutors,
            postExecutors = postExecutors
        )
    }
}
