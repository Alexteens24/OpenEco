# Installation

This guide walks through a standard single-server install. For proxy networks, see the [network mode](#network-mode) section and the [Production guide](/docs/production).

## Single-server install

### 1. Install dependencies

1. Run **Java 25** on your server.
2. Install **Paper** or **Folia** with Java 25 plugin support.
3. Install **Vault** or **VaultUnlocked** in `plugins/`.
4. Install **PlaceholderAPI** if you want placeholders (optional).

::: warning Server compatibility
OpenEco 1.8.0 was tested on Paper 1.21.11 build 133 and 26.2 build 129. Paper 1.21 build 130 rejects Java 25 bytecode even when running on Java 25. Verify your exact server build and addons on a staging server before upgrading.
:::

### 2. Install OpenEco

1. Download `OpenEco-<version>.jar` from [GitHub Releases](/docs/download).
2. Place the JAR in `plugins/`.
3. Start the server once to generate `plugins/openeco/config.yml`.
4. Stop the server and review the config.
5. Back up `plugins/openeco/` before reopening.
6. Start the server again.

### 3. Verify

Run these checks before opening to players:

```
/balance
/baltop
/pay <player> 1
/history
/eco reload
```

Also verify at least one Vault-dependent plugin (shop, jobs, rewards) can read and write balances.

::: tip Config folder name
The Bukkit plugin id and data folder are both `openeco` (`plugins/openeco/`). `paper-plugin.yml` also exposes `provides: OpenEco` as a compatibility alias for plugins depending on `OpenEco`.
:::

## Upgrading from 1.7.0 or 1.6.1

1. Stop all servers writing to the database. Back up the database, plugin folders and existing JARs together.
2. Check Java 25 and server compatibility. Replace the core JAR and any installed addons with matching 1.8.0 versions. Keep your configuration and database in place.
3. Start one backend in maintenance mode. OpenEco upgrades its config and schema automatically. You can upgrade directly from either version. Use `/openecomigrate` only when importing data or changing storage.
4. Verify balances in each currency, frozen accounts, history and a test payment. Restart and check persistence before reopening the network.

If you need to roll back, stop writes, reconcile transactions made since the backup, then restore the matching database, configuration and JARs together.

## Upgrading to 1.9.0-snapshot

Stop the server and back up the database and plugin folder before installing the snapshot. Keep your existing configuration. On startup OpenEco upgrades the file to config version 8. Payments default to enabled, with no maximum and a shared cooldown on each backend. Existing currency overrides carry over. Check the result with `/eco config check`.

## First-run configuration

Review these sections in `plugins/openeco/config.yml` before launch:

| Section | What to check |
|---|---|
| `currencies` | Default currency and definitions |
| `storage` | Backend type and connection settings |
| `persistence.autosave-interval-seconds` | Background flush frequency |
| `pay` | Cooldown, tax rate and destination, confirmation threshold, minimum amount |
| `notifications.offline-payments` | Offline payment summary on join |
| `history.retention-days` | `-1` keeps all history |
| `messages` | MiniMessage chat strings |

See [Configuration](/docs/configuration) for the full reference.

### Restart-required settings

These cannot be changed safely with `/eco reload` alone:

- `storage.type` and database file names
- Remote database connection targets
- `commands` (command names, aliases, and enabled flags)
- `account-loading.mode` and `account-loading.lazy.cache.enabled`
- `cross-server.enabled` and `cross-server.write-mode`

## Network mode

Use network mode only when you run multiple backend servers behind a Velocity proxy that share one remote database.

### Checklist

1. Use **MySQL, MariaDB, or PostgreSQL** — SQLite and H2 are not supported for cross-server mode.
2. Set `cross-server.enabled: true` on **every** backend.
3. Choose the same `cross-server.write-mode` on all backends. The default `handoff` assumes a single writer per account and uses the Velocity addon for transfers. Choose `db-authoritative` for concurrent writes to shared accounts. This mode uses database transactions and can run without the proxy addon.
4. Restart all backends after changing write mode. Restart Velocity if you installed or updated the proxy addon.
5. Test a payment and a server switch before reopening. With the addon installed, also test `/ecosync <player>`.

See the [production guide](/docs/production#storage-choice) for latency and deployment considerations.

### Typical network layout

```mermaid
flowchart LR
  player[Player] --> proxy[Velocity + OpenEco Proxy]
  proxy --> backendA[Backend A + OpenEco]
  proxy --> backendB[Backend B + OpenEco]
  backendA --> db[(Shared MySQL)]
  backendB --> db
```

## Migrating from another economy plugin

If you are replacing an existing economy plugin:

1. Put the server in maintenance mode.
2. Install **OpenEcoMigrator** alongside OpenEco.
3. Run `/openecomigrate <source> --scan`, then `--dry-run`, then import.
4. Switch Vault to OpenEco and remove the old economy plugin.

See [Migration](/docs/migration) for supported sources and workflows.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| Plugin disables on startup | Storage connection failed or account load error — check console |
| Vault plugins see no economy | Vault not installed, or OpenEco failed to register providers |
| Balances reset after crash | Up to one autosave interval of changes may be lost — lower `persistence.autosave-interval-seconds` |
| Cross-server balances stale | `cross-server.enabled` not set on all backends, or proxy addon missing |

For deeper operational guidance, see [Production guide](/docs/production) and [Technical notes](/docs/technical).


## Upgrading to OpenEco 1.9

Back up the database, plugin configuration and current JARs. Upgrade OpenEco before its addons. Start the server on a copy of your data and run `/eco config diff` before applying your configuration changes.

- Payments that would credit the recipient zero after rounding are now declined. Review currencies taxed at 100% and currencies with low precision before rollout.
- In-game account deletion now requires confirmation. Existing console and RCON automation keeps its default behavior. Enable `admin.confirm-console-delete` to require confirmation there too.
- Balance adjustment reasons are visible to the account owner and staff who can read the account history. Keep private staff notes in your moderation tools.
- Enable the new addon modules individually after checking the core features. If you need to roll back, use the backed-up matching JARs and settings. Restore from a data backup to recover deleted accounts or history.
