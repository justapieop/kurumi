package dev.justapie.kurumi.infrastructure.common.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Properties;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertiesPropertySource;

public final class DotEnv implements EnvironmentPostProcessor, Ordered {
    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER - 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        try {
            var settings = read(Path.of(".env"));
            String url = environment.getProperty("DB_URL", settings.getProperty("DB_URL"));
            if (url != null && !url.isBlank()) settings.setProperty("kurumi.local-jdbc-url", "jdbc:" + url);
            environment.getPropertySources().addLast(new PropertiesPropertySource("kurumiDotEnv", settings));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read .env", e);
        }
    }

    static Properties read(Path path) throws IOException {
        var settings = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            settings.load(reader);
        } catch (NoSuchFileException missing) {
            return settings;
        }
        for (String key : settings.stringPropertyNames()) {
            String value = settings.getProperty(key);
            boolean valid = switch (key) {
                case "PROFILE" -> value.equals("dev") || value.equals("test") || value.equals("prod");
                case "DB_USERNAME", "DB_PASSWORD", "REDIS_USERNAME", "REDIS_PASSWORD" -> true;
                case "SPRING_DATA_REDIS_HOST" -> !value.isBlank();
                case "SPRING_DATA_REDIS_PORT" -> value.matches("[0-9]{1,5}") && Integer.parseInt(value) > 0
                        && Integer.parseInt(value) <= 65535;
                case "PORT" -> value.matches("[0-9]{1,5}") && Integer.parseInt(value) <= 65535;
                case "DB_URL" -> value.matches("postgresql://(?:[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:]+\\])(?::[0-9]{1,5})?/[a-zA-Z0-9_.-]+(?:\\?sslmode=(?:disable|allow|prefer|require|verify-ca|verify-full))?");
                default -> false;
            };
            if (!valid) {
                throw new IllegalArgumentException("Invalid .env setting. See .env.example for supported inputs.");
            }
        }
        return settings;
    }
}
