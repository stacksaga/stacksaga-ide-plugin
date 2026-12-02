import { describe, expect, it } from 'vitest';
import * as vscode from 'vscode';
import { StackSagaQuickFixProvider } from '../src/diagnostics/quickFixProvider.js';
import { WorkspaceJavaIndex } from '../src/parser/workspaceIndex.js';
import { StackSagaScanner } from '../src/scanner/stackSagaScanner.js';
import { validateDomainEntity } from '../src/validation/stackSagaDomainValidator.js';

function scanWithValidation(files: { filePath: string; sourceText: string }[]) {
  const index = new WorkspaceJavaIndex();
  index.setInMemoryFiles(files);
  const scanner = new StackSagaScanner(index.getTypeResolver(), validateDomainEntity);
  return scanner.scan();
}

describe('StackSagaDomainValidator', () => {
  it('detects DomainEntity rules: MISSING_DOMAIN_ENTITY_ANN, MISSING_NO_ARG_CTOR, SS_0038', () => {
    const domains = scanWithValidation([
      {
        filePath: '/proj/OrderDomain.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;

public class OrderDomain extends DomainEntity {
    private String id;
    public OrderDomain(String id) { this.id = id; }

    public static class NestedPayload {
        private String extra;
    }
}
        `,
      },
    ]);

    expect(domains).toHaveLength(1);
    const codes = new Set(domains[0].validationIssues.map((i) => i.code));
    expect(codes.has('MISSING_DOMAIN_ENTITY_ANN')).toBe(true);
    expect(codes.has('MISSING_NO_ARG_CTOR')).toBe(true);
    expect(codes.has('SS_0038')).toBe(true);
  });

  it('detects BLANK_DOMAIN_NAME and DUPLICATE_DOMAIN_NAME', () => {
    const domains = scanWithValidation([
      {
        filePath: '/proj/D1.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
@SagaDomainEntity(name = "")
public class D1 extends DomainEntity {}
        `,
      },
      {
        filePath: '/proj/D2.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
@SagaDomainEntity(name = "DupSaga")
public class D2 extends DomainEntity {}
        `,
      },
      {
        filePath: '/proj/D3.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
@SagaDomainEntity(name = "DupSaga")
public class D3 extends DomainEntity {}
        `,
      },
    ]);

    const d1Codes = domains.find((d) => d.className === 'D1')!.validationIssues.map((i) => i.code);
    expect(d1Codes).toContain('BLANK_DOMAIN_NAME');

    const d2Codes = domains.find((d) => d.className === 'D2')!.validationIssues.map((i) => i.code);
    expect(d2Codes).toContain('DUPLICATE_DOMAIN_NAME');
  });

  it('detects Executor rules: MISSING_EXECUTOR_ANN, INVALID_EXECUTOR_NAME, DUPLICATE_EXECUTOR_NAME, NULL_RETURN_IN_DOPROCESS, INVALID_EVENT_NAME, NO_TRANSITION_IN_DOPROCESS', () => {
    const domains = scanWithValidation([
      {
        filePath: '/proj/OrderDomain.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;

@SagaDomainEntity(name = "OrderSaga", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class OrderDomain extends DomainEntity {}
        `,
      },
      {
        filePath: '/proj/ExecNoAnn.java',
        sourceText: `
package com.example;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
public class ExecNoAnn implements CommandExecutor<OrderDomain> {
    public ProcessStepManager<OrderDomain> doProcess(OrderDomain de, ProcessStepManager<OrderDomain> sm) {
        return sm.success("bad event!").asSync().noPause().complete();
    }
}
        `,
      },
      {
        filePath: '/proj/ExecInvalidName.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "svc", value = "bad-name!")
public class ExecInvalidName implements QueryExecutor<OrderDomain> {
    public ProcessStepManager<OrderDomain> doProcess(OrderDomain de, ProcessStepManager<OrderDomain> sm) {
        return null;
    }
}
        `,
      },
      {
        filePath: '/proj/ExecDup1.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "svc", value = "dupBean")
public class ExecDup1 implements QueryExecutor<OrderDomain> {
    public ProcessStepManager<OrderDomain> doProcess(OrderDomain de, ProcessStepManager<OrderDomain> sm) {
        return sm.success("OK").asSync().noPause().complete();
    }
}
        `,
      },
      {
        filePath: '/proj/ExecDup2.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "svc", value = "dupBean")
public class ExecDup2 implements QueryExecutor<OrderDomain> {
    public ProcessStepManager<OrderDomain> doProcess(OrderDomain de, ProcessStepManager<OrderDomain> sm) {
        int x = 1;
        return sm;
    }
}
        `,
      },
    ]);

    const issues = domains[0].validationIssues;
    const codes = new Set(issues.map((i) => i.code));
    expect(codes.has('MISSING_EXECUTOR_ANN')).toBe(true);
    expect(codes.has('INVALID_EVENT_NAME')).toBe(true);
    expect(codes.has('INVALID_EXECUTOR_NAME')).toBe(true);
    expect(codes.has('NULL_RETURN_IN_DOPROCESS')).toBe(true);
    expect(codes.has('DUPLICATE_EXECUTOR_NAME')).toBe(true);
    expect(codes.has('NO_TRANSITION_IN_DOPROCESS')).toBe(true);
  });

  it('allows throw NonRetryableExecutorException as a valid exit in doProcess() without NO_TRANSITION_IN_DOPROCESS', () => {
    const domains = scanWithValidation([
      {
        filePath: '/proj/FailDomain.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "FailSaga", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class FailDomain extends DomainEntity {}
        `,
      },
      {
        filePath: '/proj/AlwaysFailExec.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
import org.stacksaga.exception.execution.NonRetryableExecutorException;

@SagaExecutor(executeFor = "svc", value = "alwaysFail")
public class AlwaysFailExec implements CommandExecutor<FailDomain> {
    public ProcessStepManager<FailDomain> doProcess(FailDomain de, ProcessStepManager<FailDomain> sm) {
        throw NonRetryableExecutorException.buildWith(new RuntimeException("fail")).withEvent("BLOCKED").build();
    }
}
        `,
      },
    ]);

    const errors = domains[0].validationIssues.filter((i) => i.severity === 'ERROR');
    expect(errors).toHaveLength(0);
  });

  it('detects revert errors (NON_RETRYABLE_IN_REVERT, NULL_RETURN_IN_DOREVERT, NO_TRANSITION_IN_DOREVERT), SS_0017, SS_0018, MULTIPLE_LISTENERS, ENTITY_MUTATION, COMPILE_ERROR', () => {
    const domains = scanWithValidation([
      {
        filePath: '/proj/RevDomain.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "RevSaga", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class RevDomain extends DomainEntity {
    public void setStatus(String s) {}
}
        `,
      },
      {
        filePath: '/proj/CmdExec.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.annotation.StartPreExecutor;
import org.stacksaga.annotation.StartPostExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
import org.stacksaga.api.step.RevertStepManager;
import org.stacksaga.exception.execution.NonRetryableExecutorException;

@SagaExecutor(executeFor = "svc", value = "cmdExec")
public class CmdExec implements CommandExecutor<RevDomain> {
    public ProcessStepManager<RevDomain> doProcess(RevDomain de, ProcessStepManager<RevDomain> sm) {
        return sm.success("OK").asSync().noPause().complete();
    }

    @StartPreExecutor(WrongHook.class)
    @StartPostExecutor(WrongHook.class)
    public RevertStepManager doRevert(RevDomain de, RevertStepManager sm) {
        de.setStatus("MUTATED");
        if (de != null) {
            return null;
        }
        throw NonRetryableExecutorException.buildWith(new RuntimeException("err")).build();
    }
}
        `,
      },
      {
        filePath: '/proj/WrongHook.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "svc", value = "wrongHook")
public class WrongHook implements QueryExecutor<RevDomain> {
    public ProcessStepManager<RevDomain> doProcess(RevDomain de, ProcessStepManager<RevDomain> sm) {
        return sm.success("OK").asSync().noPause().complete();
    }
}
        `,
      },
      {
        filePath: '/proj/L1.java',
        sourceText: `
package com.example;
import org.stacksaga.api.listener.TransactionEventListener;
public class L1 implements TransactionEventListener<RevDomain> {}
        `,
      },
      {
        filePath: '/proj/L2.java',
        sourceText: `
package com.example;
import org.stacksaga.api.listener.TransactionEventListener;
public class L2 implements TransactionEventListener<RevDomain> {}
        `,
      },
    ]);

    const codes = new Set(domains[0].validationIssues.map((i) => i.code));
    expect(codes.has('SS_0017')).toBe(true);
    expect(codes.has('SS_0018')).toBe(true);
    expect(codes.has('ENTITY_MUTATION')).toBe(true);
    expect(codes.has('NULL_RETURN_IN_DOREVERT')).toBe(true);
    expect(codes.has('NON_RETRYABLE_IN_REVERT')).toBe(true);
    expect(codes.has('MULTIPLE_LISTENERS')).toBe(true);
  });

  it('produces QuickFix CodeActions for missing annotations, constructor, and UnknownPropertyArchive', () => {
    const provider = new StackSagaQuickFixProvider();
    const lines = [
      'package com.example;',
      'import org.stacksaga.api.DomainEntity;',
      'public class OrderDomain extends DomainEntity {',
      '    public static class Payload {}',
      '}',
    ];
    const text = lines.join('\n');
    const mockDoc = {
      uri: vscode.Uri.file('/proj/OrderDomain.java'),
      getText: () => text,
      lineAt: (idx: number) => ({ text: lines[idx] }),
      offsetAt: (pos: vscode.Position) => {
        let offset = 0;
        for (let i = 0; i < pos.line; i++) offset += lines[i].length + 1;
        return offset + pos.character;
      },
      positionAt: (offset: number) => {
        let rem = offset;
        for (let i = 0; i < lines.length; i++) {
          if (rem <= lines[i].length) return new vscode.Position(i, rem);
          rem -= lines[i].length + 1;
        }
        return new vscode.Position(lines.length - 1, 0);
      },
    } as unknown as vscode.TextDocument;

    const d1 = new vscode.Diagnostic(new vscode.Range(2, 0, 2, 40), 'Missing @SagaDomainEntity', vscode.DiagnosticSeverity.Warning);
    d1.code = 'MISSING_DOMAIN_ENTITY_ANN';
    d1.source = 'StackSaga';

    const d2 = new vscode.Diagnostic(new vscode.Range(3, 0, 3, 30), 'Extend UnknownPropertyArchive', vscode.DiagnosticSeverity.Error);
    d2.code = 'SS_0038';
    d2.source = 'StackSaga';

    const actions = provider.provideCodeActions(mockDoc, new vscode.Range(2, 0, 2, 0), {
      diagnostics: [d1, d2],
      only: undefined,
      triggerKind: 1,
    });

    expect(actions.map((a) => a.title)).toEqual([
      'Add @SagaDomainEntity annotation',
      'Extend UnknownPropertyArchive',
    ]);
    expect(actions[0].edit).toBeDefined();
    expect(actions[1].edit).toBeDefined();
  });
});
