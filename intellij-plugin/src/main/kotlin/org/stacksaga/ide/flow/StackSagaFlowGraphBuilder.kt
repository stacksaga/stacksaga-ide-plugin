package org.stacksaga.ide.flow

import com.intellij.codeInsight.AnnotationUtil
import com.intellij.openapi.project.Project
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.model.ExecutionRuntime
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.model.ValidationSeverity
import org.stacksaga.ide.psi.StackSagaPsiHelper
import org.stacksaga.ide.validation.StackSagaDomainValidator

class StackSagaFlowGraphBuilder(private val project: Project) {

    private data class TransitionInfo(
        val targetClass: PsiClass?,
        val isComplete: Boolean,
        val isResumeTransition: Boolean,
        val isFailureTransition: Boolean = false,
        val compensateThisStep: Boolean = false,
        val eventName: String?,
        val conditionLabel: String?,
        val conditionParts: List<String> = emptyList(),
        val switchExpression: String?,
        val executionMode: StepExecutionMode,
        val filePath: String?,
        val lineNumber: Int,
        val textOffset: Int
    )

    fun buildForDomainEntity(domainEntityClass: PsiClass): SagaFlowGraph {
        val domainQName = domainEntityClass.qualifiedName ?: domainEntityClass.name.orEmpty()
        val domainAnn = AnnotationUtil.findAnnotation(domainEntityClass, StackSagaConstants.SAGA_DOMAIN_ENTITY_ANN)
        val sagaName = domainAnn?.let { AnnotationUtil.getStringAttributeValue(it, "name") }?.takeIf { it.isNotBlank() }
        val version = domainAnn?.let { extractVersion(it) }

        val issues = StackSagaDomainValidator(project).validateDomain(domainEntityClass)
        if (issues.any { it.severity == ValidationSeverity.ERROR }) {
            return SagaFlowGraph(
                domainEntityName = domainEntityClass.name ?: domainQName,
                domainEntityQName = domainQName,
                sagaName = sagaName,
                version = version,
                nodes = emptyList(),
                edges = emptyList(),
                validationIssues = issues
            )
        }

        val nodes = linkedMapOf<String, FlowNode>()
        val edges = mutableListOf<FlowEdge>()
        val visitedExecutors = hashSetOf<String>()
        var edgeSeq = 0

        val startCalls = findStartWithCallsForDomain(domainEntityClass)
        val queue = ArrayDeque<PsiClass>()

        if (startCalls.isNotEmpty()) {
            startCalls.forEachIndexed { idx, call ->
                val targetExec = StackSagaPsiHelper.resolveClassLiteralArgument(call)
                val enclosingClass = PsiTreeUtil.getParentOfType(call, PsiClass::class.java)
                val enclosingMethod = PsiTreeUtil.getParentOfType(call, PsiMethod::class.java)
                val startId = "start:$idx:${enclosingClass?.qualifiedName ?: "entry"}"
                val (path, line) = locationOf(call)
                val label = if (enclosingMethod != null) {
                    "${enclosingClass?.name ?: "Handler"}.${enclosingMethod.name}()"
                } else {
                    enclosingClass?.name ?: "SagaTemplate.init"
                }

                nodes[startId] = FlowNode(
                    id = startId,
                    label = label,
                    qualifiedName = enclosingClass?.qualifiedName,
                    kind = FlowNodeKind.START_ENTRY,
                    runtime = null,
                    executeFor = "SagaTemplate.startWith",
                    beanName = null,
                    filePath = path,
                    lineNumber = line
                )

                if (targetExec != null) {
                    val targetId = executorNodeId(targetExec)
                    edges += FlowEdge(
                        id = "e${++edgeSeq}",
                        sourceId = startId,
                        targetId = targetId,
                        eventName = "STARTED",
                        conditionLabel = null,
                        executionMode = StepExecutionMode.SYNC_CONTINUOUS,
                        isPauseResumeTransition = false,
                        filePath = path,
                        lineNumber = line
                    )
                    queue.add(targetExec)
                }
            }
        } else {
            // Fallback: include all primary executors for this DomainEntity if no startWith call exists yet
            StackSagaPsiHelper.findPausableExecutorsForDomain(domainEntityClass).forEach { exec ->
                val match = StackSagaPsiHelper.resolveExecutorInterface(exec)
                if (match != null && (match.category == ExecutorCategory.COMMAND || match.category == ExecutorCategory.QUERY)) {
                    queue.add(exec)
                }
            }
        }

        while (queue.isNotEmpty()) {
            val execClass = queue.removeFirst()
            val execId = executorNodeId(execClass)
            if (!visitedExecutors.add(execId)) continue

            val match = StackSagaPsiHelper.resolveExecutorInterface(execClass) ?: continue
            if (match.category != ExecutorCategory.COMMAND && match.category != ExecutorCategory.QUERY) continue

            val ann = AnnotationUtil.findAnnotation(execClass, StackSagaConstants.SAGA_EXECUTOR_ANN)
            val beanName = ann?.let { AnnotationUtil.getStringAttributeValue(it, "value") }?.takeIf { it.isNotBlank() }
            val executeFor = ann?.let { AnnotationUtil.getStringAttributeValue(it, "executeFor") }?.takeIf { it.isNotBlank() }
            val (execPath, execLine) = locationOf(execClass)

            val preHooks = if (match.category == ExecutorCategory.COMMAND) {
                traceSubExecutorChain(execClass, StackSagaConstants.START_PRE_EXECUTOR_ANN, "toNextPreExecutor", ExecutorCategory.PRE)
            } else {
                emptyList()
            }
            val postHooks = if (match.category == ExecutorCategory.COMMAND) {
                traceSubExecutorChain(execClass, StackSagaConstants.START_POST_EXECUTOR_ANN, "toNextPostExecutor", ExecutorCategory.POST)
            } else {
                emptyList()
            }
            val doRevertMethod = if (match.category == ExecutorCategory.COMMAND) {
                execClass.findMethodsByName("doRevert", false).firstOrNull()
            } else {
                null
            }
            val (revPath, revLine) = if (doRevertMethod != null) locationOf(doRevertMethod) else (null to null)

            nodes[execId] = FlowNode(
                id = execId,
                label = execClass.name ?: execId,
                qualifiedName = execClass.qualifiedName,
                kind = if (match.category == ExecutorCategory.COMMAND) FlowNodeKind.COMMAND_EXECUTOR else FlowNodeKind.QUERY_EXECUTOR,
                runtime = match.runtime,
                executeFor = executeFor,
                beanName = beanName,
                filePath = execPath,
                lineNumber = execLine,
                revertFilePath = revPath,
                revertLineNumber = revLine,
                compensateOnSelfFailure = match.category == ExecutorCategory.COMMAND && hasCompensateThisStepEnabled(execClass),
                preHooks = preHooks,
                postHooks = postHooks
            )

            val transitions = extractDoProcessTransitions(execClass, match.category)
            for (tr in transitions) {
                if (tr.isFailureTransition) {
                    edges += FlowEdge(
                        id = "e${++edgeSeq}",
                        sourceId = execId,
                        targetId = "terminal:ROLLBACK",
                        eventName = tr.eventName,
                        conditionLabel = tr.conditionLabel,
                        conditionParts = tr.conditionParts,
                        switchExpression = tr.switchExpression,
                        executionMode = tr.executionMode,
                        isPauseResumeTransition = false,
                        isFailureTransition = true,
                        compensateThisStep = tr.compensateThisStep,
                        filePath = tr.filePath,
                        lineNumber = tr.lineNumber
                    )
                } else if (tr.isComplete) {
                    val completeId = "terminal:COMPLETED"
                    nodes.putIfAbsent(
                        completeId,
                        FlowNode(
                            id = completeId,
                            label = "COMPLETED",
                            qualifiedName = null,
                            kind = FlowNodeKind.TERMINAL_COMPLETED,
                            runtime = null,
                            executeFor = "Saga Terminal State",
                            beanName = null,
                            filePath = tr.filePath,
                            lineNumber = tr.lineNumber
                        )
                    )
                    edges += FlowEdge(
                        id = "e${++edgeSeq}",
                        sourceId = execId,
                        targetId = completeId,
                        eventName = tr.eventName,
                        conditionLabel = tr.conditionLabel,
                        conditionParts = tr.conditionParts,
                        switchExpression = tr.switchExpression,
                        executionMode = tr.executionMode,
                        isPauseResumeTransition = tr.isResumeTransition,
                        filePath = tr.filePath,
                        lineNumber = tr.lineNumber
                    )
                } else if (tr.targetClass != null) {
                    val targetId = executorNodeId(tr.targetClass)
                    edges += FlowEdge(
                        id = "e${++edgeSeq}",
                        sourceId = execId,
                        targetId = targetId,
                        eventName = tr.eventName,
                        conditionLabel = tr.conditionLabel,
                        conditionParts = tr.conditionParts,
                        switchExpression = tr.switchExpression,
                        executionMode = tr.executionMode,
                        isPauseResumeTransition = tr.isResumeTransition,
                        filePath = tr.filePath,
                        lineNumber = tr.lineNumber
                    )
                    if (!visitedExecutors.contains(targetId)) {
                        queue.add(tr.targetClass)
                    }
                }
            }
        }

        return SagaFlowGraph(
            domainEntityName = domainEntityClass.name ?: domainQName,
            domainEntityQName = domainQName,
            sagaName = sagaName,
            version = version,
            nodes = nodes.values.toList(),
            edges = edges,
            validationIssues = issues
        )
    }

    private fun findStartWithCallsForDomain(domainClass: PsiClass): List<PsiMethodCallExpression> {
        val domainQName = domainClass.qualifiedName ?: return emptyList()
        val javaFacade = JavaPsiFacade.getInstance(project)
        val allScope = GlobalSearchScope.allScope(project)
        val projectScope = GlobalSearchScope.projectScope(project)
        val templateClass = javaFacade.findClass(StackSagaConstants.SAGA_TEMPLATE, allScope) ?: return emptyList()

        val calls = linkedSetOf<PsiMethodCallExpression>()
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
                if (initCall.methodExpression.referenceName == "init") {
                    findStartWithInChain(initCall)?.let { calls.add(it) }
                }
            }
        }
        return calls.toList()
    }

    private fun findStartWithInChain(initCall: PsiMethodCallExpression): PsiMethodCallExpression? {
        var current: PsiElement = initCall
        while (true) {
            val parentRef = current.parent as? PsiReferenceExpression ?: return null
            val outerCall = parentRef.parent as? PsiMethodCallExpression ?: return null
            if (outerCall.methodExpression.referenceName == "startWith") {
                return outerCall
            }
            current = outerCall
        }
    }

    private fun extractDoProcessTransitions(execClass: PsiClass, category: ExecutorCategory): List<TransitionInfo> {
        val doProcess = execClass.findMethodsByName("doProcess", false).firstOrNull() ?: return emptyList()
        val body = doProcess.body ?: return emptyList()
        val terminalNames = setOf("toNextExecutor", "resumeToNextExecutor", "complete", "resumeToComplete")

        val calls = PsiTreeUtil.findChildrenOfType(body, PsiMethodCallExpression::class.java)
            .filter { it.methodExpression.referenceName in terminalNames }

        val transitions = mutableListOf<TransitionInfo>()
        for (call in calls) {
            if (!isStepManagerTransition(call)) continue
            val methodName = call.methodExpression.referenceName ?: continue
            val isComplete = methodName == "complete" || methodName == "resumeToComplete"
            val isResume = methodName == "resumeToNextExecutor" || methodName == "resumeToComplete"
            val targetClass = if (isComplete) null else StackSagaPsiHelper.resolveClassLiteralArgument(call)
            val chainDetails = inspectStepManagerChain(call)
            val condition = extractEnclosingCondition(call, doProcess)
            val (path, line) = locationOf(call)

            transitions += TransitionInfo(
                targetClass = targetClass,
                isComplete = isComplete,
                isResumeTransition = isResume,
                eventName = chainDetails.eventName,
                conditionLabel = condition.label,
                conditionParts = condition.parts,
                switchExpression = condition.switchExpression,
                executionMode = chainDetails.mode,
                filePath = path,
                lineNumber = line,
                textOffset = call.textOffset
            )
        }

        val throwStatements = PsiTreeUtil.findChildrenOfType(body, PsiThrowStatement::class.java)
        for (stmt in throwStatements) {
            val details = StackSagaPsiHelper.extractNonRetryableThrowDetails(stmt) ?: continue
            val condition = extractEnclosingCondition(stmt, doProcess)
            val catchSection = PsiTreeUtil.getParentOfType(stmt, PsiCatchSection::class.java, true, PsiMethod::class.java)
            val catchExName = catchSection?.parameter?.type?.presentableText
            val eventLabel = listOfNotNull(
                catchExName?.let { "catch ($it)" },
                details.eventName
            ).joinToString(" • ").takeIf { it.isNotBlank() }
            val (path, line) = locationOf(stmt)

            transitions += TransitionInfo(
                targetClass = null,
                isComplete = false,
                isResumeTransition = false,
                isFailureTransition = true,
                compensateThisStep = category == ExecutorCategory.COMMAND && details.compensateThisStep,
                eventName = eventLabel,
                conditionLabel = condition.label,
                conditionParts = condition.parts,
                switchExpression = condition.switchExpression,
                executionMode = StepExecutionMode.SYNC_CONTINUOUS,
                filePath = path,
                lineNumber = line,
                textOffset = stmt.textOffset
            )
        }

        return transitions.sortedBy { it.textOffset }
    }

    private data class ChainDetails(val eventName: String?, val mode: StepExecutionMode)

    private fun inspectStepManagerChain(terminalCall: PsiMethodCallExpression): ChainDetails {
        var eventName: String? = null
        var isAsync = false
        var isPaused = false

        var current: PsiExpression? = terminalCall
        while (current is PsiMethodCallExpression) {
            val name = current.methodExpression.referenceName
            when (name) {
                "asAsync" -> isAsync = true
                "pauseUntilResume" -> isPaused = true
                "success" -> {
                    val arg = current.argumentList.expressions.firstOrNull()
                    eventName = when (arg) {
                        is PsiLiteralExpression -> arg.value as? String ?: arg.text
                        is PsiReferenceExpression -> arg.referenceName ?: arg.text
                        else -> arg?.text
                    }
                }
            }
            current = current.methodExpression.qualifierExpression
        }

        val mode = when {
            isAsync -> StepExecutionMode.ASYNC_PAUSED
            isPaused -> StepExecutionMode.SYNC_PAUSED
            else -> StepExecutionMode.SYNC_CONTINUOUS
        }
        return ChainDetails(eventName, mode)
    }

    private fun isStepManagerTransition(call: PsiMethodCallExpression): Boolean {
        val resolvedClass = call.resolveMethod()?.containingClass?.qualifiedName
        if (resolvedClass != null) {
            return StackSagaConstants.isStepManagerApiClass(resolvedClass)
        }
        // Fallback if stubbed/incomplete resolution: check chain contains .success(...)
        var q = call.methodExpression.qualifierExpression
        while (q is PsiMethodCallExpression) {
            if (q.methodExpression.referenceName == "success") return true
            q = q.methodExpression.qualifierExpression
        }
        return false
    }

    private data class ConditionContext(
        val label: String?,
        val parts: List<String> = emptyList(),
        val switchExpression: String?
    )

    private fun extractEnclosingCondition(element: PsiElement, boundaryMethod: PsiMethod): ConditionContext {
        val parts = mutableListOf<String>()
        var switchExpr: String? = null
        var child: PsiElement = element
        var parent: PsiElement? = element.parent

        while (parent != null && parent != boundaryMethod) {
            when (parent) {
                is PsiIfStatement -> {
                    if (child == parent.thenBranch) {
                        parent.condition?.text?.let { parts += compactText(it) }
                    } else if (child == parent.elseBranch) {
                        // If elseBranch is an 'else if', the inner PsiIfStatement already contributes its condition.
                        if (parent.elseBranch !is PsiIfStatement) {
                            parts += "else"
                        }
                    }
                }
                is PsiConditionalExpression -> {
                    if (child == parent.thenExpression) {
                        parent.condition.text?.let { parts += compactText(it) }
                    } else if (child == parent.elseExpression) {
                        parts += "else"
                    }
                }
                is PsiSwitchLabeledRuleStatement -> {
                    if (switchExpr == null) {
                        switchExpr = parent.enclosingSwitchBlock?.expression?.text?.let { compactText(it) }
                    }
                    val caseValues = parent.caseLabelElementList?.elements?.joinToString(", ") { it.text }.orEmpty()
                    parts += if (parent.isDefaultCase) "default" else "case $caseValues"
                }
                is PsiCodeBlock -> {
                    // Classic colon switch: statement sits directly inside switchBody (PsiCodeBlock) of PsiSwitchBlock.
                    val ownerSwitch = parent.parent as? PsiSwitchBlock
                    if (ownerSwitch != null && child !is PsiSwitchLabeledRuleStatement) {
                        if (switchExpr == null) {
                            switchExpr = ownerSwitch.expression?.text?.let { compactText(it) }
                        }
                        val label = findPrecedingSwitchLabel(child)
                        if (label != null) {
                            parts += label
                        }
                    }
                }
            }
            child = parent
            parent = parent.parent
        }

        if (parts.isEmpty()) return ConditionContext(null, emptyList(), null)
        val ordered = parts.asReversed()
        return ConditionContext(ordered.joinToString(" && "), ordered, switchExpr)
    }

    private fun findPrecedingSwitchLabel(statementInsideSwitch: PsiElement): String? {
        val labels = mutableListOf<String>()
        var hasDefault = false
        var prev = statementInsideSwitch.prevSibling
        while (prev != null) {
            when (prev) {
                is PsiSwitchLabelStatement -> {
                    if (prev.isDefaultCase) {
                        hasDefault = true
                    } else {
                        val values = prev.caseLabelElementList?.elements?.joinToString(", ") { it.text }.orEmpty()
                        if (values.isNotBlank()) labels += values
                    }
                }
                is PsiWhiteSpace, is PsiComment -> { /* keep scanning consecutive labels */ }
                else -> {
                    if (labels.isNotEmpty() || hasDefault) break
                }
            }
            prev = prev.prevSibling
        }
        return when {
            hasDefault && labels.isEmpty() -> "default"
            labels.isNotEmpty() -> {
                val base = "case ${labels.asReversed().joinToString(", ")}"
                if (hasDefault) "$base, default" else base
            }
            else -> null
        }
    }

    private fun compactText(raw: String): String {
        val normalized = raw.replace(Regex("\\s+"), " ").trim()
        return if (normalized.length > 72) normalized.take(69) + "..." else normalized
    }

    private fun traceSubExecutorChain(
        commandClass: PsiClass,
        startAnnFqn: String,
        nextMethodName: String,
        category: ExecutorCategory
    ): List<HookChainItem> {
        val doRevert = commandClass.findMethodsByName("doRevert", false).firstOrNull() ?: return emptyList()
        val ann = AnnotationUtil.findAnnotation(doRevert, startAnnFqn) ?: return emptyList()
        val attr = ann.findAttributeValue("value") as? PsiClassObjectAccessExpression ?: return emptyList()
        val startHookClass = PsiUtil.resolveClassInClassTypeOnly(attr.operand.type) ?: return emptyList()

        val hookNextMethods = if (category == ExecutorCategory.PRE) {
            setOf(nextMethodName, "toNextPreExecutor", "toNextBeforeExecutor", "resumeToNextExecutor")
        } else {
            setOf(nextMethodName, "toNextPostExecutor", "toNextAfterExecutor", "resumeToNextExecutor")
        }
        val defaultExitMethods = setOf("toNextDefaultExecutor", "resumeToNextDefaultExecutor", "complete", "resumeToComplete")
        val allHookTerminals = hookNextMethods + defaultExitMethods

        val items = linkedMapOf<String, HookChainItem>()
        val queue = ArrayDeque<PsiClass>()
        val queued = hashSetOf<String>()
        val startQName = startHookClass.qualifiedName ?: startHookClass.name ?: return emptyList()
        queued.add(startQName)
        queue.add(startHookClass)

        while (queue.isNotEmpty()) {
            val currentClass = queue.removeFirst()
            val qName = currentClass.qualifiedName ?: currentClass.name ?: continue
            val hookId = "${category.name}:$qName"
            if (items.containsKey(hookId)) continue

            val execAnn = AnnotationUtil.findAnnotation(currentClass, StackSagaConstants.SAGA_EXECUTOR_ANN)
            val executeFor = execAnn?.let { AnnotationUtil.getStringAttributeValue(it, "executeFor") }
            val hookMatch = StackSagaPsiHelper.resolveExecutorInterface(currentClass)
            val (path, line) = locationOf(currentClass)
            val hookRevertMethod = currentClass.findMethodsByName("doRevert", false).firstOrNull()
            val revertLine = hookRevertMethod?.let { locationOf(it).second }

            val transitions = mutableListOf<HookTransition>()
            val hookBody = hookRevertMethod?.body
            if (hookBody != null) {
                val calls = PsiTreeUtil.findChildrenOfType(hookBody, PsiMethodCallExpression::class.java)
                    .filter { it.methodExpression.referenceName in allHookTerminals }
                    .sortedBy { it.textOffset }

                for (call in calls) {
                    if (!isStepManagerTransition(call)) continue
                    val methodName = call.methodExpression.referenceName ?: continue
                    val chainDetails = inspectStepManagerChain(call)
                    val condition = extractEnclosingCondition(call, hookRevertMethod)
                    val (callPath, callLine) = locationOf(call)
                    val isResume = methodName == "resumeToNextExecutor" ||
                        methodName == "resumeToNextDefaultExecutor" ||
                        methodName == "resumeToComplete"

                    if (methodName in defaultExitMethods) {
                        transitions += HookTransition(
                            targetHookId = null,
                            isToDefaultExecutor = true,
                            eventName = chainDetails.eventName,
                            conditionLabel = condition.label,
                            conditionParts = condition.parts,
                            switchExpression = condition.switchExpression,
                            executionMode = chainDetails.mode,
                            isPauseResumeTransition = isResume,
                            filePath = callPath ?: path,
                            lineNumber = callLine
                        )
                    } else if (methodName in hookNextMethods) {
                        val nextClass = StackSagaPsiHelper.resolveClassLiteralArgument(call)
                        if (nextClass != null) {
                            val nextQName = nextClass.qualifiedName ?: nextClass.name
                            if (nextQName != null) {
                                val targetHookId = "${category.name}:$nextQName"
                                transitions += HookTransition(
                                    targetHookId = targetHookId,
                                    isToDefaultExecutor = false,
                                    eventName = chainDetails.eventName,
                                    conditionLabel = condition.label,
                                    conditionParts = condition.parts,
                                    switchExpression = condition.switchExpression,
                                    executionMode = chainDetails.mode,
                                    isPauseResumeTransition = isResume,
                                    filePath = callPath ?: path,
                                    lineNumber = callLine
                                )
                                if (queued.add(nextQName)) {
                                    queue.add(nextClass)
                                }
                            }
                        }
                    }
                }
            }

            items[hookId] = HookChainItem(
                id = hookId,
                className = currentClass.name ?: qName,
                qualifiedName = qName,
                category = category,
                runtime = hookMatch?.runtime,
                executeFor = executeFor,
                filePath = path,
                lineNumber = line,
                revertLineNumber = revertLine,
                transitions = transitions
            )
        }
        return items.values.toList()
    }

    private fun hasCompensateThisStepEnabled(execClass: PsiClass): Boolean {
        val doProcessBody = execClass.findMethodsByName("doProcess", false).firstOrNull()?.body ?: return false
        return PsiTreeUtil.findChildrenOfType(doProcessBody, PsiMethodCallExpression::class.java).any { call ->
            call.methodExpression.referenceName == "compensateThisStep" &&
                call.argumentList.expressions.firstOrNull()?.text?.trim() == "true"
        }
    }

    private fun executorNodeId(psiClass: PsiClass): String =
        "exec:${psiClass.qualifiedName ?: psiClass.name.orEmpty()}"

    private fun locationOf(element: PsiElement): Pair<String?, Int> {
        val file = element.containingFile ?: return null to 1
        val path = file.virtualFile?.path
        val line = PsiDocumentManager.getInstance(project).getDocument(file)
            ?.let { it.getLineNumber(element.textOffset) + 1 } ?: 1
        return path to line
    }

    private fun extractVersion(ann: PsiAnnotation): String? {
        val versionValue = ann.findDeclaredAttributeValue("version") as? PsiAnnotation ?: return null
        val helper = JavaPsiFacade.getInstance(project).constantEvaluationHelper
        val major = (helper.computeConstantExpression(versionValue.findAttributeValue("major")) as? Number)?.toInt() ?: return null
        val minor = (helper.computeConstantExpression(versionValue.findAttributeValue("minor")) as? Number)?.toInt() ?: 0
        val patch = (helper.computeConstantExpression(versionValue.findAttributeValue("patch")) as? Number)?.toInt() ?: 0
        return "$major.$minor.$patch"
    }
}
