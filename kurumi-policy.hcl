# Kurumi production AppRole. Keep the database and Transit paths in sync
# with POSTGRES_ROLE, REDIS_ROLE and TRANSIT_KEY in kurumi-config/prod/resources.

# KV v2 resource names and connection URLs.
path "kurumi-config/data/prod/resources" {
  capabilities = ["read"]
}

path "kurumi-config/data/prod/postgres" {
  capabilities = ["read"]
}

path "kurumi-config/data/prod/redis" {
  capabilities = ["read"]
}

# Dynamic PostgreSQL and Redis credentials.
path "database/creds/kurumi-postgres" {
  capabilities = ["read"]
}

path "database/creds/kurumi-redis" {
  capabilities = ["read"]
}

# Sign JWTs and retrieve public keys for local verification.
path "transit/sign/kurumi-jwt-mldsa" {
  capabilities = ["update"]
}

path "transit/keys/kurumi-jwt-mldsa" {
  capabilities = ["read"]
}

# Match both paths to the login role. Check SecretID limits and issue only for this role.
path "auth/approle/role/kurumi-prod" {
  capabilities = ["read"]
}

path "auth/approle/role/kurumi-prod/secret-id" {
  capabilities = ["update"]
}

# Each pool renews and revokes its own service token.
path "auth/token/renew-self" {
  capabilities = ["update"]
}

path "auth/token/revoke-self" {
  capabilities = ["update"]
}
