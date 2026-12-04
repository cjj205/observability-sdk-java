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

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import net.openan.observability.Observability;
import net.openan.observability.SignalKind;
import net.openan.observability.TraceContextPropagation;

/** Observes one synchronous A2A HTTP+JSON handler invocation. */
public final class ObservedHttpHandler implements HttpHandler {
    private static final TraceContextPropagation.Getter<Headers> HEADERS = new TraceContextPropagation.Getter<>() {
        @Override public Iterable<String> keys(Headers carrier) { return carrier.keySet(); }
        @Override public String get(Headers carrier, String key) { return carrier.getFirst(key); }
    };
    private final HttpHandler delegate;
    private final Observability observe;
    private final String operation;

    /**
     * The supplied operation must be the A2A protocol operation served by this handler.
     * Do not use this wrapper for an already-instrumented handler, or for work whose HTTP
     * response continues after {@code handle} returns. It does not instrument the task lifecycle.
     */
    public ObservedHttpHandler(HttpHandler delegate, Observability observe, String operation) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.observe = Objects.requireNonNull(observe, "observe");
        this.operation = Objects.requireNonNull(operation, "operation");
        if (delegate instanceof ObservedHttpHandler) throw new IllegalArgumentException("handler is already instrumented");
        if (!operation.equals("SendMessage")) throw new IllegalArgumentException("only synchronous SendMessage is supported");
    }

    @Override public void handle(HttpExchange exchange) throws IOException {
        var parent = TraceContextPropagation.extract(exchange.getRequestHeaders(), HEADERS);
        try (var parentScope = parent.makeCurrent();
             var span = observe.trace(operation, SignalKind.SERVER, Map.of("operation.name", operation, "transport", "HTTP+JSON"));
             var scope = span.makeCurrent()) {
            try {
                delegate.handle(exchange);
                // A returned handler does not establish that the business task succeeded.
            } catch (IOException | RuntimeException | Error failure) {
                span.attributes(Map.of("error.type", failure.getClass().getName()));
                span.error();
                throw failure;
            }
        }
    }
}
