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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.openan.a2at.sdk.llm.LLMClient;
import net.openan.a2at.sdk.llm.LLMResponse;
import net.openan.observability.a2at.ObservedLlmClient;
import org.junit.jupiter.api.Test;

class ObservedLlmClientTest {
    private static final String INPUT = "gen_ai.client.inference.usage.input_tokens";
    private static final String OUTPUT = "gen_ai.client.inference.usage.output_tokens";

    @Test void recordsProviderUsageWithConfiguredDimensionsExactlyOnce() {
        var reader = InMemoryMetricReader.create();
        try (var sdk = OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()) {
            var response = new LLMResponse("content", "response-model", Map.of("prompt_tokens", 13, "completion_tokens", 7), Map.of());
            var observedUsage = new AtomicReference<List<Long>>();
            var client = new ObservedLlmClient((messages, schema, temperature, max) -> response, new Observability(sdk),
                "openai", "chat", "text", "diagnosis-agent", "request-model",
                (input, output) -> observedUsage.set(List.of(input, output)));
            assertSame(response, client.structured(List.of(), Map.of(), null, null));
            assertEquals(List.of(13L, 7L), observedUsage.get());
            var input = point(reader, INPUT);
            var output = point(reader, OUTPUT);
            assertEquals(13, input.getValue());
            assertEquals(7, output.getValue());
            assertEquals("openai", input.getAttributes().get(AttributeKey.stringKey("gen_ai.provider.name")));
            assertEquals("chat", input.getAttributes().get(AttributeKey.stringKey("gen_ai.operation.name")));
            assertEquals("text", input.getAttributes().get(AttributeKey.stringKey("gen_ai.token.modality")));
            assertEquals("diagnosis-agent", input.getAttributes().get(AttributeKey.stringKey("gen_ai.agent.name")));
            assertEquals("request-model", input.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model")));
        }
    }

    @Test void absentAndUnknownZeroUsageDoNotCreateTokenSamples() {
        var reader = InMemoryMetricReader.create();
        try (var sdk = OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()) {
            LLMClient missing = (messages, schema, temperature, max) -> new LLMResponse("ok", "m", Map.of(), Map.of());
            LLMClient unknown = (messages, schema, temperature, max) -> new LLMResponse("ok", "m",
                Map.of("prompt_tokens", 0, "completion_tokens", 0, "total_tokens", 0), Map.of());
            new ObservedLlmClient(missing, new Observability(sdk), "openai", "chat", "text", null, null)
                .structured(List.of(), Map.of(), null, null);
            new ObservedLlmClient(unknown, new Observability(sdk), "openai", "chat", "text", null, null)
                .structured(List.of(), Map.of(), null, null);
            assertTrue(reader.collectAllMetrics().stream().noneMatch(m -> m.getName().equals(INPUT) || m.getName().equals(OUTPUT)));
        }
    }

    @Test void partialUsageRecordsOnlyTheKnownDirection() {
        var reader = InMemoryMetricReader.create();
        try (var sdk = OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()) {
            var client = new ObservedLlmClient((messages, schema, temperature, max) ->
                new LLMResponse("ok", "m", Map.of("prompt_tokens", 8), Map.of()),
                new Observability(sdk), "openai", "chat", "text", null, null);
            client.structured(List.of(), Map.of(), null, null);
            assertEquals(8, point(reader, INPUT).getValue());
            assertTrue(reader.collectAllMetrics().stream().noneMatch(m -> m.getName().equals(OUTPUT)));
        }
    }

    @Test void explicitPresenceDistinguishesRealZeroFromUnavailableUsage() {
        var reader = InMemoryMetricReader.create();
        try (var sdk = OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()) {
            var observe = new Observability(sdk);
            var unknown = new ObservedLlmClient((messages, schema, temperature, max) ->
                new LLMResponse("ok", "m", Map.of("prompt_tokens", 3, "completion_tokens", 2), Map.of("usagePresent", false)),
                observe, "openai", "chat", "text", null, null);
            unknown.structured(List.of(), Map.of(), null, null);
            assertTrue(reader.collectAllMetrics().stream().noneMatch(m -> m.getName().equals(INPUT) || m.getName().equals(OUTPUT)));
            var captured = new AtomicReference<List<Long>>();
            var zero = new ObservedLlmClient((messages, schema, temperature, max) ->
                new LLMResponse("ok", "m", Map.of("prompt_tokens", 0, "completion_tokens", 0), Map.of("usagePresent", true)),
                observe, "openai", "chat", "text", null, null, (input, output) -> captured.set(List.of(input, output)));
            zero.structured(List.of(), Map.of(), null, null);
            assertEquals(List.of(0L, 0L), captured.get());
            assertEquals(0, point(reader, INPUT).getValue());
            assertEquals(0, point(reader, OUTPUT).getValue());
        }
    }

    @Test void preservesProviderErrorsAndIgnoresListenerErrors() {
        var reader = InMemoryMetricReader.create();
        try (var sdk = OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()) {
            var observe = new Observability(sdk);
            var failure = new IllegalStateException("synthetic failure");
            LLMClient failing = (messages, schema, temperature, max) -> { throw failure; };
            var bad = new ObservedLlmClient(failing, observe, "openai", "chat", "text", null, null);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> bad.structured(List.of(), Map.of(), null, null)));
            assertTrue(reader.collectAllMetrics().stream().noneMatch(m -> m.getName().equals(INPUT) || m.getName().equals(OUTPUT)));
            var response = new LLMResponse("ok", "m", Map.of("prompt_tokens", 4, "completion_tokens", 2), Map.of());
            var good = new ObservedLlmClient((messages, schema, temperature, max) -> response, observe,
                "openai", "chat", "text", null, null, (input, output) -> { throw new IllegalStateException(); });
            assertSame(response, good.structured(List.of(), Map.of(), null, null));
            assertEquals(4, point(reader, INPUT).getValue());
            assertThrows(IllegalArgumentException.class,
                () -> new ObservedLlmClient(good, observe, "openai", "chat", "text", null, null));
        }
    }

    private static io.opentelemetry.sdk.metrics.data.LongPointData point(InMemoryMetricReader reader, String name) {
        MetricData metric = reader.collectAllMetrics().stream().filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
        return metric.getLongSumData().getPoints().iterator().next();
    }
}
