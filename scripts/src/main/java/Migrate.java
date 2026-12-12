import io.github.cdimascio.dotenv.Dotenv;
import io.github.cdimascio.dotenv.DotenvException;
import java.util.Arrays;
import java.util.function.Function;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.postgresql.ds.PGSimpleDataSource;

/** Standalone Flyway process. Only the PostgreSQL URL can come from local settings. */
public final class Migrate {
    public static void main(String[] args) {
        var console = System.console();
        if (console == null || !console.isTerminal()) {
            System.err.println("Run scripts/migrate.py in an interactive terminal to enter PostgreSQL credentials.");
            System.exit(1);
        }
        try {
            String mode = args[0];
            String url = Dotenv.configure().ignoreIfMissing().load().get("DB_URL");
            var configuration = prompt(mode, url, console::readLine,
                    () -> console.readPassword("Migration password: "));
            run(configuration, mode);
        } catch (DotenvException invalid) {
            System.err.println("Cannot parse the repository .env file.");
            System.exit(1);
        } catch (IllegalArgumentException | FlywayException failure) {
            System.err.println(failure.getMessage());
            System.exit(1);
        }
    }

    public static FluentConfiguration prompt(String mode, String defaultUrl, Function<String, String> readLine,
                                      Supplier<char[]> readPassword) {
        String label = "PostgreSQL URL (postgresql://host:port/database)";
        if (defaultUrl != null && !defaultUrl.isBlank()) {
            jdbc(defaultUrl); // Never display a URL containing credentials.
            label += " [" + defaultUrl + "]";
        }
        String input = readLine.apply(label + ": ");
        if (input == null) throw new IllegalArgumentException("Migration cancelled.");
        String url = jdbc(input.isBlank() ? defaultUrl : input.strip());
        String user = readLine.apply("Migration username: ");
        if (user == null || user.isBlank()) throw new IllegalArgumentException("A migration username is required.");
        char[] password = readPassword.get();
        if (password == null || password.length == 0) throw new IllegalArgumentException("A migration password is required.");
        try {
            // Flyway's string-based configuration strips whitespace from passwords.
            var connection = new PGSimpleDataSource();
            connection.setUrl(url);
            connection.setUser(user);
            connection.setPassword(new String(password));
            return config(mode).dataSource(connection);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    public static FluentConfiguration config(String mode) {
        return Flyway.configure().locations("filesystem:scripts/sql").failOnMissingLocations(true)
                .validateMigrationNaming(true).baselineVersion("0").baselineOnMigrate("baseline".equals(mode));
    }

    public static void run(FluentConfiguration config, String mode) {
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

    private static String jdbc(String url) {
        if (url == null || !url.matches("postgresql://(?:[a-zA-Z0-9.-]+|\\[[0-9a-fA-F:]+\\])(?::[0-9]{1,5})?/[a-zA-Z0-9_.-]+(?:\\?sslmode=(?:disable|allow|prefer|require|verify-ca|verify-full))?")) {
            throw new IllegalArgumentException("Enter a credential-free PostgreSQL URL without the jdbc: prefix");
        }
        return "jdbc:" + url;
    }
}
