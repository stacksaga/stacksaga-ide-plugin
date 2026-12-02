import { describe, expect, it } from 'vitest';
import * as vscode from 'vscode';
import {
  formatSingleLineSnippet,
  StackSagaCodeLensProvider,
} from '../src/navigation/codeLensProvider.js';
import { StackSagaDefinitionProvider } from '../src/navigation/definitionProvider.js';
import { StackSagaFileDecorationProvider } from '../src/navigation/fileDecorations.js';
import { WorkspaceJavaIndex } from '../src/parser/workspaceIndex.js';
import { StackSagaScanner } from '../src/scanner/stackSagaScanner.js';

describe('Navigation (CodeLens, Single-Line Snippets & DefinitionProvider)', () => {
  it('collapses multi-line chained calls into a clean single-line snippet without newlines or double spaces', () => {
    const raw = `stepManager
      .success("VALIDATED_USER")
      .asSync()
      .noPause()
      .toNextExecutor(MakePaymentCommandExecutor.class)`;

    const formatted = formatSingleLineSnippet(raw);
    expect(formatted).not.toContain('\n');
    expect(formatted).not.toContain('  ');
    expect(formatted).toBe(
      'stepManager.success("VALIDATED_USER").asSync().noPause().toNextExecutor(MakePaymentCommandExecutor.class)'
    );

    const longRaw = 'a'.repeat(130);
    expect(formatSingleLineSnippet(longRaw).length).toBe(110);
    expect(formatSingleLineSnippet(longRaw).endsWith('...')).toBe(true);
  });

  it('provides bidirectional CodeLenses and Definition locations', () => {
    const index = new WorkspaceJavaIndex();
    const checkUserText = `
package com.example.nav;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;

@SagaExecutor(executeFor = "user-svc", value = "checkUser")
public class CheckUserExecutor implements QueryExecutor<NavDomain> {
    public ProcessStepManager<NavDomain> doProcess(NavDomain de, ProcessStepManager<NavDomain> sm) {
        return sm.success("OK")
            .asSync()
            .toNextExecutor(MakePaymentExecutor.class);
    }
}
    `.trim();

    index.setInMemoryFiles([
      {
        filePath: '/proj/NavDomain.java',
        sourceText: `
package com.example.nav;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "NavSaga", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class NavDomain extends DomainEntity {}
        `,
      },
      {
        filePath: '/proj/CheckUserExecutor.java',
        sourceText: checkUserText,
      },
      {
        filePath: '/proj/MakePaymentExecutor.java',
        sourceText: `
package com.example.nav;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.CommandExecutor;
import org.stacksaga.api.step.ProcessStepManager;
@SagaExecutor(executeFor = "pay-svc", value = "makePayment")
public class MakePaymentExecutor implements CommandExecutor<NavDomain> {
    public ProcessStepManager<NavDomain> doProcess(NavDomain de, ProcessStepManager<NavDomain> sm) {
        return sm.success("PAID").asSync().noPause().complete();
    }
}
        `,
      },
    ]);

    const domains = new StackSagaScanner(index.getTypeResolver()).scan();
    const codeLensProvider = new StackSagaCodeLensProvider(
      () => index.getTypeResolver(),
      () => domains
    );
    const defProvider = new StackSagaDefinitionProvider(() => index.getTypeResolver());

    const lines = checkUserText.split('\n');
    const mockDoc = {
      fileName: '/proj/CheckUserExecutor.java',
      lineAt: (idx: number) => ({ text: lines[idx] }),
    } as unknown as vscode.TextDocument;

    const lenses = codeLensProvider.provideCodeLenses(mockDoc);
    const titles = lenses.map((l) => l.command?.title);
    expect(titles).toContain('StackSaga: -> DomainEntity (NavDomain)');
    expect(titles).toContain('StackSaga: -> MakePaymentExecutor');

    const callLineIdx = lines.findIndex((l) => l.includes('toNextExecutor(MakePaymentExecutor.class)'));
    const colIdx = lines[callLineIdx].indexOf('MakePaymentExecutor');
    const defLoc = defProvider.provideDefinition(mockDoc, new vscode.Position(callLineIdx, colIdx));
    expect(defLoc).not.toBeNull();
    expect(defLoc!.uri.fsPath.replace(/\\/g, '/')).toContain('MakePaymentExecutor.java');
  });

  it('provides FileDecoration badges (DE, CE, QE) for StackSaga Java files', () => {
    const index = new WorkspaceJavaIndex();
    index.setInMemoryFiles([
      {
        filePath: '/proj/NavDomain.java',
        sourceText: `
package com.example.nav;
import org.stacksaga.api.DomainEntity;
public class NavDomain extends DomainEntity {}
        `,
      },
      {
        filePath: '/proj/MakePaymentExecutor.java',
        sourceText: `
package com.example.nav;
import org.stacksaga.api.executor.CommandExecutor;
public class MakePaymentExecutor implements CommandExecutor<NavDomain> {}
        `,
      },
      {
        filePath: '/proj/CheckUserExecutor.java',
        sourceText: `
package com.example.nav;
import org.stacksaga.api.executor.QueryExecutor;
public class CheckUserExecutor implements QueryExecutor<NavDomain> {}
        `,
      },
    ]);

    const decProvider = new StackSagaFileDecorationProvider(() => index.getTypeResolver());
    expect(decProvider.provideFileDecoration(vscode.Uri.file('/proj/NavDomain.java'))?.badge).toBe('DE');
    expect(decProvider.provideFileDecoration(vscode.Uri.file('/proj/MakePaymentExecutor.java'))?.badge).toBe('CE');
    expect(decProvider.provideFileDecoration(vscode.Uri.file('/proj/CheckUserExecutor.java'))?.badge).toBe('QE');
  });
});
