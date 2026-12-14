import static org.junit.jupiter.api.Assertions.*;

import java.sql.DriverManager;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

public class MigrateTest {
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE";

    private void execute(String mode) {
        Migrate.run(Migrate.config(mode).dataSource(this.url, "sa", ""), mode);
    }

    @Test
    public void infoDoesNotApplySqlAndRepeatedRunsApplyV1Once() throws Exception {
        try (var db = DriverManager.getConnection(this.url, "sa", ""); var sql = db.createStatement()) {
            this.execute("info");
            assertFalse(sql.executeQuery("SELECT 1 FROM information_schema.tables WHERE table_schema='public'").next());
            this.execute("migrate");
            this.execute("migrate");
            assertFalse(sql.executeQuery("SELECT * FROM roles, users").next());
            var rows = sql.executeQuery("SELECT version FROM flyway_schema_history WHERE type='SQL' AND success");
            assertTrue(rows.next());
            assertEquals("1", rows.getString(1));
            assertFalse(rows.next());
        }
    }

    @Test
    public void legacySchemaNeedsExplicitBaselineAndRetainsData() throws Exception {
        try (var db = DriverManager.getConnection(this.url, "sa", ""); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE users (value varchar(255) PRIMARY KEY)");
            sql.execute("INSERT INTO users VALUES ('existing')");
            assertThrows(FlywayException.class, () -> this.execute("migrate"));
            this.execute("baseline");
            this.execute("migrate");
            assertFalse(sql.executeQuery("SELECT * FROM roles").next());
            assertTrue(sql.executeQuery("SELECT * FROM users WHERE value='existing'").next());
        }
    }

    @Test
    public void promptsForFreshCredentialsWithDefaultOrExplicitUrl() {
        for (String input : List.of("", "postgresql://other:5432/kurumi?sslmode=require")) {
            var answers = new ArrayDeque<>(List.of(input, "migrator"));
            var password = " example password ".toCharArray();
            var result = Migrate.prompt("info", "postgresql://localhost/kurumi",
                    label -> answers.remove(), () -> password);
            var connection = assertInstanceOf(PGSimpleDataSource.class, result.getDataSource());
            assertEquals(input.isEmpty() ? "localhost" : "other", connection.getServerNames()[0]);
            assertEquals("kurumi", connection.getDatabaseName());
            if (!input.isEmpty()) assertEquals("require", connection.getSslMode());
            assertEquals("migrator", connection.getUser());
            assertEquals(" example password ", connection.getPassword());
            assertTrue(answers.isEmpty());
            assertArrayEquals(new char[password.length], password);
        }
    }

    @Test
    public void rejectsMissingInputsAndCredentialsInUrls() {
        for (String url : List.of("", "postgresql://user:private@host/db", "postgresql://host/db?password=private")) {
            var error = assertThrows(IllegalArgumentException.class, () ->
                    Migrate.prompt("migrate", url, label -> {
                        assertFalse(label.contains("private"));
                        return "";
                    }, () -> fail("Should reject the URL before requesting a password")));
            assertFalse(error.getMessage().contains("private"));
        }
        var answers = new ArrayDeque<>(List.of("postgresql://host/db", "user"));
        assertThrows(IllegalArgumentException.class, () ->
                Migrate.prompt("baseline", null, label -> answers.remove(), () -> new char[0]));
        assertThrows(IllegalArgumentException.class, () ->
                Migrate.prompt("info", "postgresql://host/db", label -> "", () -> fail("Missing username")));
    }
}
