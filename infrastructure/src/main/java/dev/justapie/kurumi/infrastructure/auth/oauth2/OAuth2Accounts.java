package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.domain.user.InvalidUserParameter;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

import static org.springframework.http.HttpStatus.*;

@Component
@RequiredArgsConstructor
final class OAuth2Accounts {
    private final JdbcTemplate database;
    private final UserIdGenerator ids;

    UserState register(String providerId, String accountId) {
        try {
            var user = User.create(this.ids.generate());
            // Recheck the provider after the exchange. A duplicate identity must roll back
            // the new user as well, so both inserts belong to the same statement.
            int inserted = this.database.update("""
                    WITH eligible AS (
                        SELECT m.id FROM login_methods m JOIN oauth_providers p ON p.provider_id = m.id
                        WHERE m.id = ? AND m.enabled AND m.type = 'OAUTH2'
                        FOR SHARE OF m
                    ), created AS (
                        INSERT INTO users (value, created_at, state, suspended)
                        SELECT ?, ?, ?, ? FROM eligible
                        RETURNING value
                    )
                    INSERT INTO external_identities (user_id, provider, provider_account_id)
                    SELECT created.value, eligible.id, ? FROM created CROSS JOIN eligible
                    """, providerId, user.id().value(), user.createdAt(), user.state().ordinal(), user.suspended(), accountId);
            if (inserted != 1) throw new OAuth2LoginFailure(NOT_FOUND);
            return user.state();
        } catch (DuplicateKeyException duplicate) {
            throw new OAuth2LoginFailure(CONFLICT);
        } catch (InvalidUserParameter invalid) {
            throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        }
    }

    UserId linkedUser(String providerId, String accountId) {
        return this.database.query("""
                SELECT u.value FROM external_identities e
                JOIN users u ON u.value = e.user_id
                JOIN login_methods m ON m.id = e.provider
                WHERE e.provider = ? AND e.provider_account_id = ?
                    AND u.state = ? AND u.suspended = false
                    AND m.enabled AND m.type = 'OAUTH2'
                """, (row, n) -> new UserId(row.getString(1)), providerId, accountId, UserState.ACTIVE.ordinal())
                .stream().findFirst().orElseThrow(() -> new OAuth2LoginFailure(FORBIDDEN));
    }

    void requireActive(UserId user) {
        var active = this.database.queryForObject("""
                SELECT EXISTS (SELECT FROM users WHERE value = ? AND state = ? AND suspended = false)
                """, Boolean.class, user.value(), UserState.ACTIVE.ordinal());
        if (!Boolean.TRUE.equals(active)) throw new OAuth2LoginFailure(FORBIDDEN);
    }

    List<String> linkedProviders(UserId user) {
        return this.database.queryForList("""
                SELECT provider FROM external_identities WHERE user_id = ? ORDER BY provider
                """, String.class, user.value());
    }

    void unlink(UserId user, String provider, String alternative) {
        String result = this.database.queryForObject("SELECT unlink_oauth_provider(?, ?, ?)",
                String.class, user.value(), provider, alternative);
        switch (result) {
            case "removed" -> { }
            case "inactive" -> throw new OAuth2LoginFailure(FORBIDDEN);
            case "not_linked" -> throw new OAuth2LoginFailure(NOT_FOUND);
            case "last_provider" -> throw new OAuth2LoginFailure(CONFLICT);
            case null, default -> throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        }
    }

    void link(UserId user, String providerId, String accountId) {
        // Recheck eligibility after the network calls. The unique key arbitrates competing claims.
        int inserted = this.database.update("""
                INSERT INTO external_identities (user_id, provider, provider_account_id)
                SELECT u.value, m.id, ?
                FROM users u CROSS JOIN login_methods m
                JOIN oauth_providers p ON p.provider_id = m.id
                WHERE u.value = ? AND u.state = ? AND u.suspended = false
                    AND m.id = ? AND m.enabled AND m.type = 'OAUTH2'
                ON CONFLICT DO NOTHING
                """, accountId, user.value(), UserState.ACTIVE.ordinal(), providerId);
        if (inserted == 1) return;

        // A concurrent insert may only be visible in a new statement. Check the caller's
        // eligibility without disclosing the other owner's status.
        var sameOwner = this.database.query("""
                SELECT e.user_id = u.value AND e.provider_account_id = ? FROM external_identities e
                JOIN login_methods m ON m.id = e.provider
                JOIN users u ON u.value = ?
                WHERE e.provider = ? AND (e.user_id = u.value OR e.provider_account_id = ?)
                    AND u.state = ? AND u.suspended = false AND m.enabled AND m.type = 'OAUTH2'
                """, (row, n) -> row.getBoolean(1), accountId, user.value(), providerId, accountId, UserState.ACTIVE.ordinal())
                .stream().findFirst().orElseThrow(() -> new OAuth2LoginFailure(FORBIDDEN));
        if (!sameOwner) throw new OAuth2LoginFailure(CONFLICT);
    }
}
