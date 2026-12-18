path "kurumi-config/data/prod/resources" {
  capabilities = ["read"]
}

path "kurumi-config/data/prod/oauth/+" {
  capabilities = ["read"]
}

path "kurumi-config/data/prod/postgres" {
  capabilities = ["read"]
}

path "kurumi-config/data/prod/redis" {
  capabilities = ["read"]
}

path "database/creds/kurumi-postgres" {
  capabilities = ["read"]
}

path "database/creds/kurumi-redis" {
  capabilities = ["read"]
}

path "transit/sign/kurumi-jwt-mldsa" {
  capabilities = ["update"]
}

path "transit/keys/kurumi-jwt-mldsa" {
  capabilities = ["read"]
}

path "auth/approle/role/kurumi-prod" {
  capabilities = ["read"]
}

path "auth/approle/role/kurumi-prod/secret-id" {
  capabilities = ["update"]
}

path "auth/token/renew-self" {
  capabilities = ["update"]
}

path "auth/token/revoke-self" {
  capabilities = ["update"]
}
