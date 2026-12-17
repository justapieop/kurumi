# kurumi

## PostgreSQL migrations

Run [the migration script](scripts/migrate.py) before the first start and
whenever a release adds SQL. Both `dev` and `prod` validate the schema on
startup. The app never runs Flyway. Use Python 3 and JDK 25. The script runs
an independent Gradle build using the repository wrapper, so you do not need
to install Flyway. On GNU/Linux use `python3` and `./gradlew`.

Run from the repository root in an interactive terminal. Check the status
first and start Kurumi only after migration succeeds.

```powershell
python scripts/migrate.py --info
python scripts/migrate.py
.\gradlew.bat :bootstrap:bootRun
```

`--info` lists migrations without applying SQL. [V1](scripts/sql/V1__create_roles_and_users.sql)
creates `roles` and `users`. [V2](scripts/sql/V2__create_login_methods.sql)
creates `login_methods`. [V3](scripts/sql/V3__seed_password_login_method.sql)
adds a disabled `password` row if it is missing and preserves any existing setting.
[V4](scripts/sql/V4__grant_login_methods_to_kurumi_runtime.sql) grants the
runtime group access to login method settings.
[V5](scripts/sql/V5__extend_login_methods_and_create_user_identities.sql)
adds a type to `login_methods` and creates `user_identities`
for [OAuth account links](#oauth-account-links).
Flyway records versions in `flyway_schema_history`
and skips applied migrations. For an existing database without Flyway history,
see [Adopting an existing schema](#adopting-an-existing-schema).

### Migration credentials

Each invocation, including `--info`, asks for the target PostgreSQL URL, a
migration username and a hidden password. Enter a URL such as
`postgresql://db.example.com:5432/kurumi?sslmode=verify-full` without a
username, password or `jdbc:` prefix. If `DB_URL` is set in the environment
or root `.env`, press Enter to accept the displayed URL or type a different
one. Check the target carefully if production uses an OpenBao KV URL.

The script connects directly to PostgreSQL in both dev and prod. It skips
OpenBao and ignores `PROFILE`, `DB_USERNAME` and `DB_PASSWORD`. It uses the
entered credentials only for this invocation. Keep the migration password
out of `.env` and command arguments.

Use a PostgreSQL login that can create objects in the target schema and
manage existing Kurumi tables and `flyway_schema_history`. Flyway runs as
that login without switching roles. Use the same schema search path as
Kurumi. The migration login needs permission to grant the runtime privileges
below and needs `CREATEROLE` only if `kurumi_runtime` is missing.

### PostgreSQL runtime role

On a normal or `--baseline` run, [beforeMigrate.sql](scripts/sql/beforeMigrate.sql)
creates `kurumi_runtime` as a `NOLOGIN` group before V4 needs it. If the role
already exists, its attributes and memberships stay unchanged. PostgreSQL
roles are shared across the cluster, so check existing members before reusing
the group in another database.

After the versioned migrations, [afterMigrate.sql](scripts/sql/afterMigrate.sql)
ensures the group has these privileges even when all versions are already installed.

| Target | Privileges granted to `kurumi_runtime` |
| --- | --- |
| Current database | `CONNECT` |
| Current schema | `USAGE` |
| `roles` and `users` | `SELECT`, `INSERT`, `UPDATE` |
| `login_methods` | `SELECT`, `UPDATE (enabled)` |
| `user_identities` | `SELECT`, `INSERT` |

The callbacks leave other grants intact and skip `--info`. If a required
privilege is missing after the grants, the command fails. Correct the
migration login's permissions and rerun `python scripts/migrate.py`. The
same command refreshes the grants when the schema is already up to date.

When configuring OpenBao later, have its PostgreSQL database role issue
temporary logins that inherit membership in `kurumi_runtime`. The migration
does not create an OpenBao management login or configure OpenBao.

If you set up the previous OpenBao integration, remove
`OPENBAO_FLYWAY_WRAP_TOKEN_FILE` from `.env`. The runtime AppRole no longer
needs the `kurumi-migrations` policy or read access to
`database/creds/kurumi-flyway`. Keep the [runtime policy](kurumi-policy.hcl)
and existing PostgreSQL and Redis leases in place. The old migration role,
its `allowed_roles` entry and the `FLYWAY_ROLE` and `FLYWAY_OWNER` KV fields
can be retired if nothing else uses them.

### Adopting an existing schema

If the schema already contains tables but has no Flyway history, check that
the database and schema belong to Kurumi before enabling a baseline. For
that first migration only, run

```powershell
python scripts/migrate.py --baseline
```

The configured baseline version is 0 so V1 still runs and creates missing
tables. It leaves existing tables intact. Hibernate reports any incompatible
columns on startup. For subsequent migrations use the normal command.

For future changes, add versioned SQL files such as `V6__add_user_email.sql`
under `scripts/sql/`. Leave previously
applied migrations unchanged so their recorded checksums stay valid.

## Production credentials and Spring Cache

The `prod` profile connects to OpenBao over HTTPS. Set `OPENBAO_HOST`, `OPENBAO_PORT`,
`OPENBAO_CA_RESOURCE` (a Spring resource containing the PEM CA), and `OPENBAO_ROLE_ID`.
### Unattended restarts

Set `OPENBAO_SECRET_ID_FILE` to a private file containing a reusable AppRole
SecretID. Keep the matching `OPENBAO_ROLE_ID`. For example, on Windows use

```dotenv
OPENBAO_SECRET_ID_FILE=C:/Users/your-user/.kurumi/secret-id
```

### Provision the SecretID

Use [scripts/new-secret-id.py](scripts/new-secret-id.py) with Python 3.9+ on Windows
or GNU/Linux. It reads the repository root `.env` and resolves relative paths
from that directory. It uses the Python standard library and, on Windows,
the built-in `whoami` and `icacls` utilities. Use HTTPS except for loopback
development. For a private CA, set `OPENBAO_CA_RESOURCE` to a PEM path or file URI.

```powershell
python scripts/new-secret-id.py --dry-run
python scripts/new-secret-id.py
```

On GNU/Linux use `python3`. The script prompts for an operator token without
echoing it. By default it lists `auth/approle/role` and matches readable role IDs
against `OPENBAO_ROLE_ID` in `.env`. It requires exactly one readable match.
Use `--list-roles` to list names only. If the operator lacks list access, pass
`--role kurumi-prod` with the actual name to skip listing and still verify the ID.

The operator needs read access to the matching role and its `role-id` endpoint
and update access to its `secret-id` endpoint with an unwrapped response.
Automatic discovery also needs operator-only list access on `auth/approle/role`.
The script checks the role
allows multiple uses before issuance.

For an AppRole limited to one or two uses, an operator can run
`python scripts/new-secret-id.py --set-secret-id-uses 100` once. This example
sets the role-wide limit to 100 logins per new SecretID, verifies the change,
then issues the file. It needs operator `update` access on
`auth/approle/role/<role>/secret-id-num-uses`. The existing TTL still applies.
The role change persists even if issuance fails. Omit the flag on later runs.

Run as the account that starts Kurumi. Keep the file outside version control.
The script restricts access to the current account and refuses to overwrite
an existing file unless given `--force`. Replacing the file does not revoke
the previous SecretID. For automation, `--token-stdin` reads a token from a
trusted pipe. Keep operator tokens out of the project's `.env`.

Kurumi reads the file at every login, including two logins at startup, pool
replacements and retries. Allow enough uses for both pools,
restarts and retries between refreshes. In this mode the SecretID file takes
precedence over both wrapping-token files.

### Internal SecretID rotation

Apply the updated [runtime policy](kurumi-policy.hcl) before deployment. Match
both AppRole paths to the role used for login (the example uses `kurumi-prod`). Configure
a finite positive SecretID TTL and at least three uses or unlimited uses.

Kurumi reads `auth.metadata.role_name` from the active PostgreSQL pool's OpenBao
login. Missing or invalid names prevent rotation and leave the file unchanged.
The same session checks the role's SecretID limits and issues a fresh SecretID
on the first scheduled pass and halfway through each
issued TTL. Allow time for the polling interval and retries. Each instance needs
its own private, writable directory and regular SecretID file. Mount the directory
so atomic replacements are visible. A failed refresh preserves the previous
file and retries on the next poll. Existing sessions continue independently.

PostgreSQL and Redis use separate tokens but share AppRole login failure tracking
within one running Kurumi instance. If OpenBao rejects a reusable SecretID login
(HTTP 400, 401 or 403), both pools stop submitting that value. They recheck the
file on refresh and retry with a different SecretID, whether issued by Kurumi
or installed by an operator. Rewriting the same value or touching the file
does not resume login. Network errors, throttling and server failures use a
shared delay starting at five seconds and doubling up to one minute.

Active sessions can still renew and rotate the SecretID. Existing connections
remain subject to their lease limits. If rotation fails, check the role read
and SecretID issuance permissions before provisioning a replacement. A process
restart clears failure tracking, so avoid restart loops with a rejected file.
Initial startup still requires a working credential for both pools.

The runtime policy allows issuing credentials for this AppRole, so a compromised
session could obtain another login. Keep role administration and discovery
permissions with the operator. If the file expires while Kurumi is offline or
its use limit is exhausted and sessions are lost, run
`python scripts/new-secret-id.py --role kurumi-prod --force` to recover.

### OpenBao health

In production, `GET /actuator/health/openbao` shows three statuses under
`components.openBaoCredentials.components`. Checks use local state and never
contact OpenBao. The endpoint hides credential values and error details.

| Indicator | Meaning |
| --- | --- |
| `authentication` | `DOWN` after an AppRole login fails, including a missing login file. A successful login with the affected file clears the failure. |
| `secretIdRotation` | `UNKNOWN` before the first attempt, `DOWN` after a failed rotation, and `UP` after a successful file replacement. |
| `secretIdExpiration` | `UNKNOWN` until Kurumi issues a SecretID, `EXPIRING` in the final quarter of its TTL, and `DOWN` at expiry. |

The expiry check tracks the last SecretID Kurumi wrote in this process. It
cannot infer the lifetime of an operator-provisioned file. Failed rotations
preserve the previous deadline. Wrapped-token deployments report only
`authentication`.

Alert on `EXPIRING` even though the warning alone returns HTTP 200. A `DOWN`
indicator returns HTTP 503 for the group and aggregate health. Liveness and
readiness remain independent of these checks.

### Wrapped SecretIDs

If `OPENBAO_SECRET_ID_FILE` is unset, supply separately wrapped AppRole SecretIDs in
`OPENBAO_WRAP_TOKEN_FILE` for PostgreSQL (default `/run/secrets/openbao/wrap-token`)
and `OPENBAO_REDIS_WRAP_TOKEN_FILE` for Redis (defaults to the PostgreSQL path with
`.redis` appended). Each instance needs a separate single-use wrapping token for each
backend. Arrange for the deployment to atomically replace each file with a fresh,
valid token for each login, including retries.

### Session renewal

Configure renewable service tokens with permission to update `auth/token/renew-self`
and `auth/token/revoke-self`. Each active pool renews its own token halfway through
the TTL and schedules the next renewal from the returned lifetime. Transient
errors are retried on the refresh interval. Once three quarters of the TTL have
elapsed, a failed renewal triggers a replacement login. Nonrenewable tokens
trigger replacement at half-life. A renewal that cannot extend the expiration
also triggers replacement. Keep the polling interval well below a quarter of
the shortest TTL. See [OpenBao token lifetimes](https://openbao.org/docs/concepts/tokens/).

### Resource names in OpenBao KV

Use one AppRole for both pools and Transit. In the existing `kurumi-config` KV v2
mount, create `prod/resources` with the names of the database roles
and Transit key. Use an operator identity for this step. The example uses the previous
defaults. `-cas=0` prevents overwriting an existing entry.

```powershell
bao kv put -mount=kurumi-config -cas=0 prod/resources POSTGRES_ROLE=kurumi-postgres REDIS_ROLE=kurumi-redis TRANSIT_KEY=kurumi-jwt-mldsa
```

If the entry already exists, inspect it with `bao kv get -mount=kurumi-config prod/resources`
and update the fields as needed. Use bare names containing only letters,
digits, underscores or hyphens. Add this rule to the existing AppRole policy
if it does not already cover the path. Preserve the permissions listed below.

```hcl
path "kurumi-config/data/prod/resources" {
  capabilities = ["read"]
}
```

Kurumi reads `POSTGRES_ROLE`, `REDIS_ROLE` and `TRANSIT_KEY` once at startup
through the first pool's session. Restart Kurumi after changing
the names. Redis and PostgreSQL still have independent sessions. The Transit
key's versions continue to refresh automatically. Changing the key name can
invalidate outstanding JWTs signed with the previous key.

Remove old resource selectors from `.env` and local resource maps from Spring
configuration. Keep `OPENBAO_ROLE_ID` and your SecretID delivery settings.
The AppRole needs access to the actual names selected above. No additional
AppRole or token is needed for the KV read.

### Database configuration

Set either or both credential-free URLs in the root `.env` or process environment.
Dev and test use local settings directly.

```dotenv
DB_URL=postgresql://localhost:5432/kurumi
REDIS_URL=redis://localhost:6379/0
```

In prod, Kurumi checks the following KV v2 paths whenever it prepares each pool.
Grant the AppRole `read` on **both** paths, even when local fallback is intended.

| KV policy path | Preferred field | Fallback |
| --- | --- | --- |
| `kurumi-config/data/prod/postgres` | `DB_URL` | Local `DB_URL` (required if missing in KV) |
| `kurumi-config/data/prod/redis` | `REDIS_URL` | Local `REDIS_URL`, then Redis host and port |

Only a missing KV entry or field selects the fallback. A denied read, network
failure or invalid value fails pool preparation. During rotation the existing
pool stays in service while Kurumi retries. Production credentials still come
from OpenBao, and `prod/resources` remains required. Use addresses reachable
from Kurumi. To create missing entries without overwriting existing ones, run

```powershell
bao kv put -mount=kurumi-config -cas=0 prod/postgres DB_URL='postgresql://db:5432/kurumi'
bao kv put -mount=kurumi-config -cas=0 prod/redis REDIS_URL='redis://cache:6379/0'
```

Kurumi reads that URL when preparing each PostgreSQL pool and retrieves credentials from
`database/creds/kurumi-postgres`. Each pool has its own OpenBao service token.
Kurumi starts replacing the pool halfway through the database
lease lifetime. It verifies the replacement before routing new borrows to it. The old
pool closes and its token is revoked after pending borrows and checked-out connections
finish. Allow database capacity for overlapping pools. Size both TTLs so the remaining
overlap covers the longest transaction, the polling interval, and retries. A forced
revocation or a hard expiry can still interrupt work.

Redis uses standalone Jedis. A URL selects plain TCP (`redis://`) or TLS (`rediss://`),
defaults to port 6379 and optionally selects a database with a path such as `/2`.
Without a URL, set `SPRING_DATA_REDIS_HOST` and `SPRING_DATA_REDIS_PORT`
(default `localhost:6379`). Other Redis client settings use
the `spring.data.redis` prefix. Configure an OpenBao dynamic database
role at `database/roles/kurumi-redis` and grant the AppRole `read` on
`database/creds/kurumi-redis`. Each Jedis pool uses
its own Redis lease and OpenBao service token. Kurumi starts replacing the pool halfway
through the Redis lease lifetime, validates the replacement with an authenticated PING,
and sends new borrows to the replacement. It destroys the old factory and revokes its token
after checked-out connections return. Size both TTLs to cover the longest Redis operation,
the polling interval, and retries before expiry. The default refresh interval for both
backends is five seconds, configurable with `kurumi.rotation.poll-interval`.

Production Spring Cache annotations and `StringRedisTemplate` share the same Jedis
connection factory. Cache entries use keys of the form `kurumi::<cacheName>::<key>`
and a ten-minute default TTL, configurable with `spring.cache.redis.time-to-live`.
Cached values use Spring Data Redis's default Java serialization and must be serializable.
Grant the Redis ACL user access to the cache key prefix and commands used by the application,
including PING for the rotation probe and SCAN/DEL for whole-cache eviction.

## Reading credential rotation logs

In production, look for these INFO messages around a scheduled rotation.
The PostgreSQL and Redis schedulers run independently, so their lines may interleave.

```text
PostgreSQL credentials rotated (lease midpoint). New connections use HikariPool-4. Retiring HikariPool-3 after current work finishes
Closing retired PostgreSQL pool HikariPool-3 after credential rotation. All connections returned
HikariPool-3 - Shutdown initiated...
HikariPool-3 - Shutdown completed.
Redis credentials rotated (lease midpoint). New connections use Jedis-4. Retiring Jedis-3 after current work finishes
Closing retired Redis client Jedis-3 after credential rotation. All connections returned
```

The handoff follows a successful database connection check or Redis PING. The
closing line can appear later while existing work finishes. Hikari's shutdown
lines refer to the named pool. If you configured a fixed Hikari name, Kurumi
adds a sequence such as `#2` to its own messages. `Jedis-N` identifies a verified
Redis connection factory within this process. These labels are independent.

An OpenBao session replacement can also trigger a handoff before the lease
midpoint. A failed replacement logs a WARN identifying the pool or client
that remains active. Normal application shutdown uses the separate messages
`during data source shutdown` and `during connection factory shutdown`.

For more detail, pass
`--logging.level.dev.justapie.kurumi.infrastructure.openbao=DEBUG`
to the application. This adds preparation, login deferral and next rotation
messages. For a JSON log collector, Spring Boot supports
`--logging.structured.format.console=ecs`. These are application arguments,
outside Kurumi's `.env` allowlist. Keep HTTP bodies, SQL parameters, cache
contents and credential values out of logs.

### Service logging and cache metrics

The default console format includes the environment beside the log level.
For mixed profiles, `prod` takes precedence over `test`, followed by `dev`.

| Profile | Kurumi log level | What to expect |
| --- | --- | --- |
| `dev` | DEBUG | Authorization decisions and cache operation outcomes. Local credentials and keys stay out of these events. |
| `test` | WARN | Warnings and errors only. Tests that verify INFO messages enable them temporarily. |
| `prod` | INFO | Pool handoffs, OpenBao failures and recoveries, signing version changes, access denials and cache errors. |

An OpenBao login, session renewal or SecretID rotation failure produces one warning
per outage. Recovery reports the number of failed attempts and elapsed milliseconds.
Polls skipped during login backoff do not count. Transit logs only the previous
and new version numbers after validating the public keys.

Route the dedicated `kurumi.audit.authorization` logger to a restricted destination
in your log collector. By default these events share the application console.
Denials contain the use case, method and reason category. They omit the caller,
arguments, required permissions and tokens.

The Micrometer timer `kurumi.cache.operation` records synchronous Redis cache
operations. Tags are limited to `operation` (get, put, evict, clear) and `result`
(hit, miss, success, error, loader_error). Calculate the hit rate from get counts
as hits divided by hits plus misses. A synchronized cache load includes loader
time. Backend errors propagate to the caller after a warning with the operation
name. Cache names, keys, values and exception messages are excluded. Metrics go
to the configured registry. Only health is exposed through Actuator HTTP.

## Global login methods

The only registered provider is `password`. A method is available when its
provider is registered and its database row is enabled. The public list starts
empty on a fresh installation. Enabling password makes it the last available
method, so the API will then reject attempts to disable it.

| Request | Access | Result |
| --- | --- | --- |
| `GET /auth/methods` | Public | Available identifiers, for example `{"methods":["password"]}` |
| `GET /admin/auth/methods` | Active role with `Permission.Super` | All registered or stored methods with `id`, `supported`, `configured`, `enabled`, `available` and `createdAt` |
| `PUT /admin/auth/methods/{id}` | Active role with `Permission.Super` | Send `{"enabled":true}` or `{"enabled":false}` as JSON. Success and repeated requests return 204. |

The admin routes require an authenticated Kurumi principal in the existing
security context. This module provides configuration only. Until a trusted
sign-in integration establishes that context, direct HTTP admin requests
receive 401. A caller without the required permission receives 403.

Malformed settings return 400 and unknown identifiers return 404. A missing
configuration row, enabling a method without a provider, or disabling the
last available method returns 409. Settings storage failures return 503.
The app reads current settings from the database on each check. Sign-in
handlers should call `LoginMethodAccess.isEnabled(id)` before accepting a new
login and reject the attempt if the check fails. Changes leave existing
sessions alone. The `kurumi.audit.authentication` logger records the method
identifier and new state after a successful commit.

### OAuth account links

V5 preserves all login method settings. It assigns `PASSWORD` to the
`password` row and `LEGACY` to all other existing rows. Set the type to
`OAUTH2` for OAuth 2.0 providers. PostgreSQL generates `login_methods.oauth_provider`
from the method ID only for these rows.

Each `user_identities` row stores just the Kurumi `user_id`, the `provider`
ID and the provider's stable, case-sensitive `provider_account_id`.
The same account ID can occur at different providers. Each provider and
account ID pair can link to only one Kurumi user. Deleting a user removes
that user's links.

V5 adds no provider registrations or sign-in handlers. OAuth client
credentials can be configured in OpenBao later.

## Token signing and verification

`SignTokenUseCase.signToken(data)` requires the Super permission. It issues ML-DSA-65 JWTs
with a string `data` claim, issuer `kurumi`, and a five-minute lifetime by default.
Inject Spring Security's blocking `JwtDecoder` and call `decode(compactToken)` for
verified claims. Dev and test share one process-local key pair between signer and verifier.

For production, provision the signing key using `bao write transit/keys/kurumi-jwt-mldsa type=mldsa-65`.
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

Kurumi uses the selected Transit key and follows OpenBao's
`latest_version` using a five-second metadata cache. Each signature request and its
JWT header use the same version even when rotation occurs during issuance.
Verifiers match the complete `kid`, such as
`kurumi-jwt-mldsa:v2`, against public keys read from that fixed Transit metadata path.
OpenBao creates new versions on its schedule, and running Kurumi instances pick them up automatically.
Keep older versions available until tokens expire, including Spring's validation clock skew.
Raising Transit's minimum decryption version also retires earlier versions from Kurumi
verification after the cache expires. Migrating from RSA requires a new ML-DSA key and
newly issued tokens. The decoder rejects legacy RS256 tokens.
