import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.github.cdimascio.dotenv.Dotenv;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrateTest {
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE";

    private void execute(String mode) {
        Migrate.run(Migrate.config(mode).dataSource(url, "sa", ""), mode);
    }

    @Test
    void infoDoesNotApplySqlAndRepeatedRunsApplyV1Once() throws Exception {
        try (var db = DriverManager.getConnection(url, "sa", ""); var sql = db.createStatement()) {
            execute("info");
            assertFalse(sql.executeQuery("SELECT 1 FROM information_schema.tables WHERE table_schema='public'").next());
            execute("migrate");
            execute("migrate");
            assertFalse(sql.executeQuery("SELECT * FROM roles, users").next());
            var rows = sql.executeQuery("SELECT version FROM flyway_schema_history WHERE type='SQL' AND success");
            assertTrue(rows.next());
            assertEquals("1", rows.getString(1));
            assertFalse(rows.next());
        }
    }

    @Test
    void legacySchemaNeedsExplicitBaselineAndRetainsData() throws Exception {
        try (var db = DriverManager.getConnection(url, "sa", ""); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE users (value varchar(255) PRIMARY KEY)");
            sql.execute("INSERT INTO users VALUES ('existing')");
            assertThrows(FlywayException.class, () -> execute("migrate"));
            execute("baseline");
            execute("migrate");
            assertFalse(sql.executeQuery("SELECT * FROM roles").next());
            assertTrue(sql.executeQuery("SELECT * FROM users WHERE value='existing'").next());
        }
    }

    @Test
    void leasesOnlyMigrationCredentialsAndRevokesAfterSuccessAndFailure(@TempDir Path dir) throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath().substring(4);
                requests.add(path + " " + exchange.getRequestHeaders().getFirst("X-Vault-Token"));
                String response = switch (path) {
                    case "auth/approle/login" -> """
                            {"auth":{"client_token":"session","token_type":"service","lease_duration":600,"renewable":true}}
                            """;
                    case "kurumi-config/data/prod/resources" -> """
                            {"data":{"data":{"POSTGRES_ROLE":"runtime","FLYWAY_ROLE":"ddl","FLYWAY_OWNER":"kurumi_owner"},
                             "metadata":{"version":1,"created_time":"2026-01-01T00:00:00Z","destroyed":false}}}
                            """;
                    case "kurumi-config/data/prod/postgres" -> """
                            {"data":{"data":{"DB_URL":"postgresql://localhost:5432/kurumi"},
                             "metadata":{"version":1,"created_time":"2026-01-01T00:00:00Z","destroyed":false}}}
                            """;
                    case "database/creds/ddl" -> """
                            {"lease_id":"db/1","lease_duration":600,"data":{"username":"migration","password":"dummy"}}
                            """;
                    case "auth/token/revoke-self" -> "{}";
                    default -> throw new AssertionError(path);
                };
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            Path secret = Files.writeString(dir.resolve("test-secret"), "dummy");
            Files.writeString(dir.resolve(".env"), """
                    OPENBAO_HOST=127.0.0.1
                    OPENBAO_PORT=%d
                    OPENBAO_SCHEME=http
                    OPENBAO_ROLE_ID=test-role-id
                    OPENBAO_SECRET_ID_FILE=%s
                    DB_URL=invalid-fallback
                    """.formatted(server.getAddress().getPort(), secret.toString().replace('\\', '/')));
            var env = Dotenv.configure().directory(dir.toString()).load();
            assertEquals("127.0.0.1", env.get("OPENBAO_HOST"));
            assertEquals(String.valueOf(server.getAddress().getPort()), env.get("OPENBAO_PORT"));
            assertEquals(secret, Path.of(env.get("OPENBAO_SECRET_ID_FILE")));
            var expected = List.of("auth/approle/login null", "kurumi-config/data/prod/resources session",
                    "kurumi-config/data/prod/postgres session", "database/creds/ddl session", "auth/token/revoke-self session");
            Migrate.withProduction(env, "info", config -> assertEquals("SET ROLE \"kurumi_owner\"", config.getInitSql()));
            assertEquals(expected, requests);
            requests.clear();
            var error = assertThrows(IllegalStateException.class, () -> Migrate.withProduction(env, "migrate",
                    config -> { throw new IllegalStateException("failed migration"); }));
            assertEquals("failed migration", error.getMessage());
            assertEquals(expected, requests);
        } finally {
            server.stop(0);
        }
    }
}
