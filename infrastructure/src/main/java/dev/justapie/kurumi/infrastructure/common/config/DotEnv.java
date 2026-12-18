package dev.justapie.kurumi.infrastructure.common.config;

import dev.justapie.kurumi.infrastructure.auth.providers.OAuth2Provider;
import io.github.cdimascio.dotenv.Dotenv;
import io.github.cdimascio.dotenv.DotenvException;
import java.nio.file.Files;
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
        var settings = read(Path.of(".env"));
        String url = environment.getProperty("DB_URL", settings.getProperty("DB_URL", ""));
        if (!url.isBlank()) settings.setProperty("kurumi.local-jdbc-url", "jdbc:" + url);
        environment.getPropertySources().addLast(new PropertiesPropertySource("kurumiDotEnv", settings));
    }

    public static Properties read(Path path) {
        var settings = new Properties();
        if (Files.notExists(path)) return settings;

        Dotenv dotenv;
        Path file = path.toAbsolutePath();
        try {
            dotenv = Dotenv.configure().directory(file.getParent().toString()).filename(file.getFileName().toString()).load();
        } catch (DotenvException e) {
            throw new IllegalArgumentException("Cannot parse .env. Use KEY=value syntax and see .env.example for supported inputs.");
        }
        for (var entry : dotenv.entries(Dotenv.Filter.DECLARED_IN_ENV_FILE)) {
            String key = entry.getKey();
            String value = entry.getValue();
            boolean valid = switch (key) {
                case "PROFILE" -> value.equals("dev") || value.equals("test") || value.equals("prod");
                case "DB_USERNAME", "DB_PASSWORD", "REDIS_USERNAME", "REDIS_PASSWORD" -> true;
                case "OPENBAO_SCHEME" -> value.equals("http") || value.equals("https");
                case "KURUMI_TOKEN_ISSUER" -> !value.isBlank();
                case "PUBLIC_BASE_URL" -> OAuth2Provider.isValidOrigin(value);
                case "REDIS_URL" -> {
                    RedisEndpoint.parse(value);
                    yield true;
                }
                case "OPENBAO_HOST", "OPENBAO_CA_RESOURCE", "OPENBAO_ROLE_ID",
                        "OPENBAO_SECRET_ID_FILE",
                        "OPENBAO_WRAP_TOKEN_FILE", "OPENBAO_REDIS_WRAP_TOKEN_FILE",
                        "SPRING_DATA_REDIS_HOST" -> !value.isBlank();
                case "OPENBAO_PORT", "SPRING_DATA_REDIS_PORT" -> value.matches("[0-9]{1,5}") && Integer.parseInt(value) > 0
                        && Integer.parseInt(value) <= 65535;
                case "PORT" -> value.matches("[0-9]{1,5}") && Integer.parseInt(value) <= 65535;
                case "DB_URL" -> value.matches("postgresql://(?:[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:]+\\])(?::[0-9]{1,5})?/[a-zA-Z0-9_.-]+(?:\\?sslmode=(?:disable|allow|prefer|require|verify-ca|verify-full))?");
                default -> false;
            };
            if (!valid) {
                throw new IllegalArgumentException("Invalid .env setting. See .env.example for supported inputs.");
            }
            settings.setProperty(key, value);
        }
        return settings;
    }
}
