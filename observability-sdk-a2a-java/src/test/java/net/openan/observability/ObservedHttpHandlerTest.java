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
package net.openan.observability;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.openan.observability.a2a.ObservedHttpHandler;
import org.junit.jupiter.api.Test;

class ObservedHttpHandlerTest {
    @Test void recordsHandlerExceptionWithoutLeakingMessage() throws Exception {
        var exporter = InMemorySpanExporter.create();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build()) {
            var observe = new Observability(sdk);
            server.createContext("/message:send", new ObservedHttpHandler(exchange -> {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                throw new IllegalStateException("password=synthetic-secret");
            }, observe, "SendMessage"));
            server.start();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/message:send"))
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(500, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            for (int i = 0; i < 100 && exporter.getFinishedSpanItems().isEmpty(); i++) Thread.sleep(10);
            var spans = exporter.getFinishedSpanItems();
            assertEquals(1, spans.size());
            assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, spans.get(0).getStatus().getStatusCode());
            assertFalse(spans.get(0).toString().contains("synthetic-secret"));
        } finally { server.stop(0); }
    }

    @Test void linksRealHttpRequestAndDoesNotInventTaskSuccess() throws Exception {
        var exporter = InMemorySpanExporter.create();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var done = new CountDownLatch(1);
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()).build()) {
            var observe = new Observability(sdk);
            var handler = new ObservedHttpHandler(exchange -> {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                done.countDown();
            }, observe, "SendMessage");
            assertThrows(IllegalArgumentException.class, () -> new ObservedHttpHandler(handler, observe, "SendMessage"));
            assertThrows(IllegalArgumentException.class, () -> new ObservedHttpHandler(handler, observe, "SendStreamingMessage"));
            server.createContext("/message:send", handler);
            server.start();
            var clientSpan = observe.trace("SendMessage", SignalKind.CLIENT, Map.of("operation.name", "SendMessage"));
            var headers = new LinkedHashMap<String, String>();
            try (var scope = clientSpan.makeCurrent()) { TraceContextPropagation.inject(headers, Map::put); }
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/message:send"))
                .timeout(Duration.ofSeconds(5)).header("traceparent", headers.get("traceparent"))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(202, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertTrue(done.await(5, TimeUnit.SECONDS));
            server.stop(0);
            clientSpan.end();
            var spans = exporter.getFinishedSpanItems();
            assertEquals(2, spans.size());
            var client = spans.stream().filter(s -> s.getKind() == io.opentelemetry.api.trace.SpanKind.CLIENT).findFirst().orElseThrow();
            var received = spans.stream().filter(s -> s.getKind() == io.opentelemetry.api.trace.SpanKind.SERVER).findFirst().orElseThrow();
            assertEquals(client.getTraceId(), received.getTraceId());
            assertEquals(client.getSpanId(), received.getParentSpanId());
            assertEquals(io.opentelemetry.api.trace.StatusCode.UNSET, received.getStatus().getStatusCode());
        } finally { server.stop(0); }
    }
}
