# clojure-pds
[![ci](https://github.com/tsirysndr/clojure-pds/actions/workflows/ci.yml/badge.svg)](https://github.com/tsirysndr/clojure-pds/actions/workflows/ci.yml)
[![nix](https://github.com/tsirysndr/clojure-pds/actions/workflows/nix.yml/badge.svg)](https://github.com/tsirysndr/clojure-pds/actions/workflows/nix.yml)

An AT Protocol Personal Data Server in Clojure with PostgreSQL persistence
and a zero-configuration SQLite fallback.
**In development: not yet a fully federating PDS.**

Implemented: hosted did:web/did:plc accounts, sessions and app passwords, email
security flows, OAuth with DPoP and scoped permissions, signed repositories with
verified CAR import/export, binary blobs (PostgreSQL or S3), a WebSocket firehose,
an authenticated streaming service proxy, account migration primitives, and
administrative/moderation APIs — 88 XRPC endpoints validated against pinned
upstream Lexicons. See the [compatibility matrix](docs/COMPATIBILITY.md) for
exact coverage and the [roadmap](docs/ROADMAP.md) for remaining work.

[Account-local Spaces](docs/COMPATIBILITY.md#spaces) support private records, blobs, membership management and scoped OAuth access.

## Quick start

```sh
mise trust && mise install

# Generate ONCE and save securely; reuse this key across restarts.
export PDS_MASTER_KEY="$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')"

# Zero configuration: stores everything in data/clojure-pds.sqlite3.
mise exec -- clojure -M:run

curl http://127.0.0.1:3000/xrpc/_health
```

For PostgreSQL (recommended beyond a single small host), export
`PDS_DATABASE_PASSWORD` and `docker compose up -d postgres` first; any
`PDS_DATABASE_*` variable switches the backend.

See [get started](docs/get-started.md) for prerequisites, master-key
handling and the account UI, and [the configuration reference](docs/CONFIGURATION.md)
for every environment variable ([.env.example](.env.example) is a template).

Run the tests with `bash scripts/test-postgres.sh`; see
[development](docs/DEVELOPMENT.md) for the full test matrix, CI and the REPL.

## Documentation

Browse these pages as a website at
<https://clojure-pds.tsirysndr.deno.net/> (`docs/` doubles as a Lume
static site; see [docs/README.md](docs/README.md)).

### Setup and operations

- [Get started](docs/get-started.md) — install, run, master key, account UI
- [Installation](docs/installation.md) — toolchain, source, Docker image, Nix flake
- [Deployment](docs/DEPLOYMENT.md) — VPS checklist, systemd unit, Docker image, Nix flake
- [Configuration](docs/CONFIGURATION.md) — environment variables and migrations
- [Development](docs/DEVELOPMENT.md) — test suites, CI, REPL
- [Database pool](docs/DATABASE.md) — connection pool lifecycle and limits
- [SQLite backend](docs/SQLITE.md) — the single-file fallback, dialect layer, scope
- [Backup and restore](docs/BACKUP.md) — checksummed archives and the recovery drill
- [Master key rotation](docs/MASTER-KEY.md) — offline re-encryption of stored secrets
- [S3 blob storage](docs/S3.md) — optional S3-compatible backend
- [Redis rate limits](docs/REDIS.md) — shared counters and write budgets
- [Admin and invites](docs/ADMIN.md) — invite codes, account administration, takedowns
- [Moderation](docs/MODERATION.md) — account, record and blob takedown semantics
- [Administrative account recovery](docs/ADMIN-ACCOUNTS.md) — operator credential recovery

### Identity and accounts

- [Hosted identities](docs/IDENTITY.md) — DID methods, resolution, PLC signup, handle updates, owner-signed PLC operations
- [Identity cache](docs/IDENTITY-CACHE.md) — public resolution freshness and bounds
- [Sessions and lifecycle](docs/ACCOUNTS.md) — sessions, app passwords, email flows, deactivation, deletion
- [Account security](docs/ACCOUNT-SECURITY.md) — TOTP, passkeys and the browser UI
- [OAuth](docs/OAUTH.md) — authorization server, DPoP, scoped permissions
- [Key rotation](docs/KEY-ROTATION.md) — managed control/signing-key rotation
- [PLC recovery keys](docs/PLC-RECOVERY-KEYS.md) — account-held recovery keys
- [PLC recovery](docs/PLC-RECOVERY.md) — externally signed recovery forks
- [PLC reconciliation](docs/PLC-RECONCILIATION.md) — adopting external directory changes

### Data, federation and services

- [Account migration](docs/MIGRATION.md) — destination preparation, repository import, blob transfer, service auth
- [Repository exports](docs/REPO-EXPORT.md) — streaming CAR export limits
- [Repository imports](docs/REPO-IMPORT.md) — disk-staged verified imports
- [Service proxy](docs/PROXY.md) — authenticated streaming proxy to AppViews/labelers
- [Relay announcements](docs/RELAY.md) — opt-in durable relay notification
- [Preferences](docs/PREFERENCES.md) — private Bluesky preferences and transfer
- [Lexicon resolution](docs/LEXICON-RESOLUTION.md) — dynamic schema validation
- [Email delivery](docs/EMAIL.md) — Cloudflare Worker outbox contract

### Status

- [Compatibility matrix](docs/COMPATIBILITY.md) — implemented routes and verification evidence
- [Current limits](docs/LIMITS.md) — validation, repository, firehose, blob and rate-limit bounds
- [Roadmap](docs/ROADMAP.md) — milestones and architecture decisions

## License

[MIT](LICENSE). Vendored conformance fixtures retain their upstream CC0
license; vendored Lexicons retain their upstream MIT/Apache notices.

## Continuous integration

Build and test checks run through the Clojure Dagger module. See [Dagger CI](.dagger/README.md) for commands, services, caching, and pipeline development.

### Public signup verification

Set both `PDS_TURNSTILE_SITE_KEY` and `PDS_TURNSTILE_SECRET_KEY` to enable
Cloudflare Turnstile on public signup. Setting only one fails startup. Leave
signup enabled and invite requirements disabled; invitations do not bypass
verification. Keep the secret in your service's private environment file.

`PDS_TURNSTILE_HOSTNAMES` is a comma-separated allowlist of the **page hostnames**
where signup is offered. It defaults to this PDS's public hostname. For a gateway
fleet, use one shared widget/site key on every signup node and include both
`rocksky.social` and the direct node signup hostnames in this allowlist and in
Cloudflare's widget configuration. No wildcard or URL syntax is accepted.

The browser sends `turnstileToken` with registration. The PDS validates the token
with Cloudflare before account provisioning, requires action `signup` and an
allowed hostname, and rejects missing/invalid tokens or provider failures. Direct
XRPC registration and the browser signup flow enforce the same check. Clients
must obtain a fresh token for each attempt. The server publishes only the site
key and action as `turnstile` in `com.atproto.server.describeServer`.

For local configuration, export the settings before launching the server, for
example `set -a; . ./.env.turnstile; set +a`. That file is ignored by Git.
