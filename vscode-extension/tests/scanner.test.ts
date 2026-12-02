import { describe, expect, it } from 'vitest';
import { WorkspaceJavaIndex } from '../src/parser/workspaceIndex.js';
import { StackSagaScanner } from '../src/scanner/stackSagaScanner.js';

describe('StackSagaScanner', () => {
  it('discovers DomainEntity, Executors (blocking & reactive), Hooks, Listeners and SagaTemplate usages', () => {
    const index = new WorkspaceJavaIndex();
    index.setInMemoryFiles([
      {
        filePath: '/proj/src/com/example/order/OrderDomainEntity.java',
        sourceText: `
package com.example.order;

import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;

@SagaDomainEntity(
    version = @SagaDomainEntityVersion(major = 2, minor = 1, patch = 0),
    name = "OrderSaga"
)
public class OrderDomainEntity extends DomainEntity {
    public double getAmount() { return 0; }
}
        `,
      },
      {
        filePath: '/proj/src/com/example/order/CheckUserQueryExecutor.java',
        sourceText: `
package com.example.order;

import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;

@SagaExecutor(executeFor = "user-service", value = "checkUser")
public class CheckUserQueryExecutor implements QueryExecutor<OrderDomainEntity> {
    public ProcessStepManager<OrderDomainEntity> doProcess(OrderDomainEntity de, ProcessStepManager<OrderDomainEntity> stepManager) {
        return stepManager.success("USER_OK").asSync().noPause().toNextExecutor(MakePaymentCommandExecutor.class);
    }
}
        `,
      },
      {
        filePath: '/proj/src/com/example/order/MakePaymentCommandExecutor.java',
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
        return stepManager.success("PAID").asSync().noPause().complete();
    }

    @StartPreExecutor(AcquireTokenPreExecutor.class)
    @StartPostExecutor(SendMailPostExecutor.class)
    public Object doRevert(Object ctx, Object mgr) { return mgr; }
}
        `,
      },
      {
        filePath: '/proj/src/com/example/order/AcquireTokenPreExecutor.java',
        sourceText: `
package com.example.order;

import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.PreExecutor;

@SagaExecutor(executeFor = "auth-service", value = "acquireToken")
public class AcquireTokenPreExecutor implements PreExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
        `,
      },
      {
        filePath: '/proj/src/com/example/order/SendMailPostExecutor.java',
        sourceText: `
package com.example.order;

import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.PostExecutor;

@SagaExecutor(executeFor = "mail-service", value = "sendMail")
public class SendMailPostExecutor implements PostExecutor<OrderDomainEntity, MakePaymentCommandExecutor> {}
        `,
      },
      {
        filePath: '/proj/src/com/example/order/OrderEventListener.java',
        sourceText: `
package com.example.order;

import org.stacksaga.api.listener.ReactiveTransactionEventListener;

public class OrderEventListener implements ReactiveTransactionEventListener<OrderDomainEntity> {}
        `,
      },
      {
        filePath: '/proj/src/com/example/order/OrderController.java',
        sourceText: `
package com.example.order;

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

    public void checkStatus() {
        sagaTemplate.getCurrentState("tx-1");
    }
}
        `,
      },
    ]);

    const domains = new StackSagaScanner(index.getTypeResolver()).scan();
    expect(domains).toHaveLength(1);

    const order = domains[0];
    expect(order.className).toBe('OrderDomainEntity');
    expect(order.sagaName).toBe('OrderSaga');
    expect(order.version).toBe('2.1.0');
    expect(order.hasSagaDomainEntityAnnotation).toBe(true);

    expect(order.executors.map((e) => e.className)).toEqual([
      'MakePaymentCommandExecutor',
      'CheckUserQueryExecutor',
    ]);

    const paymentExec = order.executors.find((e) => e.className === 'MakePaymentCommandExecutor')!;
    expect(paymentExec.category).toBe('COMMAND');
    expect(paymentExec.runtime).toBe('BLOCKING');
    expect(paymentExec.executeFor).toBe('payment-service');
    expect(paymentExec.beanName).toBe('makePayment');
    expect(paymentExec.preExecutors.map((p) => p.className)).toEqual(['AcquireTokenPreExecutor']);
    expect(paymentExec.postExecutors.map((p) => p.className)).toEqual(['SendMailPostExecutor']);

    expect(order.listeners).toHaveLength(1);
    expect(order.listeners[0].className).toBe('OrderEventListener');
    expect(order.listeners[0].runtime).toBe('REACTIVE');

    expect(order.templateUsages).toHaveLength(2);
    expect(order.templateUsages[0].usageKind).toBe('INIT_START');
    expect(order.templateUsages[0].startExecutorName).toBe('CheckUserQueryExecutor');
    expect(order.templateUsages[1].usageKind).toBe('GET_STATE');
  });

  it('reflects live dirty-buffer updates via updateFile', () => {
    const index = new WorkspaceJavaIndex();
    index.setInMemoryFiles([
      {
        filePath: '/proj/src/com/example/live/LiveDomain.java',
        sourceText: `
package com.example.live;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;

@SagaDomainEntity(name = "LiveV1", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class LiveDomain extends DomainEntity {}
        `,
      },
    ]);

    let domains = new StackSagaScanner(index.getTypeResolver()).scan();
    expect(domains[0].sagaName).toBe('LiveV1');

    // Simulate unsaved editor edit
    index.updateFile(
      '/proj/src/com/example/live/LiveDomain.java',
      `
package com.example.live;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;

@SagaDomainEntity(name = "LiveV2", version = @SagaDomainEntityVersion(major = 1, minor = 2, patch = 3))
public class LiveDomain extends DomainEntity {}
      `
    );

    domains = new StackSagaScanner(index.getTypeResolver()).scan();
    expect(domains[0].sagaName).toBe('LiveV2');
    expect(domains[0].version).toBe('1.2.3');
  });
});
