package org.stacksaga.ide.inspection

import com.intellij.codeInspection.AbstractBaseJavaLocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.psi.*
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import org.stacksaga.ide.StackSagaConstants
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.psi.StackSagaPsiHelper

class StackSagaFlowSafetyInspection : AbstractBaseJavaLocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        return object : JavaElementVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                checkEventNameConvention(expression, holder)
                checkDomainEntityImmutability(expression, holder)
                checkNonRetryableBuilderInRevert(expression, holder)
            }

            override fun visitReturnStatement(statement: PsiReturnStatement) {
                val returnValue = statement.returnValue
                val isExplicitNullLiteral = returnValue is PsiLiteralExpression && returnValue.value == null
                val isNull = returnValue == null || isExplicitNullLiteral
                if (!isNull) return

                val enclosingOwner = PsiTreeUtil.getParentOfType(statement, PsiLambdaExpression::class.java, PsiClass::class.java, PsiMethod::class.java)
                val method = when (enclosingOwner) {
                    is PsiMethod -> enclosingOwner
                    is PsiLambdaExpression -> {
                        if (!isExplicitNullLiteral || PsiTreeUtil.getParentOfType(statement, PsiAnonymousClass::class.java) != null) return
                        PsiTreeUtil.getParentOfType(enclosingOwner, PsiMethod::class.java) ?: return
                    }
                    else -> return
                }
                checkNullReturnInMethod(statement, method, holder)
            }

            override fun visitLambdaExpression(expression: PsiLambdaExpression) {
                val lit = expression.body as? PsiLiteralExpression ?: return
                if (lit.value != null) return
                if (PsiTreeUtil.getParentOfType(expression, PsiAnonymousClass::class.java) != null) return
                val method = PsiTreeUtil.getParentOfType(expression, PsiMethod::class.java) ?: return
                checkNullReturnInMethod(lit, method, holder)
            }

            private fun checkNullReturnInMethod(anchor: PsiElement, method: PsiMethod, holder: ProblemsHolder) {
                val containingClass = method.containingClass ?: return
                val match = StackSagaPsiHelper.resolveExecutorInterface(containingClass) ?: return

                if (method.name == "doProcess" &&
                    (match.category == ExecutorCategory.COMMAND || match.category == ExecutorCategory.QUERY)
                ) {
                    holder.registerProblem(
                        anchor,
                        "doProcess() must not return null; return a ProcessStepManager transition",
                        ProblemHighlightType.GENERIC_ERROR
                    )
                } else if (method.name == "doRevert" &&
                    (match.category == ExecutorCategory.COMMAND ||
                        match.category == ExecutorCategory.PRE ||
                        match.category == ExecutorCategory.POST) &&
                    method.returnType != PsiTypes.voidType()
                ) {
                    holder.registerProblem(
                        anchor,
                        "doRevert() must not return null; return a StepManager transition",
                        ProblemHighlightType.GENERIC_ERROR
                    )
                }
            }

            override fun visitThrowStatement(statement: PsiThrowStatement) {
                val enclosingMethod = PsiTreeUtil.getParentOfType(statement, PsiMethod::class.java) ?: return
                if (!isRollbackMethod(enclosingMethod)) return

                val thrownType = statement.exception?.type ?: return
                val thrownClass = PsiUtil.resolveClassInClassTypeOnly(thrownType) ?: return
                if (InheritanceUtil.isInheritor(thrownClass, StackSagaConstants.NON_RETRYABLE_EXCEPTION)) {
                    holder.registerProblem(
                        statement.exception ?: statement,
                        "NonRetryableExecutorException is forbidden in rollback (doRevert); use RetryableExecutorException or tolerate via revertHintStore",
                        ProblemHighlightType.GENERIC_ERROR
                    )
                }
            }
        }
    }

    private fun checkEventNameConvention(expression: PsiMethodCallExpression, holder: ProblemsHolder) {
        if (expression.methodExpression.referenceName != "success") return
        val resolvedMethod = expression.resolveMethod() ?: return
        val containingQName = resolvedMethod.containingClass?.qualifiedName ?: return
        if (!StackSagaConstants.isStepManagerApiClass(containingQName)) return

        val firstArg = expression.argumentList.expressions.firstOrNull() as? PsiLiteralExpression ?: return
        val eventName = firstArg.value as? String ?: return
        if (eventName.isBlank() || !StackSagaConstants.isValidEventName(eventName)) {
            holder.registerProblem(
                firstArg,
                "Event name '$eventName' is invalid; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$",
                ProblemHighlightType.GENERIC_ERROR
            )
        }
    }

    private fun checkDomainEntityImmutability(expression: PsiMethodCallExpression, holder: ProblemsHolder) {
        val methodName = expression.methodExpression.referenceName ?: return
        if (!methodName.startsWith("set") || expression.argumentList.expressionCount == 0) return

        val qualifierType = expression.methodExpression.qualifierExpression?.type ?: return
        val qualifierClass = PsiUtil.resolveClassInClassTypeOnly(qualifierType) ?: return
        if (!InheritanceUtil.isInheritor(qualifierClass, StackSagaConstants.DOMAIN_ENTITY_BASE)) return

        val mutationContext = findImmutableContextLabel(expression) ?: return
        holder.registerProblem(
            expression,
            "DomainEntity state is read-only and must not be mutated inside $mutationContext",
            ProblemHighlightType.GENERIC_ERROR
        )
    }

    private fun checkNonRetryableBuilderInRevert(expression: PsiMethodCallExpression, holder: ProblemsHolder) {
        if (expression.methodExpression.referenceName != "buildWith") return
        val enclosingMethod = PsiTreeUtil.getParentOfType(expression, PsiMethod::class.java) ?: return
        if (!isRollbackMethod(enclosingMethod)) return

        val resolvedMethod = expression.resolveMethod() ?: return
        if (resolvedMethod.containingClass?.qualifiedName == StackSagaConstants.NON_RETRYABLE_EXCEPTION) {
            holder.registerProblem(
                expression,
                "NonRetryableExecutorException is forbidden in rollback (doRevert)",
                ProblemHighlightType.GENERIC_ERROR
            )
        }
    }

    private fun findImmutableContextLabel(element: PsiElement): String? {
        val lambda = PsiTreeUtil.getParentOfType(element, PsiLambdaExpression::class.java)
        if (lambda != null) {
            val call = PsiTreeUtil.getParentOfType(lambda, PsiMethodCallExpression::class.java)
            val callName = call?.methodExpression?.referenceName
            if (callName == "invoker" || callName == "reactiveInvoker") {
                val containingQName = call.resolveMethod()?.containingClass?.qualifiedName
                if (StackSagaConstants.isStepManagerApiClass(containingQName)) {
                    return "$callName(...) closure"
                }
            }
        }

        val enclosingMethod = PsiTreeUtil.getParentOfType(element, PsiMethod::class.java) ?: return null
        if (isRollbackMethod(enclosingMethod)) {
            return "doRevert()"
        }

        val enclosingClass = enclosingMethod.containingClass ?: return null
        if (enclosingMethod.name == "onStateChanged" &&
            StackSagaPsiHelper.resolveListenerInterface(enclosingClass) != null
        ) {
            return "onStateChanged() listener"
        }
        return null
    }

    private fun isRollbackMethod(method: PsiMethod): Boolean {
        if (method.name != "doRevert") return false
        val containingClass = method.containingClass ?: return false
        val match = StackSagaPsiHelper.resolveExecutorInterface(containingClass) ?: return false
        return match.category == ExecutorCategory.COMMAND ||
            match.category == ExecutorCategory.PRE ||
            match.category == ExecutorCategory.POST
    }
}
