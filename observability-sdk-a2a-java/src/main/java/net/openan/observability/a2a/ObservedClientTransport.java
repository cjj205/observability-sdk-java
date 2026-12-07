/*
 * Copyright (c) 2026 Huawei Technologies Co., Ltd.
 * All Rights Reserved.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *    Licensed under the Apache License, Version 2.0 (the License); you may
 *    not use this file except in compliance with the License. You may obtain
 *    a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an AS IS BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */
package net.openan.observability.a2a;

import io.opentelemetry.context.Scope;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import net.openan.observability.Observability;
import net.openan.observability.ObservationSpan;
import net.openan.observability.SignalKind;
import net.openan.observability.TraceContextPropagation;
import org.a2aproject.sdk.client.transport.spi.ClientTransport;
import org.a2aproject.sdk.client.transport.spi.interceptors.ClientCallContext;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.DeleteTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.EventKind;
import org.a2aproject.sdk.spec.GetExtendedAgentCardParams;
import org.a2aproject.sdk.spec.GetTaskPushNotificationConfigParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsParams;
import org.a2aproject.sdk.spec.ListTaskPushNotificationConfigsResult;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskPushNotificationConfig;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;

/** A2A Java client transport that records protocol calls through the OpenAN SDK. */
public final class ObservedClientTransport implements ClientTransport {
    private final ClientTransport delegate;
    private final Observability observe;
    private final BiFunction<String, Object, Map<String, ?>> extraAttributes;
    private final ResponseObserver responseObserver;

    /** Called within the client span when a unary transport call returns. */
    @FunctionalInterface
    public interface ResponseObserver {
        void onResponse(String operation, Object request, Object response, ObservationSpan span);
    }

    /**
     * Adds optional application-known A2A-T attributes. Unknown fields and request/response bodies
     * are not inferred. The response observer may attach a validated response or correlated log.
     * Both hooks must avoid side effects on the protocol operation.
     */
    public ObservedClientTransport(ClientTransport delegate, Observability observe,
            BiFunction<String, Object, Map<String, ?>> extraAttributes, ResponseObserver responseObserver) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.observe = Objects.requireNonNull(observe, "observe");
        if (delegate instanceof ObservedClientTransport) throw new IllegalArgumentException("transport is already instrumented");
        this.extraAttributes = extraAttributes;
        this.responseObserver = responseObserver;
    }

    public ObservedClientTransport(ClientTransport delegate, Observability observe) {
        this(delegate, observe, null, null);
    }

    @Override public EventKind sendMessage(MessageSendParams request, ClientCallContext context) throws A2AClientException {
        return unary("SendMessage", request, context, c -> delegate.sendMessage(request, c));
    }

    @Override public Task getTask(TaskQueryParams request, ClientCallContext context) throws A2AClientException {
        return unary("GetTask", request, context, c -> delegate.getTask(request, c));
    }

    @Override public Task cancelTask(CancelTaskParams request, ClientCallContext context) throws A2AClientException {
        return unary("CancelTask", request, context, c -> delegate.cancelTask(request, c));
    }

    @Override public ListTasksResult listTasks(ListTasksParams request, ClientCallContext context) throws A2AClientException {
        return unary("ListTasks", request, context, c -> delegate.listTasks(request, c));
    }

    @Override public TaskPushNotificationConfig createTaskPushNotificationConfiguration(TaskPushNotificationConfig request,
            ClientCallContext context) throws A2AClientException {
        return unary("CreateTaskPushNotificationConfig", request, context,
            c -> delegate.createTaskPushNotificationConfiguration(request, c));
    }

    @Override public TaskPushNotificationConfig getTaskPushNotificationConfiguration(GetTaskPushNotificationConfigParams request,
            ClientCallContext context) throws A2AClientException {
        return unary("GetTaskPushNotificationConfig", request, context,
            c -> delegate.getTaskPushNotificationConfiguration(request, c));
    }

    @Override public ListTaskPushNotificationConfigsResult listTaskPushNotificationConfigurations(
            ListTaskPushNotificationConfigsParams request, ClientCallContext context) throws A2AClientException {
        return unary("ListTaskPushNotificationConfigs", request, context,
            c -> delegate.listTaskPushNotificationConfigurations(request, c));
    }

    @Override public void deleteTaskPushNotificationConfigurations(DeleteTaskPushNotificationConfigParams request,
            ClientCallContext context) throws A2AClientException {
        unary("DeleteTaskPushNotificationConfig", request, context, c -> {
            delegate.deleteTaskPushNotificationConfigurations(request, c);
            return null;
        });
    }

    @Override public AgentCard getExtendedAgentCard(GetExtendedAgentCardParams request, ClientCallContext context)
            throws A2AClientException {
        return unary("GetExtendedAgentCard", request, context, c -> delegate.getExtendedAgentCard(request, c));
    }

    /**
     * A2A Java 1.2's transport interface has no stream-completion callback. The standard method
     * therefore delegates without creating a partial stream span. Use the overload below when
     * the underlying HTTP/SSE client supplies a completion stage.
     */
    @Override public void sendMessageStreaming(MessageSendParams request, Consumer<StreamingEventKind> events,
            Consumer<Throwable> errors, ClientCallContext context) throws A2AClientException {
        delegate.sendMessageStreaming(request, events, errors, propagated(context));
    }

    /** Records a stream until its actual transport completion stage finishes. */
    public void sendMessageStreaming(MessageSendParams request, Consumer<StreamingEventKind> events,
            Consumer<Throwable> errors, ClientCallContext context, CompletionStage<Void> completion)
            throws A2AClientException {
        stream("SendStreamingMessage", request, events, errors, context, completion,
            (eventHandler, errorHandler, callContext) -> delegate.sendMessageStreaming(request, eventHandler, errorHandler, callContext));
    }

    @Override public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> events,
            Consumer<Throwable> errors, ClientCallContext context) throws A2AClientException {
        delegate.subscribeToTask(request, events, errors, propagated(context));
    }

    /** Records a task subscription until its actual transport completion stage finishes. */
    public void subscribeToTask(TaskIdParams request, Consumer<StreamingEventKind> events,
            Consumer<Throwable> errors, ClientCallContext context, CompletionStage<Void> completion)
            throws A2AClientException {
        stream("SubscribeToTask", request, events, errors, context, completion,
            (eventHandler, errorHandler, callContext) -> delegate.subscribeToTask(request, eventHandler, errorHandler, callContext));
    }

    @Override public void close() { delegate.close(); }

    private <T> T unary(String operation, Object request, ClientCallContext context, Call<T> call) {
        long start = System.nanoTime();
        Throwable failure = null;
        try (ObservationSpan span = observe.trace(operation, SignalKind.CLIENT, attributes(operation, request));
                Scope scope = span.makeCurrent()) {
            try {
                T response = call.invoke(propagated(context));
                notifyResponse(operation, request, response, span);
                span.ok();
                return response;
            } catch (RuntimeException | Error error) {
                failure = error;
                span.attributes(Map.of("error.type", errorType(error)));
                span.error();
                throw error;
            } finally {
                recordDuration(operation, start, failure, false, span);
            }
        }
    }

    private void stream(String operation, Object request, Consumer<StreamingEventKind> events, Consumer<Throwable> errors,
            ClientCallContext context, CompletionStage<Void> completion, StreamCall call) {
        Objects.requireNonNull(events, "events");
        Objects.requireNonNull(errors, "errors");
        Objects.requireNonNull(completion, "completion");
        StreamObservation state = new StreamObservation(operation, request);
        try (Scope scope = state.span.makeCurrent()) {
            call.invoke(event -> {
                if (state.finished.get()) {
                    events.accept(event);
                    return;
                }
                try {
                    try (ObservationSpan item = observe.trace(operation + "-event", SignalKind.CLIENT,
                            eventAttributes(operation, event), state.span); Scope itemScope = item.makeCurrent()) {
                        state.lastEvent.set(event);
                        notifyResponse(operation + "-event", request, event, item);
                        try { events.accept(event); item.ok(); }
                        catch (RuntimeException | Error error) { item.error(); throw error; }
                    }
                } catch (RuntimeException | Error error) {
                    state.finish(error);
                    throw error;
                }
            }, error -> {
                state.finish(error);
                errors.accept(error);
            }, propagated(context));
            completion.whenComplete((unused, failure) -> state.finish(unwrap(failure)));
        } catch (RuntimeException | Error error) {
            state.finish(error);
            throw error;
        }
    }

    private final class StreamObservation {
        private final String operation;
        private final Object request;
        private final AtomicReference<StreamingEventKind> lastEvent = new AtomicReference<>();
        private final long started = System.nanoTime();
        private final ObservationSpan span;
        private final AtomicBoolean finished = new AtomicBoolean();

        StreamObservation(String operation, Object request) {
            this.operation = operation;
            this.request = request;
            this.span = observe.trace(operation, SignalKind.CLIENT, attributes(operation, request));
        }

        void finish(Throwable failure) {
            if (!finished.compareAndSet(false, true)) return;
            Map<String, Object> endAttributes = new LinkedHashMap<>();
            endAttributes.put("operation.name", operation);
            if (failure != null) endAttributes.put("error.type", errorType(failure));
            try (ObservationSpan end = observe.trace(operation + "-end", SignalKind.CLIENT, endAttributes, span)) {
                notifyResponse(operation + "-end", request, lastEvent.get(), end);
                notifyResponse(operation, request, lastEvent.get(), span);
                if (failure == null) { end.ok(); span.ok(); }
                else { end.error(); span.attributes(Map.of("error.type", errorType(failure))); span.error(); }
            } finally {
                recordDuration(operation, started, failure, true, span);
                span.close();
            }
        }
    }

    private void notifyResponse(String operation, Object request, Object response, ObservationSpan span) {
        if (responseObserver == null) return;
        try { responseObserver.onResponse(operation, request, response, span); }
        catch (RuntimeException ignored) { /* Observability must not change the call result. */ }
    }

    private Map<String, Object> attributes(String operation, Object request) {
        Map<String, Object> attributes = protocolAttributes(request);
        if (extraAttributes != null) {
            try {
                Map<String, ?> extra = extraAttributes.apply(operation, request);
                if (extra != null) attributes.putAll(extra);
            } catch (RuntimeException ignored) { /* Keep the protocol call functional. */ }
        }
        attributes.put("operation.name", operation);
        return attributes;
    }

    static Map<String, Object> protocolAttributes(Object request) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (request instanceof MessageSendParams params && params.message() != null) message(values, params.message());
        else if (request instanceof TaskQueryParams params) put(values, "task_id", params.id());
        else if (request instanceof CancelTaskParams params) put(values, "task_id", params.id());
        else if (request instanceof TaskIdParams params) put(values, "task_id", params.id());
        else if (request instanceof ListTasksParams params) put(values, "context_id", params.contextId());
        else if (request instanceof TaskPushNotificationConfig params) { put(values, "task_id", params.taskId()); put(values, "config_id", params.id()); }
        else if (request instanceof GetTaskPushNotificationConfigParams params) { put(values, "task_id", params.taskId()); put(values, "config_id", params.id()); }
        else if (request instanceof ListTaskPushNotificationConfigsParams params) put(values, "task_id", params.id());
        else if (request instanceof DeleteTaskPushNotificationConfigParams params) { put(values, "task_id", params.taskId()); put(values, "config_id", params.id()); }
        return values;
    }

    static Map<String, Object> eventAttributes(String operation, StreamingEventKind event) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("operation.name", operation);
        if (event == null) return values;
        values.put("streaming-event", event.getClass().getSimpleName());
        if (event instanceof TaskStatusUpdateEvent status) {
            put(values, "task_id", status.taskId());
            put(values, "context_id", status.contextId());
            if (status.status() != null && status.status().state() != null)
                put(values, "task.status.state", status.status().state().name().replaceFirst("^TASK_STATE_", "").toLowerCase(java.util.Locale.ROOT));
        } else if (event instanceof TaskArtifactUpdateEvent artifact) {
            put(values, "task_id", artifact.taskId());
            put(values, "context_id", artifact.contextId());
            if (artifact.artifact() != null) {
                put(values, "artifact.name", artifact.artifact().name());
                if (artifact.artifact().parts() != null) values.put("parts.number", artifact.artifact().parts().size());
            }
            if (artifact.append() != null) values.put("artifact.append", artifact.append());
            if (artifact.lastChunk() != null) values.put("artifact.last_chunk", artifact.lastChunk());
        } else if (event instanceof Message message) {
            message(values, message);
        }
        return values;
    }

    private static void message(Map<String, Object> values, Message message) {
        put(values, "task_id", message.taskId());
        put(values, "context_id", message.contextId());
        put(values, "message_id", message.messageId());
        if (message.role() != null) put(values, "role", message.role().name());
        if (message.parts() != null) values.put("parts.number", message.parts().size());
        if (message.extensions() != null && !message.extensions().isEmpty()) put(values, "extensions", String.join(",", message.extensions()));
    }

    private static void put(Map<String, Object> values, String name, String value) {
        if (value != null && !value.isBlank()) values.put(name, value);
    }

    private static ClientCallContext propagated(ClientCallContext original) {
        Map<String, Object> state = original == null || original.getState() == null
            ? new LinkedHashMap<>() : original.getState();
        Map<String, String> headers = new LinkedHashMap<>();
        if (original != null && original.getHeaders() != null) headers.putAll(original.getHeaders());
        TraceContextPropagation.inject(headers, Map::put);
        return new ClientCallContext(state, headers);
    }

    private void recordDuration(String operation, long start, Throwable error, boolean streaming, ObservationSpan span) {
        Map<String, Object> dimensions = new LinkedHashMap<>();
        dimensions.put("operation.name", operation);
        if (error != null) dimensions.put("error.type", errorType(error));
        double seconds = (System.nanoTime() - start) / 1_000_000_000.0;
        observe.metric("gen_ai.client.operation.duration", seconds, dimensions, span);
        if (streaming) observe.metric("gen_ai.agent.a2a.streaming.duration", seconds, dimensions, span);
    }

    private static String errorType(Throwable error) {
        String name = error.getClass().getSimpleName();
        return name.isBlank() ? error.getClass().getName() : name;
    }

    private static Throwable unwrap(Throwable failure) {
        if (failure instanceof CompletionException && failure.getCause() != null) return failure.getCause();
        return failure;
    }

    @FunctionalInterface private interface Call<T> { T invoke(ClientCallContext context); }
    @FunctionalInterface private interface StreamCall {
        void invoke(Consumer<StreamingEventKind> events, Consumer<Throwable> errors, ClientCallContext context);
    }
}
