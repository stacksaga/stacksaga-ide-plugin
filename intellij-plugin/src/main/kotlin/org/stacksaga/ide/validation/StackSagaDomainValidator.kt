package org.stacksaga.ide.validation

import com.intellij.codeInsight.AnnotationUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.AnnotatedElementsSearch
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.model.SagaValidationIssue
import org.stacksaga.ide.model.ValidationSeverity
import org.stacksaga.ide.psi.ExecutorInterfaceMatch
import org.stacksaga.ide.psi.StackSagaPsiHelper

/**
 * Validates an entire StackSaga DomainEntity graph for compile-time errors,
 * invalid null returns, duplicate executor names, naming/structural rules, and flow safety issues.
 */
class StackSagaDomainValidator(private val project: Project) {

    private companion object {
        private val STEP_TERMINAL_METHODS = setOf(
            "toNextExecutor",
            "resumeToNextExecutor",
            "complete",
            "resumeToComplete"
        )
        private val REVERT_TERMINAL_METHODS = setOf(
            "resumeToNextDefaultExecutor",
            "toNextDefaultExecutor",
            "toNextPreExecutor",
            "toNextPostExecutor",
            "toNextBeforeExecutor",
            "toNextAfterExecutor",
            "resumeToNextExecutor",
            "complete",
            "resumeToComplete"
        )
        private val HOOK_NEXT_METHODS = setOf(
            "toNextPreExecutor",
            "toNextPostExecutor",
            "toNextBeforeExecutor",
            "toNextAfterExecutor",
            "resumeToNextExecutor"
        )
        private val EXECUTOR_REF_METHODS = setOf(
            "startWith",
            "toNextExecutor",
            "resumeToNextExecutor",
            "toNextPreExecutor",
            "toNextPostExecutor",
            "toNextBeforeExecutor",
            "toNextAfterExecutor"
        )
    }

    fun validateDomain(domainClass: PsiClass): List<SagaValidationIssue> {
        val domainQName = domainClass.qualifiedName ?: return emptyList()
        val issues = mutableListOf<SagaValidationIssue>()
        val seenKeys = hashSetOf<String>()
        val pointerManager = SmartPointerManager.getInstance(project)
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)

        fun addIssue(
            severity: ValidationSeverity,
            code: String,
            message: String,
            componentName: String,
            anchor: PsiElement
        ) {
            val (path, line) = locationOf(anchor)
            val key = "$code|$componentName|$path|$line|$message"
            if (!seenKeys.add(key)) return
            issues += SagaValidationIssue(
                severity = severity,
                code = code,
                message = message,
                componentName = componentName,
                filePath = path,
                lineNumber = line,
                pointer = pointerManager.createSmartPsiElementPointer(anchor)
            )
        }

        // 1. DomainEntity class checks
        val domainName = domainClass.name ?: domainQName
        collectSyntaxErrors(domainClass, domainName, ::addIssue)
        validateDomainEntityClass(domainClass, domainName, javaFacade, allScope, projectScope, ::addIssue)

        // 2. Discover project-wide @SagaExecutor names once for fast duplicate checking
        val executorNamesIndex = buildExecutorBeanNameIndex(javaFacade, allScope, projectScope)

        // 3. Collect all Executors (Command, Query, Pre, Post) belonging to this DomainEntity
        val domainExecutors = collectDomainExecutors(domainQName, javaFacade, allScope, projectScope)
        val domainExecByQName = domainExecutors.associate { (cls, match) -> (cls.qualifiedName ?: "") to match }

        for ((execClass, match) in domainExecutors) {
            val execName = execClass.name ?: execClass.qualifiedName ?: "Executor"
            collectSyntaxErrors(execClass, execName, ::addIssue)
            validateExecutorAnnotationAndName(execClass, execName, executorNamesIndex, ::addIssue)

            if (match.category == ExecutorCategory.COMMAND || match.category == ExecutorCategory.QUERY) {
                validatePrimaryExecutor(execClass, execName, domainQName, domainExecByQName, ::addIssue)
            }
            if (match.category == ExecutorCategory.COMMAND) {
                validateCommandRevertAndHooks(execClass, execName, ::addIssue)
            }
            if (match.category == ExecutorCategory.PRE || match.category == ExecutorCategory.POST) {
                validateSubExecutorRevert(execClass, execName, match.category, domainQName, match.hostCommandClass, ::addIssue)
            }
        }

        // 4. Listeners for this DomainEntity
        validateListenersForDomain(domainQName, domainName, javaFacade, allScope, projectScope, ::addIssue)

        // 5. SagaTemplate.init(...).startWith(...) entry points
        validateStartCallsForDomain(domainQName, domainName, javaFacade, allScope, projectScope, domainExecByQName, ::addIssue)

        return issues.sortedWith(compareBy<SagaValidationIssue> { it.severity.ordinal }.thenBy { it.componentName }.thenBy { it.lineNumber })
    }

    private fun validateDomainEntityClass(
        domainClass: PsiClass,
        domainName: String,
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val anchor = domainClass.nameIdentifier ?: domainClass
        val ann = AnnotationUtil.findAnnotation(domainClass, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN)
        if (ann == null) {
            addIssue(
                ValidationSeverity.WARNING,
                "MISSING_DOMAIN_ENTITY_ANN",
                "DomainEntity subclass should be annotated with @SagaDomainEntity",
                domainName,
                anchor
            )
        } else {
            val nameAttr = ann.findAttributeValue("name")
            val sagaName = AnnotationUtil.getStringAttributeValue(ann, "name")?.trim()
            if (sagaName.isNullOrEmpty()) {
                addIssue(
                    ValidationSeverity.ERROR,
                    "BLANK_DOMAIN_NAME",
                    "@SagaDomainEntity(name) must not be blank",
                    domainName,
                    nameAttr ?: ann
                )
            } else {
                val annClass = javaFacade.findClass(StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN, allScope)
                if (annClass != null) {
                    val dupNames = AnnotatedElementsSearch.searchPsiClasses(annClass, projectScope)
                        .findAll()
                        .filter { other ->
                            other != domainClass &&
                                other.qualifiedName != domainClass.qualifiedName &&
                                AnnotationUtil.findAnnotation(other, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN)
                                    ?.let { AnnotationUtil.getStringAttributeValue(it, "name")?.trim() } == sagaName
                        }
                        .mapNotNull { it.name }
                    if (dupNames.isNotEmpty()) {
                        addIssue(
                            ValidationSeverity.ERROR,
                            "DUPLICATE_DOMAIN_NAME",
                            "Duplicate @SagaDomainEntity name '$sagaName' (also declared on: ${dupNames.joinToString(", ")})",
                            domainName,
                            nameAttr ?: ann
                        )
                    }
                }
            }
        }

        if (domainClass.constructors.isNotEmpty() &&
            domainClass.constructors.none { it.parameterList.parametersCount == 0 } &&
            AnnotationUtil.findAnnotation(domainClass, "lombok.NoArgsConstructor") == null
        ) {
            addIssue(
                ValidationSeverity.WARNING,
                "MISSING_NO_ARG_CTOR",
                "DomainEntity should declare a no-arg constructor for serialization",
                domainName,
                anchor
            )
        }

        checkNestedUnknownPropertyArchive(domainClass, domainName, addIssue)
    }

    private fun checkNestedUnknownPropertyArchive(
        parentClass: PsiClass,
        domainName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        for (nested in parentClass.innerClasses) {
            checkNestedUnknownPropertyArchive(nested, domainName, addIssue)
            if (nested.isEnum || nested.isInterface || nested.isRecord || nested.isAnnotationType) continue
            if (!nested.hasModifierProperty(PsiModifier.STATIC)) continue
            if (InheritanceUtil.isInheritor(nested, StackSagaConstants.UNKNOWN_PROPERTY_ARCHIVE)) continue
            addIssue(
                ValidationSeverity.ERROR,
                "SS_0038",
                "Nested class '${nested.name}' inside DomainEntity must extend UnknownPropertyArchive (SS_0038)",
                domainName,
                nested.nameIdentifier ?: nested
            )
        }
    }

    private fun validateExecutorAnnotationAndName(
        execClass: PsiClass,
        execName: String,
        executorNamesIndex: Map<String, List<PsiClass>>,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val anchor = execClass.nameIdentifier ?: execClass
        val ann = AnnotationUtil.findAnnotation(execClass, StackSagaConstants.SAGA_EXECUTOR_ANN)
        if (ann == null) {
            addIssue(
                ValidationSeverity.ERROR,
                "MISSING_EXECUTOR_ANN",
                "Executor '$execName' must be annotated with @SagaExecutor",
                execName,
                anchor
            )
            return
        }

        val valueAttr = ann.findAttributeValue("value")
        val beanName = AnnotationUtil.getStringAttributeValue(ann, "value")?.trim()
        if (beanName.isNullOrEmpty() || !StackSagaConstants.isValidExecutorName(beanName)) {
            addIssue(
                ValidationSeverity.ERROR,
                "INVALID_EXECUTOR_NAME",
                "Executor bean name '${beanName.orEmpty()}' on '$execName' is invalid; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$",
                execName,
                valueAttr ?: ann
            )
            return
        }

        val others = executorNamesIndex[beanName]
            .orEmpty()
            .filter { it != execClass && it.qualifiedName != execClass.qualifiedName }
            .mapNotNull { it.name }
        if (others.isNotEmpty()) {
            addIssue(
                ValidationSeverity.ERROR,
                "DUPLICATE_EXECUTOR_NAME",
                "Duplicate @SagaExecutor name '$beanName' on '$execName' (also used on: ${others.joinToString(", ")})",
                execName,
                valueAttr ?: ann
            )
        }
    }

    private fun validatePrimaryExecutor(
        execClass: PsiClass,
        execName: String,
        domainQName: String,
        domainExecByQName: Map<String, ExecutorInterfaceMatch>,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val doProcess = execClass.findMethodsByName("doProcess", false).firstOrNull()
        val body = doProcess?.body
        if (doProcess == null || body == null) {
            addIssue(
                ValidationSeverity.ERROR,
                "MISSING_DO_PROCESS",
                "Executor '$execName' must implement doProcess(...) with a valid ProcessStepManager transition",
                execName,
                execClass.nameIdentifier ?: execClass
            )
            return
        }

        collectUnresolvedCodeInMethod(doProcess, execName, addIssue)

        // 1. Check return null statements in doProcess (including inside if/else/switch/reactive lambdas)
        val hasNullReturn = collectNullReturns(
            method = doProcess,
            errorCode = "NULL_RETURN_IN_DOPROCESS",
            message = "doProcess() in '$execName' must not return null; every branch must return a ProcessStepManager transition",
            componentName = execName,
            addIssue = addIssue
        )

        // 2. Check .success("EVENT") names and transition target classes
        var transitionCount = 0
        for (call in PsiTreeUtil.findChildrenOfType(body, PsiMethodCallExpression::class.java)) {
            checkStepSuccessEventName(call, execName, addIssue)
            val methodName = call.methodExpression.referenceName ?: continue
            if (methodName in STEP_TERMINAL_METHODS && isStepApiCall(call)) {
                transitionCount++
                if (methodName == "toNextExecutor" || methodName == "resumeToNextExecutor") {
                    val classAccess = call.argumentList.expressions.firstOrNull() as? PsiClassObjectAccessExpression
                    if (classAccess != null) {
                        val targetClass = PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type)
                        if (targetClass == null) {
                            addIssue(
                                ValidationSeverity.ERROR,
                                "UNRESOLVED_EXECUTOR",
                                "Cannot resolve target executor '${classAccess.operand.text}' in '$execName'",
                                execName,
                                classAccess
                            )
                        } else {
                            val targetMatch = StackSagaPsiHelper.resolveExecutorInterface(targetClass)
                            val validDomain = targetMatch != null &&
                                targetMatch.domainEntityClass.qualifiedName == domainQName &&
                                (targetMatch.category == ExecutorCategory.COMMAND || targetMatch.category == ExecutorCategory.QUERY)
                            if (!validDomain) {
                                addIssue(
                                    ValidationSeverity.ERROR,
                                    "INVALID_TRANSITION_TARGET",
                                    "'${targetClass.name}' is not a Command/QueryExecutor for this DomainEntity",
                                    execName,
                                    classAccess
                                )
                            }
                        }
                    }
                }
            }
            // Check entity mutation inside invoker(...) / reactiveInvoker(...)
            if (methodName == "invoker" || methodName == "reactiveInvoker") {
                val qName = call.resolveMethod()?.containingClass?.qualifiedName
                if (qName?.startsWith("org.stacksaga.api.step.") == true) {
                    for (nestedCall in PsiTreeUtil.findChildrenOfType(call, PsiMethodCallExpression::class.java)) {
                        checkEntitySetterCall(nestedCall, "$methodName(...) closure in '$execName'", execName, addIssue)
                    }
                }
            }
        }

        val hasNonRetryableThrow = PsiTreeUtil.findChildrenOfType(body, PsiThrowStatement::class.java)
            .any { StackSagaPsiHelper.extractNonRetryableThrowDetails(it) != null }

        if (transitionCount == 0 && !hasNullReturn && !hasNonRetryableThrow) {
            addIssue(
                ValidationSeverity.ERROR,
                "NO_TRANSITION_IN_DOPROCESS",
                "doProcess() in '$execName' has no ProcessStepManager transition (.toNextExecutor(...) or .complete())",
                execName,
                doProcess.nameIdentifier ?: doProcess
            )
        }
    }

    private fun validateCommandRevertAndHooks(
        execClass: PsiClass,
        execName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val hostQName = execClass.qualifiedName ?: return
        for (doRevert in execClass.findMethodsByName("doRevert", false)) {
            checkHookStartAnnotation(doRevert, StackSagaConstants.START_PRE_EXECUTOR_ANN, ExecutorCategory.PRE, execClass, execName, hostQName, addIssue)
            checkHookStartAnnotation(doRevert, StackSagaConstants.START_POST_EXECUTOR_ANN, ExecutorCategory.POST, execClass, execName, hostQName, addIssue)
            validateRevertMethodBody(doRevert, execName, expectedStepName = "RevertStepManager", hookCheck = null, addIssue = addIssue)
        }
    }

    private fun validateSubExecutorRevert(
        hookClass: PsiClass,
        hookName: String,
        category: ExecutorCategory,
        domainQName: String,
        hostCommandClass: PsiClass?,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val stepName = if (category == ExecutorCategory.PRE) "PreStepManager" else "PostStepManager"
        for (doRevert in hookClass.findMethodsByName("doRevert", false)) {
            validateRevertMethodBody(
                doRevert = doRevert,
                componentName = hookName,
                expectedStepName = stepName,
                hookCheck = Triple(category, domainQName, hostCommandClass),
                addIssue = addIssue
            )
        }
    }

    private fun validateRevertMethodBody(
        doRevert: PsiMethod,
        componentName: String,
        expectedStepName: String,
        hookCheck: Triple<ExecutorCategory, String, PsiClass?>?,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        collectUnresolvedCodeInMethod(doRevert, componentName, addIssue)

        val hasNullReturn = collectNullReturns(
            method = doRevert,
            errorCode = "NULL_RETURN_IN_DOREVERT",
            message = "doRevert() in '$componentName' must not return null; every branch must return a $expectedStepName transition",
            componentName = componentName,
            addIssue = addIssue
        )

        val body = doRevert.body ?: return
        var transitionCount = 0
        for (call in PsiTreeUtil.findChildrenOfType(body, PsiMethodCallExpression::class.java)) {
            checkEntitySetterCall(call, "doRevert() in '$componentName'", componentName, addIssue)
            checkStepSuccessEventName(call, componentName, addIssue)

            val methodName = call.methodExpression.referenceName ?: continue
            if (methodName == "buildWith" &&
                call.resolveMethod()?.containingClass?.qualifiedName == StackSagaConstants.NON_RETRYABLE_EXCEPTION
            ) {
                addIssue(
                    ValidationSeverity.ERROR,
                    "NON_RETRYABLE_IN_REVERT",
                    "NonRetryableExecutorException is forbidden inside doRevert() of '$componentName'",
                    componentName,
                    call
                )
            }

            if (methodName in REVERT_TERMINAL_METHODS && isStepApiCall(call)) {
                transitionCount++
            }

            if (hookCheck != null && methodName in HOOK_NEXT_METHODS) {
                val (expectedCategory, domainQName, hostCommandClass) = hookCheck
                val classAccess = call.argumentList.expressions.firstOrNull() as? PsiClassObjectAccessExpression
                if (classAccess != null) {
                    val targetClass = PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type)
                    if (targetClass == null) {
                        addIssue(
                            ValidationSeverity.ERROR,
                            "UNRESOLVED_EXECUTOR",
                            "Cannot resolve next hook '${classAccess.operand.text}' in '$componentName'",
                            componentName,
                            classAccess
                        )
                    } else {
                        val targetMatch = StackSagaPsiHelper.resolveExecutorInterface(targetClass)
                        val expectedLabel = if (expectedCategory == ExecutorCategory.PRE) "PreExecutor" else "PostExecutor"
                        val sameHost = hostCommandClass == null ||
                            targetMatch?.hostCommandClass?.qualifiedName == hostCommandClass.qualifiedName
                        if (targetMatch == null ||
                            targetMatch.category != expectedCategory ||
                            targetMatch.domainEntityClass.qualifiedName != domainQName ||
                            !sameHost
                        ) {
                            addIssue(
                                ValidationSeverity.ERROR,
                                "INVALID_TRANSITION_TARGET",
                                "'${targetClass.name}' is not a valid $expectedLabel for ${hostCommandClass?.name ?: "this DomainEntity"}",
                                componentName,
                                classAccess
                            )
                        }
                    }
                }
            }
        }

        for (throwStmt in PsiTreeUtil.findChildrenOfType(body, PsiThrowStatement::class.java)) {
            val thrownClass = throwStmt.exception?.type?.let { PsiUtil.resolveClassInClassTypeOnly(it) } ?: continue
            if (InheritanceUtil.isInheritor(thrownClass, StackSagaConstants.NON_RETRYABLE_EXCEPTION)) {
                addIssue(
                    ValidationSeverity.ERROR,
                    "NON_RETRYABLE_IN_REVERT",
                    "NonRetryableExecutorException is forbidden inside doRevert() of '$componentName'",
                    componentName,
                    throwStmt.exception ?: throwStmt
                )
            }
        }

        if (transitionCount == 0 && !hasNullReturn && StackSagaPsiHelper.isStepManagerType(doRevert.returnType)) {
            addIssue(
                ValidationSeverity.ERROR,
                "NO_TRANSITION_IN_DOREVERT",
                "doRevert() in '$componentName' has no $expectedStepName transition (e.g. .resumeToNextDefaultExecutor())",
                componentName,
                doRevert.nameIdentifier ?: doRevert
            )
        }
    }

    private fun checkHookStartAnnotation(
        method: PsiMethod,
        annFqn: String,
        expectedCategory: ExecutorCategory,
        hostCommandClass: PsiClass,
        hostName: String,
        hostQName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val ann = AnnotationUtil.findAnnotation(method, annFqn) ?: return
        val attrVal = ann.findAttributeValue("value") as? PsiClassObjectAccessExpression ?: return
        val targetClass = PsiUtil.resolveClassInClassTypeOnly(attrVal.operand.type)
        if (targetClass == null) {
            addIssue(
                ValidationSeverity.ERROR,
                "UNRESOLVED_EXECUTOR",
                "Cannot resolve hook class '${attrVal.operand.text}' on '$hostName'",
                hostName,
                attrVal
            )
            return
        }
        val targetMatch = StackSagaPsiHelper.resolveExecutorInterface(targetClass)
        if (targetMatch == null ||
            targetMatch.category != expectedCategory ||
            targetMatch.hostCommandClass?.qualifiedName != hostQName
        ) {
            val label = if (expectedCategory == ExecutorCategory.PRE) "PreExecutor" else "PostExecutor"
            val code = if (expectedCategory == ExecutorCategory.PRE) "SS_0017" else "SS_0018"
            addIssue(
                ValidationSeverity.ERROR,
                code,
                "${targetClass.name} must implement $label<${hostCommandClass.name}'s DomainEntity, ${hostCommandClass.name}> ($code)",
                hostName,
                attrVal
            )
        }
    }

    private fun validateListenersForDomain(
        domainQName: String,
        domainName: String,
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val listeners = linkedSetOf<PsiClass>()
        for (fqn in listOf(StackSagaConstants.TX_EVENT_LISTENER, StackSagaConstants.REACTIVE_TX_EVENT_LISTENER)) {
            val iface = javaFacade.findClass(fqn, allScope) ?: continue
            ClassInheritorsSearch.search(iface, projectScope, true).forEach { candidate ->
                val match = StackSagaPsiHelper.resolveListenerInterface(candidate) ?: return@forEach
                if (match.domainEntityClass.qualifiedName == domainQName) {
                    listeners.add(candidate)
                }
            }
        }

        if (listeners.size > 1) {
            val names = listeners.mapNotNull { it.name }.joinToString(", ")
            listeners.forEach { listener ->
                val lName = listener.name ?: domainName
                addIssue(
                    ValidationSeverity.ERROR,
                    "MULTIPLE_LISTENERS",
                    "Multiple transaction event listeners found for '$domainName' ($names). Only one listener is allowed.",
                    lName,
                    listener.nameIdentifier ?: listener
                )
            }
        }

        for (listener in listeners) {
            val lName = listener.name ?: "Listener"
            collectSyntaxErrors(listener, lName, addIssue)
            for (method in listener.findMethodsByName("onStateChanged", false)) {
                collectUnresolvedCodeInMethod(method, lName, addIssue)
                val body = method.body ?: continue
                for (call in PsiTreeUtil.findChildrenOfType(body, PsiMethodCallExpression::class.java)) {
                    checkEntitySetterCall(call, "onStateChanged() in '$lName'", lName, addIssue)
                }
            }
        }
    }

    private fun validateStartCallsForDomain(
        domainQName: String,
        domainName: String,
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope,
        domainExecByQName: Map<String, ExecutorInterfaceMatch>,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val templateClass = javaFacade.findClass(StackSagaConstants.SAGA_TEMPLATE, allScope) ?: return
        val visitedEntries = hashSetOf<PsiMethodCallExpression>()

        ReferencesSearch.search(templateClass, projectScope).forEach { ref ->
            val typeElement = PsiTreeUtil.getParentOfType(ref.element, PsiTypeElement::class.java) ?: return@forEach
            val classType = typeElement.type as? PsiClassType ?: return@forEach
            if (classType.resolve()?.qualifiedName != StackSagaConstants.SAGA_TEMPLATE) return@forEach
            val resolvedDomain = PsiUtil.resolveClassInClassTypeOnly(classType.parameters.firstOrNull())
            if (resolvedDomain?.qualifiedName != domainQName) return@forEach

            val variable = PsiTreeUtil.getParentOfType(typeElement, PsiVariable::class.java, false) ?: return@forEach
            if (variable.typeElement != typeElement) return@forEach
            val searchScope = if (variable is PsiField) {
                projectScope
            } else {
                variable.containingFile?.let { GlobalSearchScope.fileScope(it) } ?: projectScope
            }

            ReferencesSearch.search(variable, searchScope).forEach { varRef ->
                val initCall = PsiTreeUtil.getParentOfType(varRef.element, PsiMethodCallExpression::class.java) ?: return@forEach
                if (initCall.methodExpression.referenceName != "init") return@forEach

                val enclosingMethod = PsiTreeUtil.getParentOfType(initCall, PsiMethod::class.java)
                val enclosingClass = PsiTreeUtil.getParentOfType(initCall, PsiClass::class.java)
                val compName = enclosingClass?.name ?: domainName
                if (enclosingMethod != null) {
                    collectSyntaxErrors(enclosingMethod, compName, addIssue)
                }

                var current: PsiElement = initCall
                while (true) {
                    val parentRef = current.parent as? PsiReferenceExpression ?: break
                    val outerCall = parentRef.parent as? PsiMethodCallExpression ?: break
                    if (outerCall.methodExpression.referenceName == "startWith" && visitedEntries.add(outerCall)) {
                        val classAccess = outerCall.argumentList.expressions.firstOrNull() as? PsiClassObjectAccessExpression
                        if (classAccess != null) {
                            val targetExec = PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type)
                            if (targetExec == null) {
                                addIssue(
                                    ValidationSeverity.ERROR,
                                    "UNRESOLVED_EXECUTOR",
                                    "Cannot resolve startWith(...) executor '${classAccess.operand.text}'",
                                    compName,
                                    classAccess
                                )
                            } else {
                                val match = domainExecByQName[targetExec.qualifiedName]
                                    ?: StackSagaPsiHelper.resolveExecutorInterface(targetExec)
                                val validStart = match != null &&
                                    match.domainEntityClass.qualifiedName == domainQName &&
                                    (match.category == ExecutorCategory.COMMAND || match.category == ExecutorCategory.QUERY)
                                if (!validStart) {
                                    addIssue(
                                        ValidationSeverity.ERROR,
                                        "INVALID_START_EXECUTOR",
                                        "startWith(${targetExec.name}) must target a CommandExecutor or QueryExecutor for '$domainName'",
                                        compName,
                                        classAccess
                                    )
                                }
                            }
                        }
                        break
                    }
                    current = outerCall
                }
            }
        }
    }

    private fun collectDomainExecutors(
        domainQName: String,
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope
    ): List<Pair<PsiClass, ExecutorInterfaceMatch>> {
        val result = linkedMapOf<String, Pair<PsiClass, ExecutorInterfaceMatch>>()
        val interfaces = listOf(
            StackSagaConstants.COMMAND_EXECUTOR,
            StackSagaConstants.REACTIVE_COMMAND_EXECUTOR,
            StackSagaConstants.QUERY_EXECUTOR,
            StackSagaConstants.REACTIVE_QUERY_EXECUTOR,
            StackSagaConstants.PRE_EXECUTOR,
            StackSagaConstants.REACTIVE_PRE_EXECUTOR,
            StackSagaConstants.POST_EXECUTOR,
            StackSagaConstants.REACTIVE_POST_EXECUTOR
        )
        for (fqn in interfaces) {
            val iface = javaFacade.findClass(fqn, allScope) ?: continue
            ClassInheritorsSearch.search(iface, projectScope, true).forEach { candidate ->
                val match = StackSagaPsiHelper.resolveExecutorInterface(candidate) ?: return@forEach
                if (match.domainEntityClass.qualifiedName != domainQName) return@forEach
                val key = candidate.qualifiedName ?: return@forEach
                result.putIfAbsent(key, candidate to match)
            }
        }
        return result.values.toList()
    }

    private fun buildExecutorBeanNameIndex(
        javaFacade: JavaPsiFacade,
        allScope: GlobalSearchScope,
        projectScope: GlobalSearchScope
    ): Map<String, List<PsiClass>> {
        val annClass = javaFacade.findClass(StackSagaConstants.SAGA_EXECUTOR_ANN, allScope) ?: return emptyMap()
        val grouped = linkedMapOf<String, MutableList<PsiClass>>()
        AnnotatedElementsSearch.searchPsiClasses(annClass, projectScope).forEach { cls ->
            if (!StackSagaPsiHelper.isConcreteClass(cls)) return@forEach
            val ann = AnnotationUtil.findAnnotation(cls, StackSagaConstants.SAGA_EXECUTOR_ANN) ?: return@forEach
            val beanName = AnnotationUtil.getStringAttributeValue(ann, "value")?.trim()
            if (!beanName.isNullOrEmpty()) {
                grouped.getOrPut(beanName) { mutableListOf() }.add(cls)
            }
        }
        return grouped
    }

    private fun collectSyntaxErrors(
        scope: PsiElement,
        componentName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val errors = PsiTreeUtil.findChildrenOfType(scope, PsiErrorElement::class.java)
        for (err in errors) {
            addIssue(
                ValidationSeverity.ERROR,
                "COMPILE_ERROR",
                "Syntax error in '$componentName': ${err.errorDescription}",
                componentName,
                err
            )
        }
    }

    private fun collectUnresolvedCodeInMethod(
        method: PsiMethod,
        componentName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val body = method.body ?: return
        for (call in PsiTreeUtil.findChildrenOfType(body, PsiMethodCallExpression::class.java)) {
            if (call.resolveMethod() == null) {
                val methodName = call.methodExpression.referenceName ?: call.text
                if (methodName !in EXECUTOR_REF_METHODS) {
                    addIssue(
                        ValidationSeverity.ERROR,
                        "COMPILE_ERROR",
                        "Unresolved method call '${call.methodExpression.text}(...)' in '$componentName'",
                        componentName,
                        call.methodExpression
                    )
                }
            }
        }
        for (classAccess in PsiTreeUtil.findChildrenOfType(body, PsiClassObjectAccessExpression::class.java)) {
            if (PsiUtil.resolveClassInClassTypeOnly(classAccess.operand.type) == null) {
                addIssue(
                    ValidationSeverity.ERROR,
                    "COMPILE_ERROR",
                    "Unresolved class '${classAccess.operand.text}' in '$componentName'",
                    componentName,
                    classAccess
                )
            }
        }
    }

    private fun checkEntitySetterCall(
        call: PsiMethodCallExpression,
        contextLabel: String,
        componentName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        val name = call.methodExpression.referenceName ?: return
        if (!name.startsWith("set") || call.argumentList.expressionCount == 0) return
        val qualifierType = call.methodExpression.qualifierExpression?.type ?: return
        val qualifierClass = PsiUtil.resolveClassInClassTypeOnly(qualifierType) ?: return
        if (InheritanceUtil.isInheritor(qualifierClass, StackSagaConstants.DOMAIN_ENTITY_BASE)) {
            addIssue(
                ValidationSeverity.ERROR,
                "ENTITY_MUTATION",
                "DomainEntity state is read-only inside $contextLabel",
                componentName,
                call
            )
        }
    }

    private fun collectNullReturns(
        method: PsiMethod,
        errorCode: String,
        message: String,
        componentName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ): Boolean {
        val body = method.body ?: return false
        var found = false
        val isVoidMethod = method.returnType == PsiTypes.voidType()
        val reported = hashSetOf<PsiElement>()

        if (!isVoidMethod) {
            for (ret in directReturnStatements(method)) {
                if (isNullReturn(ret)) {
                    found = true
                    reported.add(ret)
                    addIssue(ValidationSeverity.ERROR, errorCode, message, componentName, ret)
                }
            }
        }

        // Also catch explicit `return null;` or `x -> null` inside reactive/Mono lambdas within the method
        for (ret in PsiTreeUtil.findChildrenOfType(body, PsiReturnStatement::class.java)) {
            if (ret in reported) continue
            val valExpr = ret.returnValue as? PsiLiteralExpression ?: continue
            if (valExpr.value == null &&
                PsiTreeUtil.getParentOfType(ret, PsiLambdaExpression::class.java) != null &&
                PsiTreeUtil.getParentOfType(ret, PsiAnonymousClass::class.java) == null
            ) {
                found = true
                addIssue(ValidationSeverity.ERROR, errorCode, message, componentName, ret)
            }
        }
        for (lambda in PsiTreeUtil.findChildrenOfType(body, PsiLambdaExpression::class.java)) {
            val lit = lambda.body as? PsiLiteralExpression ?: continue
            if (lit.value == null && PsiTreeUtil.getParentOfType(lambda, PsiAnonymousClass::class.java) == null) {
                found = true
                addIssue(ValidationSeverity.ERROR, errorCode, message, componentName, lit)
            }
        }
        return found
    }

    private fun checkStepSuccessEventName(
        call: PsiMethodCallExpression,
        componentName: String,
        addIssue: (ValidationSeverity, String, String, String, PsiElement) -> Unit
    ) {
        if (call.methodExpression.referenceName != "success" || !isStepApiCall(call)) return
        val firstArg = call.argumentList.expressions.firstOrNull() as? PsiLiteralExpression ?: return
        val evName = firstArg.value as? String ?: return
        if (evName.isBlank() || !StackSagaConstants.isValidEventName(evName)) {
            addIssue(
                ValidationSeverity.ERROR,
                "INVALID_EVENT_NAME",
                "Invalid event name '$evName' in '$componentName'; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$",
                componentName,
                firstArg
            )
        }
    }

    private fun directReturnStatements(method: PsiMethod): List<PsiReturnStatement> {
        val body = method.body ?: return emptyList()
        return PsiTreeUtil.findChildrenOfType(body, PsiReturnStatement::class.java)
            .filter { ret ->
                PsiTreeUtil.getParentOfType(ret, PsiLambdaExpression::class.java, PsiClass::class.java, PsiMethod::class.java) == method
            }
    }

    private fun isNullReturn(ret: PsiReturnStatement): Boolean {
        val value = ret.returnValue ?: return true
        return value is PsiLiteralExpression && value.value == null
    }

    private fun isStepApiCall(call: PsiMethodCallExpression): Boolean {
        val qName = call.resolveMethod()?.containingClass?.qualifiedName
        if (qName != null) return StackSagaConstants.isStepManagerApiClass(qName)
        var q = call.methodExpression.qualifierExpression
        while (q is PsiMethodCallExpression) {
            if (q.methodExpression.referenceName == "success") return true
            q = q.methodExpression.qualifierExpression
        }
        return false
    }

    private fun locationOf(element: PsiElement): Pair<String?, Int> {
        val file = element.containingFile ?: return null to 1
        val path = file.virtualFile?.path
        val line = PsiDocumentManager.getInstance(project).getDocument(file)
            ?.let { it.getLineNumber(element.textOffset) + 1 } ?: 1
        return path to line
    }
}
