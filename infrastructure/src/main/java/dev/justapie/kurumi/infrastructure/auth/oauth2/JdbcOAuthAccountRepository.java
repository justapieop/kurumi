package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.application.auth.OAuthFailure;
import dev.justapie.kurumi.application.auth.ports.out.OAuthAccountRepository;
import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.auth.OAuthAccount;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Optional;

import static dev.justapie.kurumi.application.auth.OAuthFailure.Reason.*;

@Component
@RequiredArgsConstructor
final class JdbcOAuthAccountRepository implements OAuthAccountRepository {
    private final JdbcTemplate database;

    @Override
    public void register(User user, ExternalIdentity identity) {
        try {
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
                    """, identity.provider(), user.id().value(), user.createdAt(), user.state().ordinal(),
                    user.suspended(), identity.accountId());
            if (inserted != 1) throw new OAuthFailure(PROVIDER_DISABLED);
        } catch (DuplicateKeyException duplicate) {
            throw new OAuthFailure(IDENTITY_IN_USE);
        }
    }

    @Override
    public Optional<OAuthAccount> find(UserId user) {
        return load("u.value = ?", user.value());
    }

    @Override
    public Optional<OAuthAccount> findOwner(ExternalIdentity identity) {
        // Read ownership and provider enablement in the same snapshot as the user state.
        return load("""
                u.value = (SELECT owner.user_id FROM external_identities owner
                           JOIN login_methods m ON m.id = owner.provider
                           WHERE owner.provider = ? AND owner.provider_account_id = ?
                               AND m.enabled AND m.type = 'OAUTH2')
                """, identity.provider(), identity.accountId());
    }

    private Optional<OAuthAccount> load(String predicate, Object... args) {
        return this.database.query("""
                SELECT u.value, u.state, u.suspended, e.provider, e.provider_account_id
                FROM users u LEFT JOIN external_identities e ON u.value = e.user_id
                WHERE %s
                """.formatted(predicate), rows -> {
            if (!rows.next()) return Optional.empty();
            var id = new UserId(rows.getString("value"));
            // Legacy rows may have null flags. Only an explicit false clears suspension.
            var state = Boolean.FALSE.equals(rows.getObject("suspended"))
                    ? UserState.values()[rows.getInt("state")] : UserState.SUSPENDED;
            var identities = new ArrayList<ExternalIdentity>();
            do {
                var provider = rows.getString("provider");
                if (provider != null) identities.add(new ExternalIdentity(provider, rows.getString("provider_account_id")));
            } while (rows.next());
            return Optional.of(new OAuthAccount(id, state, identities));
        }, args);
    }

    @Override
    public void unlink(UserId user, String provider, String alternative) {
        String result = this.database.queryForObject("SELECT unlink_oauth_provider(?, ?, ?)",
                String.class, user.value(), provider, alternative);
        switch (result) {
            case "removed" -> { }
            case "inactive" -> throw new OAuthFailure(ACCOUNT_INELIGIBLE);
            case "not_linked" -> throw new OAuthFailure(NOT_LINKED);
            case "last_provider" -> throw new OAuthFailure(LAST_SIGN_IN_METHOD);
            case null, default -> throw new OAuthFailure(UNAVAILABLE);
        }
    }

    @Override
    public void link(UserId user, ExternalIdentity identity) {
        String providerId = identity.provider();
        String accountId = identity.accountId();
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
                .stream().findFirst().orElseThrow(() -> new OAuthFailure(ACCOUNT_INELIGIBLE));
        if (!sameOwner) throw new OAuthFailure(IDENTITY_IN_USE);
    }
}
