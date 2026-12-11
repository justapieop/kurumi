# kurumi

## Production credentials and Spring Cache

The `prod` profile connects to OpenBao over HTTPS. Set `OPENBAO_HOST`, `OPENBAO_PORT`,
`OPENBAO_CA_RESOURCE` (a Spring resource containing the PEM CA), and `OPENBAO_ROLE_ID`.
Supply separately wrapped AppRole SecretIDs in
`OPENBAO_WRAP_TOKEN_FILE` for PostgreSQL (default `/run/secrets/openbao/wrap-token`)
and `OPENBAO_REDIS_WRAP_TOKEN_FILE` for Redis (defaults to the PostgreSQL path with
`.redis` appended). Each instance needs a separate single-use wrapping token for each
backend. Arrange for the deployment to atomically replace each file with a fresh,
valid token for each login, including retries.

Set `DB_URL=postgresql://localhost:5432/kurumi` in `.env` for dev and test. For prod,
put the credential-free URL in the `kurumi-config` KV v2 mount and grant the AppRole
`read` on `kurumi-config/data/prod/postgres`. Use the address reachable from Kurumi.

```powershell
bao kv put -mount=kurumi-config prod/postgres DB_URL='postgresql://db:5432/kurumi'
```

Kurumi reads that URL when preparing each PostgreSQL pool and retrieves credentials from `database/creds/kurumi-postgres`
(role override `OPENBAO_DATABASE_ROLE`). Each pool has its own OpenBao service token.
Kurumi starts replacing the pool halfway through the shorter of the token and database
lease lifetimes. It verifies the replacement before routing new borrows to it. The old
pool closes and its token is revoked after pending borrows and checked-out connections
finish. Allow database capacity for overlapping pools. Size both TTLs so the remaining
overlap covers the longest transaction, the polling interval, and retries. A forced
revocation or a hard expiry can still interrupt work.

Redis uses standalone Jedis. Set `SPRING_DATA_REDIS_HOST` and `SPRING_DATA_REDIS_PORT`
in `.env` or the process environment for any profile. Other Redis client settings use
the `spring.data.redis` prefix. Configure an OpenBao dynamic database
role at `database/roles/kurumi-redis` and grant the AppRole `read` on
`database/creds/kurumi-redis` (role override `OPENBAO_REDIS_ROLE`). Each Jedis pool uses
its own Redis lease and OpenBao service token. Kurumi starts replacing the pool halfway
through the shorter lifetime, validates the replacement with an authenticated PING,
and sends new borrows to the replacement. It closes the old pool and revokes its token
after checked-out connections return. Size both TTLs to cover the longest Redis operation,
the polling interval, and retries before expiry. The default refresh interval for both
backends is five seconds, configurable with `kurumi.rotation.poll-interval`.

Production Spring Cache annotations and `StringRedisTemplate` share the same Jedis
connection factory. Cache entries use keys of the form `kurumi::<cacheName>::<key>`
and a ten-minute default TTL, configurable with `spring.cache.redis.time-to-live`.
Cached values use Spring Data Redis's default Java serialization and must be serializable.
Grant the Redis ACL user access to the cache key prefix and commands used by the application,
including PING for the rotation probe and SCAN/DEL for whole-cache eviction.

## Token signing and verification

`SignTokenUseCase.signToken(data)` requires the Super permission. It issues ML-DSA-65 JWTs
with a string `data` claim, issuer `kurumi`, and a five-minute lifetime by default.
Inject Spring Security's blocking `JwtDecoder` and call `decode(compactToken)` for
verified claims. Dev and test share one process-local key pair between signer and verifier.

For production, provision the default key using `bao write transit/keys/kurumi-jwt-mldsa type=mldsa-65`.
To enable automatic rotation on an existing key, run the following as an OpenBao operator.
This example rotates every 30 days.

```powershell
bao write transit/keys/kurumi-jwt-mldsa/config auto_rotate_period=720h
bao read -field=auto_rotate_period transit/keys/kurumi-jwt-mldsa
```

Grant Kurumi's AppRole the following capabilities.

```hcl
path "transit/sign/kurumi-jwt-mldsa" { capabilities = ["update"] }
path "transit/keys/kurumi-jwt-mldsa" { capabilities = ["read"] }
```

`kurumi.token.transit-key` selects the key name. Kurumi follows OpenBao's
`latest_version` using a five-second metadata cache. Each signature request and its
JWT header use the same version even when rotation occurs during issuance.
Verifiers match the complete `kid`, such as
`kurumi-jwt-mldsa:v2`, against public keys read from that fixed Transit metadata path.
OpenBao creates new versions on its schedule, and running Kurumi instances pick them up automatically.
Keep older versions available until tokens expire, including Spring's validation clock skew.
Raising Transit's minimum decryption version also retires earlier versions from Kurumi
verification after the cache expires. Migrating from RSA requires a new ML-DSA key and
newly issued tokens. The decoder rejects legacy RS256 tokens.
