# StackSaga — IntelliJ IDEA Plugin

Official IntelliJ IDEA developer experience plugin for the **[StackSaga](https://www.stacksaga.org)** distributed saga orchestration framework.

Visualize complex saga execution graphs, catch contract & immutability errors before runtime, and navigate seamlessly across Domain Entities, Executors, Pre/Post Revert Hooks, Listeners, and `SagaTemplate` call sites.

---

## Key Features

### 1. Interactive Dual-Lane Saga Flow Diagram
- **Unified Forward & Compensating Rollback (LIFO) View**: Inspect the full forward execution path alongside the automatic LIFO compensating rollback lane in one synchronized diagram.
- **View Modes**: Switch between **Unified**, **Forward Only**, and **Revert Only** layouts.
- **Conditional Branching**: Automatically extracts and renders `if / else`, nested conditions, ternary (`? :`), and `switch` (arrow & colon) decision diamonds, plus `throw NonRetryableExecutorException` rollback triggers.
- **Pre/Post Hook Chains**: Expandable `@StartPreExecutor` and `@StartPostExecutor` conditional hook trees on every `CommandExecutor`.
- **Interactive Failure Simulator (`⚡ Fail`)**: Click `⚡ Fail` on any executor to simulate a failure and highlight the exact forward path and LIFO rollback sequence.
- **Export & Navigation**: Click any node, condition diamond, or edge to jump directly to the exact Java source line. Export diagrams as **SVG** or standalone **HTML**.

### 2. StackSaga Explorer ToolWindow
- Automatically discovers all `@SagaDomainEntity` (`DomainEntity` subclasses) in your project.
- Organizes each saga into:
  - **Open Flow Diagram** quick launcher (or validation blocker summary)
  - **Validation Issues** (grouped errors & warnings with click-to-navigate)
  - **SagaTemplate Usages** (`init().startWith(...)`, `resume(...)`, `getCurrentState(...)`)
  - **Executors** (`CommandExecutor`, `ReactiveCommandExecutor`, `QueryExecutor`, `ReactiveQueryExecutor`) with nested **Pre/Post Hooks**
  - **Listeners** (`TransactionEventListener`, `ReactiveTransactionEventListener`)

### 3. Real-Time Inspections & Quick Fixes
- Detects structural, naming, and flow-safety issues in real time:
  - Missing `@SagaDomainEntity` / `@SagaExecutor` annotations, blank or duplicate saga/executor names, invalid event names (`INVALID_EVENT_NAME`)
  - Missing no-arg constructor, nested class missing `UnknownPropertyArchive` (`SS_0038`), invalid hook generics (`SS_0017`, `SS_0018`)
  - `return null` or missing transitions in `doProcess()` / `doRevert()`, forbidden `NonRetryableExecutorException` inside `doRevert()`, and `DomainEntity` mutation inside `doRevert()`, `invoker(...)`, or `onStateChanged()`
- Includes one-click **Quick Fixes** for missing annotations, constructors, and `UnknownPropertyArchive`.

### 4. Bidirectional Navigation & Custom Icons
- Custom file icons in the Project View for Domain Entities, Command/Query/Pre/Post Executors, and Listeners.
- Gutter line markers and single-line caller popups for instant navigation between Executors, Hooks, and Callers.

---

## Requirements
- IntelliJ IDEA **2024.3+** (Community or Ultimate)
- Java project using **StackSaga**

## Build & Run Locally
```powershell
.\gradlew.bat test
.\gradlew.bat buildPlugin verifyPluginStructure
.\gradlew.bat runIde
```

## Support
- Website: [https://www.stacksaga.org](https://www.stacksaga.org)
- Email: `info@stacksaga.org`
- License: Apache-2.0
