package org.stacksaga.ide.inspection

import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

class StackSagaInspectionsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor(): LightProjectDescriptor = JAVA_21

    override fun setUp() {
        super.setUp()
        addStackSagaApiStubs()
        myFixture.enableInspections(
            StackSagaComponentInspection::class.java,
            StackSagaFlowSafetyInspection::class.java
        )
    }

    fun testComponentInspectionsAndQuickFix() {
        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),
                name = "OrderDomainEntity"
            )
            public class OrderDomainEntity extends DomainEntity {
                private String status;
                public void setStatus(String s) { this.status = s; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            @SagaExecutor(executeFor = "other-service", value = "otherCmd")
            public class OtherCommandExecutor implements CommandExecutor<OrderDomainEntity> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PreExecutor;
            @SagaExecutor(executeFor = "auth-service", value = "wrongPre")
            public class WrongHostPreExecutor implements PreExecutor<OrderDomainEntity, OtherCommandExecutor> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.listener.TransactionEventListener;
            public class FirstOrderListener implements TransactionEventListener<OrderDomainEntity> {}
            """.trimIndent()
        )

        // Nested class missing UnknownPropertyArchive + QuickFix
        myFixture.configureByText(
            "BrokenDomainEntity.java",
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),
                name = <error descr="Duplicate @SagaDomainEntity name 'OrderDomainEntity' (also declared on: OrderDomainEntity)">"OrderDomainEntity"</error>
            )
            public class BrokenDomainEntity extends DomainEntity {
                public static class <error descr="Nested class 'ItemData' inside DomainEntity must extend UnknownPropertyArchive (SS_0038)">Item<caret>Data</error> {}
            }
            """.trimIndent()
        )
        myFixture.checkHighlighting(false, false, false)

        val extendFix = myFixture.getAllQuickFixes().first { it.familyName == "Extend UnknownPropertyArchive" }
        myFixture.launchAction(extendFix)
        assertTrue(myFixture.file.text.contains("extends UnknownPropertyArchive"))

        // Executor invalid name + @StartPreExecutor mismatch
        myFixture.configureByText(
            "BadCommandExecutor.java",
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.api.executor.CommandExecutor;

            @SagaExecutor(executeFor = "pay", value = <error descr="Executor bean name 'bad-name!' is invalid; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$">"bad-name!"</error>)
            public class BadCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                @StartPreExecutor(<error descr="WrongHostPreExecutor must implement PreExecutor<BadCommandExecutor's DomainEntity, BadCommandExecutor> (SS_0017)">WrongHostPreExecutor.class</error>)
                public Object doRevert(Object ctx, Object mgr) { return mgr; }
            }
            """.trimIndent()
        )
        myFixture.checkHighlighting(false, false, false)

        // Multiple listeners for same DomainEntity
        myFixture.configureByText(
            "SecondOrderListener.java",
            """
            package com.example.order;
            import org.stacksaga.api.listener.TransactionEventListener;

            public class <error descr="Multiple transaction event listeners found for 'OrderDomainEntity' (also: FirstOrderListener). Only one listener is allowed per DomainEntity.">SecondOrderListener</error> implements TransactionEventListener<OrderDomainEntity> {}
            """.trimIndent()
        )
        myFixture.checkHighlighting(false, false, false)
    }

    fun testFlowSafetyInspections() {
        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),
                name = "OrderDomainEntity"
            )
            public class OrderDomainEntity extends DomainEntity {
                public void setStatus(String s) {}
            }
            """.trimIndent()
        )

        myFixture.configureByText(
            "UnsafeCommandExecutor.java",
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;
            import org.stacksaga.exception.execution.NonRetryableExecutorException;

            @SagaExecutor(executeFor = "order-service", value = "unsafeExecutor")
            public class UnsafeCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
                    return stepManager.success(<error descr="Event name 'bad event!' is invalid; must match ^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$">"bad event!"</error>)
                        .asAsync()
                        .invoker(key -> {
                            <error descr="DomainEntity state is read-only and must not be mutated inside invoker(...) closure">de.setStatus("MUTATED_IN_ASYNC")</error>;
                        }, null, Exception.class)
                        .pauseUntilResume(null)
                        .resumeToComplete();
                }

                public Object doRevert(OrderDomainEntity de, Object mgr) {
                    <error descr="DomainEntity state is read-only and must not be mutated inside doRevert()">de.setStatus("MUTATED_IN_REVERT")</error>;
                    if (mgr == null) {
                        <error descr="doRevert() must not return null; return a StepManager transition">return null;</error>
                    }
                    throw <error descr="NonRetryableExecutorException is forbidden in rollback (doRevert); use RetryableExecutorException or tolerate via revertHintStore">new NonRetryableExecutorException()</error>;
                }
            }
            """.trimIndent()
        )
        myFixture.checkHighlighting(false, false, false)

        myFixture.configureByText(
            "UnsafeListener.java",
            """
            package com.example.order;
            import org.stacksaga.api.listener.TransactionEventListener;

            public class UnsafeListener implements TransactionEventListener<OrderDomainEntity> {
                public void onStateChanged(OrderDomainEntity de) {
                    <error descr="DomainEntity state is read-only and must not be mutated inside onStateChanged() listener">de.setStatus("MUTATED_IN_LISTENER")</error>;
                }
            }
            """.trimIndent()
        )
        myFixture.checkHighlighting(false, false, false)
    }

    private fun addStackSagaApiStubs() {
        myFixture.addClass("package org.stacksaga.api; public class UnknownPropertyArchive {}")
        myFixture.addClass("package org.stacksaga.api; public abstract class DomainEntity extends UnknownPropertyArchive {}")
        myFixture.addClass("package org.stacksaga.annotation; public @interface SagaDomainEntityVersion { int major(); int minor(); int patch(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface SagaDomainEntity { SagaDomainEntityVersion version(); String name(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface SagaExecutor { String executeFor(); String value(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface StartPreExecutor { Class<?> value(); }")
        myFixture.addClass("package org.stacksaga.annotation; public @interface StartPostExecutor { Class<?> value(); }")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface SagaExecutor<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface CommandExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PreExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PostExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.listener; import org.stacksaga.api.DomainEntity; public interface TransactionEventListener<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.listener; import org.stacksaga.api.DomainEntity; public interface ReactiveTransactionEventListener<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.exception.execution; public class NonRetryableExecutorException extends RuntimeException { public static NonRetryableExecutorException buildWith(Throwable t) { return new NonRetryableExecutorException(); } }")
        myFixture.addClass(
            """
            package org.stacksaga.api.step;
            import org.stacksaga.api.DomainEntity;
            import java.util.function.Consumer;
            public interface ProcessStepManager<DE extends DomainEntity> {
                ExecutionModeStage<DE> success(String event);
                interface ExecutionModeStage<DE extends DomainEntity> {
                    AsyncInvokerStage<DE> asAsync();
                }
                interface AsyncInvokerStage<DE extends DomainEntity> {
                    PauseStage<DE> invoker(Consumer<String> invoker, Object retention, Class<? extends Exception> ex);
                }
                interface PauseStage<DE extends DomainEntity> {
                    ResumeRoutingStage<DE> pauseUntilResume(Object duration);
                }
                interface ResumeRoutingStage<DE extends DomainEntity> {
                    ProcessStepManager<DE> resumeToComplete();
                }
            }
            """.trimIndent()
        )
    }
}
