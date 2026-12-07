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
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import net.openan.observability.Observability;
import net.openan.observability.ObservationSpan;
import net.openan.observability.SignalKind;
import org.a2aproject.sdk.spec.StreamingEventKind;

/** Creates one span per subscribed A2A response stream. */
final class ObservedServerPublisher implements Flow.Publisher<StreamingEventKind> {
    private final Flow.Publisher<StreamingEventKind> delegate;
    private final Observability observe;
    private final Context parent;
    private final String operation;
    private final Map<String, Object> attributes;

    ObservedServerPublisher(Flow.Publisher<StreamingEventKind> delegate, Observability observe,
            Context parent, String operation, Map<String, Object> attributes) {
        this.delegate = delegate; this.observe = observe; this.parent = parent;
        this.operation = operation; this.attributes = Map.copyOf(attributes);
    }

    @Override public void subscribe(Flow.Subscriber<? super StreamingEventKind> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        ObservationSpan span;
        try (var scope = parent.makeCurrent()) { span = observe.trace(operation, SignalKind.SERVER, attributes); }
        var state = new State(span);
        try (var scope = span.makeCurrent()) {
            try { delegate.subscribe(new Observer(subscriber, state)); }
            catch (RuntimeException | Error failure) { state.finish(failure); throw failure; }
        }
    }

    private final class State {
        final ObservationSpan span;
        final AtomicBoolean finished = new AtomicBoolean();
        State(ObservationSpan span) { this.span = span; }
        void finish(Throwable failure) {
            if (!finished.compareAndSet(false, true)) return;
            try (var end = observe.trace(operation + "-end", SignalKind.SERVER, Map.of("operation.name", operation), span)) {
                if (failure == null) { end.ok(); span.ok(); }
                else {
                    String type = failure.getClass().getName();
                    end.attributes(Map.of("error.type", type));
                    span.attributes(Map.of("error.type", type));
                    end.error(); span.error();
                }
            } finally { span.close(); }
        }
    }

    private final class Observer implements Flow.Subscriber<StreamingEventKind> {
        private final Flow.Subscriber<? super StreamingEventKind> downstream;
        private final State state;
        Observer(Flow.Subscriber<? super StreamingEventKind> downstream, State state) { this.downstream = downstream; this.state = state; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            try (var scope = state.span.makeCurrent()) {
                downstream.onSubscribe(new Flow.Subscription() {
                    @Override public void request(long n) {
                        try (var ignored = state.span.makeCurrent()) { subscription.request(n); }
                    }
                    @Override public void cancel() {
                        try { subscription.cancel(); }
                        finally { state.finish(new CancellationException()); }
                    }
                });
            }
        }
        @Override public void onNext(StreamingEventKind event) {
            if (state.finished.get()) { downstream.onNext(event); return; }
            try (var span = observe.trace(operation + "-event", SignalKind.SERVER,
                    ObservedClientTransport.eventAttributes(operation, event), state.span);
                    var scope = span.makeCurrent()) {
                try { downstream.onNext(event); span.ok(); }
                catch (RuntimeException | Error failure) { span.error(); state.finish(failure); throw failure; }
            }
        }
        @Override public void onError(Throwable failure) {
            try (var scope = state.span.makeCurrent()) {
                try { downstream.onError(failure); }
                finally { state.finish(failure); }
            }
        }
        @Override public void onComplete() {
            try (var scope = state.span.makeCurrent()) {
                try { downstream.onComplete(); state.finish(null); }
                catch (RuntimeException | Error failure) { state.finish(failure); throw failure; }
            }
        }
    }
}
