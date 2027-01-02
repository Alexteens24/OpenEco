# Configuration

The `config.yml` file lives in `plugins/openeco/`. OpenEco auto-migrates legacy `currency.*` keys into `currencies.*`, `autosave-interval` into `persistence.autosave-interval-seconds`, and `baltop.cache-ttl-seconds` into `baltop.refresh-interval-seconds` on startup. Use `/eco config check` before reloading. If validation fails, the current settings stay active.

Migration edits your file **in place**: it only retires the settings it replaces and adds the keys an upgrade introduced. Your own ordering, custom keys and comments are never rewritten, and the file is not saved at all when no key was added. A key named `currency` below the top level belongs to another plugin and is left alone — only the root `currency` section is migrated.

Click any option below to view additional information.

::: tip Apply most changes without a restart
After editing `config.yml`, run `/eco reload` to apply messages and most runtime rules. Storage backends, the `commands` section, `cross-server.enabled`, `cross-server.write-mode`, `account-loading.mode`, and `account-loading.lazy.cache.enabled` still require a restart.
:::

<ConfigGroup name="currencies">

<ConfigProperty name="default" value="openeco" type="string">
Default currency for commands, Vault v1, PlaceholderAPI placeholders without a suffix, and API methods that do not take an explicit `currencyId`. To rename an existing currency ID once balances exist, see [Renaming a currency ID](/docs/migration#renaming-a-currency-id).
</ConfigProperty>

<ConfigGroup name="definitions">

<ConfigGroup name="&lt;currency-id&gt;">

<ConfigProperty name="name-singular" value="Dollar" type="string">
Display name for a single unit.
</ConfigProperty>

<ConfigProperty name="name-plural" value="Dollars" type="string">
Display name for multiple units.
</ConfigProperty>

<ConfigProperty name="decimal-digits" value="2" type="number">
Number of decimal places (0–8). Controls rounding and formatting.
</ConfigProperty>

<ConfigProperty name="starting-balance" value="0.00" type="number">
Balance given to new accounts and used by `/eco reset`.
</ConfigProperty>

<ConfigProperty name="max-balance" value="-1" type="number">
Maximum balance a player can hold. `-1` means unlimited.
</ConfigProperty>

<ConfigProperty name="format" value="&lt;amount&gt; &lt;name&gt;" type="string">
Display format for this currency. `&lt;amount&gt;` is required; `&lt;name&gt;` selects the singular/plural name and `&lt;currency&gt;` inserts the currency ID.
</ConfigProperty>

<ConfigProperty name="grouping" value="false" type="boolean">
Insert a grouping separator every three integer digits.
</ConfigProperty>

<ConfigProperty name="decimal-separator" value="." type="string">
Single character displayed between the integer and fractional parts.
</ConfigProperty>

<ConfigProperty name="grouping-separator" value="," type="string">
Single character used for digit grouping. It must differ from `decimal-separator`.
</ConfigProperty>

</ConfigGroup>

</ConfigGroup>

</ConfigGroup>

<ConfigGroup name="storage">

<ConfigProperty name="type" value="sqlite" type="string">
Backend: `sqlite`, `h2`, `mysql`, `mariadb`, or `postgresql`. Changing type does not move data — use `/openecomigrate`. **Restart required.**
</ConfigProperty>

<ConfigGroup name="sqlite">

<ConfigProperty name="file" value="economy.db" type="string">
SQLite database file name under `plugins/openeco/`. WAL sidecar files (`-wal`, `-shm`) are normal while running.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="h2">

<ConfigProperty name="file" value="economy" type="string">
H2 file base name (without extension). H2 appends `.mv.db` automatically. Local-only.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="mysql">

<ConfigProperty name="host" value="localhost" type="string">Database host.</ConfigProperty>
<ConfigProperty name="port" value="3306" type="number">Database port.</ConfigProperty>
<ConfigProperty name="database" value="openeco" type="string">Database name.</ConfigProperty>
<ConfigProperty name="username" value="root" type="string">Connection username.</ConfigProperty>
<ConfigProperty name="password" value="" type="string">Connection password.</ConfigProperty>
<ConfigProperty name="pool-size" value="10" type="number">HikariCP pool size for remote backends.</ConfigProperty>
<ConfigProperty name="connection-timeout-seconds" value="10" type="number">Maximum time to wait for a pooled connection (1–300 seconds).</ConfigProperty>
<ConfigProperty name="ssl-mode" value="preferred" type="string">`disabled`, `preferred`, `required`, `verify-ca`, or `verify-full`.</ConfigProperty>
<ConfigProperty name="jdbc-url" value="" type="string">Optional full `jdbc:mysql:` URL. Overrides host, port, database, and SSL mode.</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="mariadb">

<ConfigProperty name="host" value="localhost" type="string">Database host.</ConfigProperty>
<ConfigProperty name="port" value="3306" type="number">Database port.</ConfigProperty>
<ConfigProperty name="database" value="openeco" type="string">Database name.</ConfigProperty>
<ConfigProperty name="username" value="root" type="string">Connection username.</ConfigProperty>
<ConfigProperty name="password" value="" type="string">Connection password.</ConfigProperty>
<ConfigProperty name="pool-size" value="10" type="number">HikariCP pool size.</ConfigProperty>
<ConfigProperty name="connection-timeout-seconds" value="10" type="number">Maximum time to wait for a pooled connection (1–300 seconds).</ConfigProperty>
<ConfigProperty name="ssl-mode" value="disabled" type="string">`disabled`, `trust`, `verify-ca`, or `verify-full`.</ConfigProperty>
<ConfigProperty name="jdbc-url" value="" type="string">Optional full `jdbc:mariadb:` URL. Overrides host, port, database, and SSL mode.</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="postgresql">

<ConfigProperty name="host" value="localhost" type="string">Database host.</ConfigProperty>
<ConfigProperty name="port" value="5432" type="number">Database port.</ConfigProperty>
<ConfigProperty name="database" value="openeco" type="string">Database name.</ConfigProperty>
<ConfigProperty name="username" value="postgres" type="string">Connection username.</ConfigProperty>
<ConfigProperty name="password" value="" type="string">Connection password.</ConfigProperty>
<ConfigProperty name="pool-size" value="10" type="number">HikariCP pool size.</ConfigProperty>
<ConfigProperty name="connection-timeout-seconds" value="10" type="number">Maximum time to wait for a pooled connection (1–300 seconds).</ConfigProperty>
<ConfigProperty name="ssl-mode" value="prefer" type="string">`disable`, `allow`, `prefer`, `require`, `verify-ca`, or `verify-full`.</ConfigProperty>
<ConfigProperty name="jdbc-url" value="" type="string">Optional full `jdbc:postgresql:` URL. Overrides host, port, database, and SSL mode.</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="migration">

<ConfigProperty name="source-type" value="sqlite" type="string">
Optional local backup source when the server already runs on a remote backend.
</ConfigProperty>

<ConfigProperty name="source-folder" value="" type="string">
Folder containing the source database file. Leave empty to use the active local database.
</ConfigProperty>

<ConfigProperty name="source-file" value="" type="string">
Source database file name for storage migration helpers.
</ConfigProperty>

</ConfigGroup>

</ConfigGroup>

<ConfigGroup name="persistence">

<ConfigProperty name="autosave-interval-seconds" value="30" type="number">
Seconds between automatic background saves. Must be greater than `0`. Lower values reduce crash loss window but increase write pressure.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="account-loading">

<ConfigProperty name="mode" value="lazy" type="string">
`lazy` (default) reads accounts from the database on demand. `eager` loads every account at startup. **Restart required.**
</ConfigProperty>

<ConfigProperty name="lazy.cache.enabled" value="true" type="boolean">
Controls record retention inside `lazy` mode. When `true`, clean loaded accounts are reused according to the size and expiry settings. When `false`, clean offline records are evicted on the short maintenance cycle; online, dirty, login-pinned, and actively leased records remain for correctness. Ignored in `eager` mode. **Restart required.**
</ConfigProperty>

<ConfigProperty name="lazy.cache.maximum-size" value="50000" type="number">
Lazy mode soft limit for clean inactive accounts retained in RAM. Online or dirty accounts are never evicted, so the cache may temporarily exceed this value.
Ignored unless lazy mode and lazy cache retention are both enabled.
</ConfigProperty>

<ConfigProperty name="lazy.cache.expire-after-access-minutes" value="30" type="number">
Lazy mode idle time before a clean offline account becomes eligible for eviction.
Ignored unless lazy mode and lazy cache retention are both enabled.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="pay">

<ConfigProperty name="enabled" value="true" type="boolean">
Set to `false` to disable player payments in all currencies. Vault deposits, admin grants and direct transfers still work.
</ConfigProperty>

<ConfigProperty name="max-amount" value="0" type="number">
Inclusive limit per payment, before tax and after rounding to currency precision. Zero removes the limit.
</ConfigProperty>

<ConfigProperty name="cooldown-scope" value="global" type="string">
With `global`, the last successful payment determines the wait across all currencies. Use `per-currency` for separate timers. Timers apply on the current backend and survive configuration reloads. Restarting the backend clears them.
</ConfigProperty>

<ConfigProperty name="cooldown-seconds" value="0" type="number">
Cooldown between `/pay` uses in seconds. `0` disables cooldown.
</ConfigProperty>

<ConfigProperty name="tax-percent" value="0.0" type="number">
Percentage of the sent amount deducted as tax. `0.0` disables tax.
</ConfigProperty>

<ConfigProperty name="tax-destination" value="burn" type="string">
Where the tax goes: `burn` removes it from the economy, `treasury` credits it to the account named by `treasury-account-name`. If the treasury account is missing, frozen, or at `max-balance`, the tax is burned for that payment instead.
</ConfigProperty>

<ConfigProperty name="treasury-account-name" value="Server-Treasury" type="string">
Display name of the server-owned treasury account (max 16 characters). The account is created automatically, starts at zero, is hidden from `/baltop` and tab completion, and cannot be renamed, deleted, or frozen.
</ConfigProperty>

<ConfigProperty name="confirm-above" value="0" type="number">
Payments of at least this amount require a second confirmation: the first attempt shows a clickable confirm button, and repeating the same command before it expires also confirms. `0` disables confirmation.
</ConfigProperty>

<ConfigProperty name="confirm-timeout-seconds" value="30" type="number">
How long a pending `/pay` confirmation stays valid before the player must start over.
</ConfigProperty>

<ConfigProperty name="min-amount" value="0.01" type="number">
Minimum amount per `/pay` transaction. `0` means no minimum.
</ConfigProperty>

<ConfigGroup name="per-currency.&lt;currency-id&gt;">

Each currency inherits omitted fields from `pay`. You can override `enabled`, `max-amount`, `cooldown-seconds`, `tax-percent`, `tax-destination`, `min-amount` and `confirm-above`. A global `enabled: false` takes precedence. If payment rules change while a confirmation is open, review the new preview before paying.

```yaml
pay:
  cooldown-scope: per-currency
  per-currency:
    gems:
      max-amount: 100
      cooldown-seconds: 30
      tax-percent: 5
      tax-destination: treasury
    tokens:
      enabled: false
```

Define both currency IDs before using this example.

<ConfigProperty name="min-amount" value="(inherits pay.min-amount)" type="number">
Optional per-currency minimum amount for `/pay` (currency ID matching is case-insensitive). Set to `0` to disable the minimum for this currency even when the global `pay.min-amount` is greater than `0`.
</ConfigProperty>

<ConfigProperty name="confirm-above" value="(inherits pay.confirm-above)" type="number">
Optional per-currency confirmation threshold for `/pay` (currency ID matching is case-insensitive). Set to `0` to disable confirmation for this currency even when the global `pay.confirm-above` is greater than `0`.
</ConfigProperty>

</ConfigGroup>

</ConfigGroup>

<ConfigGroup name="notifications">

<ConfigGroup name="offline-payments">

<ConfigProperty name="enabled" value="true" type="boolean">
Show a summary of payments a player received while offline the next time they join.
</ConfigProperty>

<ConfigProperty name="max-lines" value="5" type="number">
Maximum number of payments listed individually in the summary. The rest are collapsed into a count.
</ConfigProperty>

<ConfigProperty name="max-age-days" value="30" type="number">
Ignore offline payments older than this many days.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="pay-received">

<ConfigProperty name="cross-server" value="false" type="boolean">
Also notify the recipient when the `/pay` was made on a different backend. Requires `cross-server.enabled: true` and `cross-server.write-mode: db-authoritative`, and uses the online-account version poll, so the message arrives with the next poll (see `cross-server.refresh-interval-seconds`) and does nothing while that interval is `0`. When the payer and the recipient are on the same backend, the notification is still immediate and is not repeated. Changing this setting with `/eco reload` takes effect for players who are already online.
</ConfigProperty>

<ConfigGroup name="sound">

<ConfigProperty name="enabled" value="false" type="boolean">
Play a sound to the recipient when they receive a `/pay` while online on the same backend as the payer.
</ConfigProperty>

<ConfigProperty name="key" value="entity.experience_orb.pickup" type="string">
Namespaced sound key, for example `entity.experience_orb.pickup` or `minecraft:block.note_block.bell`. An invalid key is rejected when the configuration is loaded.
</ConfigProperty>

<ConfigProperty name="volume" value="1.0" type="number">
Playback volume, `0` or greater.
</ConfigProperty>

<ConfigProperty name="pitch" value="1.2" type="number">
Playback pitch, between `0.5` and `2.0`.
</ConfigProperty>

</ConfigGroup>

</ConfigGroup>

<ConfigGroup name="pay-sent">

<ConfigGroup name="sound">

<ConfigProperty name="enabled" value="false" type="boolean">
Play a sound to the payer when their `/pay` succeeds.
</ConfigProperty>

<ConfigProperty name="key" value="block.note_block.chime" type="string">
Namespaced sound key. An invalid key is rejected when the configuration is loaded.
</ConfigProperty>

<ConfigProperty name="volume" value="1.0" type="number">
Playback volume, `0` or greater.
</ConfigProperty>

<ConfigProperty name="pitch" value="1.0" type="number">
Playback pitch, between `0.5` and `2.0`.
</ConfigProperty>

</ConfigGroup>

</ConfigGroup>

</ConfigGroup>

<ConfigGroup name="baltop">

<ConfigProperty name="page-size" value="10" type="number">
Number of entries per `/baltop` page.
</ConfigProperty>

<ConfigProperty name="refresh-interval-seconds" value="30" type="number">
Seconds between background refreshes of dirty leaderboard snapshots. Also affects PlaceholderAPI top and supply placeholders.
</ConfigProperty>

<ConfigProperty name="short-format" value="false" type="boolean">
Display compact balances in `/baltop` using `number-format.suffixes` (for example `1.5k` instead of `1500.00`).
</ConfigProperty>

<ConfigProperty name="excluded-accounts" value="[]" type="string list">
Account names or UUIDs hidden from `/baltop`, the top placeholders, and the leaderboard API. Name matching ignores case. System accounts such as the treasury are always hidden. In eager mode a change applies on the next leaderboard refresh; in lazy mode it applies immediately.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="number-format">

<ConfigProperty name="suffixes" value="{k: 1000, m: 1000000, b: 1000000000, t: 1000000000000}" type="map">
Custom trailing suffixes shared by command input (e.g. `/pay Steve 1.5k`) and compact display formatting (`%openeco_balance_short%`, `baltop.short-format`). Matching is case-insensitive (longest suffix first), display preserves the configured key casing, and values must be finite numbers greater than `1`. Set to `{}` to disable suffixes.
</ConfigProperty>

<ConfigProperty name="short-decimal-digits" value="1" type="integer">
Maximum decimal digits shown in compact display formatting (`0–4`). Trailing zeroes are stripped.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="history">

<ConfigProperty name="page-size" value="10" type="number">
Number of entries per `/history` page.
</ConfigProperty>

<ConfigProperty name="retention-days" value="-1" type="number">
Days to keep transaction history. `≤ 0` keeps all history with no pruning.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="ui">

<ConfigProperty name="dialogs.enabled" value="true" type="boolean">
Render `/balance`, `/baltop`, `/history`, and the `/pay` confirmation as native Paper dialogs on servers with the Dialog API (Paper/Folia 1.21.7+). Servers without it always use chat, and console senders always get chat output. Applies on `/eco reload`.
</ConfigProperty>

<ConfigGroup name="dialogs.menus">

<ConfigProperty name="balance" value="true" type="boolean">
Use a dialog for `/balance`. Set to `false` to keep the chat output for this command only.
</ConfigProperty>

<ConfigProperty name="baltop" value="true" type="boolean">
Use a dialog for `/baltop`. Set to `false` to keep the chat output for this command only.
</ConfigProperty>

<ConfigProperty name="history" value="true" type="boolean">
Use a dialog for `/history`. Set to `false` to keep the chat output for this command only.
</ConfigProperty>

<ConfigProperty name="pay" value="true" type="boolean">
Use a dialog for the `/pay` confirmation prompt. Set to `false` to keep the clickable chat confirmation only.
</ConfigProperty>

</ConfigGroup>

<ConfigProperty name="dialogs.button-width" value="100" type="integer">
Width of every dialog button, in pixels (clamped to 1–1024).
</ConfigProperty>

<ConfigProperty name="dialogs.button-columns" value="2" type="integer">
Buttons per row on dialogs with several buttons, such as pagination and the balance shortcuts (clamped to 1–9).
</ConfigProperty>

<ConfigProperty name="dialogs.can-close-with-escape" value="true" type="boolean">
Allow players to dismiss dialogs with Escape.
</ConfigProperty>

<ConfigProperty name="dialogs.close-button" value="true" type="boolean">
Show a Close button on `/balance`, `/baltop`, and `/history` dialogs. When `false`, players close those dialogs with Escape instead (see above).
</ConfigProperty>

<ConfigProperty name="dialogs.balance-shortcuts" value="true" type="boolean">
Show the History and Top Balances shortcut buttons on the self `/balance` dialog.
</ConfigProperty>

<ConfigProperty name="chat.clickable-pagination" value="true" type="boolean">
Add clickable `[Prev]`/`[Next]` links below `/baltop` and `/history` chat pages so players do not have to retype the command. Applies on `/eco reload`.
</ConfigProperty>

</ConfigGroup>

<ConfigGroup name="commands">

<ConfigProperty name="fallback-prefix" value="openeco" type="string">
Namespace for the always-available long form of every command, for example `/openeco:pay`. It keeps working when another plugin has taken the short name. **Restart required.**
</ConfigProperty>

<ConfigGroup name="&lt;command&gt;">

<ConfigProperty name="enabled" value="true" type="boolean">
Set to `false` to remove a command completely, aliases included. `&lt;command&gt;` is one of `balance`, `baltop`, `pay`, `paytoggle`, `eco`, `history`, `openecomigrate`. Disabling `eco` also removes `/eco reload`, so later config changes need a restart. **Restart required.**
</ConfigProperty>

<ConfigProperty name="name" value="&lt;command&gt;" type="string">
The main command, without the slash. Letters, digits, `_` and `-` only; anything else is ignored with a warning. Permissions keep their original nodes, and usage hints show the new name. **Restart required.**
</ConfigProperty>

<ConfigProperty name="aliases" value="[]" type="string">
Extra names for the command (e.g. `[bal, money]`). Use `[]` for none. If the key is omitted the built-in aliases are kept. **Restart required.**
</ConfigProperty>

</ConfigGroup>

If a name is already used by another plugin, OpenEco logs a warning and the command stays reachable through its namespaced form, for example `/openeco:pay`.

</ConfigGroup>

<ConfigGroup name="cross-server">

<ConfigProperty name="enabled" value="false" type="boolean">
Enable cross-server sync against a shared remote database. Requires MySQL, MariaDB, or PostgreSQL on every backend. **Restart required.** Do not enable on single-server setups.
</ConfigProperty>

<ConfigProperty name="write-mode" value="handoff" type="string">
Write strategy when `cross-server.enabled` is `true`. **Restart required.**
- `handoff` *(default)*: in-memory updates flushed on quit/autosave (last-writer-wins; assumes one active authority per account).
- `db-authoritative`: opt-in transactional mode using `SELECT ... FOR UPDATE`, targeted single-currency updates, tail-end delta increments for `Server-Treasury` tax credits, and `accounts.version` checks. Prevents lost updates across servers (including `/eco give`, offline `/pay`, `Vault`/`OpenEcoApi`, and treasury tax) at the cost of one preview read plus one DB transaction per write. `/balance`, `/pay` confirmation previews, and `/eco info` refresh directly from the DB asynchronously; commands run asynchronously in this mode, while synchronous third-party `Vault` v1 calls on the main thread incur DB latency on writes.
</ConfigProperty>

<ConfigProperty name="refresh-interval-seconds" value="2" type="number">
Seconds between lightweight batched `accounts.version` polls for online players (and `Server-Treasury` when `pay.tax-destination: treasury`) when `write-mode: db-authoritative`. Only accounts whose version changed are reloaded into local RAM, keeping PlaceholderAPI and `Vault` v1 reads fresh without requiring the Velocity proxy addon. Set to `0` to disable polling. Applies on `/eco reload`.
</ConfigProperty>

</ConfigGroup>

## Messages

The `messages` section contains MiniMessage-formatted chat strings. Placeholders like `<player>`, `<balance>`, `<amount>`, and `<currency>` are replaced at runtime.

Run `/eco reload` after editing messages. No restart needed.

## Full example

```yaml
currencies:
  default: openeco
  definitions:
    openeco:
      name-singular: "Dollar"
      name-plural: "Dollars"
      decimal-digits: 2
      starting-balance: 0.00
      max-balance: -1
      format: "<amount> <name>"
      grouping: false
      decimal-separator: "."
      grouping-separator: ","

storage:
  type: sqlite
  sqlite:
    file: economy.db

persistence:
  autosave-interval-seconds: 30

account-loading:
  mode: lazy
  lazy:
    cache:
      enabled: true
      maximum-size: 50000
      expire-after-access-minutes: 30

pay:
  cooldown-seconds: 0
  tax-percent: 0.0
  tax-destination: burn
  treasury-account-name: "Server-Treasury"
  confirm-above: 0
  confirm-timeout-seconds: 30
  min-amount: 0.01

notifications:
  offline-payments:
    enabled: true
    max-lines: 5
    max-age-days: 30
  pay-received:
    cross-server: false
    sound:
      enabled: false
      key: entity.experience_orb.pickup
      volume: 1.0
      pitch: 1.2
  pay-sent:
    sound:
      enabled: false
      key: block.note_block.chime
      volume: 1.0
      pitch: 1.0

baltop:
  page-size: 10
  refresh-interval-seconds: 30

history:
  page-size: 10
  retention-days: -1

ui:
  dialogs:
    enabled: true
    menus:
      balance: true
      baltop: true
      history: true
      pay: true
    button-width: 100
    button-columns: 2
    can-close-with-escape: true
    close-button: true
    balance-shortcuts: true
  chat:
    clickable-pagination: true

commands:
  fallback-prefix: openeco
  balance:
    enabled: true
    name: balance
    aliases: [bal, money]
  baltop:
    enabled: true
    name: baltop
    aliases: [balancetop, moneytop]
  pay:
    enabled: true
    name: pay
    aliases: []
  paytoggle:
    enabled: true
    name: paytoggle
    aliases: []
  eco:
    enabled: true
    name: eco
    aliases: [economy]
  history:
    enabled: true
    name: history
    aliases: [txhistory, ecohistory]
  openecomigrate:
    enabled: true
    name: openecomigrate
    aliases: []

cross-server:
  enabled: false
  write-mode: handoff
  refresh-interval-seconds: 2
```

See [Production guide](/docs/production) for recommended starting values on live servers.

## Account deletion confirmation

Core `admin.confirm-console-delete` defaults to `false`. Set it to `true` to require the confirmation step from console and RCON as well as in game.

## Optional modules in 1.9

OpenEcoEnhancements reads these settings from its own config. Restart the server after changing which modules are enabled.

- `wallet.enabled` enables the wallet. `wallet.hide-zero-balances` hides balances of zero by default.
- `pay-preview.enabled` enables payment previews. `pay-rules.enabled` enables the rules viewer.
- `transactions.enabled` enables filtered history. `transactions.page-size` defaults to 10.
- `admin-reason.enabled` enables balance adjustments with a reason.
- `placeholders.enabled` enables the payment placeholders.
- `alerts.treasury-fallback` enables alerts when intended treasury tax is burned.
- `alerts.large-transfers.enabled` enables alerts at or above `alerts.large-transfers.threshold`. Override the threshold by currency under `alerts.large-transfers.per-currency`.
- `alerts.log-to-console` also sends alert summaries to the console. `dialogs.enabled` controls the addon menus.

The optional modules default to disabled. OpenEcoMigrator enables its read-only audit with `currency-audit.enabled` in its own config.
