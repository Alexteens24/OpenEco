# OpenEco

<p align="center">
  <img src="docs/public/logo.png" width="112" alt="OpenEco logo">
</p>

OpenEco is a single-server-first economy plugin for Paper and Folia.

Account state lives in memory for fast reads and writes. JDBC persistence handles storage in the background. On proxy networks, an optional handoff mode flushes and refreshes accounts as players move between backend servers.

[![CI](https://github.com/Alexteens24/OpenEco/actions/workflows/ci.yml/badge.svg)](https://github.com/Alexteens24/OpenEco/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Alexteens24/OpenEco)](https://github.com/Alexteens24/OpenEco/releases)

**Documentation:** https://alexteens24.github.io/OpenEco/

## Features

- In-memory balances with JDBC persistence (SQLite, H2, MySQL, MariaDB, PostgreSQL)
- Native dialog menus on Paper/Folia 1.21.7+, with clickable chat pagination on older servers
- Multi-currency definitions with per-currency decimals, starting balances, and max caps
- Vault v1 and VaultUnlocked v2 providers, plus an optional PlaceholderAPI expansion
- Transaction history with optional retention pruning
- Per-currency payment controls for limits, confirmation, cooldown and tax routing
- Offline payment summaries when players return
- Account administration: freeze, unfreeze, rename, delete, reset
- Lazy account loading for large account sets
- Optional cross-server handoff through the Velocity proxy addon

## Requirements

- Java 25
- Paper or Folia with Java 25 plugin support
- [Vault](https://www.spigotmc.org/resources/vault.34315/) or [VaultUnlocked](https://github.com/TheNewEconomy/VaultUnlocked) (hard dependency; the plugin name must be `Vault`)
- [PlaceholderAPI](https://placeholderapi.com/) (optional)

OpenEco 1.8.0 was tested on Paper 1.21.11 build 133 and 26.2 build 129. Paper 1.21 build 130 cannot load Java 25 plugins. See the [upgrade guide](https://alexteens24.github.io/OpenEco/docs/installation#upgrading-from-1-7-0-or-1-6-1) before updating.

## Quick start

1. Download `OpenEco-<version>.jar` from [Releases](https://github.com/Alexteens24/OpenEco/releases).
2. Install Vault or VaultUnlocked in `plugins/`.
3. Drop the JAR in `plugins/` and start the server once.
4. Review `plugins/openeco/config.yml` and back up `plugins/openeco/`, then start the server again.
5. Verify with `/balance`, `/baltop`, `/pay <player> 1`, and `/history`.

For network mode and full setup details, see the [Installation guide](https://alexteens24.github.io/OpenEco/docs/installation).

## Commands

| Command | Description |
|---|---|
| `/balance [player] [currency]` | Check your balance or another player's |
| `/baltop [page] [currency]` | Richest players leaderboard |
| `/pay <player> <amount> [currency]` | Send money to another player |
| `/paytoggle [on\|off]` | Allow or block incoming player payments |
| `/history [self\|player] [page] [currency]` | Transaction history |
| `/eco config check` | Validate configuration and list changes requiring a restart |
| `/eco <give\|take\|set\|reset\|delete\|freeze\|unfreeze\|rename\|info\|supply\|reload>` | Admin tools for balances and accounts |
| `/openecomigrate <source>` | Import from another economy plugin or migrate storage |

Command names, aliases, and enabled flags are configurable. Permission nodes and defaults are listed on the [Permissions](https://alexteens24.github.io/OpenEco/docs/permissions) page.

## Storage and network mode

Use SQLite (default) or H2 for a single server, or MySQL, MariaDB, or PostgreSQL through HikariCP when you need one shared remote database.

With cross-server mode enabled, the default `handoff` mode assumes a single writer per account. Use the Velocity addon to coordinate server switches. If multiple backends write to the same account, choose `db-authoritative` on all backends and review the [network setup](https://alexteens24.github.io/OpenEco/docs/installation#network-mode).

## Addons

- **OpenEcoMigrator**: imports balances from EssentialsX, CMI, LiteEco, XConomy, BOSEconomy, TheNewEconomy, PlayerPoints, or any active Vault provider.
- **OpenEcoEnhancements**: adds interest payouts, pay limits, permission-based balance caps, and `/exchange` currency conversion.
- **OpenEco Proxy**: Velocity-side handoff helper for cross-server networks; exposes `/ecosync <player>`.

## Build from source

```bash
./gradlew build
```

Output: `build/libs/OpenEco-<version>.jar`

To build every addon artifact:

```bash
./gradlew shadowJar :migrator-addon:jar :enhancements-addon:jar :proxy-addon:jar
```

## Documentation

| Topic | Link |
|---|---|
| Features | [docs/features](https://alexteens24.github.io/OpenEco/docs/features) |
| Commands | [docs/commands](https://alexteens24.github.io/OpenEco/docs/commands) |
| Configuration | [docs/configuration](https://alexteens24.github.io/OpenEco/docs/configuration) |
| Permissions | [docs/permissions](https://alexteens24.github.io/OpenEco/docs/permissions) |
| Migration | [docs/migration](https://alexteens24.github.io/OpenEco/docs/migration) |
| Production guide | [docs/production](https://alexteens24.github.io/OpenEco/docs/production) |
| Addon API | [docs/api](https://alexteens24.github.io/OpenEco/docs/api) |
| Development | [docs/development](https://alexteens24.github.io/OpenEco/docs/development) |
| Proxy addon | [proxy-addon/README.md](proxy-addon/README.md) |

## License

This project is licensed under the Apache License 2.0. See [LICENSE](LICENSE).

## OpenEco 1.9 addon modules

OpenEcoEnhancements offers optional wallets, payment previews, rule summaries, filtered history, balance adjustments with reasons, payment placeholders and alerts. OpenEcoMigrator offers a read-only currency audit. See the [command guide](docs/docs/commands.md) and [configuration reference](docs/docs/configuration.md).
