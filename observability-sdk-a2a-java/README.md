# A2A Java client integration

This optional module decorates the A2A Java 1.2 `ClientTransport`. Synchronous operations produce a client span and `gen_ai.client.operation.duration`, inject W3C trace context into a copy of the outbound headers, and retain the original result or exception. It extracts protocol identifiers from supported request objects; it does not guess A2A-T business attributes or capture request/response bodies by default. An optional attribute provider can supply known, SDK-defined A2A-T attributes. An optional response observer runs within the client span for application-specific logging or response attributes.

```java
ClientTransport observed = new ObservedClientTransport(transport, sdk.observe());
EventKind result = observed.sendMessage(params, callContext);
```

The A2A Java 1.2 `ClientTransport` stream methods expose events and errors but no stream completion callback. Consequently the interface's ordinary streaming methods delegate without recording a misleading partial stream span. Use the overload taking a `CompletionStage<Void>` when the underlying HTTP/SSE client supplies the real completion signal:

```java
ObservedClientTransport observed = new ObservedClientTransport(transport, sdk.observe());
CompletableFuture<Void> streamClosed = new CompletableFuture<>();
// The HTTP/SSE completion callback completes streamClosed; transport failure,
// cancellation, and caller timeout must complete it exceptionally.
observed.sendMessageStreaming(params, onEvent, onError, callContext, streamClosed);
```

The overload records a client stream span, an event child span per received event, an end child span, and both operation and streaming durations. The span remains open until the completion stage finishes or a stream error is received. Task subscription has the equivalent overload. Ensure the stage is always completed; otherwise the stream span cannot be ended. Event handlers run with the event span current. This integration does not instrument the server side and should not be combined with another client transport tracer for the same call unless duplicate spans are intended.

This is an independent Maven module. Install the root SDK first, then run `mvn -B -ntp clean verify` in this directory.
