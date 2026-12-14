package dev.justapie.kurumi.infrastructure.common.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.cache.Cache;
import org.springframework.data.redis.cache.RedisCacheWriter;

/** Instrument the synchronous writer so dynamic cache names, keys and payloads never become tags. */
@Slf4j
@RequiredArgsConstructor
final class RedisCacheMetrics implements MethodInterceptor {
    private final MeterRegistry registry;

    RedisCacheWriter observe(RedisCacheWriter writer) {
        var proxy = new ProxyFactory();
        proxy.setTarget(writer);
        proxy.setInterfaces(RedisCacheWriter.class);
        proxy.addAdvice(this);
        return (RedisCacheWriter) proxy.getProxy(RedisCacheWriter.class.getClassLoader());
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        String operation = switch (invocation.getMethod().getName()) {
            case "get" -> "get";
            case "put", "putIfAbsent" -> "put";
            case "evict", "evictIfPresent" -> "evict";
            case "clear", "invalidate" -> "clear";
            default -> null;
        };
        if (operation == null) return invocation.proceed();

        // A synchronized cache read returns the loaded value even on a miss.
        var args = invocation.getArguments();
        var loaded = new AtomicBoolean();
        if (operation.equals("get") && args.length > 2 && args[2] instanceof Supplier<?> loader) {
            args[2] = (Supplier<?>) () -> {
                loaded.set(true);
                return loader.get();
            };
        }
        var sample = Timer.start(this.registry);
        String result = "error";
        try {
            Object value = invocation.proceed();
            result = operation.equals("get") ? (value == null || loaded.get() ? "miss" : "hit") : "success";
            log.debug("Redis cache {} {}", operation, result);
            return value;
        } catch (Cache.ValueRetrievalException failure) {
            result = "loader_error";
            throw failure;
        } catch (RuntimeException failure) {
            log.warn("Redis cache {} failed", operation);
            throw failure;
        } finally {
            sample.stop(this.registry.timer("kurumi.cache.operation", "operation", operation, "result", result));
        }
    }
}
