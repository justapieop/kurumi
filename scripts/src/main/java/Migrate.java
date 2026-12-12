import io.github.cdimascio.dotenv.Dotenv;
import io.github.cdimascio.dotenv.DotenvException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.client.ClientHttpRequestFactoryFactory;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.ClientOptions;
import org.springframework.vault.support.SslConfiguration;
import org.springframework.vault.support.VaultToken;

/** Standalone Flyway process. No Kurumi application context or runtime pools. */
public final class Migrate {
    public static void main(String[] args) throws IOException {
        String mode = args[0];
        Dotenv env;
        try {
            env = Dotenv.configure().ignoreIfMissing().load();
        } catch (DotenvException invalid) {
            throw new IllegalArgumentException("Invalid .env file");
        }
        String profile = env.get("SPRING_PROFILES_ACTIVE", env.get("PROFILE", "prod"));
        switch (profile) {
            case "dev" -> run(config(mode).dataSource(jdbc(env.get("DB_URL", "postgresql://localhost:5432/kurumi")),
                    env.get("DB_USERNAME", "postgres"), env.get("DB_PASSWORD", "postgres")), mode);
            case "prod" -> withProduction(env, mode, configuration -> run(configuration, mode));
            default -> throw new IllegalArgumentException("Choose exactly one migration profile: dev or prod");
        }
    }

    static void withProduction(Dotenv env, String mode, Consumer<FluentConfiguration> action) throws IOException {
        var vault = login(env);
        try {
            action.accept(production(vault, env.get("DB_URL"), mode));
        } finally {
            vault.write("auth/token/revoke-self", Map.of());
        }
    }

    static FluentConfiguration config(String mode) {
        return Flyway.configure().locations("filesystem:scripts/sql").failOnMissingLocations(true)
                .validateMigrationNaming(true).baselineVersion("0").baselineOnMigrate("baseline".equals(mode));
    }

    static void run(FluentConfiguration config, String mode) {
        var flyway = config.load();
        switch (mode) {
            case "info" -> {
                for (var migration : flyway.info().all()) {
                    System.out.printf("%s  %s  %s%n", migration.getVersion(), migration.getState(), migration.getDescription());
                }
            }
            case "migrate", "baseline" -> System.out.println("Migrations applied: " + flyway.migrate().migrationsExecuted);
            default -> throw new IllegalArgumentException("Unknown migration mode");
        }
    }

    static FluentConfiguration production(VaultOperations vault, String fallback, String mode) {
        var kv = vault.opsForVersionedKeyValue("kurumi-config");
        var entry = kv.get("prod/resources");
        if (entry == null || !entry.hasData()) throw new IllegalStateException("Missing kurumi-config/prod/resources");
        var names = entry.getRequiredData();
        String role = name(names, "FLYWAY_ROLE");
        String owner = name(names, "FLYWAY_OWNER");
        if (role.equals(name(names, "POSTGRES_ROLE")) || role.equals(names.get("REDIS_ROLE"))) {
            throw new IllegalStateException("Flyway requires a dedicated database role");
        }
        var postgres = kv.get("prod/postgres");
        String url = jdbc(postgres != null && postgres.hasData() && postgres.getRequiredData().containsKey("DB_URL")
                ? required(postgres.getRequiredData(), "DB_URL") : fallback);
        var lease = vault.read("database/creds/" + role);
        if (lease == null || lease.getLeaseDuration() <= 0 || lease.getLeaseId() == null || lease.getLeaseId().isBlank()) {
            throw new IllegalStateException("Missing Flyway credential lease");
        }
        var data = lease.getRequiredData();
        return config(mode).dataSource(url, required(data, "username"), required(data, "password"))
                .initSql("SET ROLE \"" + owner + "\"");
    }

    private static String jdbc(String url) {
        if (url == null || !url.matches("postgresql://(?:[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:]+\\])(?::[0-9]{1,5})?/[a-zA-Z0-9_.-]+(?:\\?sslmode=(?:disable|allow|prefer|require|verify-ca|verify-full))?")) {
            throw new IllegalArgumentException("Set a credential-free PostgreSQL DB_URL without the jdbc: prefix");
        }
        return "jdbc:" + url;
    }

    private static String required(Map<String, Object> data, String key) {
        if (data.get(key) instanceof String value && !value.isBlank()) return value;
        throw new IllegalStateException("Missing OpenBao field " + key);
    }

    private static String name(Map<String, Object> data, String key) {
        String value = required(data, key);
        if (!value.matches("[A-Za-z0-9_-]+")) throw new IllegalStateException("Invalid " + key);
        return value;
    }

    static VaultOperations login(Dotenv env) throws IOException {
        String host = env.get("OPENBAO_HOST", "localhost");
        String scheme = env.get("OPENBAO_SCHEME", "https");
        var endpoint = VaultEndpoint.create(host, Integer.parseInt(env.get("OPENBAO_PORT", "8200")));
        endpoint.setScheme(scheme);
        var ssl = SslConfiguration.unconfigured();
        if ("https".equals(scheme)) {
            String ca = env.get("OPENBAO_CA_RESOURCE");
            if (ca == null || ca.isBlank()) throw new IllegalArgumentException("Set OPENBAO_CA_RESOURCE for HTTPS");
            var trust = SslConfiguration.KeyStoreConfiguration.of(new DefaultResourceLoader().getResource(ca));
            ssl = SslConfiguration.forTrustStore(trust.withStoreType("PEM"));
        } else if (!"http".equals(scheme) || !Set.of("localhost", "127.0.0.1", "::1").contains(host)) {
            throw new IllegalArgumentException("Use HTTPS outside loopback");
        }
        var client = RestTemplateBuilder.builder().endpoint(endpoint)
                .requestFactory(ClientHttpRequestFactoryFactory.create(new ClientOptions(), ssl));
        String file = env.get("OPENBAO_SECRET_ID_FILE", "");
        String wrapper = env.get("OPENBAO_FLYWAY_WRAP_TOKEN_FILE",
                env.get("OPENBAO_WRAP_TOKEN_FILE", "/run/secrets/openbao/wrap-token") + ".flyway");
        String value = Files.readString(Path.of(file.isBlank() ? wrapper : file)).strip();
        var secret = file.isBlank() ? AppRoleAuthenticationOptions.SecretId.wrapped(VaultToken.of(value))
                : AppRoleAuthenticationOptions.SecretId.provided(value);
        var options = AppRoleAuthenticationOptions.builder()
                .roleId(AppRoleAuthenticationOptions.RoleId.provided(env.get("OPENBAO_ROLE_ID")))
                .secretId(secret).build();
        var token = new AppRoleAuthentication(options, client.build()).login();
        if (!(token instanceof LoginToken service) || service.isBatchToken() || !service.getLeaseDuration().isPositive()) {
            throw new IllegalStateException("Expected a service token with a positive TTL");
        }
        return new VaultTemplate(client, () -> token);
    }
}
