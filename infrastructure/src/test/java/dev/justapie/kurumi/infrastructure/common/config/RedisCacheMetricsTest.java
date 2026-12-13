package dev.justapie.kurumi.infrastructure.common.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.cache.RedisCacheWriter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class RedisCacheMetricsTest {
    @Test
    void measuresOperationsAndPropagatesFailuresWithoutLoggingInputs(CapturedOutput output) {
        var registry = new SimpleMeterRegistry();
        try {
            var delegate = mock(RedisCacheWriter.class);
            var writer = new RedisCacheMetrics(registry).observe(delegate);
            String name = "private-cache";
            byte[] key = "private-key".getBytes(StandardCharsets.UTF_8);
            byte[] value = "private-payload".getBytes(StandardCharsets.UTF_8);
            var ttl = Duration.ofSeconds(30);
            when(delegate.get(name, key)).thenReturn(null, value);
            assertNull(writer.get(name, key));
            assertSame(value, writer.get(name, key));
            when(delegate.get(eq(name), eq(key), any(), eq(ttl), eq(false))).thenAnswer(call -> {
                Supplier<byte[]> loader = call.getArgument(2);
                return loader.get();
            });
            assertSame(value, writer.get(name, key, () -> value, ttl, false));
            var failure = new IllegalStateException("private-error");
            doThrow(failure).when(delegate).put(name, key, value, ttl);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> writer.put(name, key, value, ttl)));

            assertEquals(1, registry.get("kurumi.cache.operation").tags("operation", "get", "result", "hit").timer().count());
            assertEquals(2, registry.get("kurumi.cache.operation").tags("operation", "get", "result", "miss").timer().count());
            assertEquals(1, registry.get("kurumi.cache.operation").tags("operation", "put", "result", "error").timer().count());
            registry.getMeters().forEach(meter -> assertThat(meter.getId().toString()).doesNotContain("private-"));
            assertThat(output.getAll()).contains("Redis cache put failed").doesNotContain("private-");
        } finally {
            registry.close();
        }
    }
}
