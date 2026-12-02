import { describe, expect, it } from 'vitest';
import { StackSagaFlowGraphBuilder } from '../src/flow/flowGraphBuilder.js';
import { WorkspaceJavaIndex } from '../src/parser/workspaceIndex.js';

function buildGraph(files: { filePath: string; sourceText: string }[], domainQName: string) {
  const index = new WorkspaceJavaIndex();
  index.setInMemoryFiles(files);
  const builder = new StackSagaFlowGraphBuilder(index.getTypeResolver());
  return builder.buildForDomainEntity(domainQName)!;
}

describe('StackSagaFlowGraphBuilder', () => {
  it('1. builds flow graph with if/else branches, async pause, hooks, and revertLineNumber', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/OrderDomainEntity.java',
          sourceText: `
package com.example.order;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;

@SagaDomainEntity(version = @SagaDomainEntityVersion(major = 2, minor = 1, patch = 0), name = "OrderDomainEntity")
public class OrderDomainEntity extends DomainEntity {
    public double getAmount() { return 0; }
}
          `,
        },
        {
          filePath: '/proj/CheckUserQueryExecutor.java',
          sourceText: `
package com.example.order;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;

@SagaExecutor(executeFor = "user-service", value = "checkUser")
public class CheckUserQueryExecutor implements QueryExecutor<OrderDomainEntity> {
    public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
        if (de.getAmount() > 1000) {
            return stepManager.success("HIGH_VALUE_ORDER").asSync().noPause().toNextExecutor(FraudReviewCommandExecutor.class);
        } else {
            return stepManager.success("STANDARD_ORDER").asSync().noPause().toNextExecutor(MakePaymentCommandExecutor.class);
        }
    }
}
          `,
        },
        {
          filePath: '/proj/FraudReviewCommandExecutor.java',
          sourceText: `
package com.example.order;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;

@SagaExecutor(executeFor = "fraud-service", value = "fraudReview")
public class FraudReviewCommandExecutor implements CommandExecutor<OrderDomainEntity> {
    public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
        return stepManager.success("FRAUD_DISPATCHED").asAsync().invoker(k -> {}, null, Exception.class).pauseUntilResume(null).resumeToNextExecutor(MakePaymentCommandExecutor.class);
    }
}
          `,
        },
        {
          filePath: '/proj/MakePaymentCommandExecutor.java',
          sourceText: `
package com.example.order;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.annotation.StartPreExecutor;
import org.stacksaga.annotation.StartPostExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;

@SagaExecutor(executeFor = "payment-service", value = "makePayment")
public class MakePaymentCommandExecutor implements CommandExecutor<OrderDomainEntity> {
    public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
        return stepManager.success("PAYMENT_COMPLETED").asSync().noPause().complete();
    }

    @StartPreExecutor(AcquireTokenPreExecutor.class)
    @StartPostExecutor(SendMailPostExecutor.class)
    public Object doRevert(Object ctx, Object mgr) { return mgr; }
}
          `,
        },
        {
          filePath: '/proj/AcquireTokenPreExecutor.java',
          sourceText: `
package com.example.order;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.PreExecutor;
@SagaExecutor(executeFor = "auth-service", value = "acquireToken")
public class AcquireTokenPreExecutor implements PreExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
          `,
        },
        {
          filePath: '/proj/SendMailPostExecutor.java',
          sourceText: `
package com.example.order;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.PostExecutor;
@SagaExecutor(executeFor = "mail-service", value = "sendMail")
public class SendMailPostExecutor implements PostExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
          `,
        },
        {
          filePath: '/proj/PlaceOrderHandler.java',
          sourceText: `
package com.example.order;
import org.stacksaga.core.SagaTemplate;
public class PlaceOrderHandler {
    private SagaTemplate<OrderDomainEntity> sagaTemplate;
    public void placeOrder() {
        sagaTemplate.init(() -> new OrderDomainEntity()).configure(c -> c).startWith(CheckUserQueryExecutor.class).fireAndForget().execute();
    }
}
          `,
        },
      ],
      'com.example.order.OrderDomainEntity'
    );

    expect(graph.domainEntityName).toBe('OrderDomainEntity');
    expect(graph.version).toBe('2.1.0');

    const kinds = Object.fromEntries(graph.nodes.map((n) => [n.label, n.kind]));
    expect(kinds['PlaceOrderHandler.placeOrder()']).toBe('START_ENTRY');
    expect(kinds['CheckUserQueryExecutor']).toBe('QUERY_EXECUTOR');
    expect(kinds['FraudReviewCommandExecutor']).toBe('COMMAND_EXECUTOR');
    expect(kinds['MakePaymentCommandExecutor']).toBe('COMMAND_EXECUTOR');
    expect(kinds['COMPLETED']).toBe('TERMINAL_COMPLETED');

    const ifEdge = graph.edges.find((e) => e.eventName === 'HIGH_VALUE_ORDER')!;
    expect(ifEdge.conditionLabel).toBe('de.getAmount() > 1000');
    expect(ifEdge.targetId).toBe('exec:com.example.order.FraudReviewCommandExecutor');
    expect(ifEdge.executionMode).toBe('SYNC_CONTINUOUS');

    const elseEdge = graph.edges.find((e) => e.eventName === 'STANDARD_ORDER')!;
    expect(elseEdge.conditionLabel).toBe('else');
    expect(elseEdge.targetId).toBe('exec:com.example.order.MakePaymentCommandExecutor');

    const asyncEdge = graph.edges.find((e) => e.eventName === 'FRAUD_DISPATCHED')!;
    expect(asyncEdge.executionMode).toBe('ASYNC_PAUSED');
    expect(asyncEdge.isPauseResumeTransition).toBe(true);

    const payNode = graph.nodes.find((n) => n.label === 'MakePaymentCommandExecutor')!;
    expect(payNode.preHooks.map((h) => h.className)).toEqual(['AcquireTokenPreExecutor']);
    expect(payNode.postHooks.map((h) => h.className)).toEqual(['SendMailPostExecutor']);
    expect(payNode.revertLineNumber).toBeGreaterThan(payNode.lineNumber);
  });

  it('2. builds flow graph with classic switch case conditions and fall-through', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/BillingDomain.java',
          sourceText: `
package com.example.billing;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0), name = "BillingDomain")
public class BillingDomain extends DomainEntity { public int getTier() { return 1; } }
          `,
        },
        {
          filePath: '/proj/RouteByTierExecutor.java',
          sourceText: `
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
          `,
        },
        {
          filePath: '/proj/TierOneExecutor.java',
          sourceText: `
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
          `,
        },
      ],
      'com.example.billing.BillingDomain'
    );

    const switchEdges = graph.edges.filter(
      (e) => e.sourceId === 'exec:com.example.billing.RouteByTierExecutor'
    );
    expect(switchEdges).toHaveLength(3);
    expect(switchEdges.map((e) => e.conditionLabel)).toEqual(['case 1', 'case 2', 'default']);
    expect(switchEdges.every((e) => e.switchExpression === 'de.getTier()')).toBe(true);
  });

  it('3. blocks flow graph with empty nodes/edges on validation errors', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/BrokenDomain.java',
          sourceText: `
package com.example.broken;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0), name = "BrokenDomain")
public class BrokenDomain extends DomainEntity { public boolean isReady() { return false; } }
          `,
        },
        {
          filePath: '/proj/FirstExecutor.java',
          sourceText: `
package com.example.broken;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "svc", value = "sharedName")
public class FirstExecutor implements CommandExecutor<BrokenDomain> {
    public ProcessStepManager<BrokenDomain> doProcess(BrokenDomain de, ProcessStepManager<BrokenDomain> stepManager) {
        if (de.isReady()) {
            return stepManager.success("OK").asSync().noPause().complete();
        } else {
            return null;
        }
    }
}
          `,
        },
      ],
      'com.example.broken.BrokenDomain'
    );

    expect(graph.nodes).toEqual([]);
    expect(graph.edges).toEqual([]);
    expect(graph.validationIssues.some((i) => i.code === 'NULL_RETURN_IN_DOPROCESS')).toBe(true);
  });

  it('4. detects compensateThisStep(true) on self failure', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/CompDomain.java',
          sourceText: `
package com.example.comp;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "CompDomain", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class CompDomain extends DomainEntity { public boolean shouldFailSelf() { return false; } }
          `,
        },
        {
          filePath: '/proj/SelfCompCommandExecutor.java',
          sourceText: `
package com.example.comp;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
import org.stacksaga.exception.execution.NonRetryableExecutorException;
@SagaExecutor(executeFor = "payment-service", value = "selfCompExec")
public class SelfCompCommandExecutor implements CommandExecutor<CompDomain> {
    public ProcessStepManager<CompDomain> doProcess(CompDomain de, ProcessStepManager<CompDomain> stepManager) {
        if (de.shouldFailSelf()) {
            throw NonRetryableExecutorException.buildWith(new RuntimeException("fail")).compensateThisStep(true).build();
        }
        return stepManager.success("PAID").asSync().noPause().complete();
    }
    public Object doRevert(Object ctx, Object mgr) { return mgr; }
}
          `,
        },
      ],
      'com.example.comp.CompDomain'
    );

    const node = graph.nodes.find((n) => n.label === 'SelfCompCommandExecutor')!;
    expect(node.compensateOnSelfFailure).toBe(true);
  });

  it('5. extracts Pre and Post hook conditional branching with switch & if/else', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/HookBranchDomain.java',
          sourceText: `
package com.example.hookbranch;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "HookBranchDomain", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class HookBranchDomain extends DomainEntity {
    public boolean needsExtraAuth() { return true; }
    public String auditLevel() { return "FULL"; }
}
          `,
        },
        {
          filePath: '/proj/BranchPayCommandExecutor.java',
          sourceText: `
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
          `,
        },
        {
          filePath: '/proj/FirstPreHook.java',
          sourceText: `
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
          `,
        },
        {
          filePath: '/proj/SecondPreHook.java',
          sourceText: `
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
          `,
        },
        {
          filePath: '/proj/FirstPostHook.java',
          sourceText: `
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
          `,
        },
        {
          filePath: '/proj/SecondPostHook.java',
          sourceText: `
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
          `,
        },
      ],
      'com.example.hookbranch.HookBranchDomain'
    );

    const cmdNode = graph.nodes.find((n) => n.label === 'BranchPayCommandExecutor')!;
    expect(cmdNode.preHooks.map((h) => h.className)).toEqual(['FirstPreHook', 'SecondPreHook']);
    expect(cmdNode.postHooks.map((h) => h.className)).toEqual(['FirstPostHook', 'SecondPostHook']);

    const firstPre = cmdNode.preHooks[0];
    expect(firstPre.transitions).toHaveLength(2);
    expect(firstPre.transitions[0].conditionLabel).toBe('de.needsExtraAuth()');
    expect(firstPre.transitions[0].targetHookId).toBe('PRE:com.example.hookbranch.SecondPreHook');
    expect(firstPre.transitions[1].conditionLabel).toBe('else');
    expect(firstPre.transitions[1].isToDefaultExecutor).toBe(true);

    const firstPost = cmdNode.postHooks[0];
    expect(firstPost.transitions).toHaveLength(2);
    expect(firstPost.transitions[0].conditionLabel).toBe('case "FULL"');
    expect(firstPost.transitions[0].switchExpression).toBe('de.auditLevel()');
    expect(firstPost.transitions[1].conditionLabel).toBe('default');
    expect(firstPost.transitions[1].isToDefaultExecutor).toBe(true);
  });

  it('6. models throw NonRetryableExecutorException in doProcess() as terminal:ROLLBACK with nested conditionParts', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/FailBranchDomain.java',
          sourceText: `
package com.example.failbranch;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "FailBranchDomain", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class FailBranchDomain extends DomainEntity {
    public boolean allowPayment() { return false; }
    public boolean isUserValidated() { return true; }
}
          `,
        },
        {
          filePath: '/proj/AlwaysFailCommandExecutor.java',
          sourceText: `
package com.example.failbranch;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
import org.stacksaga.exception.execution.NonRetryableExecutorException;
@SagaExecutor(executeFor = "billing-service", value = "alwaysFailCommand")
public class AlwaysFailCommandExecutor implements CommandExecutor<FailBranchDomain> {
    public ProcessStepManager<FailBranchDomain> doProcess(FailBranchDomain de, ProcessStepManager<FailBranchDomain> stepManager) {
        throw NonRetryableExecutorException.buildWith(new RuntimeException("blocked")).withEvent("BLOCKED_STEP").compensateThisStep(false).build();
    }
    public Object doRevert(Object ctx, Object mgr) { return mgr; }
}
          `,
        },
        {
          filePath: '/proj/BranchPayCommandExecutor.java',
          sourceText: `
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
            throw NonRetryableExecutorException.buildWith(new RuntimeException("insufficient")).withEvent("PAYMENT_DECLINED").compensateThisStep(true).build();
        }
    }
    public Object doRevert(Object ctx, Object mgr) { return mgr; }
}
          `,
        },
        {
          filePath: '/proj/FailController.java',
          sourceText: `
package com.example.failbranch;
import org.stacksaga.core.SagaTemplate;
public class FailController {
    private SagaTemplate<FailBranchDomain> sagaTemplate;
    public void start() {
        sagaTemplate.init(() -> new FailBranchDomain()).configure(c -> c).startWith(BranchPayCommandExecutor.class).fireAndForget().execute();
    }
}
          `,
        },
      ],
      'com.example.failbranch.FailBranchDomain'
    );

    expect(graph.validationIssues.filter((i) => i.severity === 'ERROR')).toHaveLength(0);

    const nextEdge = graph.edges.find((e) => e.eventName === 'VERIFIED_NEXT')!;
    expect(nextEdge.conditionParts).toEqual(['de.allowPayment()', 'de.isUserValidated()']);

    const paidEdge = graph.edges.find((e) => e.eventName === 'PAID')!;
    expect(paidEdge.conditionParts).toEqual(['de.allowPayment()', 'else']);

    const failEdge = graph.edges.find((e) => e.isFailureTransition && e.sourceId.includes('BranchPayCommandExecutor'))!;
    expect(failEdge.targetId).toBe('terminal:ROLLBACK');
    expect(failEdge.eventName).toBe('PAYMENT_DECLINED');
    expect(failEdge.compensateThisStep).toBe(true);
    expect(failEdge.conditionParts).toEqual(['else']);
  });

  it('7. discovers SagaTemplate.init().startWith() when passed as method parameter or with semicolons inside init lambda', () => {
    const graph = buildGraph(
      [
        {
          filePath: '/proj/ParamDomain.java',
          sourceText: `
package com.example.param;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "ParamDomain", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class ParamDomain extends DomainEntity {}
          `,
        },
        {
          filePath: '/proj/StartExec.java',
          sourceText: `
package com.example.param;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "svc", value = "startExec")
public class StartExec implements CommandExecutor<ParamDomain> {
    public ProcessStepManager<ParamDomain> doProcess(ParamDomain de, ProcessStepManager<ParamDomain> sm) {
        return sm.success("DONE").asSync().noPause().complete();
    }
    public Object doRevert(Object ctx, Object mgr) { return mgr; }
}
          `,
        },
        {
          filePath: '/proj/ParamController.java',
          sourceText: `
package com.example.param;
import org.stacksaga.core.SagaTemplate;
public class ParamController {
    public void trigger(SagaTemplate<ParamDomain> sagaTemplate) {
        sagaTemplate.init(() -> {
            ParamDomain d = new ParamDomain();
            return d;
        }).startWith(StartExec.class).fireAndForget().execute();
    }
}
          `,
        },
      ],
      'com.example.param.ParamDomain'
    );

    const startNode = graph.nodes.find((n) => n.kind === 'START_ENTRY');
    expect(startNode).toBeDefined();
    expect(startNode!.label).toBe('ParamController.trigger()');
  });
});
