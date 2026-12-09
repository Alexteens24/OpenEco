# Migration

OpenEco uses one admin command for every migration path:

```
/openecomigrate <source> [--scan] [--dry-run] [--overwrite]
```

Permission: `openeco.migrator.admin` (default: op)

**Economy plugin import** requires the **OpenEcoMigrator** addon. **Storage migration** is built into the core JAR.

::: warning Back up first
Stop player traffic or use maintenance mode. Back up `plugins/openeco/` and any source plugin data before running migrations.
:::

## Before you start

1. Put the server in maintenance mode.
2. Back up `plugins/openeco/` (and source plugin folders).
3. Run `--scan`, then `--dry-run`, then the command without flags.
4. Spot-check balances and `/history` for a few players before reopening.

## Economy plugin import

Install **OpenEco** and **OpenEcoMigrator** together:

```bash
./gradlew shadowJar :migrator-addon:jar
```

Copy both JARs into `plugins/`.

### Workflow

| Step | Command |
|---|---|
| List sources | `/openecomigrate` |
| Count accounts | `/openecomigrate <source> --scan` |
| Preview import | `/openecomigrate <source> --dry-run` |
| Import | `/openecomigrate <source>` |
| Overwrite existing | `/openecomigrate <source> --overwrite` |

### Supported sources

| Source | Plugin | Data location |
|---|---|---|
| `essentials` | EssentialsX | `plugins/Essentials/userdata/*.yml` |
| `cmi` | CMI | SQLite under `plugins/CMI/` |
| `liteeco` | LiteEco | `plugins/LiteEco/database.db` |
| `xconomy` | XConomy | `plugins/XConomy/playerdata/.../data.db` |
| `boseconomy` | BOSEconomy7 | SQLite under `plugins/BOSEconomy/` |
| `tne` | TheNewEconomy | YAML `accounts/*.yml` or SQLite |
| `playerpoints` | PlayerPoints | SQLite or legacy `storage.yml` |
| `vault` | Any Vault economy | Active Vault provider |

Alias examples: `ess`, `lite`, `xcon`, `bose`, `theneweconomy`, `pp`.

### Addon config

File: `plugins/OpenEcoMigrator/config.yml` — `target-currency` and optional `paths.*` overrides.

### Example

```
/openecomigrate essentials --scan
/openecomigrate essentials --dry-run
/openecomigrate essentials
```

### Limitations

- File/database readers work while OpenEco is active; the old plugin does not need to run.
- **Vault** only works when the source economy is still the active Vault provider.
- Remote MySQL data for CMI / XConomy / LiteEco / TNE / PlayerPoints: copy the SQLite file locally first.
- **TNE multi-currency** merges into one OpenEco currency (VIRTUAL holdings preferred).
- **EssentialsX** userdata files with missing, blank, or unparseable `money` values are silently skipped instead of being imported as zero.
- **PlayerPoints** legacy username-only rows are skipped.

## Storage backend migration

Built into OpenEco. Uses `storage.mysql`, `storage.mariadb`, or `storage.postgresql` connection settings in config (and `storage.h2` / `storage.migration.target-type` when exporting to H2).

Storage migrations run in the background: the command reports that it started, and the result is printed when the copy finishes. Only one storage migration can run at a time.

| Command | Description |
|---|---|
| `/openecomigrate sqlitetomysql --scan` | Count rows in local SQLite/H2 and remote MySQL |
| `/openecomigrate sqlitetomysql --dry-run` | Preview copy to MySQL |
| `/openecomigrate sqlitetomysql --overwrite` | Copy local data into MySQL |
| `/openecomigrate mysqltosqlite --scan` | Count rows when exporting MySQL to local storage |
| `/openecomigrate mysqltosqlite --overwrite` | Copy MySQL data into local SQLite/H2 |
| `/openecomigrate sqlitetomariadb [--scan\|--dry-run\|--overwrite]` | Migrate between local storage and MariaDB (`mariadbtosqlite` to export back) |
| `/openecomigrate sqlitetopostgresql [--scan\|--dry-run\|--overwrite]` | Migrate between local storage and PostgreSQL (`postgresqltosqlite` to export back) |

After uploading to a remote database, set `storage.type: mysql`, `mariadb`, or `postgresql` and restart. After exporting locally, set `storage.type: sqlite` (or `h2` when using `h2` target) and restart.

`/openecomigrate` copies transaction history rows without preserving source `id` values; the target database assigns fresh `id` values.

Optional backup source when the server already runs on MySQL:

```yaml
storage:
  migration:
    source-type: sqlite
    source-folder: ""
    source-file: ""
```

## Typical server cutover

1. Import economy data with `/openecomigrate <plugin>`.
2. Move storage with `/openecomigrate sqlitetomysql` if you need a shared remote database.
3. Switch Vault to OpenEco and remove the old economy plugin.
4. Verify balances, history, and Vault-dependent plugins before reopening.
