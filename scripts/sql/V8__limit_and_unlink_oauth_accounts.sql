-- Existing links represent sign-in credentials. Never choose a survivor automatically.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM external_identities GROUP BY user_id, provider HAVING count(*) > 1
    ) THEN
        RAISE EXCEPTION 'Multiple external accounts linked to the same user and provider'
            USING HINT = 'Review duplicate (user_id, provider) groups in external_identities before retrying V8.';
    END IF;
END
$$;

ALTER TABLE external_identities
    ADD CONSTRAINT external_identities_user_provider_key UNIQUE (user_id, provider);

-- Keep DELETE off the runtime role. Only remove a link when the alternative
-- checked by Kurumi is still linked and enabled at the time of removal.
CREATE FUNCTION unlink_oauth_provider(p_user text, p_provider text, p_alternative text)
RETURNS text
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
    -- Serialize competing unlinks before reading the remaining links.
    PERFORM 1 FROM users WHERE value = p_user AND state = 1 AND suspended = false FOR UPDATE;
    IF NOT FOUND THEN RETURN 'inactive'; END IF;

    PERFORM 1 FROM external_identities WHERE user_id = p_user AND provider = p_provider;
    IF NOT FOUND THEN RETURN 'not_linked'; END IF;

    PERFORM 1 FROM external_identities e
        JOIN login_methods m ON m.id = e.provider
        JOIN oauth_providers p ON p.provider_id = m.id
        WHERE e.user_id = p_user AND e.provider = p_alternative AND e.provider <> p_provider
            AND m.enabled AND m.type = 'OAUTH2'
        FOR SHARE;
    IF NOT FOUND THEN RETURN 'last_provider'; END IF;

    DELETE FROM external_identities WHERE user_id = p_user AND provider = p_provider;
    RETURN 'removed';
END
$$;

REVOKE ALL ON FUNCTION unlink_oauth_provider(text, text, text) FROM PUBLIC;

-- Bind the function to the migration schema regardless of the caller's search path.
DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION unlink_oauth_provider(text, text, text)
                    SET search_path = pg_catalog, %I, pg_temp', current_schema());
END
$$;
