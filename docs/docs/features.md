# Features

OpenEco is built around a simple operational model: one server authority per account, in-memory hot path, JDBC cold storage, and optional proxy-assisted handoff for multi-backend networks.

## Core economy

- **In-memory account registry** — balance reads and writes stay on the JVM after accounts are loaded.
- **Batched account loading** — accounts preload into memory in bounded batches so hot-path operations never query storage.
- **Multi-currency support** — define currencies under `currencies.definitions.*` with per-currency decimals, starting balances, and max caps.
- **Transaction history** — balance changes and payments are recorded; optional retention pruning.
- **Offline payment notifications** — when a player joins, they see which payments arrived while they were away.
- **Account administration** — freeze, unfreeze, rename, delete, and reset accounts from `/eco`.

## Integrations

### Vault

OpenEco registers two economy providers:

- **VaultUnlocked v2** — full multi-currency API when VaultUnlocked is present.
- **Legacy Vault v1** — default-currency compatibility layer for older plugins.

Both providers route through the same core money rules, so behavior stays consistent regardless of which Vault API a dependent plugin uses.

### PlaceholderAPI

When PlaceholderAPI is installed, OpenEco registers its own expansion automatically. Placeholders cover player balances, ranks, currency names, and leaderboard entries. See [Placeholders](/docs/placeholders).

### Public addon API

Plugin developers can integrate directly through `OpenEcoApi` registered in Bukkit's `ServicesManager`. See [Addon API](/docs/api).

## Player-facing commands

| Feature | Command |
|---|---|
| Check balance | `/balance [player] [currency]` |
| Leaderboard | `/baltop [page] [currency]` |
| Send money | `/pay <player> <amount> [currency]` |
| Transaction history | `/history [player] [page] [currency]` |

Pay supports configurable cooldown, tax percentage, minimum amount, and a confirmation threshold for large transfers. Tax is burned by default, or credited to a server-run treasury account when `pay.tax-destination: treasury`. Baltop uses lightweight snapshots refreshed in the background, and accounts listed under `baltop.excluded-accounts` are hidden from it.

## Menus and chat

On servers with the Paper Dialog API (Paper/Folia 1.21.7+), OpenEco renders `/balance`, `/baltop`, `/history`, and the `/pay` confirmation as native in-game dialogs. Buttons for page navigation, balance shortcuts, and confirm/cancel re-run the same namespaced commands as the chat buttons, so permissions, currency rules, and the pending-payment timeout apply unchanged.

Servers without the Dialog API and console senders keep the existing chat output. Chat pages gain clickable Prev/Next links so paging no longer means retyping the command. Both behaviors are controlled by the `ui` section in `config.yml` and hot-apply on `/eco reload`; a missing Dialog API is detected at startup and falls back to chat automatically.

The same section tunes the dialogs themselves: per-command switches (keep chat for `/bal` while `/baltop` stays a dialog), button width and columns, Escape-to-close, optional Close buttons, optional balance shortcuts, and hover tooltips for every dialog button via the `messages` section.

## Admin tools

`/eco` provides give, take, set, reset, delete, freeze, unfreeze, rename, and reload subcommands. `/openecomigrate` handles economy plugin imports and storage backend migrations.

Give, take, set, and reset record the acting sender as the history source (`admin:<name>`, or `console` for the console). The default history lines are unchanged; message templates may render the actor with the `<source>` placeholder.

The treasury account used for tax routing is a system account: it is hidden from `/baltop` and tab completion, and `/eco delete`, `/eco freeze`, `/eco unfreeze`, and `/eco rename` refuse to modify it.

`/eco reload` refreshes messages and most runtime rules. Storage backend changes, the `commands` section, `cross-server.enabled`, and `account-loading` changes require a restart.

## Optional addons

### OpenEcoMigrator

Imports balances from EssentialsX, CMI, LiteEco, XConomy, BOSEconomy, TheNewEconomy, PlayerPoints, or any active Vault economy provider. See [Migration](/docs/migration).

### OpenEcoEnhancements

Adds interest payouts, pay limits, permission-based balance caps, and `/exchange` for currency conversion. A conversion is atomic — both currency legs are applied together or not at all, so a conversion refused by another plugin never leaves the source balance debited.

### OpenEco Proxy (Velocity)

Coordinates account flush and refresh during server transfers when `cross-server.enabled` is true on backends. Exposes `/ecosync <player>` on the proxy for manual admin refreshes.

## Network handoff mode

When `cross-server.enabled` is true and every backend shares one remote JDBC database:

1. A player's account is flushed to the database when they leave a backend.
2. The account is re-read from the database before they finish joining the next backend.
3. The optional Velocity proxy addon can trigger targeted flush/refresh requests.

The default `handoff` mode assumes a single writer per account. For concurrent writes from several backends, enable [DB-authoritative mode](/docs/production#storage-choice) on every backend.

## Platform support

- **Paper** — tested on 1.21.11 build 133 and 26.2 build 129. See [server compatibility](/docs/installation#_1-install-dependencies).
- **Folia** — requires a build that can load Java 25 plugins. OpenEco uses region-aware schedulers for player-facing replies and mutations.
- **Native dialogs** — Paper/Folia 1.21.7+ with the Dialog API; older builds fall back to chat automatically.
- **Java 25** — required runtime.

## What OpenEco does not do

- Real-time balance replication across all backends.
- Cross-server mode on SQLite or H2 (local-only backends).
- Shared accounts between players.

For operational guidance, see the [Production guide](/docs/production).

## OpenEco 1.9 addons

OpenEcoEnhancements can show a multi-currency wallet, preview payments, explain per-currency rules, filter transaction history and record admin reasons. It can also provide payment placeholders and alert staff about failed treasury credits or large transfers.

OpenEcoMigrator can audit two currency IDs before maintenance. Enable each optional feature in its addon configuration.
