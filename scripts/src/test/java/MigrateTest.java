import static org.junit.jupiter.api.Assertions.*;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

public class MigrateTest {
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE";

    private FluentConfiguration h2Config(String mode) {
        // The role callbacks and V4 use PostgreSQL privileges that H2 does not implement.
        return Migrate.config(mode).skipDefaultCallbacks(true).dataSource(this.url, "sa", "");
    }

    private void execute(String mode) {
        Migrate.run(this.h2Config(mode).target("3"), mode);
    }

    @Test
    public void infoDoesNotApplySqlAndRepeatedRunsApplyEachH2CompatibleMigrationOnce() throws Exception {
        try (var db = DriverManager.getConnection(this.url, "sa", ""); var sql = db.createStatement()) {
            this.execute("info");
            assertFalse(sql.executeQuery("SELECT 1 FROM information_schema.tables WHERE table_schema='public'").next());
            this.execute("migrate");
            this.execute("migrate");
            assertFalse(sql.executeQuery("SELECT * FROM roles, users").next());
            var rows = sql.executeQuery("SELECT version FROM flyway_schema_history WHERE type='SQL' AND success ORDER BY installed_rank");
            assertTrue(rows.next());
            assertEquals("1", rows.getString(1));
            assertTrue(rows.next());
            assertEquals("2", rows.getString(1));
            assertTrue(rows.next());
            assertEquals("3", rows.getString(1));
            assertFalse(rows.next());

            var pending = this.h2Config("info").load().info().pending();
            assertEquals(5, pending.length);
            assertEquals("V4__grant_login_methods_to_kurumi_runtime.sql", pending[0].getScript());
            assertEquals("V5__extend_login_methods_and_create_user_identities.sql", pending[1].getScript());
            assertEquals("V6__rename_user_identities_to_external_identities.sql", pending[2].getScript());
            assertEquals("V7__create_oauth_providers.sql", pending[3].getScript());
            assertEquals("V8__limit_and_unlink_oauth_accounts.sql", pending[4].getScript());
        }
    }

    @Test
    public void upgradeFromV1PreservesUsersAndCreatesLoginMethods() throws Exception {
        try (var db = DriverManager.getConnection(this.url, "sa", ""); var sql = db.createStatement()) {
            Migrate.run(this.h2Config("migrate").target("1"), "migrate");
            sql.executeUpdate("INSERT INTO users (value) VALUES ('existing')");
            this.execute("migrate");

            assertTrue(sql.executeQuery("SELECT 1 FROM users WHERE value='existing'").next());
            assertFalse(sql.executeQuery("SELECT 1 FROM login_methods WHERE id <> 'password'").next());
            var method = sql.executeQuery("SELECT enabled, created_at FROM login_methods WHERE id='password'");
            assertTrue(method.next());
            assertEquals(Boolean.FALSE, method.getObject("enabled"));
            assertNotNull(method.getTimestamp("created_at"));
            assertThrows(SQLException.class, () -> sql.executeUpdate("INSERT INTO login_methods (id) VALUES ('password')"));
            assertThrows(SQLException.class, () -> sql.executeUpdate("INSERT INTO login_methods (id, enabled) VALUES ('a', NULL)"));
            assertThrows(SQLException.class, () -> sql.executeUpdate("INSERT INTO login_methods (id, created_at) VALUES ('b', NULL)"));
        }
    }

    @Test
    public void upgradeFromV2PreservesConfiguredPassword() throws Exception {
        try (var db = DriverManager.getConnection(this.url, "sa", ""); var sql = db.createStatement()) {
            Migrate.run(this.h2Config("migrate").target("2"), "migrate");
            assertFalse(sql.executeQuery("SELECT 1 FROM login_methods").next());
            sql.executeUpdate("INSERT INTO login_methods (id, enabled) VALUES ('password', true)");
            this.execute("migrate");
            assertTrue(sql.executeQuery("SELECT 1 FROM login_methods WHERE id='password' AND enabled").next());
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
