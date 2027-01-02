# Production Guide

Use OpenEco when you want a single-server-first economy for Paper or Folia, with an optional proxy-assisted handoff mode for shared remote databases.

## Good fit

- One server, or a proxy network with controlled player handoff.
- Local file-based storage, or one shared remote JDBC database.
- Standard Vault economy integrations.
- Predictable operational model over feature breadth.

## Not a fit

- Real-time distributed balance replication across every backend.
- Simultaneous writes to the same account in `handoff` mode.
- Network mode on SQLite or H2.
- Shared accounts between players.
- Per-currency cooldown or tax rules beyond the current feature set.

## Before you launch

1. Install Java 25.
2. Install Paper or Folia with Java 25 plugin support.
3. Install Vault or VaultUnlocked.
4. Start once so `plugins/openeco/config.yml` is created.
5. Review storage, autosave, pay, history retention, and messages.
6. Back up `plugins/openeco/`.
7. Test one restart, one `/eco reload`, one `/pay`, and one Vault-dependent plugin.

For network mode, also:

1. Use MySQL, MariaDB, or PostgreSQL.
2. For handoff mode, install the proxy addon JAR on Velocity.
3. Enable `cross-server.enabled: true` on every backend.
4. Restart the proxy and all backends.

## Storage choice

### SQLite (default)

- Easy to back up.
- Uses WAL mode.
- Best fit for a local single-server economy.

### H2

- Supported alternative file format.
- Still local-only.

### Remote JDBC

Use MySQL, MariaDB, or PostgreSQL when you need one shared database for backend handoff.

- Required for cross-server mode.
- With the default `cross-server.write-mode: handoff`, assume one active writer per account (last-writer-wins).
- Set `cross-server.write-mode: db-authoritative` (opt-in, restart required) when multiple backends may mutate the same account, offline players, or shared `Server-Treasury` concurrently. Keep the database on the same host or low-latency LAN; third-party plugins calling synchronous Vault v1 on the main thread incur one preview read plus one DB transaction per write. With `db-authoritative`, `proxy-addon` is no longer required for money safety — it only speeds up cache refreshes on server switches.

### MySQL InnoDB Cluster and Group Replication

- Every OpenEco table (`accounts`, `account_balances`, `transactions`, `openeco_schema_meta`) has an explicit `PRIMARY KEY`, satisfying Group Replication and `sql_require_primary_key=ON` on both fresh MySQL databases and upgrades (all backends define a primary key on fresh tables, while pre-existing SQLite databases are left without one on `transactions` as noted below).
- When upgrading an existing database, run the first startup on a single node pointing at the primary (writer) member so schema `ALTER` changes apply once before bringing other nodes online.
- If you run multi-primary Group Replication, configure distinct `auto_increment_increment` and `auto_increment_offset` values on every member to prevent `transactions.id` auto-increment conflicts across writers.
- If an existing MySQL or MariaDB `transactions` table already has an `id` column but no primary key, OpenEco refuses to start instead of silently leaving the table non-compliant. Drop the column, or promote it to an `AUTO_INCREMENT PRIMARY KEY`, before upgrading.

### Changing backends

Changing `storage.type` does not move data automatically. Use `/openecomigrate sqlitetomysql` or see [Migration](/docs/migration).

## Recommended starting values

```yaml
persistence:
  autosave-interval-seconds: 30 # Usually 10-30

pay:
  cooldown-seconds: 0          # Usually 0-5
  tax-percent: 0.0             # Usually 0.0-5.0
  tax-destination: burn        # burn removes tax; treasury banks it
  confirm-above: 0             # e.g. 1000 to confirm large payments
  min-amount: 0.01             # Usually 0.01-1.00

baltop:
  refresh-interval-seconds: 30 # Usually 15-60

history:
  retention-days: -1

account-loading:
  mode: lazy                      # Default; eager preloads every account at startup
  lazy:
    cache:
      enabled: true               # Retain the hot working set
      maximum-size: 50000
      expire-after-access-minutes: 30
```

- Lower `persistence.autosave-interval-seconds` reduces worst-case balance loss after an unclean stop.
- `pay.min-amount` helps prevent spammy micro-transfers.
- `pay.confirm-above` adds a click-to-confirm step for large payments. Set it when accidental large transfers are a real risk; leave it at `0` on servers where a confirm prompt would just add friction.
- `pay.tax-destination: treasury` keeps tax inside the economy on a hidden server account instead of burning it. The account is excluded from `/baltop` and cannot be deleted, frozen, or renamed.
- `history.retention-days: -1` keeps all history; positive values prune in the background.
- Start with the default `account-loading.mode: lazy` and monitor cold DB latency. Smaller servers can switch to `eager` to preload every account at startup and trade startup load for fully warm lookups. Keep `account-loading.lazy.cache.enabled: true` for a bounded hot set, or disable it when minimizing retained clean records matters more than repeated database reads.

## Backups

Best method:

1. Stop the server.
2. Copy the full `plugins/openeco/` directory.

If backing up SQLite while running, copy all of these together:

- `economy.db`
- `economy.db-wal`
- `economy.db-shm`

After a restore, verify `/balance`, `/history`, `/baltop`, and any Vault or PlaceholderAPI integrations.

## History and file growth

- History entries are created for balance changes and payments.
- Deleting an account deletes that account's history.
- `history.retention-days` can prune old rows in bounded background chunks.
- Upgrading a large existing `transactions` table adds an auto-increment `id BIGINT` primary key (a one-time table rebuild — InnoDB in-place on MySQL/MariaDB, or a table rewrite under an `ACCESS EXCLUSIVE` lock on PostgreSQL) and creates the `idx_tx_ts` timestamp index on first startup, and upgrading an existing `account_balances` table backfills `normalized_currency_id` and creates `idx_account_balances_currency_balance`. Schedule a maintenance window for large tables and expect a longer initial boot (several seconds to tens of seconds or more depending on table sizes and storage backend) during that first upgrade. Pre-existing SQLite databases are not altered to add a primary key to `transactions`; only newly created SQLite tables receive it.
- SQLite file size may not shrink after deletes until a manual `VACUUM` during maintenance.

## Crash semantics

- Balance mutations apply in memory immediately.
- Dirty balances flush on the autosave interval and on normal shutdown.
- An unclean stop can lose up to one autosave interval of recent balance changes.
- Network mode suspends server switches until the origin backend confirms the flush (fail-closed; see below). Disconnect flushes remain best-effort, and this is not global real-time replication.

## Telemetry

OpenEco starts bStats and FastStats only after the economy has enabled successfully. Telemetry startup or shutdown failures are isolated and do not disable economy features.

The FastStats integration submits built-in Bukkit platform metrics plus these OpenEco metrics:

| Source ID | Type | Value |
|---|---|---|
| `storage_backend` | String | Active database type |
| `account_count` | Number | Total number of stored economy accounts |
| `currency_count` | Number | Number of configured currencies |
| `cross_server_enabled` | Boolean | Whether proxy-assisted handoff is enabled |
| `integrations` | String array | Detected Vault and PlaceholderAPI integrations |

These source IDs and types must match the data sources configured in the FastStats project. OpenEco does not submit account balances, account names, UUIDs, transaction history, or error tracking.

- Disable FastStats for the whole server with the JVM option `-Dfaststats.enabled=false`.
- Configure the existing bStats integration in `plugins/bStats/config.yml`.
- See the [FastStats system properties](https://docs.faststats.dev/java/system-properties) for debug and initial-delay controls.

## Network mode checklist

1. Shared backend must be MySQL, MariaDB, or PostgreSQL.
2. Install proxy addon on Velocity.
3. Enable `cross-server.enabled: true` on all backends.
4. Restart everything after toggling cross-server mode.
5. Test at least one server switch, one disconnect, and one `/ecosync <player>`.

### How a switch is verified

Before the player leaves a backend, the proxy asks it to flush the balance and **suspends the
switch** until that backend confirms the write reached storage. The backend answers `flushed`
only when the balance is durable, and `flushfailed` when the write did not happen — a failure
cancels the switch and tells the player to retry, rather than letting the destination server
load a stale balance and silently roll the amount back.

If no answer arrives within two seconds the switch is cancelled as well. Flush requests carry a
per-attempt token that the backend echoes back, and an acknowledgement for a superseded attempt
is ignored, so a late reply can never satisfy a newer flush.

The proxy addon must be updated alongside the core plugin. An older backend cannot parse the
tokenized flush request at all, so it never acknowledges and every switch is denied (fail-closed)
until that backend is updated. Because newer backends accept both legacy and tokenized flushes,
update all backends first and then update the proxy.

## Rollout advice

1. Use staging first.
2. Test with the real plugins that call Vault.
3. Keep backups before changing storage settings.
4. Treat backend changes as maintenance, not live toggles.

## Payment diagnostics in OpenEco 1.9

Use `/eco config diff` to review live settings, pending restarts and history retention before reloading. In DB-authoritative mode, the account poll logs the first failure, batches repeated failures and reports recovery after a successful query. Initial polling is staggered across backend startups.

Enable the optional Enhancements alerts to report intended treasury credits that fell back to burning tax and payments at or above your large-transfer threshold. Alerts summarize activity on the backend that processed the payment.
