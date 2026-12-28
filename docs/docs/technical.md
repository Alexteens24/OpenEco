# Technical Notes

Operational details behind OpenEco's runtime model. For contributor internals, see [Development](/docs/development).

## Runtime model

OpenEco supports eager in-memory state and an opt-in lazy working-set cache. Both modes write dirty balances through JDBC in the background.

### Account loading

In `eager` mode, accounts and balances are read with one ordered streaming join and retained in the in-memory registry.

In `lazy` mode, startup does not scan account balances and cold UUID/name lookups load from JDBC. With `account-loading.lazy.cache.enabled: true`, recently accessed accounts form a bounded hot set and clean offline entries expire after the configured idle period. With caching disabled, clean records are removed on a short maintenance cycle while dirty, online, login-pinned, and actively leased records remain for correctness. Concurrent UUID and normalized-name misses are coalesced, and loader queues are bounded. Synchronous Vault and OpenEco API calls can therefore wait for database I/O on a cold lookup; VaultUnlocked's async facade uses a separate bounded worker pool.

Lazy PlaceholderAPI requests never wait for a cold database read. Player balance placeholders read loaded accounts directly. For unloaded accounts they return a previous snapshot or a blank while the balance loads asynchronously. Player account creation/rename and required storage checks run during async pre-login; a storage failure denies login instead of admitting a player with an unusable economy account.

Explicit bulk APIs such as `getUUIDNameMap()` still materialize the requested full result for compatibility. Addons that iterate every account can therefore create temporary memory and database load even when lazy caching is enabled.

Dirty account snapshots flush on the autosave interval and on normal shutdown.

### History writes

Transaction history is written on a dedicated single-thread executor. Before a dirty balance batch is persisted, OpenEco waits for older queued history writes so persisted balances do not outrun their audit trail.

Admin balance changes (`/eco give|take|set|reset`) store the acting sender in the history `source` column: `admin:<name>` for in-game administrators and `console` for the console. Rows written before this behavior existed have no source. History message templates can render the value with `<source>`; the default templates do not use it.

### Treasury and tax routing

With `pay.tax-destination: treasury`, pay tax is credited to a hidden system account instead of being removed from the economy. The account uses a fixed UUID, starts at zero, receives no starting balance, and is kept in sync with `pay.treasury-account-name` at startup and reload. It is excluded from leaderboards, account counts, and tab completion, and cannot be renamed, deleted, or frozen. If the treasury account is unavailable, frozen, or above the currency cap, tax on that payment falls back to burn.

### Baltop cache

Eager mode uses lightweight per-currency snapshots. Lazy mode flushes dirty balances on the configured refresh interval and queries leaderboard pages/ranks from the database, avoiding an all-account leaderboard copy in RAM.

## Storage

- Local: SQLite or H2 under `plugins/openeco/`.
- Remote: MySQL, MariaDB, or PostgreSQL through HikariCP.
- SQLite uses WAL mode — `economy.db-wal` and `economy.db-shm` are normal while running.
- Deleting rows does not immediately shrink the SQLite file.
- Cross-server mode requires a remote backend.

## Cross-server handoff

When `cross-server.enabled` is true:

1. Account flush on backend disconnect.
2. Account refresh during async pre-login, including remote deletion detection.
3. `openeco:sync` plugin messaging channel for proxy-triggered flush/refresh.

This is handoff sync, not real-time global replication. Balances are not broadcast live to every backend.

### Write conflicts and `write-mode`

With the default `cross-server.write-mode: handoff`, flushes are last-writer-wins. A dirty account is written by updating its `accounts` row and replacing all of its `account_balances` rows from the in-memory snapshot. On a single server this is safe because the registry serializes writes per account. It is unsafe when two processes write the same account:

- two backends holding the same account at once (including offline `/pay`, `/eco give`, or shared `Server-Treasury` tax writes),
- a migration or backup restore pointed at a database a live server is still writing,
- manual SQL edits while the server is running.

When `cross-server.enabled: true` (lazy mode), clean accounts are now evicted from RAM after flushing on quit to narrow the stale-cache window in `handoff` mode.

To eliminate lost updates across backends sharing MySQL, MariaDB, or PostgreSQL, set `cross-server.write-mode: db-authoritative` (opt-in, restart required):

- Balance mutations (`deposit`, `withdraw`, `set`, `reset`, `convertCurrency`, `directTransfer`, `pay`) and lifecycle mutations (`freeze`, `unfreeze`, `rename`, `delete`) execute in a single database transaction using `SELECT ... FOR UPDATE` on `accounts` ordered by UUID (preventing deadlocks between paired player transfers).
- Only the affected `account_balances` row(s) are updated (other currencies on the same account are preserved).
- `Server-Treasury` tax credits run at the end of the `/pay` transaction inside a savepoint as a conditional delta update (`balance = balance + ?`), avoiding lock waits during player checks and falling back to burn if the treasury is missing, frozen, or over its cap. Because this lock is acquired after `{from, to}`, a concurrent transfer directly involving `Server-Treasury` can trigger a transient deadlock, which is safely rolled back and retried.
- Transaction history rows are inserted in the same database transaction with monotonic timestamps, and `accounts.version` is incremented on every write.
- Account creation writes the new row before returning in both eager and lazy loading modes. A balance change can use the account immediately.
- A named `/pay` looks up the current owner in storage on every attempt. Confirmation is bound to the recipient UUID. A change of owner requires a new confirmation when the threshold applies. The transaction checks the name again under the recipient row lock before moving funds.
- Any fallback snapshot flush uses `upsertBatchOptimistic` (`UPDATE ... WHERE id = ? AND version = ?`) so stale snapshots never overwrite newer remote state.
- Transient deadlocks and serialization failures (`SQLState 40xxx`, including `40001` and PostgreSQL `40P01`, plus MySQL/MariaDB error `1213`) are retried up to 3 times with short jittered backoff.
- Cancellable pre-events run on the dispatch thread using a fresh preview read before the DB transaction (if cancelled, no write occurs); all invariants are re-verified under `FOR UPDATE` inside the transaction. Post-events fire after commit.
- A partial cache update applies only to the next consecutive account version. The server ignores older or duplicate updates and reloads the full account when a commit skips versions, even when periodic polling is disabled. A failed reload leaves the cached version unchanged so a later refresh can retry.
- `/pay` and `/eco` mutations run asynchronously in this mode so remote DB latency does not stall the main tick thread (note that RCON replies are therefore not returned synchronously). `pay.cooldown-seconds` remains per-server in memory.
- `/balance`, `/pay` confirmation previews (`previewTransfer`), and `/eco info` refresh directly from the database asynchronously before responding. In addition, an online-account version poller runs every `cross-server.refresh-interval-seconds` (default `2s`, `0` to disable) with one batched `SELECT id, version FROM accounts WHERE id IN (...)` query per backend (zero queries when no players are online), reloading only changed rows so PlaceholderAPI and synchronous `Vault` v1 reads converge without main-thread DB reads or requiring the Velocity proxy addon.
- With `notifications.pay-received.cross-server: true`, the same poll also announces `/pay` payments written by another backend. Each online player has a cursor holding the highest `transactions.id` already handled, set to the current `MAX(id)` during the asynchronous pre-login, before the player is online (or when the setting is enabled by `/eco reload`). That same id closes the offline summary: payments up to it belong to the summary, later ones are announced live, so a payment made while the player joins is covered exactly once, with or without summaries. The cursor belongs to one login session, and a join task that finishes after the player left or reconnected changes nothing. One batched query reads the new `PAY_RECEIVED` rows (`id > cursor`) of the accounts that need a look: those the poll found stale, and those whose cache was refreshed from the database outside the poll (for example by `/balance`), since the poll would then see an up-to-date version. Only the id decides what is new; timestamps are never compared, because each backend writes them with its own clock. Writes made by the player's own backend never mark the account stale, and a refresh that does not raise the version flags nothing, so local payouts add no query. Each payment is announced exactly once: the `/pay` command claims it by the id of the row it wrote, the poll claims every other row, and both go through the same cursor, so it does not matter where the payer is connected at that moment. Within one recipient the ids follow commit order, because the payment holds the recipient's row lock while it inserts the row.

Single-server deployments (`cross-server.enabled: false`) remain completely in-memory with periodic autosave and zero extra DB round-trips.

## Crash semantics

- Recent balance changes can be lost after an unclean stop.
- Loss window is at most one `persistence.autosave-interval-seconds` under normal conditions.
- Normal shutdown drains queued history writes, then performs a final balance flush.

## Scaling notes

- OpenEco is designed around one active server authority per account.
- Large account counts increase eager startup load time and leaderboard work. Lazy mode trades cold-read latency and database work for bounded retained heap.
- `/pay`, `/baltop`, and name tab-complete are the most visible features under account-count growth.
- Large history volumes can dominate file size before account rows do.

Observed staging signal (not a guarantee for every server):

- 1000 accounts, 100 operations per tick, 180 seconds, 2-thread 2 GB host — successful verify after the run.
- 500,000 accounts, H2, one currency, 1 GB heap — streaming preload retained about 228 MiB, peaked around 638 MiB, and completed in roughly 3.6–3.8 seconds on the benchmark host.

## Hot path callers

These use the hot account registry; in lazy mode a cold synchronous call may first load from JDBC:

- Player commands (`/balance`, `/pay`, `/eco`, …)
- Vault v1 and VaultUnlocked v2 providers
- PlaceholderAPI expansion (non-blocking snapshots in lazy mode)
- `OpenEcoApi` for addon integrations

For architecture and component details, see [Development](/docs/development).
