# kurumi

## PostgreSQL migrations

Run [the migration script](scripts/migrate.py) before the first start and
whenever a release adds SQL. Both `dev` and `prod` validate the schema on
startup. The app never runs Flyway. Use Python 3 and JDK 25. The script runs
an independent Gradle build using the repository wrapper, so you do not need
to install Flyway. On GNU/Linux use `python3` and `./gradlew`.

After configuring the database and credentials below, run from the repository
root. Check the status first and only start Kurumi after migration succeeds.

```powershell
python scripts/migrate.py --info
python scripts/migrate.py
.\gradlew.bat :bootstrap:bootRun
```

`--info` lists migrations without applying SQL. [V1](scripts/sql/V1__create_roles_and_users.sql)
creates `roles` and `users`. Flyway records versions in `flyway_schema_history`
and skips applied migrations. For an existing database without Flyway history,
see [Adopting an existing schema](#adopting-an-existing-schema).

### PostgreSQL permissions and OpenBao

The script reads the repository root `.env` and process environment. Set
`PROFILE=dev` for local `DB_URL`, `DB_USERNAME` and `DB_PASSWORD`. The default
is `prod`. An explicit `SPRING_PROFILES_ACTIVE` takes precedence over `PROFILE`.
In prod, Flyway signs in
with the same AppRole as Kurumi and a separate service token. It reads a dynamic
login from `database/creds/<FLYWAY_ROLE>`, prefers the PostgreSQL URL from
`kurumi-config/prod/postgres` over local `DB_URL`, and runs `SET ROLE` for
`FLYWAY_OWNER` on every connection. It revokes its token on exit, including
on migration failure. The runtime pool never supplies migration credentials.

The shared AppRole can request migration credentials from any of its sessions.
The short lease limits exposure after use, but this is not a privilege boundary
between the running service and the migrator.

#### One-time PostgreSQL setup

As a database administrator in the target database, create a stable NOLOGIN
owner (or reuse the existing migration owner). These examples assume the
`public` schema. Replace `bao_admin` with the PostgreSQL management user
configured on the OpenBao database connection. It must already be able to
create and drop temporary logins.

```sql
CREATE ROLE kurumi_owner NOLOGIN;
GRANT USAGE, CREATE ON SCHEMA public TO kurumi_owner;
GRANT kurumi_owner TO bao_admin WITH ADMIN OPTION;
```

The OpenBao management user must be trusted to grant membership in that owner.
Use the same schema search path for both logins. If database CONNECT is
restricted, also arrange CONNECT for temporary migration logins before SET ROLE.
For existing installations ensure the owner can alter the existing Kurumi
tables and `flyway_schema_history`. Keep ordinary runtime logins out of
`kurumi_owner`. They need schema USAGE and application-table privileges via
a stable runtime group, including tables created after their initial login.
For example, if your runtime group is `kurumi_runtime`, grant it USAGE on
`public` and grant SELECT, INSERT, UPDATE, DELETE on `public.roles` and
`public.users` after V1. Do not grant write access to the migration history.

#### One-time OpenBao setup

1. Look up the existing PostgreSQL connection with
   `bao read database/roles/kurumi-postgres`. Use its `db_name` in the
   [migration role template](openbao/kurumi-flyway.json). Match the SQL owner
   in that file to `FLYWAY_OWNER`.
2. Include `kurumi-flyway` in the existing connection's `allowed_roles` at
   `database/config/<db_name>`. Preserve its other roles and connection settings.
   Skip this edit if the connection already allows the new role.
3. Run the following as an OpenBao operator after editing the template. The
   patch preserves the other fields in the existing KV v2 entry.

```powershell
bao write database/roles/kurumi-flyway '@openbao/kurumi-flyway.json'
bao kv patch -mount=kurumi-config prod/resources FLYWAY_ROLE=kurumi-flyway FLYWAY_OWNER=kurumi_owner
```

4. Keep the [runtime policy](kurumi-policy.hcl) attached to the shared AppRole.
   Also attach the [migration policy](openbao/kurumi-migrations.hcl) if the
   AppRole lacks those permissions. To register the policy, run
   `bao policy write kurumi-migrations openbao/kurumi-migrations.hcl`.
   Include `kurumi-migrations` in the role's token policies alongside existing
   policies. If the shared role already has all these permissions, skip this step.

Size both the AppRole service token TTL and the migration credential TTL to
cover the longest migration and any lock wait. The standalone script does
not renew the lease. The template defaults to 15 minutes.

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

For future changes, add versioned SQL files such as `V2__add_user_email.sql`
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
Automatic discovery also needs list access on `auth/approle/role`. Keep these
permissions separate from Kurumi's runtime policy. The script checks the role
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
replacements and retries. Each production invocation of the migration script
uses one more login, including `--info`. Size the AppRole's
[SecretID usage and lifetime limits](https://openbao.org/docs/auth/approle/)
accordingly. Have your secret manager atomically replace the file before either
limit is reached. Session renewal does not extend the SecretID lifetime.
No session token is persisted. A restart authenticates again with the file.
While this setting is present, the wrapping-token files are ignored.

### Wrapped SecretIDs

If `OPENBAO_SECRET_ID_FILE` is unset, supply separately wrapped AppRole SecretIDs in
`OPENBAO_WRAP_TOKEN_FILE` for PostgreSQL (default `/run/secrets/openbao/wrap-token`),
`OPENBAO_REDIS_WRAP_TOKEN_FILE` for Redis and `OPENBAO_FLYWAY_WRAP_TOKEN_FILE` for
the standalone script (defaults append `.redis` and `.flyway` to the PostgreSQL path).
Only the script needs the Flyway token. Arrange for the deployment to atomically
replace each required file with a fresh,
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

Use one AppRole for both pools, Flyway and Transit. In the existing `kurumi-config` KV v2
mount, create `prod/resources` with the names of the database roles, migration owner
and Transit key. Use an operator identity for this step. The example uses the previous
defaults. `-cas=0` prevents overwriting an existing entry.

```powershell
bao kv put -mount=kurumi-config -cas=0 prod/resources POSTGRES_ROLE=kurumi-postgres REDIS_ROLE=kurumi-redis TRANSIT_KEY=kurumi-jwt-mldsa FLYWAY_ROLE=kurumi-flyway FLYWAY_OWNER=kurumi_owner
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
through the first pool's session. Only the migration script requires
`FLYWAY_ROLE` and `FLYWAY_OWNER`. Restart Kurumi after changing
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
