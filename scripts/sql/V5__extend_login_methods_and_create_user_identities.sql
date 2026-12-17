-- Only the built-in password method has a known type on upgrade.
ALTER TABLE login_methods
    ADD COLUMN type varchar(16) NOT NULL DEFAULT 'LEGACY';

UPDATE login_methods SET type = 'PASSWORD' WHERE id = 'password';

ALTER TABLE login_methods
    ALTER COLUMN type DROP DEFAULT,
    ADD CONSTRAINT login_methods_type CHECK (type IN ('PASSWORD', 'OAUTH2', 'LEGACY')),
    ADD CONSTRAINT login_methods_password CHECK ((id = 'password') = (type = 'PASSWORD')),
    -- Only OAuth providers can be referenced by an account link.
    ADD COLUMN oauth_provider varchar(255) GENERATED ALWAYS AS (
        CASE WHEN type = 'OAUTH2' THEN id END
    ) STORED UNIQUE;

CREATE TABLE user_identities (
    user_id varchar(255) NOT NULL REFERENCES users (value) ON DELETE CASCADE,
    provider varchar(255) NOT NULL REFERENCES login_methods (oauth_provider),
    provider_account_id varchar(255) COLLATE "C" NOT NULL CHECK (provider_account_id ~ '[^[:space:]]'),
    PRIMARY KEY (provider, provider_account_id)
);

CREATE INDEX user_identities_user_id ON user_identities (user_id);
