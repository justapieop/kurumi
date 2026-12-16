package dev.justapie.kurumi.infrastructure.common.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoggingProfilesTest {
    @ParameterizedTest
    @CsvSource({"dev,dev,DEBUG", "test,test,WARN", "prod,prod,INFO",
            "'test,dev',test,WARN", "'prod,test,dev',prod,INFO"})
    void profileSelectsSafeLogLevels(String profiles, String mode, String level) {
        new ApplicationContextRunner()
                .withPropertyValues("spring.profiles.active=" + profiles)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> {
                    var env = context.getEnvironment();
                    assertEquals("%5p [" + mode + "]", env.getProperty("logging.pattern.level"));
                    assertEquals(level, env.getProperty("logging.level.dev.justapie.kurumi"));
                    assertEquals(level, env.getProperty("logging.level.kurumi.audit.authorization"));
                    assertEquals(level, env.getProperty("logging.level.kurumi.audit.authentication"));
                    assertEquals("OFF", env.getProperty("logging.level.org.hibernate.orm.jdbc.bind"));
                    assertEquals("OFF", env.getProperty("logging.level.org.apache.hc.client5.http.headers"));
                });
    }
}
