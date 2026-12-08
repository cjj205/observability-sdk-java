# Trace context for durable tasks and webhooks

[简体中文](../zh/长周期任务与Webhook.md) · [API reference](api-reference.md)

`TaskTraceContext` handles validated W3C `traceparent` / `tracestate` only. The host owns authentication, lookup by trusted task ID, access controls, persistence, expiration, concurrency and idempotency. Do not trust a carrier supplied by an unauthenticated callback or attach one task's carrier to another task.

## Accepting a task

Capture while the span representing the task is current. `taskStore` below denotes an existing host store; these operations are illustrative and require host transactions and access controls.

```java
// While the task span's makeCurrent() Scope is active:
var trace = TaskTraceContext.capture(Context.current());
// Atomically persist this optional carrier alongside the authenticated task ID.
taskStore.saveAcceptedTask(taskId, trace.map(TaskTraceContext::headers));
```

Persist only the W3C fields returned by `headers()` under the task's access controls and retention policy. Vendor `tracestate` can contain sensitive information and is not an authentication credential. The carrier excludes baggage, business data and authentication headers.

## Webhook or task recovery

Authenticate the request and authorize its task first; then load the carrier for that trusted task ID. A missing, invalid or mismatched carrier must not inherit another task's worker context. This pseudocode illustrates the flow; the host must implement authentication, persistence and deduplication:

```java
AuthenticatedTask task = taskStore.authenticateAndFind(request);
if (task == null || task.isExpired()) return rejectRequest();
if (!taskStore.claimNotification(task.id(), request.notificationId())) return alreadyProcessed();

var carrier = task.traceHeaders().flatMap(TaskTraceContext::fromHeaders);
Context parent = carrier.map(TaskTraceContext::restore).orElse(Context.root());
try (var parentScope = parent.makeCurrent();
     var span = observe.trace("workflow", SignalKind.INTERNAL, workflowAttributes(task))) {
    try (var scope = span.makeCurrent()) {
        processNotification(task, request);
        span.ok();
    } catch (RuntimeException error) {
        span.error(error);
        throw error;
    }
}
```

`claimNotification` is illustrative: host idempotency must be designed with business updates, retries, locking and transactions. The SDK does not promise exactly-once processing. Decide whether a webhook should use a parent span or a new trace with a link based on actual causality and lifecycle. This example uses a parent-child relationship; using an ended span as a remote parent must also fit the application's trace conventions.

## Verification boundary

`TaskTraceContextTest.restoresParentAcrossIndependentJvmProcesses` uses two independent JVMs and a temporary file to check recovery after the first process exits, matching trace / parent span IDs, task mismatch and invalid carrier isolation. It uses an in-memory exporter and synthetic tasks; it does not validate a real database, webhook authentication, task replay, expiration or idempotency. For a real host test multiple tasks in one trace, concurrent duplicate callbacks, wrong identity, expiry and process restart, then inspect parentage at the Collector.
