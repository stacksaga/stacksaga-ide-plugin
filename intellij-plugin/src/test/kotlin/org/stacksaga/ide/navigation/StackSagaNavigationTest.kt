package org.stacksaga.ide.navigation

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import org.stacksaga.ide.icons.StackSagaClassIconProvider
import org.stacksaga.ide.icons.StackSagaIcons

class StackSagaNavigationTest : LightJavaCodeInsightFixtureTestCase() {

    override fun setUp() {
        super.setUp()
        addStackSagaApiStubs()
    }

    fun testClassIconProviderAndBidirectionalGutterMarkers() {
        val domainClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.DomainEntity;
            import org.stacksaga.annotation.SagaDomainEntity;
            import org.stacksaga.annotation.SagaDomainEntityVersion;

            @SagaDomainEntity(
                version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0),
                name = "OrderDomainEntity"
            )
            public class OrderDomainEntity extends DomainEntity {}
            """.trimIndent()
        )

        val queryClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.QueryExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "user-service", value = "checkUser")
            public class CheckUserQueryExecutor implements QueryExecutor<OrderDomainEntity> {
                public ProcessStepManager<OrderDomainEntity> doProcess(Object ctx, ProcessStepManager<OrderDomainEntity> stepManager) {
                    return stepManager.success("OK").asSync().noPause().toNextExecutor(MakePaymentCommandExecutor.class);
                }
            }
            """.trimIndent()
        )

        val cmdClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.annotation.StartPreExecutor;
            import org.stacksaga.annotation.StartPostExecutor;
            import org.stacksaga.api.executor.CommandExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "payment-service", value = "makePayment")
            public class MakePaymentCommandExecutor implements CommandExecutor<OrderDomainEntity> {
                public ProcessStepManager<OrderDomainEntity> doProcess(Object ctx, ProcessStepManager<OrderDomainEntity> stepManager) {
                    return stepManager.success("PAID").asSync().pauseUntilResume(null).resumeToComplete();
                }

                @StartPreExecutor(AcquireTokenPreExecutor.class)
                @StartPostExecutor(SendMailPostExecutor.class)
                public Object doRevert(Object ctx, Object mgr) { return null; }
            }
            """.trimIndent()
        )

        val preClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PreExecutor;

            @SagaExecutor(executeFor = "auth-service", value = "acquireToken")
            public class AcquireTokenPreExecutor implements PreExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        val postClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.PostExecutor;

            @SagaExecutor(executeFor = "mail-service", value = "sendMail")
            public class SendMailPostExecutor implements PostExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
            """.trimIndent()
        )

        val listenerClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.api.listener.TransactionEventListener;

            public class OrderListener implements TransactionEventListener<OrderDomainEntity> {}
            """.trimIndent()
        )

        val controllerClass = myFixture.addClass(
            """
            package com.example.order;
            import org.stacksaga.core.SagaTemplate;

            public class OrderController {
                private SagaTemplate<OrderDomainEntity> sagaTemplate;

                public void start() {
                    sagaTemplate.init(() -> new OrderDomainEntity())
                        .configure(c -> c)
                        .startWith(CheckUserQueryExecutor.class)
                        .fireAndForget()
                        .execute();
                }

                public void resumeOrder(String key) {
                    sagaTemplate.resume(key, null).execute();
                }
            }
            """.trimIndent()
        )

        // 1. IconProvider applies official StackSaga icon to DomainEntity and category icons to Executors
        val iconProvider = StackSagaClassIconProvider()
        assertEquals(StackSagaIcons.DomainEntity, iconProvider.getIcon(domainClass, 0))
        assertEquals(StackSagaIcons.DomainEntity, iconProvider.getIcon(domainClass.containingFile, 0))
        assertEquals(StackSagaIcons.CommandExecutor, iconProvider.getIcon(cmdClass, 0))
        assertEquals(StackSagaIcons.CommandExecutor, iconProvider.getIcon(cmdClass.containingFile, 0))
        assertEquals(StackSagaIcons.QueryExecutor, iconProvider.getIcon(queryClass, 0))
        assertEquals(StackSagaIcons.PreExecutor, iconProvider.getIcon(preClass, 0))
        assertEquals(StackSagaIcons.PostExecutor, iconProvider.getIcon(postClass, 0))
        assertEquals(StackSagaIcons.Listener, iconProvider.getIcon(listenerClass, 0))
        assertEquals(StackSagaIcons.Listener, iconProvider.getIcon(listenerClass.containingFile, 0))
        assertNull(iconProvider.getIcon(controllerClass, 0))

        // 2. DomainEntity gutter marker links to executors, listeners & template usages
        myFixture.configureFromExistingVirtualFile(domainClass.containingFile.virtualFile)
        val domainGutters = myFixture.findAllGutters()
        assertEquals(1, domainGutters.size)
        assertEquals(StackSagaIcons.DomainEntity, domainGutters.single().icon)
        val domainTargets = resolveTargets(domainGutters.single())
        assertTrue(domainTargets.containsAll(listOf(queryClass, cmdClass, preClass, postClass, listenerClass)))

        // 3. QueryExecutor gutter has class marker + toNextExecutor(MakePaymentCommandExecutor) marker
        myFixture.configureFromExistingVirtualFile(queryClass.containingFile.virtualFile)
        val queryGutters = myFixture.findAllGutters()
        assertTrue(queryGutters.any { it.icon == StackSagaIcons.QueryExecutor && resolveTargets(it).contains(domainClass) })
        assertTrue(queryGutters.any { it.icon == StackSagaIcons.CommandExecutor && resolveTargets(it).contains(cmdClass) })

        // 4. CommandExecutor gutter has class marker + @StartPreExecutor + @StartPostExecutor
        myFixture.configureFromExistingVirtualFile(cmdClass.containingFile.virtualFile)
        val cmdGutters = myFixture.findAllGutters()
        assertTrue(cmdGutters.any { it.icon == StackSagaIcons.CommandExecutor && resolveTargets(it).contains(domainClass) })
        assertTrue(cmdGutters.any { it.icon == StackSagaIcons.PreExecutor && resolveTargets(it).contains(preClass) })
        assertTrue(cmdGutters.any { it.icon == StackSagaIcons.PostExecutor && resolveTargets(it).contains(postClass) })

        // 5. PreExecutor navigates back to Host CommandExecutor's doRevert() and DomainEntity
        myFixture.configureFromExistingVirtualFile(preClass.containingFile.virtualFile)
        val preTargets = resolveTargets(myFixture.findAllGutters().single { it.icon == StackSagaIcons.PreExecutor })
        assertTrue(preTargets.contains(domainClass))
        assertTrue(preTargets.any { it is PsiMethod && it.name == "doRevert" && it.containingClass == cmdClass })

        // 6. Controller SagaTemplate gutters (init, startWith, resume -> pausable executor)
        myFixture.configureFromExistingVirtualFile(controllerClass.containingFile.virtualFile)
        val controllerGutters = myFixture.findAllGutters()
        assertTrue(controllerGutters.any { resolveTargets(it).contains(queryClass) })
        assertTrue(controllerGutters.any { resolveTargets(it).contains(cmdClass) })
    }

    fun testCollapsesMultiLineCallSnippetsIntoCleanSingleLine() {
        val multiLine = """
            stepManager
                    .success("VALIDATED_USER")
                    .asSync()
                    .noPause()
                    .toNextExecutor(ReserveOrderExecutor.class)
        """.trimIndent()
        val formatted = StackSagaLineMarkerProvider.formatSingleLineSnippet(multiLine)
        assertFalse("Formatted snippet must not contain newlines: $formatted", formatted.contains('\n'))
        assertFalse("Formatted snippet must not contain double spaces: $formatted", formatted.contains("  "))
        assertEquals(
            "stepManager.success(\"VALIDATED_USER\").asSync().noPause().toNextExecutor(ReserveOrderExecutor.class)",
            formatted
        )

        val domainClass = myFixture.addClass("package com.example.nav; import org.stacksaga.api.DomainEntity; public class NavDomain extends DomainEntity {}")
        val cmdTarget = myFixture.addClass("package com.example.nav; import org.stacksaga.annotation.SagaExecutor; import org.stacksaga.api.executor.CommandExecutor; @SagaExecutor(executeFor = \"s\", value = \"t\") public class TargetCmd implements CommandExecutor<NavDomain> {}")
        val caller = myFixture.addClass(
            """
            package com.example.nav;
            import org.stacksaga.annotation.SagaExecutor;
            import org.stacksaga.api.executor.QueryExecutor;
            import org.stacksaga.api.step.ProcessStepManager;

            @SagaExecutor(executeFor = "u", value = "c")
            public class CallerQuery implements QueryExecutor<NavDomain> {
                public ProcessStepManager<NavDomain> doProcess(ProcessStepManager<NavDomain> stepManager) {
                    return stepManager
                            .success("OK")
                            .asSync()
                            .noPause()
                            .toNextExecutor(TargetCmd.class);
                }
            }
            """.trimIndent()
        )
        val callExpr = com.intellij.psi.util.PsiTreeUtil.findChildOfType(caller, com.intellij.psi.PsiMethodCallExpression::class.java)!!
        val presentation = StackSagaLineMarkerProvider.StackSagaNavigationTargetRenderer().getPresentation(callExpr)
        assertFalse(presentation.presentableText.contains('\n'))
        assertFalse(presentation.presentableText.contains("  "))
        assertEquals("(in CallerQuery.doProcess())", presentation.containerText)
        assertEquals("NavDomain", StackSagaLineMarkerProvider.StackSagaNavigationTargetRenderer().getPresentation(domainClass).presentableText)
        assertNotNull(cmdTarget)
    }

    private fun resolveTargets(gutter: com.intellij.codeInsight.daemon.GutterMark): List<PsiElement> {
        val renderer = gutter as? com.intellij.codeInsight.daemon.LineMarkerInfo.LineMarkerGutterIconRenderer<*> ?: return emptyList()
        val info = renderer.lineMarkerInfo as? RelatedItemLineMarkerInfo<*> ?: return emptyList()
        return info.createGotoRelatedItems().mapNotNull { it.element }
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
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactiveQueryExecutor<DE extends DomainEntity> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PreExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactivePreExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface PostExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.executor; import org.stacksaga.api.DomainEntity; public interface ReactivePostExecutor<DE extends DomainEntity, E> extends SagaExecutor<DE> {}")
        myFixture.addClass("package org.stacksaga.api.listener; import org.stacksaga.api.DomainEntity; public interface TransactionEventListener<DE extends DomainEntity> {}")
        myFixture.addClass("package org.stacksaga.api.listener; import org.stacksaga.api.DomainEntity; public interface ReactiveTransactionEventListener<DE extends DomainEntity> {}")
        myFixture.addClass(
            """
            package org.stacksaga.api.step;
            import org.stacksaga.api.DomainEntity;
            public interface ProcessStepManager<DE extends DomainEntity> {
                ExecutionModeStage<DE> success(String event);
                interface ExecutionModeStage<DE extends DomainEntity> { LifecycleStage<DE> asSync(); }
                interface LifecycleStage<DE extends DomainEntity> {
                    ContinuousRoutingStage<DE> noPause();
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
                StateSpec<DE> getCurrentState(String transactionId);
                ResumeSpec<DE> resume(String resumeKey, Object duration);
                interface ConfigStage<DE extends DomainEntity> { StartWithSpec<DE> configure(Function<Object, Object> fn); }
                interface StartWithSpec<DE extends DomainEntity> { ExecutionModeSpec<DE> startWith(Class<?> executor); }
                interface ExecutionModeSpec<DE extends DomainEntity> { FireSpec fireAndForget(); }
                interface FireSpec { String execute(); }
                interface StateSpec<DE extends DomainEntity> { Object fetch(); }
                interface ResumeSpec<DE extends DomainEntity> { void execute(); }
            }
            """.trimIndent()
        )
    }
}
