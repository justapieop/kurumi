CREATE DOMAIN oauth_endpoint_uri AS text
    CHECK (VALUE ~ '^https://([a-zA-Z0-9.-]+|\[[a-fA-F0-9:]+\])(:[0-9]{1,5})?([/?][^#[:space:]]*)?$');

CREATE TABLE oauth_providers (
    provider_id varchar(255) PRIMARY KEY REFERENCES login_methods (oauth_provider) ON DELETE CASCADE
        CHECK (provider_id ~ '^[a-z][a-z0-9_-]{0,63}$'),
    authorization_uri oauth_endpoint_uri NOT NULL,
    token_uri oauth_endpoint_uri NOT NULL,
    user_info_uri oauth_endpoint_uri NOT NULL,
    user_id_attribute text NOT NULL CHECK (user_id_attribute ~ '[^[:space:]]'),
    -- OAuth scope tokens are space-delimited. An empty string omits the scope parameter.
    scopes text NOT NULL DEFAULT ''
        CHECK (scopes = '' OR (scopes COLLATE "C" ~ '^[!-~]+( [!-~]+)*$' AND scopes !~ '["\\]')),
    client_authentication_method varchar(32) NOT NULL DEFAULT 'client_secret_basic'
        CHECK (client_authentication_method IN ('client_secret_basic', 'client_secret_post')),
    created_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
