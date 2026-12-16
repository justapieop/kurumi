DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = 'kurumi_runtime') THEN
        CREATE ROLE kurumi_runtime NOLOGIN;
    END IF;
END
$$;
