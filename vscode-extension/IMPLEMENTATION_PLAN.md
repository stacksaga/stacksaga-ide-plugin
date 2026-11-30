# StackSaga VS Code Extension — Exhaustive Implementation Blueprint (100% IntelliJ Parity)

> [!IMPORTANT]
> This plan is written as a complete, self-contained specification for an independent LLM session starting fresh. Every file path, data schema, rule code, UI protocol, and test requirement below has been verified directly against the current `intellij-plugin/` and `shared-flow-ui/` codebase (as of commit `8eeb26e`).

---

## 1. Repository Context & Module Goals

Monorepo root: `C:/Users/mafei/STACKSAGA-PROJECT/stacksaga-ide-plugin`

Existing modules:
1. `intellij-plugin/` — Complete reference implementation in Kotlin + IntelliJ Platform SDK (`src/main/kotlin/org/stacksaga/ide/...`, `src/test/kotlin/org/stacksaga/ide/...`, `src/main/resources/icons/*.svg`).
2. `shared-flow-ui/` — Shared single-file interactive flow diagram UI at `shared-flow-ui/flow-ui/flow-diagram.html` (Unified Dual-Lane Saga View, Forward-Only View, Revert-Only View, Interactive `⚡ Fail` Simulator, Pre/Post Hook conditional trees, Decision Diamonds, Validation Error Blocker screen, Executor Search Combobox, Theme switcher, Pan/Zoom/Fit, Export SVG/HTML, and Code Navigation bridge).
3. `vscode-extension/` — Target directory (currently contains only a placeholder `README.md`).

**Primary Goal:** Build `vscode-extension/` in TypeScript targeting Visual Studio Code (`^1.90.0`+) with **full 1:1 feature parity** with `intellij-plugin/`, while **reusing `shared-flow-ui/flow-ui/flow-diagram.html` and existing SVG icons directly without forking UI logic**.

---

## 2. Target Architecture & Directory Structure

```text
vscode-extension/
├── package.json                       # Extension manifest, views, commands, menus, build scripts
├── tsconfig.json                      # Strict TypeScript config
├── esbuild.config.mjs                 # Bundles extension host + copies shared-flow-ui & icons to dist/
├── vitest.config.ts                   # Fast unit + UI contract tests (mocked VS Code API where needed)
├── README.md                          # Updated documentation
├── media/
│   └── icons/                         # Synced/copied from ../intellij-plugin/src/main/resources/icons/
│       ├── command-executor.svg
│       ├── domain-entity.svg
│       ├── flow-diagram.svg
│       ├── listener.svg
│       ├── post-executor.svg
│       ├── pre-executor.svg
│       ├── query-executor.svg
│       ├── saga-template.svg
│       └── stacksaga-toolwindow.svg
└── src/
    ├── extension.ts                   # Activation entrypoint: registers service, views, commands, providers
    ├── constants/
    │   └── stackSagaConstants.ts      # FQNs, regex validators, step manager API helpers
    ├── model/
    │   ├── domainModel.ts             # Parity with StackSagaModels.kt
    │   └── flowModels.ts              # Parity with StackSagaFlowModels.kt
    ├── parser/
    │   ├── javaAstParser.ts           # java-parser CST -> structured Java Class/Method/Expr index
    │   ├── typeResolver.ts            # Package + import + wildcard + static resolution helper
    │   └── workspaceIndex.ts          # Disk + dirty TextDocument cache + incremental file watcher
    ├── scanner/
    │   └── stackSagaScanner.ts        # Parity with StackSagaPsiScanner.kt + StackSagaPsiHelper.kt
    ├── validation/
    │   └── stackSagaDomainValidator.ts # Parity with StackSagaDomainValidator.kt
    ├── diagnostics/
    │   ├── diagnosticsManager.ts      # Parity with StackSagaComponentInspection + StackSagaFlowSafetyInspection
    │   └── quickFixProvider.ts        # CodeActionProvider parity with StackSagaQuickFixes.kt
    ├── flow/
    │   ├── flowGraphBuilder.ts        # Parity with StackSagaFlowGraphBuilder.kt
    │   └── flowDiagramPanel.ts        # WebviewPanel host parity with StackSagaFlowFileEditor.kt
    ├── views/
    │   └── explorerTreeProvider.ts    # TreeDataProvider parity with StackSagaExplorerPanel.kt + Renderer
    └── navigation/
        ├── codeLensProvider.ts        # Parity with StackSagaLineMarkerProvider.kt (QuickPick + single-line snippets)
        ├── definitionProvider.ts      # F12 / Ctrl+Click navigation for class literals & hook annotations
        └── gutterDecorations.ts       # Optional lightweight editor gutter icons for Saga classes/calls
```

---

## 3. Core Engineering Decision: Offline Java AST Index (`java-parser`) + Dirty-Buffer Sync

VS Code does not expose IntelliJ PSI natively, and users may open projects without `redhat.java` warmed up (or in multi-root/plain Java workspaces). Therefore:

1. **Use `java-parser` (Chevrotain-based pure TypeScript Java parser, zero JDK process overhead, sub-millisecond per file):**
   - Scan workspace `.java` files with `vscode.workspace.findFiles('**/*.java', '{**/target/**,**/build/**,**/.git/**,**/node_modules/**}')`.
   - **Always overlay unsaved editor buffers** from `vscode.workspace.textDocuments` matched by normalized `fsPath` before parsing (critical so diagnostics and `↻ Refresh` reflect unsaved edits immediately!).
   - Listen to:
     - `vscode.workspace.onDidChangeTextDocument` (debounced ~300ms for active Java files -> re-parse changed file & update explorer/diagnostics).
     - `vscode.workspace.onDidSaveTextDocument`
     - `vscode.workspace.onDidCreateFiles` / `onDidDeleteFiles` / `onDidRenameFiles` (filtered to `.java`).
2. **Type & Inheritance Resolution (`typeResolver.ts`):**
   - For every parsed file, extract: `packageName`, explicit imports (`import a.b.Foo;`), wildcard imports (`import a.b.*;`), static imports, nested static/non-static classes, and class heritage (`extends`, `implements` including generic type arguments!).
   - Build a `WorkspaceJavaIndex` supporting:
     - `resolveTypeName(rawTypeName, contextFile): string | null` (resolving against explicit imports -> `java.lang` -> same package -> wildcard imports against indexed classes + known `org.stacksaga.*` FQNs!).
     - `isInheritor(classFqn, targetBaseFqn)` (recursive walk of `superClass` & `interfaces`, matching `org.stacksaga.api.*` FQNs cleanly without requiring compiled StackSaga JARs on classpath!).
     - Extracting generic type arguments on `implements CommandExecutor<OrderDomainEntity>`, `implements PreExecutor<OrderDomainEntity, MakePaymentExecutor>`, `Mono<ProcessStepManager<OrderDomainEntity>>`, `SagaTemplate<OrderDomainEntity>`.
   - Record syntax errors reported by `java-parser` directly on each `ParsedFile` (`syntaxErrors`) so `COMPILE_ERROR` validation matches IntelliJ!
   - *Optional enhancement:* If `redhat.java` is active and has compiler errors (`vscode.languages.getDiagnostics(uri)` with `source === 'Java'` and `severity === Error`) on any StackSaga component file, optionally surface them as `COMPILE_ERROR` issues blocking invalid diagrams cleanly.

---

## 4. Exact Constants, Patterns & Naming Rules (`constants/stackSagaConstants.ts`)

Must match `intellij-plugin/src/main/kotlin/org/stacksaga/ide/StackSagaConstants.kt` verbatim:

| Constant | Exact Value |
| :--- | :--- |
| `DOMAIN_ENTITY_BASE` | `"org.stacksaga.api.DomainEntity"` |
| `UNKNOWN_PROPERTY_ARCHIVE` | `"org.stacksaga.api.UnknownPropertyArchive"` |
| `SAGA_DOMAIN_ENTITY_ANN` | `"org.stacksaga.annotation.SagaDomainEntity"` |
| `SAGA_DOMAIN_ENTITY_VERSION_ANN` | `"org.stacksaga.annotation.SagaDomainEntityVersion"` |
| `SAGA_EXECUTOR_ANN` | `"org.stacksaga.annotation.SagaExecutor"` |
| `START_PRE_EXECUTOR_ANN` | `"org.stacksaga.annotation.StartPreExecutor"` |
| `START_POST_EXECUTOR_ANN` | `"org.stacksaga.annotation.StartPostExecutor"` |
| `COMMAND_EXECUTOR` | `"org.stacksaga.api.executor.CommandExecutor"` |
| `REACTIVE_COMMAND_EXECUTOR` | `"org.stacksaga.api.executor.ReactiveCommandExecutor"` |
| `QUERY_EXECUTOR` | `"org.stacksaga.api.executor.QueryExecutor"` |
| `REACTIVE_QUERY_EXECUTOR` | `"org.stacksaga.api.executor.ReactiveQueryExecutor"` |
| `PRE_EXECUTOR` | `"org.stacksaga.api.executor.PreExecutor"` |
| `REACTIVE_PRE_EXECUTOR` | `"org.stacksaga.api.executor.ReactivePreExecutor"` |
| `POST_EXECUTOR` | `"org.stacksaga.api.executor.PostExecutor"` |
| `REACTIVE_POST_EXECUTOR` | `"org.stacksaga.api.executor.ReactivePostExecutor"` |
| `TX_EVENT_LISTENER` | `"org.stacksaga.api.listener.TransactionEventListener"` |
| `REACTIVE_TX_EVENT_LISTENER` | `"org.stacksaga.api.listener.ReactiveTransactionEventListener"` |
| `SAGA_TEMPLATE` | `"org.stacksaga.core.SagaTemplate"` |
| `NON_RETRYABLE_EXCEPTION` | `"org.stacksaga.exception.execution.NonRetryableExecutorException"` |

- `EXECUTOR_NAME_REGEX`: `/^[A-Za-z0-9]+(_[A-Za-z0-9]+)*$/`
- `EXECUTOR_NAME_REGEX_UNKNOWN`: `/^UNKNOWN:\d+$/`
- `isValidExecutorName(name)`: true if `name.toLowerCase() === 'initexecutordefault'` OR matches `EXECUTOR_NAME_REGEX` OR `EXECUTOR_NAME_REGEX_UNKNOWN`.
- `isValidEventName(name)`: true if matches `EXECUTOR_NAME_REGEX` OR `EXECUTOR_NAME_REGEX_UNKNOWN`.
- `isStepManagerApiClass(qName)`: true if starts with `org.stacksaga.api.step.` OR (`org.stacksaga.api.` && contains `StepManager`).

---

## 5. Scanner & Domain Model (`scanner/stackSagaScanner.ts` + `model/domainModel.ts`)

Must produce exact parity with `StackSagaPsiScanner.kt`, `StackSagaPsiHelper.kt`, and `StackSagaModels.kt`:

### 5.1 Model Types
- `SourceLocation`: `{ filePath: string; lineNumber: number; column?: number; endLineNumber?: number; endColumn?: number }` (1-based line numbers for Webview/Diagnostics compatibility).
- `ValidationSeverity`: `'ERROR' | 'WARNING'`
- `SagaValidationIssue`: `{ severity, code, message, componentName, filePath, lineNumber, range? }`
- `ExecutorCategory`: `'COMMAND' | 'QUERY' | 'PRE' | 'POST'`
- `ExecutionRuntime`: `'BLOCKING' | 'REACTIVE'`
- `DomainEntityModel`: `{ className, qualifiedName, sagaName?, version?, hasSagaDomainEntityAnnotation, location, executors, listeners, templateUsages, validationIssues, errorCount, warningCount }`
- `ExecutorModel`: `{ className, qualifiedName, beanName?, executeFor?, category, runtime, location, preExecutors, postExecutors }`
- `ListenerModel`: `{ className, qualifiedName, runtime, location }`
- `TemplateUsageKind`: `'INIT_START' | 'RESUME' | 'GET_STATE' | 'DECLARATION'`
- `SagaTemplateUsageModel`: `{ enclosingClassName, enclosingMethodName?, usageKind, startExecutorName?, filePath, lineNumber }`

### 5.2 Hook Collection Rules (Exact Match)
For each primary `CommandExecutor` (`COMMAND` category):
- Collect `preExecutors`:
  1. Follow `@StartPreExecutor(value = Hook.class)` on `doRevert(...)` and walk hook-to-hook `toNextPreExecutor`, `toNextBeforeExecutor`, `resumeToNextExecutor` chains via BFS/queue (cycle-guarded).
  2. Also include any other concrete `PreExecutor<DE, HostCommand>` / `ReactivePreExecutor<DE, HostCommand>` whose 2nd generic type arg matches `HostCommand` (deduplicated!).
- Collect `postExecutors`:
  1. Same via `@StartPostExecutor(value = Hook.class)` + `toNextPostExecutor`, `toNextAfterExecutor`, `resumeToNextExecutor` chains + generic 2nd arg match `HostCommand`.

### 5.3 `SagaTemplate` Usage Discovery
Scan variables/fields of type `SagaTemplate<DE>`:
1. Locate all method chains starting on that variable:
   - `template.init(...) ... .startWith(Exec.class)` -> `INIT_START` (`startExecutorName = Exec`)
   - `template.resume(...)` -> `RESUME`
   - `template.getCurrentState(...)` -> `GET_STATE`
2. If a `SagaTemplate<DE>` field/variable has zero usages in its scope -> record `DECLARATION` fallback.

---

## 6. Validation Rules & Quick Fixes (`validation/stackSagaDomainValidator.ts`, `diagnostics/`)

Must implement **ALL** checks across `StackSagaDomainValidator.kt`, `StackSagaComponentInspection.kt`, `StackSagaFlowSafetyInspection.kt`, and `StackSagaQuickFixes.kt`.

### 6.1 Validation Matrix (Exact Codes, Severities & Quick Fixes)

| Scope | Condition | Severity | Error Code | VS Code Quick Fix (`CodeAction`) |
| :--- | :--- | :--- | :--- | :--- |
| DomainEntity | Extends `DomainEntity`, missing `@SagaDomainEntity` | `WARNING` | `MISSING_DOMAIN_ANNOTATION` | `Add @SagaDomainEntity annotation` (adds imports + `@SagaDomainEntity(version = @SagaDomainEntityVersion(major = 1, minor = 0, patch = 0), name = "<ClassName>")`) |
| DomainEntity | `@SagaDomainEntity(name = "")` is blank | `ERROR` | `BLANK_DOMAIN_NAME` | — |
| DomainEntity | Duplicate `@SagaDomainEntity(name)` in project | `ERROR` | `DUPLICATE_DOMAIN_NAME` | — |
| DomainEntity | Has explicit parameterized constructor(s), no 0-arg constructor, no `@lombok.NoArgsConstructor` | `WARNING` | `MISSING_NOARG_CONSTRUCTOR` | `Add public no-arg constructor` |
| DomainEntity | `static` nested class (non-enum/interface/record/annotation) not extending `UnknownPropertyArchive` | `ERROR` | `SS_0038` | `Extend UnknownPropertyArchive` |
| Executor | Implements Executor interface without `@SagaExecutor` | `ERROR` | `MISSING_SAGA_EXECUTOR` | `Add @SagaExecutor annotation` (`@SagaExecutor(executeFor = "service-name", value = "<camelCaseName>")`) |
| Executor | `@SagaExecutor(value)` blank or fails `isValidExecutorName` | `ERROR` | `INVALID_EXECUTOR_NAME` | — |
| Executor | Duplicate `@SagaExecutor(value)` bean name across project | `ERROR` | `DUPLICATE_EXECUTOR_NAME` | — |
| Command Hook Ann | `@StartPreExecutor(X.class)` target is unresolved or not matching `PreExecutor<DE, Host>` | `ERROR` | `UNRESOLVED_EXECUTOR` / `SS_0017` | — |
| Command Hook Ann | `@StartPostExecutor(X.class)` target is unresolved or not matching `PostExecutor<DE, Host>` | `ERROR` | `UNRESOLVED_EXECUTOR` / `SS_0018` | — |
| Primary `doProcess()` | Missing `doProcess` method | `ERROR` | `MISSING_DO_PROCESS` | — |
| Primary `doProcess()` | `return;` or `return null;` (including inside lambda or `x -> null`) | `ERROR` | `NULL_RETURN_IN_DOPROCESS` | — |
| Primary `doProcess()` | `toNextExecutor` / `resumeToNextExecutor` target unresolved | `ERROR` | `UNRESOLVED_EXECUTOR` | — |
| Primary `doProcess()` | `toNextExecutor` / `resumeToNextExecutor` target is not `CommandExecutor`/`QueryExecutor` for same `DomainEntity` | `ERROR` | `INVALID_TRANSITION_TARGET` | — |
| Primary `doProcess()` | `transitionCount == 0 && !hasNullReturn && !hasNonRetryableThrow` | `ERROR` | `NO_TRANSITION_IN_DOPROCESS` | — |
| Revert `doRevert()` | Non-void `doRevert()` has null return (`return null;` / `x -> null`) | `ERROR` | `NULL_RETURN_IN_DOREVERT` | — |
| Revert `doRevert()` | Throws `NonRetryableExecutorException` OR calls `NonRetryableExecutorException.buildWith(...)` inside `doRevert()` (CMD/PRE/POST) | `ERROR` | `NON_RETRYABLE_IN_REVERT` | — |
| Revert `doRevert()` | Non-void `StepManager`-returning `doRevert()` has `transitionCount == 0 && !hasNullReturn` | `ERROR` | `NO_TRANSITION_IN_DOREVERT` | — |
| Hook `doRevert()` | `toNextPreExecutor` / `toNextPostExecutor` / `toNextBeforeExecutor` / `toNextAfterExecutor` / `resumeToNextExecutor` target invalid/unresolved | `ERROR` | `UNRESOLVED_EXECUTOR` / `INVALID_TRANSITION_TARGET` | — |
| Listener | More than 1 `TransactionEventListener` / `ReactiveTransactionEventListener` for same `DomainEntity` | `ERROR` | `MULTIPLE_LISTENERS` | — |
| Flow Safety | `.success("EVENT")` string literal blank or fails `isValidEventName` | `ERROR` | `INVALID_EVENT_NAME` | — |
| Immutability | `DomainEntity` setter (`set*(arg)`) called inside `doRevert()`, `invoker(...)` / `reactiveInvoker(...)` lambda, or listener `onStateChanged()` | `ERROR` | `ENTITY_MUTATION` | — |
| Entry `startWith` | `SagaTemplate.startWith(...)` target unresolved or not a primary executor for that domain | `ERROR` | `UNRESOLVED_EXECUTOR` / `INVALID_START_EXECUTOR` | — |
| Syntax | Java parse errors inside domain/executor/hook/listener/entry method | `ERROR` | `COMPILE_ERROR` | — |

> [!TIP]
> **Critical parity detail (fixed in IntelliJ recently):** In `doProcess()`, an intentional `throw NonRetryableExecutorException...` **MUST** count as a valid control-flow exit (`hasNonRetryableThrow`) so executors that terminate via `NonRetryableExecutorException` do NOT falsely fail with `NO_TRANSITION_IN_DOPROCESS`.

---

## 7. Flow Graph Builder (`flow/flowGraphBuilder.ts`) & Exact JSON Schema

The output of `flowGraphBuilder.ts` is consumed directly by `shared-flow-ui/flow-ui/flow-diagram.html` via `window.renderStackSagaFlow(payload)`. Any schema drift will break rendering, so match every field name and enum value **verbatim**.

### 7.1 Payload Envelope Sent to Webview
```json
{
  "isLightTheme": false,
  "graph": {
    "domainEntityName": "OrderDomainEntity",
    "domainEntityQName": "com.example.orderservice.domainentity.OrderDomainEntity",
    "sagaName": "OrderSaga",
    "version": "1.0.0",
    "nodes": [ ... ],
    "edges": [ ... ],
    "validationIssues": [ ... ]
  }
}
```
- If `validationIssues` contains ANY issue with `severity === 'ERROR'`: return `nodes: [], edges: []` and populate `validationIssues` (this activates the clickable Validation Error Blocker screen in `flow-diagram.html`).
- If no `startWith` calls exist yet for the `DomainEntity`, fall back to queuing `findPausableExecutorsForDomain` (pausable executors first, else all CMD/QRY executors for domain).

### 7.2 Exact Schema Definitions
- **`FlowNode`**:
  ```ts
  export interface FlowNode {
    id: string; // "start:0:fqn" | "exec:fqn" | "terminal:COMPLETED"
    label: string;
    qualifiedName: string | null;
    kind: 'START_ENTRY' | 'COMMAND_EXECUTOR' | 'QUERY_EXECUTOR' | 'TERMINAL_COMPLETED';
    runtime: 'BLOCKING' | 'REACTIVE' | null;
    executeFor: string | null;
    beanName: string | null;
    filePath: string | null;
    lineNumber: number; // 1-based
    revertFilePath?: string | null;
    revertLineNumber?: number | null;
    compensateOnSelfFailure: boolean;
    preHooks: HookChainItem[];
    postHooks: HookChainItem[];
  }
  ```
- **`FlowEdge`**:
  ```ts
  export interface FlowEdge {
    id: string;
    sourceId: string;
    targetId: string; // target node id, or "terminal:COMPLETED", or "terminal:ROLLBACK"
    eventName: string | null;
    conditionLabel: string | null;       // parts joined by " && "
    conditionParts: string[];            // AST-exact ordered condition parts (outer -> inner)
    switchExpression?: string | null;
    executionMode: 'SYNC_CONTINUOUS' | 'SYNC_PAUSED' | 'ASYNC_PAUSED';
    isPauseResumeTransition: boolean;
    isFailureTransition: boolean;        // true for throw NonRetryableExecutorException in doProcess
    compensateThisStep: boolean;         // true iff COMMAND executor & .compensateThisStep(true)
    filePath: string | null;
    lineNumber: number;                  // points to call or throw statement
  }
  ```
- **`HookChainItem` & `HookTransition`**:
  ```ts
  export interface HookChainItem {
    id: string; // "PRE:fqn" | "POST:fqn"
    className: string;
    qualifiedName: string;
    category: 'PRE' | 'POST';
    runtime: 'BLOCKING' | 'REACTIVE' | null;
    executeFor: string | null;
    filePath: string | null;
    lineNumber: number;
    revertLineNumber?: number | null;
    transitions: HookTransition[];
  }

  export interface HookTransition {
    targetHookId: string | null; // "PRE:fqn" | "POST:fqn" | null (when default exit)
    isToDefaultExecutor: boolean;
    eventName: string | null;
    conditionLabel: string | null;
    conditionParts: string[];
    switchExpression?: string | null;
    executionMode: 'SYNC_CONTINUOUS' | 'SYNC_PAUSED' | 'ASYNC_PAUSED';
    isPauseResumeTransition: boolean;
    filePath: string | null;
    lineNumber: number;
  }
  ```

### 7.3 Crucial Extraction Behaviors (All Recent Fixes Preserved)
1. **Enclosing Condition Tree Extraction (`extractEnclosingCondition`)**:
   - Walk AST ancestors from the statement up to the method boundary (`doProcess` or hook `doRevert`):
     - `IfStatement`:
       - If in `thenBranch` -> push `compactText(condition)` (normalize whitespace, max **72 chars** so expressions like `context.currentDomainEntityState().isUserValidated()` are NOT chopped off).
       - If in `elseBranch` AND `elseBranch` is NOT another `IfStatement` (`else if`) -> push `"else"`.
     - `TernaryExpression` (`? :`): `true` -> `compactText(condition)`, `false` -> `"else"`.
     - `Switch` (both arrow rule `case X ->` and classic colon `case X:` with preceding labels & fall-through consecutive labels + `default`) -> push `"case X"` / `"default"` and capture `switchExpression`.
   - Reverse ancestor list (`outer -> inner`) -> `conditionParts = ordered`, `conditionLabel = ordered.join(' && ')`.
   - **Never split on `" && "` in UI when `conditionParts` is present** — `if (a && b)` is 1 entry in `conditionParts` and renders as ONE diamond; nested `if (A) { if (B) ... else ... }` produces 2 entries `["A", "B"]` / `["A", "else"]` and renders hierarchically in `flow-diagram.html`.
2. **`throw NonRetryableExecutorException` Extraction in `doProcess()`**:
   - Recognize both resolved exception type (`InheritanceUtil`-equivalent check against `org.stacksaga.exception.execution.NonRetryableExecutorException`) AND builder chain fallback (`NonRetryableExecutorException.buildWith(...)` / `new NonRetryableExecutorException(...)`).
   - Extract `.withEvent("...")` literal/ref and `.compensateThisStep(true)`.
   - If inside a `catch (ExType e)` block, prepend `"catch (ExType)"` to `eventName` (`catch (ExType) • EVENT`).
   - Emit `FlowEdge` with `targetId: "terminal:ROLLBACK"`, `isFailureTransition: true`, `compensateThisStep: category === 'COMMAND' && details.compensateThisStep`, `lineNumber` pointing to the `throw` statement.
   - Combine `StepManager` calls and `NonRetryableExecutorException` throws sorted by `startOffset` in file order!
   - Also compute `node.compensateOnSelfFailure` when any `compensateThisStep(true)` call appears in `doProcess` of a `COMMAND` executor.
3. **Hook Chain Extraction (`PRE` / `POST`)**:
   - Scan `toNextPreExecutor`, `toNextBeforeExecutor`, `toNextPostExecutor`, `toNextAfterExecutor`, `resumeToNextExecutor` (next hook) and `toNextDefaultExecutor`, `resumeToNextDefaultExecutor`, `complete`, `resumeToComplete` (exit hook phase).
   - Extract `conditionParts`, `conditionLabel`, `switchExpression`, `eventName`, `executionMode`, and `revertLineNumber` on every hook!

---

## 8. Interactive Webview Panel & Bridge (`flow/flowDiagramPanel.ts`)

Replace IntelliJ's loopback HTTP server + `JBCefBrowser` (`StackSagaFlowFileEditor.kt`) with VS Code's native **`vscode.window.createWebviewPanel`**:

1. **Panel Management**:
   - ViewType: `'stacksaga.flowDiagram'`
   - Cache open panels by `domainEntityQName` in a `Map<string, vscode.WebviewPanel>` so clicking `Open Flow Diagram` again reveals/focuses the existing panel instead of opening duplicates.
   - Set `tab.iconPath` to `media/icons/flow-diagram.svg`.
   - `enableScripts: true`, `retainContextWhenHidden: true` (preserves zoom/pan/selected mode when switching editor tabs!).
2. **HTML Serving & CSP**:
   - Load `shared-flow-ui/flow-ui/flow-diagram.html` packaged inside `dist/flow-ui/flow-diagram.html`.
   - Inject `<meta http-equiv="Content-Security-Policy" ...>` appropriate for VS Code Webview (`'unsafe-inline'` scripts/styles or rewrite `<script>`/`<style>` with nonce — generating a per-render random nonce and adding `nonce="${nonce}"` to both `<style>` and `<script>` tags cleanly satisfies strict VS Code CSP without modifying `shared-flow-ui/flow-ui/flow-diagram.html`!).
   - Inject a tiny VS Code bridge `<script nonce="${nonce}">` immediately before `</body>` (remember `flow-diagram.html` runs inside `(() => { ... })()` and activates server bridge ONLY on `http:`/`https:`, whereas Webview runs on `vscode-webview:`!):
     ```js
     (function() {
       const vscode = acquireVsCodeApi();
       const pendingRefresh = new Map();
       let seq = 0;

       window.__stackSagaBridge = {
         navigate: function(filePath, lineNumber) {
           vscode.postMessage({ type: 'navigate', filePath, lineNumber });
         },
         saveSvg: function(svgText, fileName) {
           vscode.postMessage({ type: 'saveSvg', content: svgText, fileName });
         },
         saveHtml: function(htmlText, fileName) {
           vscode.postMessage({ type: 'saveHtml', content: htmlText, fileName });
         },
         setCursor: function() {},
         notifyRendered: function() {},
         refresh: function() {
           return new Promise(function(resolve) {
             const requestId = ++seq;
             pendingRefresh.set(requestId, resolve);
             vscode.postMessage({ type: 'refresh', requestId });
           });
         }
       };

       window.addEventListener('message', function(event) {
         const msg = event.data;
         if (!msg) return;
         if (msg.type === 'renderGraph') {
           if (typeof window.renderStackSagaFlow === 'function') {
             window.renderStackSagaFlow(msg.payload);
           }
           if (msg.requestId && pendingRefresh.has(msg.requestId)) {
             const res = pendingRefresh.get(msg.requestId);
             pendingRefresh.delete(msg.requestId);
             res(msg.payload);
           }
         }
       });

       vscode.postMessage({ type: 'ready' });
     })();
     ```
   - Notice: Let's verify how `flow-diagram.html` handles `#btnRefresh` when `window.location.protocol` is `vscode-webview:`!
     - Currently in `flow-diagram.html` lines ~1622-1640, `#btnRefresh` calls `window.__stackSagaBridge.refresh()`.
     - **Note one small bug to anticipate in `flow-diagram.html`:** Look at lines 5192-5210 of `flow-diagram.html`! The `Updated at HH:mm:ss` tooltip update currently lives inside `loadFromServer()` (`if (protocol === 'http:' || protocol === 'https:')`), NOT inside `#btnRefresh`'s `.finally(done)`! So either:
       1. Make a minimal, backward-compatible update in `shared-flow-ui/flow-ui/flow-diagram.html`: move tooltip `Updated at HH:mm:ss` into `#btnRefresh` `done(succeeded)` helper when `!isError` (keeps IntelliJ HTTP mode working identically AND gives VS Code the same `"Updated at HH:mm:ss"` tooltip on refresh!), OR update it in the bridge wrapper before resolving `refresh()` promise! Updating `btnRefresh.title` inside the VS Code bridge's `refresh` handler works cleanly even with zero edits to `flow-diagram.html`!
3. **Host Message Handlers in `flowDiagramPanel.ts`**:
   - `'ready'` & `'refresh'`:
     - Re-scan/build graph via `flowGraphBuilder.buildForDomainEntity(domainQName)` (reading live unsaved `TextDocument` buffers!).
     - Detect theme: `const isLight = vscode.window.activeColorTheme.kind === vscode.ColorThemeKind.Light || vscode.window.activeColorTheme.kind === vscode.ColorThemeKind.HighContrastLight`.
     - Post `{ type: 'renderGraph', requestId, payload: { isLightTheme: isLight, graph } }`.
   - `'navigate'`:
     - Open `vscode.Uri.file(msg.filePath)` via `vscode.window.showTextDocument(doc, { viewColumn: vscode.ViewColumn.One, preserveFocus: false, selection: new vscode.Range(line - 1, 0, line - 1, 0) })` + `editor.revealRange(..., vscode.TextEditorRevealType.InCenter)` (targets main editor group so detached/beside diagram panels stay visible, matching `StackSagaFlowFileEditor.kt`!).
   - `'saveSvg'` / `'saveHtml'`:
     - Prompt `vscode.window.showSaveDialog({ defaultUri, filters })` and write UTF-8 via `vscode.workspace.fs.writeFile(...)` + show toast notification with `"Open File"` option.
4. **Live Theme Sync**:
   - Subscribe `vscode.window.onDidChangeActiveColorTheme` -> push updated `isLightTheme` payload automatically just like `LafManagerListener` in IntelliJ.

---

## 9. Explorer TreeView (`views/explorerTreeProvider.ts` & `package.json`)

Replicate `StackSagaExplorerPanel.kt` + `StackSagaTreeCellRenderer.kt`:

### 9.1 `package.json` Declarations
- **`viewsContainers.activitybar`**:
  ```json
  { "id": "stacksaga", "title": "StackSaga", "icon": "media/icons/stacksaga-toolwindow.svg" }
  ```
- **`views.stacksaga`**:
  ```json
  { "id": "stacksagaExplorer", "name": "StackSaga Explorer", "contextualTitle": "StackSaga" }
  ```
- **Commands**:
  - `stacksaga.openFlowDiagram` (`Open Flow Diagram`, icon: `$(graph)`)
  - `stacksaga.refreshExplorer` (`Refresh`, icon: `$(refresh)`)
  - `stacksaga.jumpToSource` (`Jump to Source`, icon: `$(go-to-file)`)
  - `stacksaga.collapseAll` (use built-in `workbench.actions.treeView.stacksagaExplorer.collapseAll` or Explorer toolbar Expand/Collapse parity)
- **Menus**:
  - `view/title` (`stacksagaExplorer`): `stacksaga.openFlowDiagram`, `stacksaga.refreshExplorer`
  - `view/item/context`:
    - `stacksaga.jumpToSource` (`when: "view == stacksagaExplorer && viewItem =~ /hasLocation/"`)
    - `stacksaga.openFlowDiagram` (`when: "view == stacksagaExplorer && (viewItem == domainEntity || viewItem == flowDiagram)"`)

### 9.2 Exact Tree Node Hierarchy & Rendering
```text
OrderDomainEntity  (name="OrderSaga", v1.0.0)  [icon: domain-entity.svg, red/yellow status indicator]
├── Open Flow Diagram  (if/else & rollback graph)  [OR (blocked: N errors)]
├── Validation Issues (N)  [shown only when validationIssues.length > 0]
│   └── [CODE] Message  (ComponentName:line)
├── SagaTemplate Usages (N)
│   └── ClassName.method() -> startWith(Exec)  :line
├── Executors (N)
│   ├── [CMD] InitializeOrderExecutor  (order-service)
│   │   ├── [PRE] SamplePreExecutor  (service-name)
│   │   └── [POST] SamplePostExecutor  (service-name)
│   └── [QRY | REACTIVE] LogExecutor  (service-name)
└── Listeners (N)
    └── [REACTIVE] OrderListener
```
- Clicking any navigable item (or double-clicking via single-click/command `onClick`) runs `stacksaga.jumpToSource` (except `FlowDiagramNode` which opens the Webview Flow Diagram!).
- When workspace has 0 `@SagaDomainEntity` classes, configure `viewsWelcome` in `package.json`: `"No @SagaDomainEntity classes found in workspace."`.

---

## 10. Navigation: CodeLens + Single-Line Snippets + Definition + Gutter Icons (`navigation/`)

Because VS Code does not allow clickable SVG gutter popups directly, provide **superior VS Code-native ergonomics**:

### 10.1 CodeLens (`codeLensProvider.ts`)
Display clean lenses directly above declarations / call sites:
1. On `@SagaDomainEntity` / `DomainEntity` class:
   - `StackSaga: Open Flow Diagram` (opens diagram directly!)
   - `StackSaga: Navigate Components (N)` -> opens `vscode.window.showQuickPick` listing Executors, Pre/Post Hooks, Listeners, and `SagaTemplate` usages with category tags & file paths!
2. On Executor class (`COMMAND`/`QUERY`/`PRE`/`POST`):
   - `StackSaga: → DomainEntity (OrderDomainEntity)` -> direct jump
   - If `PRE`/`POST`: `StackSaga: → Host doRevert (MakePaymentExecutor)` -> direct jump
   - `StackSaga: Callers & Hooks (N)` -> opens `vscode.window.showQuickPick`!
   - **CRUCIAL (8eeb26e / 4ce587f parity):** Every caller snippet (`stepManager\n  .success("VALIDATED_USER")\n  .asSync()\n  .toNextExecutor(...)`) MUST pass through `formatSingleLineSnippet(raw)`:
     ```ts
     export function formatSingleLineSnippet(raw: string): string {
       const collapsed = raw.replace(/\s+/g, ' ').replace(/\s+\./g, '.').trim();
       return collapsed.length > 110 ? collapsed.slice(0, 107) + '...' : collapsed;
     }
     ```
     And put `(in ClassName.methodName())` in the QuickPick `description` field! Zero multi-line whitespace gaps!
3. On `TransactionEventListener` class:
   - `StackSaga: → DomainEntity & Executors (N)` -> QuickPick / direct jump.
4. On transition calls (`toNextExecutor`, `resumeToNextExecutor`, `toNextPreExecutor`, `toNextPostExecutor`, `toNextBeforeExecutor`, `toNextAfterExecutor`, `startWith`), `@StartPreExecutor`, `@StartPostExecutor`, and `SagaTemplate.init` / `getCurrentState` / `resume`:
   - `StackSaga: → TargetClass` (or QuickPick for pausable executors on `resume(...)`).

### 10.2 Definition Provider (`definitionProvider.ts`) & Editor Gutter Icons (`gutterDecorations.ts`)
- **DefinitionProvider (`F12` / `Ctrl+Click`):** Clicking `TargetExecutor.class` inside `.toNextExecutor(...)`, `.startWith(...)`, `@StartPreExecutor(...)`, `@StartPostExecutor(...)` resolves cleanly to that target Java class file!
- **Gutter Decorations (`createTextEditorDecorationType`):** Render the corresponding 16x16 StackSaga SVG (`command-executor.svg`, `query-executor.svg`, `pre-executor.svg`, `post-executor.svg`, `domain-entity.svg`, `listener.svg`, `saga-template.svg`) in the left editor gutter next to StackSaga classes, transition calls, and `@StartPreExecutor`/`@StartPostExecutor` annotations for instant visual recognition matching IntelliJ! (Configurable via `stacksaga.enableGutterIcons` and `stacksaga.enableCodeLens` settings).

---

## 11. Packaging, Build & Verification Workflow

### 11.1 `package.json` Scripts & Dependencies
- Runtime dependencies: `java-parser` (keep bundle lightweight; no heavyweight JVM/language server dependency required).
- Dev dependencies: `typescript`, `esbuild`, `@types/vscode`, `@types/node`, `vitest`.
- `esbuild.config.mjs`:
  - Bundle `src/extension.ts` -> `dist/extension.js` (`platform: 'node'`, `external: ['vscode']`, `format: 'cjs'`).
  - Copy `../shared-flow-ui/flow-ui/flow-diagram.html` -> `dist/flow-ui/flow-diagram.html`.
  - Copy `../intellij-plugin/src/main/resources/icons/*.svg` -> `media/icons/` (or bundle cleanly so `package` `.vsix` includes `dist/` and `media/`).
- Add `@vscode/vsce` (`vsce package`) script to verify `.vsix` builds cleanly without missing files!

### 11.2 Automated Verification Suite (100% Parity with `intellij-plugin/src/test/`)
Create decoupled tests runnable via `npm test` (plus headless Node render test against `flow-diagram.html`!):

1. **`tests/scanner.test.ts`** (parity with `StackSagaPsiScannerTest.kt`):
   - Discovers `@SagaDomainEntity` (`name`, `version`), CMD/QRY/PRE/POST executors (blocking & reactive), hooks via annotations & type arguments, listeners, `SagaTemplate` usages (`init().startWith`, `resume`, `getCurrentState`), and dirty unsaved `TextDocument` overrides!
2. **`tests/validator.test.ts`** (parity with `StackSagaInspectionsTest.kt` + `StackSagaDomainValidator`):
   - Verifies all 20+ validation codes (`SS_0038`, `SS_0017`, `SS_0018`, `INVALID_EVENT_NAME`, `INVALID_EXECUTOR_NAME`, `DUPLICATE_EXECUTOR_NAME`, `DUPLICATE_DOMAIN_NAME`, `NULL_RETURN_IN_DOPROCESS`, `NULL_RETURN_IN_DOREVERT`, `NO_TRANSITION_IN_DOPROCESS`, `NO_TRANSITION_IN_DOREVERT`, `NON_RETRYABLE_IN_REVERT`, `ENTITY_MUTATION`, `MULTIPLE_LISTENERS`, `COMPILE_ERROR`) and verifies `QuickFix` edits produce valid Java code!
3. **`tests/flowGraphBuilder.test.ts`** (parity with `StackSagaFlowGraphBuilderTest.kt`):
   - All 7+ core test scenarios:
     1. Linear + `if/else` transitions, hooks, `revertLineNumber`
     2. `switch` expression & colon-switch cases + fall-through labels
     3. Blocking validation errors return empty `nodes`/`edges` + issues
     4. `compensateThisStep(true)` detection
     5. Invalid `doRevert` blocking (`NULL_RETURN_IN_DOREVERT`, `NON_RETRYABLE_IN_REVERT`)
     6. Conditional branching inside `PreExecutor` / `PostExecutor` hooks (`conditionParts`, `isToDefaultExecutor`)
     7. Intentional `throw NonRetryableExecutorException` in `doProcess()` (both conditional `else` branch and throw-only executor) + nested `conditionParts` hierarchy!
4. **`tests/navigation.test.ts`** (parity with `StackSagaNavigationTest.kt`):
   - Verifies bidirectional CodeLens/Definition targets AND `formatSingleLineSnippet` collapsing multi-line chained calls without `\n` or double spaces.
5. **`tests/webviewParityContract.test.ts`**:
   - Takes real JSON generated by TypeScript `flowGraphBuilder.ts` (including nested `if/else` + `throw NonRetryableExecutorException` + `Pre/Post` hook branches) and executes `../shared-flow-ui/flow-ui/flow-diagram.html` in a Node `vm` DOM sandbox! Asserts zero runtime errors, exact diamonds/edges rendered, and working `window.__stackSagaBridge.refresh()` contract!

---

## 12. Recommended Phased Execution Roadmap for Next Session

1. **Phase 1 — Scaffold & Build Pipeline**:
   - Initialize `vscode-extension/package.json`, `tsconfig.json`, `esbuild.config.mjs`, `vitest.config.ts`, copy SVGs + verify `../shared-flow-ui/flow-ui/flow-diagram.html` asset sync.
2. **Phase 2 — Java AST Parser, Type Resolver & Scanner**:
   - Implement `javaAstParser.ts`, `typeResolver.ts`, `workspaceIndex.ts`, `stackSagaScanner.ts`, and `tests/scanner.test.ts`.
3. **Phase 3 — Validation Engine, VS Code Diagnostics & Quick Fixes**:
   - Implement `stackSagaDomainValidator.ts`, `diagnosticsManager.ts`, `quickFixProvider.ts`, and `tests/validator.test.ts`.
4. **Phase 4 — Flow Graph Builder & Webview Diagram Panel**:
   - Implement `flowGraphBuilder.ts`, `flowDiagramPanel.ts` (CSP nonce + `acquireVsCodeApi()` bridge + theme sync + SVG/HTML save dialogs + click-to-navigate), `tests/flowGraphBuilder.test.ts`, and `tests/webviewParityContract.test.ts`.
5. **Phase 5 — Explorer TreeView, CodeLens, Definitions & Gutter Decorations**:
   - Implement `explorerTreeProvider.ts`, `codeLensProvider.ts` (single-line snippet QuickPick), `definitionProvider.ts`, `gutterDecorations.ts`, and `tests/navigation.test.ts`.
6. **Phase 6 — Full End-to-End Packaging & Verification**:
   - Run `npm run lint`, `npm test`, `npm run build`, `npx vsce package`, and verify the `.vsix` cleanly inside VS Code against `stacksaga-demo-1`!
