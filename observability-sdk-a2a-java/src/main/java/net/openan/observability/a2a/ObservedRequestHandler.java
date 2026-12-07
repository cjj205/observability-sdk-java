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

import io.opentelemetry.context.Context;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.concurrent.Flow;
import net.openan.observability.Observability;
import net.openan.observability.SignalKind;
import net.openan.observability.TraceContextPropagation;
import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.StreamingEventKind;

/** Observes synchronous A2A Java request handler calls. */
public final class ObservedRequestHandler implements InvocationHandler {
    private static final Map<String, String> OPERATIONS = Map.of(
        "onGetTask", "GetTask", "onListTasks", "ListTasks", "onCancelTask", "CancelTask",
        "onMessageSend", "SendMessage", "onCreateTaskPushNotificationConfig", "CreateTaskPushNotificationConfig",
        "onGetTaskPushNotificationConfig", "GetTaskPushNotificationConfig",
        "onListTaskPushNotificationConfigs", "ListTaskPushNotificationConfigs",
        "onDeleteTaskPushNotificationConfig", "DeleteTaskPushNotificationConfig");
    private static final TraceContextPropagation.Getter<Map<String, String>> HEADERS = new TraceContextPropagation.Getter<>() {
        @Override public Iterable<String> keys(Map<String, String> headers) { return headers.keySet(); }
        @Override public String get(Map<String, String> headers, String key) {
            return headers.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(key))
                .map(Map.Entry::getValue).findFirst().orElse(null);
        }
    };
    private final RequestHandler delegate;
    private final Observability observe;
    private final Function<ServerCallContext, Map<String, String>> headers;

    private ObservedRequestHandler(RequestHandler delegate, Observability observe,
            Function<ServerCallContext, Map<String, String>> headers) {
        this.delegate = delegate;
        this.observe = observe;
        this.headers = headers;
    }

    /**
     * Wraps the handler once. The optional extractor must return the actual incoming transport
     * headers; when omitted the host's current context is used. Authorization checks pass through.
     * Unary spans measure handler invocation; streaming spans measure each actual subscription.
     * Neither duration implies task completion.
     */
    public static RequestHandler wrap(RequestHandler delegate, Observability observe,
            Function<ServerCallContext, Map<String, String>> headers) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(observe, "observe");
        if (Proxy.isProxyClass(delegate.getClass()) && Proxy.getInvocationHandler(delegate) instanceof ObservedRequestHandler)
            throw new IllegalArgumentException("handler is already instrumented");
        return (RequestHandler) Proxy.newProxyInstance(RequestHandler.class.getClassLoader(),
            new Class<?>[] {RequestHandler.class}, new ObservedRequestHandler(delegate, observe, headers));
    }

    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String streamOperation = switch (method.getName()) {
            case "onMessageSendStream" -> "SendStreamingMessage";
            case "onSubscribeToTask" -> "SubscribeToTask";
            default -> null;
        };
        if (streamOperation != null) {
            Context parent = parent((ServerCallContext) args[1]);
            Map<String, Object> attributes = new LinkedHashMap<>(ObservedClientTransport.protocolAttributes(args[0]));
            attributes.put("operation.name", streamOperation);
            try (var scope = parent.makeCurrent()) {
                try {
                    @SuppressWarnings("unchecked")
                    Flow.Publisher<StreamingEventKind> publisher = (Flow.Publisher<StreamingEventKind>) call(method, args);
                    return publisher == null ? null : new ObservedServerPublisher(publisher, observe, parent, streamOperation, attributes);
                } catch (Throwable failure) {
                    try (var span = observe.trace(streamOperation, SignalKind.SERVER, attributes)) {
                        span.attributes(Map.of("error.type", failure.getClass().getName()));
                        span.error();
                    }
                    throw failure;
                }
            }
        }
        String operation = OPERATIONS.get(method.getName());
        if (operation == null) return call(method, args);
        Context parent = parent((ServerCallContext) args[1]);
        Map<String, Object> attributes = new LinkedHashMap<>(ObservedClientTransport.protocolAttributes(args[0]));
        attributes.put("operation.name", operation);
        try (var parentScope = parent.makeCurrent();
                var span = observe.trace(operation, SignalKind.SERVER, attributes);
                var scope = span.makeCurrent()) {
            try { return call(method, args); }
            catch (Throwable failure) {
                span.attributes(Map.of("error.type", failure.getClass().getName()));
                span.error();
                throw failure;
            }
        }
    }

    private Object call(Method method, Object[] args) throws Throwable {
        try { return method.invoke(delegate, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }

    private Context parent(ServerCallContext call) {
        if (headers == null) return Context.current();
        try {
            Map<String, String> carrier = headers.apply(call);
            return carrier == null ? Context.root() : TraceContextPropagation.extract(carrier, HEADERS);
        } catch (RuntimeException ignored) { return Context.root(); }
    }
}
