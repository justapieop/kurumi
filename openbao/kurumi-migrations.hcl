# Attach to the AppRole used by scripts/migrate.py.
path "kurumi-config/data/prod/resources" {
  capabilities = ["read"]
}

path "kurumi-config/data/prod/postgres" {
  capabilities = ["read"]
}

path "database/creds/kurumi-flyway" {
  capabilities = ["read"]
}

path "auth/token/revoke-self" {
  capabilities = ["update"]
}
