package org.stacksaga.ide.flow

import org.stacksaga.ide.model.SagaValidationIssue

object StackSagaFlowJson {

    fun toJson(graph: SagaFlowGraph): String = buildString {
        append('{')
        field("domainEntityName", graph.domainEntityName); append(',')
        field("domainEntityQName", graph.domainEntityQName); append(',')
        field("sagaName", graph.sagaName); append(',')
        field("version", graph.version); append(',')
        append("\"nodes\":[")
        graph.nodes.forEachIndexed { idx, n ->
            if (idx > 0) append(',')
            appendNode(n)
        }
        append("],\"edges\":[")
        graph.edges.forEachIndexed { idx, e ->
            if (idx > 0) append(',')
            appendEdge(e)
        }
        append("],\"validationIssues\":[")
        graph.validationIssues.forEachIndexed { idx, issue ->
            if (idx > 0) append(',')
            appendIssue(issue)
        }
        append("]}")
    }

    private fun StringBuilder.appendNode(n: FlowNode) {
        append('{')
        field("id", n.id); append(',')
        field("label", n.label); append(',')
        field("qualifiedName", n.qualifiedName); append(',')
        field("kind", n.kind.name); append(',')
        field("runtime", n.runtime?.name); append(',')
        field("executeFor", n.executeFor); append(',')
        field("beanName", n.beanName); append(',')
        field("filePath", n.filePath); append(',')
        append("\"lineNumber\":").append(n.lineNumber).append(',')
        field("revertFilePath", n.revertFilePath); append(',')
        append("\"revertLineNumber\":").append(n.revertLineNumber?.toString() ?: "null").append(',')
        append("\"compensateOnSelfFailure\":").append(n.compensateOnSelfFailure).append(',')
        append("\"preHooks\":[")
        n.preHooks.forEachIndexed { idx, h -> if (idx > 0) append(','); appendHook(h) }
        append("],\"postHooks\":[")
        n.postHooks.forEachIndexed { idx, h -> if (idx > 0) append(','); appendHook(h) }
        append("]}")
    }

    private fun StringBuilder.appendHook(h: HookChainItem) {
        append('{')
        field("id", h.id); append(',')
        field("className", h.className); append(',')
        field("qualifiedName", h.qualifiedName); append(',')
        field("category", h.category.name); append(',')
        field("runtime", h.runtime?.name); append(',')
        field("executeFor", h.executeFor); append(',')
        field("filePath", h.filePath); append(',')
        append("\"lineNumber\":").append(h.lineNumber).append(',')
        append("\"revertLineNumber\":").append(h.revertLineNumber?.toString() ?: "null").append(',')
        append("\"transitions\":[")
        h.transitions.forEachIndexed { idx, t -> if (idx > 0) append(','); appendHookTransition(t) }
        append("]}")
    }

    private fun StringBuilder.appendHookTransition(t: HookTransition) {
        append('{')
        field("targetHookId", t.targetHookId); append(',')
        append("\"isToDefaultExecutor\":").append(t.isToDefaultExecutor).append(',')
        field("eventName", t.eventName); append(',')
        field("conditionLabel", t.conditionLabel); append(',')
        append("\"conditionParts\":[")
        t.conditionParts.forEachIndexed { idx, p -> if (idx > 0) append(','); append('"').append(escape(p)).append('"') }
        append("],")
        field("switchExpression", t.switchExpression); append(',')
        field("executionMode", t.executionMode.name); append(',')
        append("\"isPauseResumeTransition\":").append(t.isPauseResumeTransition).append(',')
        field("filePath", t.filePath); append(',')
        append("\"lineNumber\":").append(t.lineNumber)
        append('}')
    }

    private fun StringBuilder.appendEdge(e: FlowEdge) {
        append('{')
        field("id", e.id); append(',')
        field("sourceId", e.sourceId); append(',')
        field("targetId", e.targetId); append(',')
        field("eventName", e.eventName); append(',')
        field("conditionLabel", e.conditionLabel); append(',')
        append("\"conditionParts\":[")
        e.conditionParts.forEachIndexed { idx, p -> if (idx > 0) append(','); append('"').append(escape(p)).append('"') }
        append("],")
        field("switchExpression", e.switchExpression); append(',')
        field("executionMode", e.executionMode.name); append(',')
        append("\"isPauseResumeTransition\":").append(e.isPauseResumeTransition).append(',')
        append("\"isFailureTransition\":").append(e.isFailureTransition).append(',')
        append("\"compensateThisStep\":").append(e.compensateThisStep).append(',')
        field("filePath", e.filePath); append(',')
        append("\"lineNumber\":").append(e.lineNumber)
        append('}')
    }

    private fun StringBuilder.appendIssue(issue: SagaValidationIssue) {
        append('{')
        field("severity", issue.severity.name); append(',')
        field("code", issue.code); append(',')
        field("message", issue.message); append(',')
        field("componentName", issue.componentName); append(',')
        field("filePath", issue.filePath); append(',')
        append("\"lineNumber\":").append(issue.lineNumber)
        append('}')
    }

    private fun StringBuilder.field(key: String, value: String?) {
        append('"').append(escape(key)).append("\":")
        if (value == null) {
            append("null")
        } else {
            append('"').append(escape(value)).append('"')
        }
    }

    private fun escape(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}
