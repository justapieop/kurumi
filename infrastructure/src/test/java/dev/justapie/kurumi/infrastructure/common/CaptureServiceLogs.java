package dev.justapie.kurumi.infrastructure.common;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Isolate INFO assertions from profile settings left by earlier Spring contexts in this JVM. */
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith({OutputCaptureExtension.class, CaptureServiceLogs.Levels.class})
public @interface CaptureServiceLogs {
    final class Levels implements BeforeEachCallback {
        @Override
        public void beforeEach(ExtensionContext context) {
            var logging = LoggingSystem.get(this.getClass().getClassLoader());
            var store = context.getStore(ExtensionContext.Namespace.create(Levels.class));
            for (var name : new String[]{"dev.justapie.kurumi", "kurumi.audit.authorization", "com.zaxxer.hikari.HikariDataSource"}) {
                var config = logging.getLoggerConfiguration(name);
                var old = config == null ? null : config.getConfiguredLevel();
                store.put(name, (AutoCloseable) () -> logging.setLogLevel(name, old));
                logging.setLogLevel(name, LogLevel.INFO);
            }
        }
    }
}
