DO $$
DECLARE
    required_privilege text;
BEGIN
    IF has_database_privilege(current_database(), 'CONNECT WITH GRANT OPTION') THEN
        EXECUTE format('GRANT CONNECT ON DATABASE %I TO kurumi_runtime', current_database());
    ELSIF NOT has_database_privilege('kurumi_runtime', current_database(), 'CONNECT') THEN
        RAISE EXCEPTION 'Migration login cannot grant CONNECT on database % to kurumi_runtime', current_database();
    END IF;

    IF has_schema_privilege(current_schema(), 'USAGE WITH GRANT OPTION') THEN
        EXECUTE format('GRANT USAGE ON SCHEMA %I TO kurumi_runtime', current_schema());
    ELSIF NOT has_schema_privilege('kurumi_runtime', current_schema(), 'USAGE') THEN
        RAISE EXCEPTION 'Migration login cannot grant USAGE on schema % to kurumi_runtime', current_schema();
    END IF;

    GRANT SELECT, INSERT, UPDATE ON TABLE roles, users TO kurumi_runtime;
    GRANT SELECT, UPDATE (enabled) ON TABLE login_methods TO kurumi_runtime;
    GRANT SELECT, INSERT ON TABLE external_identities TO kurumi_runtime;
    GRANT SELECT ON TABLE oauth_providers TO kurumi_runtime;
    GRANT EXECUTE ON FUNCTION unlink_oauth_provider(text, text, text) TO kurumi_runtime;

    -- PostgreSQL can warn and apply only part of a GRANT.
    FOREACH required_privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE'] LOOP
        IF NOT has_table_privilege('kurumi_runtime', 'roles', required_privilege)
            OR NOT has_table_privilege('kurumi_runtime', 'users', required_privilege) THEN
            RAISE EXCEPTION 'kurumi_runtime requires % on both roles and users', required_privilege;
        END IF;
    END LOOP;
    IF NOT has_table_privilege('kurumi_runtime', 'login_methods', 'SELECT')
        OR NOT has_column_privilege('kurumi_runtime', 'login_methods', 'enabled', 'UPDATE') THEN
        RAISE EXCEPTION 'kurumi_runtime requires SELECT and UPDATE (enabled) on login_methods';
    END IF;
    IF NOT has_table_privilege('kurumi_runtime', 'external_identities', 'SELECT')
        OR NOT has_table_privilege('kurumi_runtime', 'external_identities', 'INSERT') THEN
        RAISE EXCEPTION 'kurumi_runtime requires SELECT and INSERT on external_identities';
    END IF;
    IF NOT has_table_privilege('kurumi_runtime', 'oauth_providers', 'SELECT') THEN
        RAISE EXCEPTION 'kurumi_runtime requires SELECT on oauth_providers';
    END IF;
    IF NOT has_function_privilege('kurumi_runtime', 'unlink_oauth_provider(text,text,text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'kurumi_runtime requires EXECUTE on unlink_oauth_provider';
    END IF;
END
$$;
