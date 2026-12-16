import static org.junit.jupiter.api.Assertions.*;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;

class PostgresMigrationTest {
    @Test
    void freshInstallCreatesGroupAndGrantsAccessToMemberLogins() throws Exception {
        try (var postgres = EmbeddedPostgres.start();
             var db = postgres.getPostgresDatabase().getConnection();
             var admin = db.createStatement()) {
            admin.execute("REVOKE CONNECT ON DATABASE postgres FROM PUBLIC");
            admin.execute("CREATE SCHEMA \"Kurumi data\"");
            admin.execute("ALTER DATABASE postgres SET search_path TO \"Kurumi data\"");

            Migrate.run(Migrate.config("info").dataSource(postgres.getPostgresDatabase()), "info");
            assertFalse(admin.executeQuery("SELECT 1 FROM pg_roles WHERE rolname = 'kurumi_runtime'").next());
            Migrate.run(Migrate.config("migrate").dataSource(postgres.getPostgresDatabase()), "migrate");
            assertTrue(admin.executeQuery("""
                    SELECT 1 FROM pg_roles WHERE rolname = 'kurumi_runtime'
                    AND NOT (rolcanlogin OR rolsuper OR rolcreatedb OR rolcreaterole)
                    """).next());

            admin.execute("CREATE ROLE leased_user LOGIN IN ROLE kurumi_runtime");
            try (var login = postgres.getDatabase("leased_user", "postgres").getConnection();
                 var sql = login.createStatement()) {
                assertEquals(1, sql.executeUpdate("INSERT INTO roles (value) VALUES ('reader')"));
                assertEquals(1, sql.executeUpdate("UPDATE roles SET active = true WHERE value = 'reader'"));
                assertEquals(1, sql.executeUpdate("INSERT INTO users (value) VALUES ('alice')"));
                assertEquals(1, sql.executeUpdate("UPDATE users SET state = 1 WHERE value = 'alice'"));
                assertTrue(sql.executeQuery("SELECT * FROM login_methods FOR UPDATE").next());
                assertEquals(1, sql.executeUpdate("UPDATE login_methods SET enabled = true WHERE id = 'password'"));

                assertDenied(sql, "UPDATE login_methods SET id = 'changed'");
                assertDenied(sql, "INSERT INTO login_methods (id) VALUES ('other')");
                assertDenied(sql, "DELETE FROM users");
                assertDenied(sql, "CREATE TABLE other (id int)");
                assertDenied(sql, "SELECT * FROM flyway_schema_history");
            }
        }
    }

    @Test
    void upToDateDatabaseGetsGrantsWithoutRecreatingTheGroup() throws Exception {
        try (var postgres = EmbeddedPostgres.start();
             var db = postgres.getPostgresDatabase().getConnection();
             var admin = db.createStatement()) {
            admin.execute("CREATE ROLE kurumi_runtime NOLOGIN");
            admin.execute("CREATE ROLE migrator LOGIN");
            admin.execute("CREATE SCHEMA app AUTHORIZATION migrator");
            admin.execute("ALTER DATABASE postgres SET search_path TO app");
            var source = postgres.getDatabase("migrator", "postgres");
            Migrate.run(Migrate.config("migrate").dataSource(source).skipDefaultCallbacks(true), "migrate");

            admin.execute("REVOKE CONNECT ON DATABASE postgres FROM PUBLIC");
            admin.execute("GRANT CONNECT ON DATABASE postgres TO migrator");
            var failure = assertThrows(FlywayException.class, () ->
                    Migrate.run(Migrate.config("migrate").dataSource(source), "migrate"));
            assertTrue(failure.getMessage().contains("cannot grant CONNECT"), failure::getMessage);

            admin.execute("GRANT CONNECT ON DATABASE postgres TO migrator WITH GRANT OPTION");
            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            assertTrue(admin.executeQuery("""
                    SELECT 1 WHERE has_table_privilege('kurumi_runtime', 'app.users', 'INSERT')
                    AND has_table_privilege('kurumi_runtime', 'app.roles', 'SELECT')
                    AND has_schema_privilege('kurumi_runtime', 'app', 'USAGE')
                    """).next());
        }
    }

    private static void assertDenied(Statement sql, String command) {
        var denied = assertThrows(SQLException.class, () -> sql.execute(command));
        assertEquals("42501", denied.getSQLState(), command);
    }
}
