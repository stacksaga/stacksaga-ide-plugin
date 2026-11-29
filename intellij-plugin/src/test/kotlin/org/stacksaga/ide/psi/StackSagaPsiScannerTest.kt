package org.stacksaga.ide.psi

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import org.stacksaga.ide.model.ExecutionRuntime
import org.stacksaga.ide.model.ExecutorCategory
import org.stacksaga.ide.model.TemplateUsageKind

class StackSagaPsiScannerTest : LightJavaCodeInsightFixtureTestCase() {

    override fun setUp() {
        super.setUp()
        addStackSagaApiStubs()
    }

    fun testScannerDiscoversDomainEntitiesExecutorsHooksListenersAndTemplateUsages() {
        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 2, patch = 0),
                name = "OrderDomainEntity"
            )
            public class OrderDomainEntity extends DomainEntity {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order.executors;
            import com.example.order.OrderDomainEntity;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.QueryExecutor;

            @SagaExecutor(executeFor = "user-service", value = "checkUserQuery")
            public class CheckUserQueryExecutor implements QueryExecutor<OrderDomainEntity> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order.executors;
            import com.example.order.OrderDomainEntity;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.annotation.StartPostExecutor;
            import org.stacksaga.api.executor.CommandExecutor;

            @SagaExecutor(executeFor = "payment-service", value = "makePaymentCmd")
            public class MakePaymentCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                @StartPreExecutor(AcquireTokenPreExecutor.class)
                @StartPostExecutor(SendMailPostExecutor.class)
                public Object doRevert(Object ctx, Object mgr) { return null; }
            }
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order.executors;
            import com.example.order.OrderDomainEntity;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PreExecutor;

            @SagaExecutor(executeFor = "auth-service", value = "acquireTokenPre")
            public class AcquireTokenPreExecutor implements PreExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order.executors;
            import com.example.order.OrderDomainEntity;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PostExecutor;

            @SagaExecutor(executeFor = "notification-service", value = "sendMailPost")
            public class SendMailPostExecutor implements PostExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order.executors;
            import com.example.order.OrderDomainEntity;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.ReactiveCommandExecutor;

            @SagaExecutor(executeFor = "inventory-service", value = "reserveInventory")
            public class ReactiveInventoryExecutor implements ReactiveCommandExecutor<OrderDomainEntity> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.listener.TransactionEventListener;

            public class OrderEventListener implements TransactionEventListener<OrderDomainEntity> {}
            """.trimIndent()
        )

        myFixture.addClass(
            """
            package com.example.order;
            import com.example.order.executors.CheckUserQueryExecutor;
            import org.stacksaga.core.SagaTemplate;

            public class OrderController {
                private SagaTemplate<OrderDomainEntity> sagaTemplate;

                public void placeOrder() {
                    sagaTemplate.init(() -> new OrderDomainEntity())
                        .configure(c -> c)
                        .startWith(CheckUserQueryExecutor.class)
                        .fireAndForget()
                        .execute();
                }

                public void webhook(String key) {
                    sagaTemplate.resume(key, null).execute();
                }

                public void status(String txId) {
                    sagaTemplate.getCurrentState(txId).fetch();
                }
            }
            """.trimIndent()
        )

        val models = StackSagaPsiScanner(project).scan()
        assertEquals(1, models.size)

        val order = models.single()
        assertEquals("OrderDomainEntity", order.className)
        assertEquals("OrderDomainEntity", order.sagaName)
        assertEquals("1.2.0", order.version)
        assertTrue(order.hasSagaDomainEntityAnnotation)

        assertEquals(3, order.executors.size)

        val queryExec = order.executors.first { it.className == "CheckUserQueryExecutor" }
        assertEquals(ExecutorCategory.QUERY, queryExec.category)
        assertEquals(ExecutionRuntime.BLOCKING, queryExec.runtime)
        assertEquals("user-service", queryExec.executeFor)
        assertEquals("checkUserQuery", queryExec.beanName)

        val cmdExec = order.executors.first { it.className == "MakePaymentCommandExecutor" }
        assertEquals(ExecutorCategory.COMMAND, cmdExec.category)
        assertEquals(ExecutionRuntime.BLOCKING, cmdExec.runtime)
        assertEquals(listOf("AcquireTokenPreExecutor"), cmdExec.preExecutors.map { it.className })
        assertEquals(listOf("SendMailPostExecutor"), cmdExec.postExecutors.map { it.className })

        val reactiveCmd = order.executors.first { it.className == "ReactiveInventoryExecutor" }
        assertEquals(ExecutorCategory.COMMAND, reactiveCmd.category)
        assertEquals(ExecutionRuntime.REACTIVE, reactiveCmd.runtime)

        assertEquals(1, order.listeners.size)
        assertEquals("OrderEventListener", order.listeners.single().className)

        val usageKinds = order.templateUsages.map { it.usageKind }.toSet()
        assertEquals(
            setOf(TemplateUsageKind.INIT_START, TemplateUsageKind.RESUME, TemplateUsageKind.GET_STATE),
            usageKinds
        )
        val initUsage = order.templateUsages.first { it.usageKind == TemplateUsageKind.INIT_START }
        assertEquals("CheckUserQueryExecutor", initUsage.startExecutorName)
        assertEquals("OrderController", initUsage.enclosingClassName)
        assertEquals("placeOrder", initUsage.enclosingMethodName)
    }

    private fun addStackSagaApiStubs() {
        myFixture.addClass("package org.stacksaga.api; public abstract class DomainEntity {}")
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface SagaDomainEntityVersion {
                int major();
                int minor();
                int patch();
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface SagaDomainEntity {
                SagaDomainEntityVersion version();
                String name();
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface SagaExecutor {
                String executeFor();
                String value();
            }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface StartPreExecutor { Class<?> value(); }
            """.trimIndent()
        )
        myFixture.addClass(
            """
            package org.stacksaga.annotation;
            public @interface StartPostExecutor { Class<?> value(); }
            """.trimIndent()
        )
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface SagaExecutor<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface CommandExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactiveCommandExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface QueryExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactiveQueryExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PreExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactivePreExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PostExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactivePostExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.listener; import org.stacksaga.api.DomainEntity; public interface TransactionEventListener<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.listener; import org.stacksaga.api.DomainEntity; public interface ReactiveTransactionEventListener<DE extends DomainEntity> {}")
        myFixture.addClass(
            """
            package org.stacksaga.core;
            import org.stacksaga.api.DomainEntity;
            import java.util.function.Function;
            import java.util.function.Supplier;
            public interface SagaTemplate<DE extends DomainEntity> {
                ConfigStage<DE> init(Supplier<DE> supplier);
                StateSpec<DE> getCurrentState(String transactionId);
                ResumeSpec<DE> resume(String resumeKey, Object duration);
                interface ConfigStage<DE extends DomainEntity> {
                    StartWithSpec<DE> configure(Function<Object, Object> fn);
                }
                interface StartWithSpec<DE extends DomainEntity> {
                    ExecutionModeSpec<DE> startWith(Class<?> executor);
                }
                interface ExecutionModeSpec<DE extends DomainEntity> {
                    FireSpec fireAndForget();
                }
                interface FireSpec { String execute(); }
                interface StateSpec<DE extends DomainEntity> { Object fetch(); }
                interface ResumeSpec<DE extends DomainEntity> { void execute(); }
            }
            """.trimIndent()
        )
    }
}
