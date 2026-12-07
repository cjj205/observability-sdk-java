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

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskTraceContextTest {
    @Test void restoresPersistedTraceWithoutInheritingWorkerContext(@TempDir Path directory) throws Exception {
        var parent = Span.wrap(SpanContext.create("0123456789abcdef0123456789abcdef", "0123456789abcdef",
            TraceFlags.getSampled(), TraceState.getDefault()));
        var saved = TaskTraceContext.capture(Context.root().with(parent)).orElseThrow();
        assertEquals(1, saved.headers().size());
        var file = directory.resolve("carrier.properties");
        var output = new Properties();
        output.putAll(saved.headers());
        try (var stream = Files.newOutputStream(file)) { output.store(stream, "synthetic task trace"); }
        var input = new Properties();
        try (var stream = Files.newInputStream(file)) { input.load(stream); }
        var restored = TaskTraceContext.fromHeaders(Map.of("traceparent", input.getProperty("traceparent"),
            "authorization", "synthetic-secret")).orElseThrow();
        assertFalse(restored.headers().toString().contains("synthetic-secret"));
        var span = Span.fromContext(restored.restore()).getSpanContext();
        assertEquals(parent.getSpanContext().getTraceId(), span.getTraceId());
        assertEquals(parent.getSpanContext().getSpanId(), span.getSpanId());
        assertTrue(span.isRemote());
        assertThrows(UnsupportedOperationException.class, () -> restored.headers().put("other", "value"));
    }

    @Test void missingOrInvalidCarrierDoesNotInventParent() {
        assertTrue(TaskTraceContext.capture(Context.root()).isEmpty());
        assertTrue(TaskTraceContext.fromHeaders(Map.of()).isEmpty());
        assertTrue(TaskTraceContext.fromHeaders(Map.of("traceparent", "invalid")).isEmpty());
    }
}
