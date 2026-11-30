package org.stacksaga.ide.flow

import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.model.ValidationSeverity
import org.stacksaga.ide.psi.StackSagaPsiScanner

class StackSagaFlowGraphBuilderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor(): LightProjectDescriptor = JAVA_21

    override fun setUp() {
        super.setUp()
        addStackSagaApiStubs()
    }

    fun testBuildsFlowGraphWithIfElseBranchesAsyncPauseAndHooks() {
        val domainClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 2, minor = 1, patch = 0),
                name = "OrderDomainEntity"
            )
            public class OrderDomainEntity extends DomainEntity {
                public double getAmount() { return 0; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.QueryExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "user-service", value = "checkUser")
            public class CheckUserQueryExecutor implements QueryExecutor<OrderDomainEntity> {
                public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
                    if (de.getAmount() > 1000) {
                        return stepManager.success("HIGH_VALUE_ORDER")
                            .asSync()
                            .noPause()
                            .toNextExecutor(FraudReviewCommandExecutor.class);
                    } else {
                        return stepManager.success("STANDARD_ORDER")
                            .asSync()
                            .noPause()
                            .toNextExecutor(MakePaymentCommandExecutor.class);
                    }
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "fraud-service", value = "fraudReview")
            public class FraudReviewCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
                    return stepManager.success("FRAUD_DISPATCHED")
                        .asAsync()
                        .invoker(key -> {}, null, Exception.class)
                        .pauseUntilResume(null)
                        .resumeToNextExecutor(MakePaymentCommandExecutor.class);
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.annotation.StartPostExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "payment-service", value = "makePayment")
            public class MakePaymentCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
                    return stepManager.success("PAYMENT_COMPLETED")
                        .asSync()
                        .noPause()
                        .complete();
                }

                @StartPreExecutor(AcquireTokenPreExecutor.class)
                @StartPostExecutor(SendMailPostExecutor.class)
                public Object doRevert(Object ctx, Object mgr) { return mgr; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PreExecutor;

            @SagaExecutor(executeFor = "auth-service", value = "acquireToken")
            public class AcquireTokenPreExecutor implements PreExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PostExecutor;

            @SagaExecutor(executeFor = "mail-service", value = "sendMail")
            public class SendMailPostExecutor implements PostExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.core.SagaTemplate;

            public class PlaceOrderHandler {
                private SagaTemplate<OrderDomainEntity> sagaTemplate;

                public void placeOrder() {
                    sagaTemplate.init(() -> new OrderDomainEntity())
                        .configure(c -> c)
                        .startWith(CheckUserQueryExecutor.class)
                        .fireAndForget()
                        .execute();
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        assertEquals("OrderDomainEntity", graph.domainEntityName)
        assertEquals("2.1.0", graph.version)

        val nodeKinds = graph.nodes.associate { it.label to it.kind }
        assertEquals(FlowNodeKind.START_ENTRY, nodeKinds["PlaceOrderHandler.placeOrder()"])
        assertEquals(FlowNodeKind.QUERY_EXECUTOR, nodeKinds["CheckUserQueryExecutor"])
        assertEquals(FlowNodeKind.COMMAND_EXECUTOR, nodeKinds["FraudReviewCommandExecutor"])
        assertEquals(FlowNodeKind.COMMAND_EXECUTOR, nodeKinds["MakePaymentCommandExecutor"])
        assertEquals(FlowNodeKind.TERMINAL_COMPLETED, nodeKinds["COMPLETED"])

        val ifEdge = graph.edges.first { it.eventName == "HIGH_VALUE_ORDER" }
        assertEquals("de.getAmount() > 1000", ifEdge.conditionLabel)
        assertEquals("exec:com.example.order.FraudReviewCommandExecutor", ifEdge.targetId)
        assertEquals(StepExecutionMode.SYNC_CONTINUOUS, ifEdge.executionMode)

        val elseEdge = graph.edges.first { it.eventName == "STANDARD_ORDER" }
        assertEquals("else", elseEdge.conditionLabel)
        assertEquals("exec:com.example.order.MakePaymentCommandExecutor", elseEdge.targetId)

        val asyncEdge = graph.edges.first { it.eventName == "FRAUD_DISPATCHED" }
        assertEquals(StepExecutionMode.ASYNC_PAUSED, asyncEdge.executionMode)
        assertTrue(asyncEdge.isPauseResumeTransition)

        val paymentNode = graph.nodes.first { it.label == "MakePaymentCommandExecutor" }
        assertEquals(listOf("AcquireTokenPreExecutor"), paymentNode.preHooks.map { it.className })
        assertEquals(listOf(ExecutorCategory.PRE), paymentNode.preHooks.map { it.category })
        assertEquals(listOf("SendMailPostExecutor"), paymentNode.postHooks.map { it.className })
        assertNotNull("doRevert file path should be recorded on CommandExecutor node", paymentNode.revertFilePath)
        assertNotNull("doRevert line number should be recorded on CommandExecutor node", paymentNode.revertLineNumber)
        assertTrue(
            "doRevert line should point inside MakePaymentCommandExecutor",
            paymentNode.revertLineNumber!! > paymentNode.lineNumber
        )

        val json = StackSagaFlowJson.toJson(graph)
        assertTrue(json.contains("\"conditionLabel\":\"de.getAmount() > 1000\""))
        assertTrue(json.contains("\"conditionLabel\":\"else\""))
        assertTrue(json.contains("\"revertLineNumber\":${paymentNode.revertLineNumber}"))
    }

    fun testBuildsFlowGraphWithSwitchCaseConditions() {
        val domainClass = myFixture.addClass(
            """
            package com.example.billing;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),
                name = "BillingDomain"
            )
            public class BillingDomain extends DomainEntity {
                public int getTier() { return 1; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.billing;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.QueryExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "billing", value = "routeByTier")
            public class RouteByTierExecutor implements QueryExecutor<BillingDomain> {
                public ProcessStepManager<BillingDomain> doProcess(BillingDomain de, ProcessStepManager<BillingDomain> stepManager) {
                    switch (de.getTier()) {
                        case 1:
                            return stepManager.success("TIER_ONE").asSync().noPause().toNextExecutor(TierOneExecutor.class);
                        case 2:
                            return stepManager.success("TIER_TWO").asSync().noPause().complete();
                        default:
                            return stepManager.success("TIER_DEFAULT").asSync().noPause().complete();
                    }
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.billing;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "billing", value = "tierOne")
            public class TierOneExecutor implements CommandExecutor<BillingDomain> {
                public ProcessStepManager<BillingDomain> doProcess(BillingDomain de, ProcessStepManager<BillingDomain> stepManager) {
                    return stepManager.success("DONE").asSync().noPause().complete();
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        val switchEdges = graph.edges.filter { it.sourceId == "exec:com.example.billing.RouteByTierExecutor" }
        assertEquals(3, switchEdges.size)
        assertEquals(listOf("case 1", "case 2", "default"), switchEdges.map { it.conditionLabel })
        assertTrue(switchEdges.all { it.switchExpression == "de.getTier()" })
    }

    fun testBlocksFlowGraphOnReturnNullDuplicateNameAndCompileError() {
        val domainClass = myFixture.addClass(
            """
            package com.example.broken;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),
                name = "BrokenDomain"
            )
            public class BrokenDomain extends DomainEntity {
                public boolean isReady() { return false; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.broken;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "svc-a", value = "sharedName")
            public class FirstExecutor implements CommandExecutor<BrokenDomain> {
                public ProcessStepManager<BrokenDomain> doProcess(BrokenDomain de, ProcessStepManager<BrokenDomain> stepManager) {
                    if (de.isReady()) {
                        return stepManager.success("OK").asSync().noPause().toNextExecutor(SecondExecutor.class);
                    } else {
                        return null;
                    }
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.broken;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "svc-b", value = "sharedName")
            public class SecondExecutor implements CommandExecutor<BrokenDomain> {
                public ProcessStepManager<BrokenDomain> doProcess(BrokenDomain de, ProcessStepManager<BrokenDomain> stepManager) {
                    return stepManager.success("bad event!").asSync().noPause().complete();
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        assertTrue("Graph nodes must be empty when domain has errors", graph.nodes.isEmpty())
        assertTrue("Graph edges must be empty when domain has errors", graph.edges.isEmpty())

        val errorCodes = graph.validationIssues
            .filter { it.severity == ValidationSeverity.ERROR }
            .map { it.code }
            .toSet()
        assertTrue("Expected NULL_RETURN_IN_DOPROCESS in $errorCodes", "NULL_RETURN_IN_DOPROCESS" in errorCodes)
        assertTrue("Expected DUPLICATE_EXECUTOR_NAME in $errorCodes", "DUPLICATE_EXECUTOR_NAME" in errorCodes)
        assertTrue("Expected INVALID_EVENT_NAME in $errorCodes", "INVALID_EVENT_NAME" in errorCodes)

        val scanned = StackSagaPsiScanner(project).scan().first { it.className == "BrokenDomain" }
        assertTrue("ToolWindow model should carry errorCount >= 3", scanned.errorCount >= 3)
    }

    fun testDetectsCompensateThisStepOnSelfFailure() {
        val domainClass = myFixture.addClass(
            """
            package com.example.comp;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                name = "CompDomain",
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0)
            )
            public class CompDomain extends DomainEntity {
                public boolean shouldFailSelf() { return false; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.comp;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;
            import org.stacksaga.exception.execution.NonRetryableExecutorException;

            @SagaExecutor(executeFor = "payment-service", value = "selfCompExec")
            public class SelfCompCommandExecutor implements CommandExecutor<CompDomain> {
                public ProcessStepManager<CompDomain> doProcess(CompDomain de, ProcessStepManager<CompDomain> stepManager) {
                    if (de.shouldFailSelf()) {
                        throw NonRetryableExecutorException.buildWith(new RuntimeException("fail"))
                            .compensateThisStep(true)
                            .build();
                    }
                    return stepManager.success("PAID").asSync().noPause().complete();
                }

                public Object doRevert(Object ctx, Object mgr) { return mgr; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.comp;
            import org.stacksaga.core.SagaTemplate;

            public class CompController {
                private SagaTemplate<CompDomain> sagaTemplate;
                public void start() {
                    sagaTemplate.init(() -> new CompDomain()).configure(c -> c).startWith(SelfCompCommandExecutor.class).fireAndForget().execute();
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        val selfCompNode = graph.nodes.first { it.label == "SelfCompCommandExecutor" }
        assertTrue("Expected compensateOnSelfFailure = true", selfCompNode.compensateOnSelfFailure)
        val json = StackSagaFlowJson.toJson(graph)
        assertTrue(json.contains("\"compensateOnSelfFailure\":true"))
    }

    fun testBlocksFlowGraphOnInvalidDoRevertCases() {
        val domainClass = myFixture.addClass(
            """
            package com.example.revbroken;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                name = "RevBrokenDomain",
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0)
            )
            public class RevBrokenDomain extends DomainEntity {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.revbroken;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.api.ProcessStepManager;
            import org.stacksaga.api.RevertStepManager;
            import org.stacksaga.api.executor.CommandExecutor;

            @SagaExecutor(executeFor = "pay-service", value = "nullRevertCmd")
            public class NullRevertCommandExecutor implements CommandExecutor<RevBrokenDomain> {
                public ProcessStepManager<RevBrokenDomain> doProcess(RevBrokenDomain de, ProcessStepManager<RevBrokenDomain> stepManager) {
                    return stepManager.success("PAID").asSync().noPause().complete();
                }

                @StartPreExecutor(BrokenHookPreExecutor.class)
                public RevertStepManager doRevert(Object ctx, RevertStepManager stepManager) {
                    if (ctx != null) {
                        return null;
                    }
                    return stepManager.success("bad event!").asSync().noPause().resumeToNextDefaultExecutor();
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.revbroken;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.ProcessStepManager;
            import org.stacksaga.api.RevertStepManager;
            import org.stacksaga.api.executor.ReactiveCommandExecutor;
            import reactor.core.publisher.Mono;

            @SagaExecutor(executeFor = "inv-service", value = "noTransitionReactiveCmd")
            public class NoTransitionReactiveCommandExecutor implements ReactiveCommandExecutor<RevBrokenDomain> {
                public Mono<ProcessStepManager<RevBrokenDomain>> doProcess(RevBrokenDomain de, ProcessStepManager<RevBrokenDomain> stepManager) {
                    return Mono.just(stepManager.success("RESERVED").asSync().noPause().toNextExecutor(NullRevertCommandExecutor.class));
                }

                public Mono<RevertStepManager> doRevert(Object ctx, RevertStepManager stepManager) {
                    return Mono.empty();
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.revbroken;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.PreStepManager;
            import org.stacksaga.api.executor.PreExecutor;
            import org.stacksaga.exception.execution.NonRetryableExecutorException;

            @SagaExecutor(executeFor = "auth-service", value = "brokenPreHook")
            public class BrokenHookPreExecutor implements PreExecutor<RevBrokenDomain, NullRevertCommandExecutor> {
                public PreStepManager<RevBrokenDomain, NullRevertCommandExecutor> doRevert(Object ctx, PreStepManager<RevBrokenDomain, NullRevertCommandExecutor> stepManager) {
                    if (ctx == null) {
                        throw NonRetryableExecutorException.buildWith(new RuntimeException("nope")).build();
                    }
                    return null;
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        assertTrue("Graph nodes must be blocked when doRevert has validation errors", graph.nodes.isEmpty())
        assertTrue("Graph edges must be blocked when doRevert has validation errors", graph.edges.isEmpty())

        val codesByComponent = graph.validationIssues
            .filter { it.severity == ValidationSeverity.ERROR }
            .groupBy({ it.componentName }, { it.code })

        assertTrue(
            "Expected NULL_RETURN_IN_DOREVERT and INVALID_EVENT_NAME on NullRevertCommandExecutor, got $codesByComponent",
            codesByComponent["NullRevertCommandExecutor"].orEmpty().containsAll(listOf("NULL_RETURN_IN_DOREVERT", "INVALID_EVENT_NAME"))
        )
        assertTrue(
            "Expected NO_TRANSITION_IN_DOREVERT on NoTransitionReactiveCommandExecutor, got $codesByComponent",
            codesByComponent["NoTransitionReactiveCommandExecutor"].orEmpty().contains("NO_TRANSITION_IN_DOREVERT")
        )
        assertTrue(
            "Expected NULL_RETURN_IN_DOREVERT and NON_RETRYABLE_IN_REVERT on BrokenHookPreExecutor, got $codesByComponent",
            codesByComponent["BrokenHookPreExecutor"].orEmpty().containsAll(listOf("NULL_RETURN_IN_DOREVERT", "NON_RETRYABLE_IN_REVERT"))
        )
    }

    fun testExtractsPreAndPostHookConditionalBranching() {
        val domainClass = myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                name = "HookBranchDomain",
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0)
            )
            public class HookBranchDomain extends DomainEntity {
                public boolean needsExtraAuth() { return true; }
                public String auditLevel() { return "FULL"; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.annotation.StartPostExecutor;
            import org.stacksaga.api.ProcessStepManager;
            import org.stacksaga.api.RevertStepManager;
            import org.stacksaga.api.executor.CommandExecutor;

            @SagaExecutor(executeFor = "pay-service", value = "branchPayCmd")
            public class BranchPayCommandExecutor implements CommandExecutor<HookBranchDomain> {
                public ProcessStepManager<HookBranchDomain> doProcess(HookBranchDomain de, ProcessStepManager<HookBranchDomain> stepManager) {
                    return stepManager.success("PAID").asSync().noPause().complete();
                }

                @StartPreExecutor(FirstPreHook.class)
                @StartPostExecutor(FirstPostHook.class)
                public RevertStepManager doRevert(Object ctx, RevertStepManager stepManager) {
                    return stepManager.success("PAY_REVERTED").asSync().noPause().resumeToNextDefaultExecutor();
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.PreStepManager;
            import org.stacksaga.api.executor.PreExecutor;

            @SagaExecutor(executeFor = "auth-service", value = "firstPreHook")
            public class FirstPreHook implements PreExecutor<HookBranchDomain, BranchPayCommandExecutor> {
                public PreStepManager<HookBranchDomain, BranchPayCommandExecutor> doRevert(HookBranchDomain de, PreStepManager<HookBranchDomain, BranchPayCommandExecutor> stepManager) {
                    if (de.needsExtraAuth()) {
                        return stepManager.success("NEED_EXTRA_AUTH").asSync().noPause().toNextPreExecutor(SecondPreHook.class);
                    } else {
                        return stepManager.success("SKIP_EXTRA_AUTH").asSync().noPause().toNextDefaultExecutor();
                    }
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.PreStepManager;
            import org.stacksaga.api.executor.PreExecutor;

            @SagaExecutor(executeFor = "auth-service", value = "secondPreHook")
            public class SecondPreHook implements PreExecutor<HookBranchDomain, BranchPayCommandExecutor> {
                public PreStepManager<HookBranchDomain, BranchPayCommandExecutor> doRevert(HookBranchDomain de, PreStepManager<HookBranchDomain, BranchPayCommandExecutor> stepManager) {
                    return stepManager.success("EXTRA_AUTH_DONE").asSync().noPause().toNextDefaultExecutor();
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.PostStepManager;
            import org.stacksaga.api.executor.PostExecutor;

            @SagaExecutor(executeFor = "audit-service", value = "firstPostHook")
            public class FirstPostHook implements PostExecutor<HookBranchDomain, BranchPayCommandExecutor> {
                public PostStepManager<HookBranchDomain, BranchPayCommandExecutor> doRevert(HookBranchDomain de, PostStepManager<HookBranchDomain, BranchPayCommandExecutor> stepManager) {
                    switch (de.auditLevel()) {
                        case "FULL" -> {
                            return stepManager.success("FULL_AUDIT").asSync().noPause().toNextPostExecutor(SecondPostHook.class);
                        }
                        default -> {
                            return stepManager.success("MIN_AUDIT").asSync().noPause().toNextDefaultExecutor();
                        }
                    }
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.PostStepManager;
            import org.stacksaga.api.executor.PostExecutor;

            @SagaExecutor(executeFor = "audit-service", value = "secondPostHook")
            public class SecondPostHook implements PostExecutor<HookBranchDomain, BranchPayCommandExecutor> {
                public PostStepManager<HookBranchDomain, BranchPayCommandExecutor> doRevert(HookBranchDomain de, PostStepManager<HookBranchDomain, BranchPayCommandExecutor> stepManager) {
                    return stepManager.success("AUDIT_DONE").asSync().noPause().toNextDefaultExecutor();
                }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.hookbranch;
            import org.stacksaga.core.SagaTemplate;

            public class HookBranchController {
                private SagaTemplate<HookBranchDomain> sagaTemplate;
                public void start() {
                    sagaTemplate.init(() -> new HookBranchDomain()).configure(c -> c).startWith(BranchPayCommandExecutor.class).fireAndForget().execute();
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        assertTrue("Expected no blocking validation errors, got ${graph.validationIssues}", graph.validationIssues.none { it.severity == ValidationSeverity.ERROR })

        val cmdNode = graph.nodes.first { it.label == "BranchPayCommandExecutor" }
        assertEquals(listOf("FirstPreHook", "SecondPreHook"), cmdNode.preHooks.map { it.className })
        assertEquals(listOf("FirstPostHook", "SecondPostHook"), cmdNode.postHooks.map { it.className })

        val firstPre = cmdNode.preHooks.first { it.className == "FirstPreHook" }
        assertEquals(2, firstPre.transitions.size)
        assertEquals("de.needsExtraAuth()", firstPre.transitions[0].conditionLabel)
        assertEquals("PRE:com.example.hookbranch.SecondPreHook", firstPre.transitions[0].targetHookId)
        assertFalse(firstPre.transitions[0].isToDefaultExecutor)
        assertEquals("else", firstPre.transitions[1].conditionLabel)
        assertNull(firstPre.transitions[1].targetHookId)
        assertTrue(firstPre.transitions[1].isToDefaultExecutor)

        val firstPost = cmdNode.postHooks.first { it.className == "FirstPostHook" }
        assertEquals(2, firstPost.transitions.size)
        assertEquals("case \"FULL\"", firstPost.transitions[0].conditionLabel)
        assertEquals("de.auditLevel()", firstPost.transitions[0].switchExpression)
        assertEquals("POST:com.example.hookbranch.SecondPostHook", firstPost.transitions[0].targetHookId)
        assertEquals("default", firstPost.transitions[1].conditionLabel)
        assertTrue(firstPost.transitions[1].isToDefaultExecutor)

        val json = StackSagaFlowJson.toJson(graph)
        assertTrue(json.contains("\"isToDefaultExecutor\":true"))
        assertTrue(json.contains("\"targetHookId\":\"PRE:com.example.hookbranch.SecondPreHook\""))
    }

    fun testModelsNonRetryableThrowAsRollbackTransition() {
        val domainClass = myFixture.addClass(
            """
            package com.example.failbranch;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                name = "FailBranchDomain",
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0)
            )
            public class FailBranchDomain extends DomainEntity {
                public boolean allowPayment() { return false; }
                public boolean isUserValidated() { return true; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.failbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;
            import org.stacksaga.exception.execution.NonRetryableExecutorException;

            @SagaExecutor(executeFor = "billing-service", value = "alwaysFailCommand")
            public class AlwaysFailCommandExecutor implements CommandExecutor<FailBranchDomain> {
                public ProcessStepManager<FailBranchDomain> doProcess(FailBranchDomain de, ProcessStepManager<FailBranchDomain> stepManager) {
                    throw NonRetryableExecutorException.buildWith(new RuntimeException("blocked"))
                        .withEvent("BLOCKED_STEP")
                        .compensateThisStep(false)
                        .build();
                }

                public Object doRevert(Object ctx, Object mgr) { return mgr; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.failbranch;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;
            import org.stacksaga.exception.execution.NonRetryableExecutorException;

            @SagaExecutor(executeFor = "payment-service", value = "branchPayCommand")
            public class BranchPayCommandExecutor implements CommandExecutor<FailBranchDomain> {
                public ProcessStepManager<FailBranchDomain> doProcess(FailBranchDomain de, ProcessStepManager<FailBranchDomain> stepManager) {
                    if (de.allowPayment()) {
                        if (de.isUserValidated()) {
                            return stepManager.success("VERIFIED_NEXT").asSync().noPause().toNextExecutor(AlwaysFailCommandExecutor.class);
                        } else {
                            return stepManager.success("PAID").asSync().noPause().complete();
                        }
                    } else {
                        throw NonRetryableExecutorException.buildWith(new RuntimeException("insufficient"))
                            .withEvent("PAYMENT_DECLINED")
                            .compensateThisStep(true)
                            .build();
                    }
                }

                public Object doRevert(Object ctx, Object mgr) { return mgr; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.failbranch;
            import org.stacksaga.core.SagaTemplate;

            public class FailController {
                private SagaTemplate<FailBranchDomain> sagaTemplate;
                public void start() {
                    sagaTemplate.init(() -> new FailBranchDomain()).configure(c -> c).startWith(BranchPayCommandExecutor.class).fireAndForget().execute();
                }
            }
            """.trimIndent()
        )

        val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
        val blocking = graph.validationIssues.filter { it.severity == ValidationSeverity.ERROR }
        assertTrue("Expected no NO_TRANSITION_IN_DOPROCESS error for throw-only executor, got $blocking", blocking.isEmpty())

        val nextEdge = graph.edges.first { it.eventName == "VERIFIED_NEXT" }
        assertEquals(listOf("de.allowPayment()", "de.isUserValidated()"), nextEdge.conditionParts)

        val paidEdge = graph.edges.first { it.eventName == "PAID" }
        assertEquals(listOf("de.allowPayment()", "else"), paidEdge.conditionParts)

        val failEdge = graph.edges.first { it.isFailureTransition }
        assertEquals("PAYMENT_DECLINED", failEdge.eventName)
        assertEquals(listOf("else"), failEdge.conditionParts)
        assertEquals("else", failEdge.conditionLabel)
        assertTrue(failEdge.compensateThisStep)
        assertFalse("Throw edge must never target terminal:COMPLETED", failEdge.targetId == "terminal:COMPLETED")

        val json = StackSagaFlowJson.toJson(graph)
        assertTrue(json.contains("\"isFailureTransition\":true"))
        assertTrue(json.contains("\"compensateThisStep\":true"))
        assertTrue(json.contains("\"eventName\":\"PAYMENT_DECLINED\""))
        assertTrue(json.contains("\"conditionParts\":[\"de.allowPayment()\",\"else\"]"))
    }

    private fun addStackSagaApiStubs() {
        myFixture.addClass("package org.stacksaga.api; public abstract class DomainEntity {}")
        myFixture.addClass("package org.stacksaga.annotation; public @interface SagaDomainEntityVersion { int major(); int minor(); int patch(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface SagaDomainEntity { SagaDomainEntityVersion version(); String name(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface SagaExecutor { String executeFor(); String value(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface StartPreExecutor { Class<?> value(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface StartPostExecutor { Class<?> value(); }")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface SagaExecutor<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface CommandExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactiveCommandExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface QueryExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PreExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PostExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package reactor.core.publisher; public class Mono<T> { public static <T> Mono<T> just(T v) { return new Mono<>(); } public static <T> Mono<T> empty() { return new Mono<>(); } }")
        myFixture.addClass(
            """
            package org.stacksaga.api;
            public interface ProcessStepManager<DE extends DomainEntity> {
                ExecutionModeStage<DE> success(String event);
                interface ExecutionModeStage<DE extends DomainEntity> { LifecycleStage<DE> asSync(); }
                interface LifecycleStage<DE extends DomainEntity> { RoutingStage<DE> noPause(); }
                interface RoutingStage<DE extends DomainEntity> {
                    ProcessStepManager<DE> toNextExecutor(Class<?> next);
                    ProcessStepManager<DE> complete();
                }
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.api;
            public interface RevertStepManager {
                ExecutionModeStage success(String event);
                interface ExecutionModeStage { LifecycleStage asSync(); }
                interface LifecycleStage { RoutingStage noPause(); }
                interface RoutingStage { RevertStepManager resumeToNextDefaultExecutor(); }
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.api;
            public interface PreStepManager<DE extends DomainEntity, E> {
                ExecutionModeStage<DE, E> success(String event);
                interface ExecutionModeStage<DE extends DomainEntity, E> { LifecycleStage<DE, E> asSync(); }
                interface LifecycleStage<DE extends DomainEntity, E> { RoutingStage<DE, E> noPause(); }
                interface RoutingStage<DE extends DomainEntity, E> {
                    PreStepManager<DE, E> toNextPreExecutor(Class<?> next);
                    PreStepManager<DE, E> toNextDefaultExecutor();
                }
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.api;
            public interface PostStepManager<DE extends DomainEntity, E> {
                ExecutionModeStage<DE, E> success(String event);
                interface ExecutionModeStage<DE extends DomainEntity, E> { LifecycleStage<DE, E> asSync(); }
                interface LifecycleStage<DE extends DomainEntity, E> { RoutingStage<DE, E> noPause(); }
                interface RoutingStage<DE extends DomainEntity, E> {
                    PostStepManager<DE, E> toNextPostExecutor(Class<?> next);
                    PostStepManager<DE, E> toNextDefaultExecutor();
                }
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.exception.execution;
            public class NonRetryableExecutorException extends RuntimeException {
                public static Builder buildWith(Throwable cause) { return new Builder(); }
                public static class Builder {
                    public Builder withEvent(String ev) { return this; }
                    public Builder compensateThisStep(boolean val) { return this; }
                    public NonRetryableExecutorException build() { return new NonRetryableExecutorException(); }
                }
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.api.step;
            import org.stacksaga.api.DomainEntity;
            import java.util.function.Consumer;
            public interface ProcessStepManager<DE extends DomainEntity> {
                ExecutionModeStage<DE> success(String event);
                interface ExecutionModeStage<DE extends DomainEntity> {
                    LifecycleStage<DE> asSync();
                    AsyncInvokerStage<DE> asAsync();
                }
                interface AsyncInvokerStage<DE extends DomainEntity> {
                    PauseStage<DE> invoker(Consumer<String> invoker, Object retention, Class<? extends Exception> ex);
                }
                interface LifecycleStage<DE extends DomainEntity> extends PauseStage<DE> {
                    ContinuousRoutingStage<DE> noPause();
                }
                interface PauseStage<DE extends DomainEntity> {
                    ResumeRoutingStage<DE> pauseUntilResume(Object duration);
                }
                interface ContinuousRoutingStage<DE extends DomainEntity> {
                    ProcessStepManager<DE> toNextExecutor(Class<?> next);
                    ProcessStepManager<DE> complete();
                }
                interface ResumeRoutingStage<DE extends DomainEntity> {
                    ProcessStepManager<DE> resumeToNextExecutor(Class<?> next);
                    ProcessStepManager<DE> resumeToComplete();
                }
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.core;
            import org.stacksaga.api.DomainEntity;
            import java.util.function.Function;
            import java.util.function.Supplier;
            public interface SagaTemplate<DE extends DomainEntity> {
                ConfigStage<DE> init(Supplier<DE> supplier);
                interface ConfigStage<DE extends DomainEntity> { StartWithSpec<DE> configure(Function<Object, Object> fn); }
                interface StartWithSpec<DE extends DomainEntity> { ExecutionModeSpec<DE> startWith(Class<?> executor); }
                interface ExecutionModeSpec<DE extends DomainEntity> { FireSpec fireAndForget(); }
                interface FireSpec { String execute(); }
            }
            """.trimIndent()
        )
    }
}
