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

            admin.execute("SET search_path TO \"Kurumi data\"");
            assertTrue(admin.executeQuery("""
                    SELECT 1 FROM login_methods WHERE id = 'password' AND type = 'PASSWORD'
                    AND NOT enabled AND oauth_provider IS NULL
                    """).next());
            admin.execute("INSERT INTO login_methods (id, type) VALUES ('example', 'OAUTH2')");
            admin.execute("""
                    INSERT INTO oauth_providers
                        (provider_id, authorization_uri, token_uri, user_info_uri, user_id_attribute)
                    VALUES ('example', 'https://login.example/authorize', 'https://login.example/token',
                            'https://api.example/me', 'id')
                    """);
            admin.execute("CREATE ROLE leased_user LOGIN IN ROLE kurumi_runtime");
            admin.execute("CREATE ROLE unprivileged NOLOGIN");
            assertFalse(admin.executeQuery("""
                    SELECT 1 WHERE has_function_privilege(
                        'unprivileged', 'unlink_oauth_provider(text,text,text)', 'EXECUTE')
                    """).next());
            try (var login = postgres.getDatabase("leased_user", "postgres").getConnection();
                 var sql = login.createStatement()) {
                assertEquals(1, sql.executeUpdate("INSERT INTO roles (value) VALUES ('reader')"));
                assertEquals(1, sql.executeUpdate("UPDATE roles SET active = true WHERE value = 'reader'"));
                assertEquals(1, sql.executeUpdate("INSERT INTO users (value) VALUES ('alice')"));
                assertEquals(1, sql.executeUpdate("UPDATE users SET state = 1, suspended = false WHERE value = 'alice'"));
                assertTrue(sql.executeQuery("SELECT * FROM login_methods FOR UPDATE").next());
                assertTrue(sql.executeQuery("""
                        SELECT 1 FROM oauth_providers WHERE provider_id = 'example' AND scopes = ''
                        AND client_authentication_method = 'client_secret_basic' AND created_at IS NOT NULL
                        """).next());
                assertDenied(sql, "UPDATE oauth_providers SET token_uri = 'https://other.example/token'");
                assertDenied(sql, "INSERT INTO oauth_providers DEFAULT VALUES");
                assertDenied(sql, "DELETE FROM oauth_providers");
                assertEquals(1, sql.executeUpdate("UPDATE login_methods SET enabled = true WHERE id = 'password'"));
                assertEquals(1, sql.executeUpdate("""
                        INSERT INTO external_identities (user_id, provider, provider_account_id)
                        VALUES ('alice', 'example', '123')
                        """));
                assertTrue(sql.executeQuery("""
                        SELECT 1 FROM external_identities WHERE user_id = 'alice'
                        AND provider = 'example' AND provider_account_id = '123'
                        """).next());

                assertDenied(sql, "UPDATE login_methods SET id = 'changed'");
                assertDenied(sql, "UPDATE login_methods SET type = 'LEGACY' WHERE id = 'example'");
                assertDenied(sql, "INSERT INTO login_methods (id, type) VALUES ('other', 'OAUTH2')");
                assertDenied(sql, "UPDATE external_identities SET provider_account_id = 'changed'");
                assertTrue(sql.executeQuery("""
                        SELECT 1 WHERE unlink_oauth_provider('alice', 'example', 'example') = 'last_provider'
                        """).next());
                assertDenied(sql, "DELETE FROM external_identities");
                assertDenied(sql, "DELETE FROM users");
                assertDenied(sql, "CREATE TABLE other (id int)");
                assertDenied(sql, "SELECT * FROM flyway_schema_history");
            }
        }
    }

    @Test
    void upgradeFromV4PreservesSettingsAndScopesAccountIdsByProvider() throws Exception {
        try (var postgres = EmbeddedPostgres.start();
             var db = postgres.getPostgresDatabase().getConnection();
             var sql = db.createStatement()) {
            var source = postgres.getPostgresDatabase();
            sql.execute("CREATE ROLE kurumi_runtime NOLOGIN");
            Migrate.run(Migrate.config("migrate").dataSource(source).target("4").skipDefaultCallbacks(true), "migrate");
            sql.execute("UPDATE login_methods SET enabled = true WHERE id = 'password'");
            sql.execute("INSERT INTO login_methods (id) VALUES ('retired')");
            sql.execute("INSERT INTO users (value) VALUES ('alice'), ('bob')");
            Migrate.run(Migrate.config("migrate").dataSource(source).target("5").skipDefaultCallbacks(true), "migrate");
            assertTrue(sql.executeQuery("""
                    SELECT 1 FROM login_methods WHERE id = 'password' AND enabled AND type = 'PASSWORD'
                    """).next());
            assertTrue(sql.executeQuery("""
                    SELECT 1 FROM login_methods WHERE id = 'retired' AND NOT enabled AND type = 'LEGACY'
                    """).next());

            sql.execute("""
                    INSERT INTO login_methods (id, type) VALUES ('first', 'OAUTH2'), ('second', 'OAUTH2')
                    """);
            assertSqlState("23514", sql, "INSERT INTO login_methods (id, type) VALUES ('other', 'OIDC')");
            assertSqlState("23514", sql, "UPDATE login_methods SET type = 'OAUTH2' WHERE id = 'password'");

            sql.execute("""
                    INSERT INTO user_identities (user_id, provider, provider_account_id)
                    VALUES ('alice', 'first', 'abc')
                    """);
            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            assertTrue(sql.executeQuery("""
                    SELECT 1 FROM external_identities
                    WHERE user_id = 'alice' AND provider = 'first' AND provider_account_id = 'abc'
                    AND to_regclass('user_identities') IS NULL
                    AND to_regclass('external_identities_user_id') IS NOT NULL
                    """).next());

            var link = "INSERT INTO external_identities (user_id, provider, provider_account_id) VALUES ";
            sql.execute(link + """
                    ('alice', 'second', '123'),
                    ('bob', 'second', 'abc'),
                    ('bob', 'first', 'ABC')
                    """);
            assertSqlState("23505", sql, link + "('bob', 'first', 'abc')");
            assertSqlState("23505", sql, link + "('alice', 'first', 'another')");
            assertSqlState("23503", sql, link + "('bob', 'password', 'other')");
            assertSqlState("23503", sql, link + "('bob', 'retired', 'other')");
            assertSqlState("23503", sql, link + "('bob', 'unknown', 'other')");
            assertSqlState("23503", sql, link + "('missing', 'first', 'other')");
            assertSqlState("23514", sql, link + "('bob', 'first', '   ')");
            assertSqlState("23503", sql, "UPDATE login_methods SET type = 'LEGACY' WHERE id = 'first'");

            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            assertTrue(sql.executeQuery("SELECT 1 FROM external_identities HAVING count(*) = 4").next());
            sql.execute("DELETE FROM users WHERE value = 'alice'");
            assertFalse(sql.executeQuery("SELECT 1 FROM external_identities WHERE user_id = 'alice'").next());
        }
    }

    @Test
    void upgradeFromV6RequiresValidOAuthProviderSettings() throws Exception {
        try (var postgres = EmbeddedPostgres.start();
             var db = postgres.getPostgresDatabase().getConnection();
             var sql = db.createStatement()) {
            var source = postgres.getPostgresDatabase();
            sql.execute("CREATE ROLE kurumi_runtime NOLOGIN");
            Migrate.run(Migrate.config("migrate").dataSource(source).target("6").skipDefaultCallbacks(true), "migrate");
            sql.execute("""
                    INSERT INTO login_methods (id, type, enabled) VALUES
                        ('company-sso', 'OAUTH2', true), ('invalid/id', 'OAUTH2', false), ('old', 'LEGACY', false)
                    """);
            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            assertTrue(sql.executeQuery("SELECT 1 FROM login_methods WHERE id = 'company-sso' AND enabled").next());
            assertFalse(sql.executeQuery("SELECT 1 FROM oauth_providers").next());

            var insert = """
                    INSERT INTO oauth_providers
                        (provider_id, authorization_uri, token_uri, user_info_uri, user_id_attribute,
                         scopes, client_authentication_method)
                    VALUES ('%s', 'https://auth.example/authorize', 'https://auth.example/token',
                            'https://api.example/me?fields=id', 'id', 'profile read:user', 'client_secret_post')
                    """;
            for (var id : new String[]{"password", "old", "unknown"}) {
                assertSqlState("23503", sql, insert.formatted(id));
            }
            assertSqlState("23514", sql, insert.formatted("invalid/id"));
            sql.execute(insert.formatted("company-sso"));
            assertSqlState("23505", sql, insert.formatted("company-sso"));
            for (var invalid : new String[]{"authorization_uri = 'http://auth.example'",
                    "token_uri = 'https://secret@auth.example'", "user_info_uri = 'https://api.example/me#id'",
                    "user_id_attribute = '  '", "scopes = 'read  write'", "scopes = 'read\"write'",
                    "client_authentication_method = 'none'"}) {
                assertSqlState("23514", sql, "UPDATE oauth_providers SET " + invalid);
            }
            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            assertTrue(sql.executeQuery("SELECT 1 FROM oauth_providers WHERE scopes = 'profile read:user'").next());
            sql.execute("DELETE FROM login_methods WHERE id = 'company-sso'");
            assertFalse(sql.executeQuery("SELECT 1 FROM oauth_providers").next());
        }
    }

    @Test
    void upgradeFromV7StopsOnDuplicateLinksWithoutChoosingAnAccount() throws Exception {
        try (var postgres = EmbeddedPostgres.start();
             var db = postgres.getPostgresDatabase().getConnection();
             var sql = db.createStatement()) {
            var source = postgres.getPostgresDatabase();
            sql.execute("CREATE ROLE kurumi_runtime NOLOGIN");
            Migrate.run(Migrate.config("migrate").dataSource(source).target("7").skipDefaultCallbacks(true), "migrate");
            sql.execute("INSERT INTO users (value) VALUES ('alice')");
            sql.execute("INSERT INTO login_methods (id, type) VALUES ('team', 'OAUTH2')");
            sql.execute("INSERT INTO external_identities VALUES ('alice', 'team', '1'), ('alice', 'team', '2')");
            var failure = assertThrows(FlywayException.class, () ->
                    Migrate.run(Migrate.config("migrate").dataSource(source), "migrate"));
            assertTrue(failure.getMessage().contains("Multiple external accounts"), failure::getMessage);
            assertTrue(sql.executeQuery("SELECT 1 FROM external_identities HAVING count(*) = 2").next());
            sql.execute("DELETE FROM external_identities WHERE provider_account_id = '2'");
            Migrate.run(Migrate.config("migrate").dataSource(source), "migrate");
            assertSqlState("23505", sql, "INSERT INTO external_identities VALUES ('alice', 'team', '3')");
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
                    AND has_function_privilege('kurumi_runtime', 'app.unlink_oauth_provider(text,text,text)', 'EXECUTE')
                    AND has_schema_privilege('kurumi_runtime', 'app', 'USAGE')
                    """).next());
        }
    }

    private static void assertDenied(Statement sql, String command) {
        assertSqlState("42501", sql, command);
    }

    private static void assertSqlState(String state, Statement sql, String command) {
        var failure = assertThrows(SQLException.class, () -> sql.execute(command), command);
        assertEquals(state, failure.getSQLState(), command);
    }
}
