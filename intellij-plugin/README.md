# StackSaga IntelliJ IDEA Plugin

IntelliJ IDEA plugin for visualizing and navigating StackSaga projects.

## Step 1 Features (StackSaga Explorer ToolWindow)
- Discovers all `@SagaDomainEntity` (`DomainEntity` subclasses) in the project
- Groups under each Domain Entity:
  - **SagaTemplate Usages** (`init`/`startWith`, `resume`, `getCurrentState`)
  - **Executors** (`CommandExecutor`, `ReactiveCommandExecutor`, `QueryExecutor`, `ReactiveQueryExecutor`) with nested **Pre/Post Compensation Hooks** (`@StartPreExecutor`, `@StartPostExecutor`, `PreExecutor`, `PostExecutor`)
  - **Listeners** (`TransactionEventListener`, `ReactiveTransactionEventListener`)
- Double-click / Enter navigation directly to source classes and call sites

## Build & Run
```powershell
.\gradlew.bat test
.\gradlew.bat buildPlugin
.\gradlew.bat runIde
```
