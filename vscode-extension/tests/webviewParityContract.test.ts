import * as fs from 'node:fs';
import * as path from 'node:path';
import * as vm from 'node:vm';
import { describe, expect, it } from 'vitest';
import { StackSagaFlowGraphBuilder } from '../src/flow/flowGraphBuilder.js';
import { WorkspaceJavaIndex } from '../src/parser/workspaceIndex.js';

interface MockElement {
  tagName: string;
  id: string;
  className: string;
  textContent: string;
  innerHTML: string;
  value: string;
  title: string;
  disabled: boolean;
  style: Record<string, string>;
  dataset: Record<string, string>;
  children: MockElement[];
  [key: string]: unknown;
}

function createMockElement(tagName: string): MockElement {
  const listeners = new Map<string, ((ev?: unknown) => void)[]>();
  const children: MockElement[] = [];
  const attrs = new Map<string, string>();
  const el: MockElement = {
    tagName: tagName.toUpperCase(),
    id: '',
    className: '',
    textContent: '',
    innerHTML: '',
    value: '',
    title: '',
    disabled: false,
    style: {} as Record<string, string>,
    dataset: {} as Record<string, string>,
    children,
    classList: {
      add: () => {},
      remove: () => {},
      toggle: () => {},
      contains: () => false,
    },
    setAttribute: (k: string, v: string) => {
      attrs.set(k, String(v));
      if (k === 'id') el.id = String(v);
    },
    getAttribute: (k: string) => attrs.get(k) ?? null,
    appendChild: (child: ReturnType<typeof createMockElement>) => {
      children.push(child);
      return child;
    },
    removeChild: () => {},
    addEventListener: (type: string, fn: (ev?: unknown) => void) => {
      const list = listeners.get(type) ?? [];
      list.push(fn);
      listeners.set(type, list);
    },
    removeEventListener: () => {},
    dispatchEvent: (ev: { type: string }) => {
      for (const fn of listeners.get(ev.type) ?? []) fn(ev);
    },
    click: () => {
      for (const fn of listeners.get('click') ?? []) fn({ stopPropagation: () => {}, preventDefault: () => {} });
    },
    querySelector: () => null,
    querySelectorAll: () => [],
    getBoundingClientRect: () => ({ width: 1200, height: 800, left: 0, top: 0 }),
    getBBox: () => ({ x: 0, y: 0, width: 100, height: 40 }),
    getContext: () => ({
      font: '',
      measureText: (s: string) => ({ width: String(s ?? '').length * 7 }),
    }),
    focus: () => {},
    blur: () => {},
    scrollIntoView: () => {},
  };
  return el;
}

describe('Webview Parity Contract (flow-diagram.html)', () => {
  it('renders real SagaFlowGraph JSON in shared flow-diagram.html without runtime errors', () => {
    const htmlPath = path.resolve(__dirname, '../../shared-flow-ui/flow-ui/flow-diagram.html');
    const html = fs.readFileSync(htmlPath, 'utf8');

    const scriptMatch = html.match(/<script>([\s\S]*?)<\/script>/i);
    expect(scriptMatch).not.toBeNull();
    const scriptCode = scriptMatch![1];

    // Build real graph JSON from flowGraphBuilder
    const index = new WorkspaceJavaIndex();
    index.setInMemoryFiles([
      {
        filePath: '/proj/OrderDomain.java',
        sourceText: `
package com.example;
import org.stacksaga.api.DomainEntity;
import org.stacksaga.annotation.SagaDomainEntity;
import org.stacksaga.annotation.SagaDomainEntityVersion;
@SagaDomainEntity(name = "OrderSaga", version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0))
public class OrderDomain extends DomainEntity { public boolean isValid() { return true; } }
        `,
      },
      {
        filePath: '/proj/ValidateExec.java',
        sourceText: `
package com.example;
import org.stacksaga.annotation.SagaExecutor;
import org.stacksaga.api.executor.QueryExecutor;
import org.stacksaga.api.step.ProcessStepManager;
import org.stacksaga.exception.execution.NonRetryableExecutorException;
@SagaExecutor(executeFor = "user-svc", value = "validateExec")
public class ValidateExec implements QueryExecutor<OrderDomain> {
    public ProcessStepManager<OrderDomain> doProcess(OrderDomain de, ProcessStepManager<OrderDomain> sm) {
        if (de.isValid()) {
            return sm.success("VALID").asSync().noPause().complete();
        } else {
            throw NonRetryableExecutorException.buildWith(new RuntimeException("invalid")).withEvent("INVALID_USER").build();
        }
    }
}
        `,
      },
    ]);
    const graph = new StackSagaFlowGraphBuilder(index.getTypeResolver()).buildForDomainEntity(
      'com.example.OrderDomain'
    )!;
    expect(graph.nodes.length).toBeGreaterThan(0);

    const elementsById = new Map<string, ReturnType<typeof createMockElement>>();
    const getOrCreate = (id: string) => {
      if (!elementsById.has(id)) {
        const el = createMockElement('div');
        el.id = id;
        elementsById.set(id, el);
      }
      return elementsById.get(id)!;
    };

    const documentMock = {
      getElementById: (id: string) => getOrCreate(id),
      createElement: (tag: string) => createMockElement(tag),
      createElementNS: (_ns: string, tag: string) => createMockElement(tag),
      createTextNode: (t: string) => ({ textContent: t }),
      querySelector: () => null,
      querySelectorAll: () => [],
      addEventListener: () => {},
      body: createMockElement('body'),
      documentElement: createMockElement('html'),
    };

    const contextObj: Record<string, unknown> = {
      location: { protocol: 'vscode-webview:' },
      document: documentMock,
      addEventListener: () => {},
      requestAnimationFrame: (cb: () => void) => cb(),
      getComputedStyle: () => ({ getPropertyValue: () => '' }),
      setTimeout,
      clearTimeout,
      devicePixelRatio: 1,
      innerWidth: 1200,
      innerHeight: 800,
      navigator: { clipboard: { writeText: async () => {} } },
      console,
      Map,
      Set,
      Promise,
      Date,
      Math,
      JSON,
      RegExp,
      Array,
      Object,
      String,
      Number,
      Boolean,
    };
    contextObj.window = contextObj;
    contextObj.self = contextObj;

    const context = vm.createContext(contextObj);

    vm.runInContext(scriptCode, context);

    expect(typeof context.renderStackSagaFlow).toBe('function');

    // Render real graph payload
    (context.renderStackSagaFlow as (payload: unknown) => void)({
      isLightTheme: false,
      graph,
    });

    const nodesLayer = elementsById.get('nodesLayer');
    const edgesLayer = elementsById.get('edgesLayer');
    expect(nodesLayer).toBeDefined();
    expect(edgesLayer).toBeDefined();
    expect(nodesLayer!.children.length).toBeGreaterThan(0);
    expect(edgesLayer!.children.length).toBeGreaterThan(0);
  });
});
