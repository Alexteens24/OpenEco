# Addon API

This document is for plugin developers integrating with OpenEco directly. Server owners can ignore it unless another plugin needs the OpenEco service.

## Scope

OpenEco exposes a plugin-native API for same-server integrations.

**Good for:** account lookups, balance reads/writes, transfers, history, leaderboard, currency metadata.

**Not for:** cross-server sync, async-safe thread wrapping, or distributed ledger behavior.

Methods without a `currencyId` parameter use the default currency compatibility layer. Currency-aware overloads target the named currency directly.

## Maven dependency

Published on [JitPack](https://jitpack.io/#Alexteens24/OpenEco).

Gradle (`build.gradle.kts`):

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    compileOnly("com.github.Alexteens24:OpenEco:v1.8.0")
}
```

Use a release tag or commit hash for snapshots. Paper API remains a separate `compileOnly` dependency.

## Getting the service

Add OpenEco as a dependency in `plugin.yml`:

```yaml
depend: [OpenEco]
```

For a Paper plugin using `paper-plugin.yml`:

```yaml
dependencies:
  server:
    OpenEco:
      load: AFTER
      required: true
```

Resolve through Bukkit:

```java
RegisteredServiceProvider<OpenEcoApi> registration = Bukkit.getServicesManager()
        .getRegistration(OpenEcoApi.class);
if (registration == null) {
    throw new IllegalStateException("OpenEco API is not available");
}

OpenEcoApi api = registration.getProvider();
```

Resolve during plugin startup and fail fast if missing.

## Threading

In lazy storage mode, cold account JDBC loads happen on the caller thread before OpenEco hops to the server/global dispatch thread to take account locks and fire Bukkit events:

- **Sync callers** (Paper main thread / Folia owning region thread): safe for warm accounts, though cold lazy reads will wait on JDBC.
- **Async callers**: safe to call from your own executor to keep cold lazy JDBC loads off latency-sensitive server threads; pre/post Bukkit events still run on the server dispatch thread.

## Result model

OpenEco uses result objects for normal business-rule failures (insufficient funds, account not found, balance limit, cooldown, cancelled events).

`OpenEcoApiException` reports storage-backed API failures such as cold account, leaderboard, or history reads.

## Accounts

| Method | Result |
|---|---|
| `hasAccount(UUID)` | `boolean` |
| `getAccount(UUID)` | `Optional<AccountSnapshot>` |
| `findByName(String)` | `Optional<AccountSnapshot>` |
| `createAccount(UUID, String)` | `AccountOperationResult` |
| `ensureAccount(UUID, String)` | `AccountOperationResult` |
| `renameAccount(UUID, String)` | `AccountOperationResult` |
| `deleteAccount(UUID)` | `AccountOperationResult` |
| `freezeAccount(UUID)` | `boolean` (returns `true` if existed and frozen) |
| `unfreezeAccount(UUID)` | `boolean` (returns `true` if existed and unfrozen) |
| `isFrozen(UUID)` | `boolean` |

`ensureAccount` creates if missing, returns `UNCHANGED` if the name matches, or attempts rename if different.

`AccountSnapshot` fields: `id`, `lastKnownName`, `balance`, `createdAt`, `updatedAt`, `frozen`.

## Balances

| Method | Result |
|---|---|
| `getBalance(UUID)` / `getBalance(UUID, currencyId)` | `BigDecimal` |
| `has(UUID, amount)` / `has(UUID, currencyId, amount)` | `boolean` |
| `canDeposit(UUID, amount)` / `canDeposit(UUID, currencyId, amount)` | `BalanceCheckResult` |
| `canWithdraw(UUID, amount)` / `canWithdraw(UUID, currencyId, amount)` | `BalanceCheckResult` |
| `deposit(UUID, amount)` / `deposit(UUID, currencyId, amount)` / `deposit(UUID, currencyId, amount, source)` | `BalanceChangeResult` |
| `withdraw(UUID, amount)` / `withdraw(UUID, currencyId, amount)` | `BalanceChangeResult` |
| `setBalance(UUID, amount)` / `setBalance(UUID, currencyId, amount)` | `BalanceChangeResult` |
| `reset(UUID)` / `reset(UUID, currencyId)` | `BalanceChangeResult` |
| `convertCurrency(UUID, fromCurrencyId, toCurrencyId, debited, credited)` | `ExchangeResult` |
| `isPersistableAmount(BigDecimal)` | `boolean` |

`getBalance` returns `0` when the account does not exist. `CANCELLED` means another plugin cancelled the Bukkit event. `convertCurrency` applies both legs atomically inside a single account lock and returns `ExchangeResult`.

The tagged `deposit` overload trims `source` and treats blank tags as absent. A tag longer than 64 characters after trimming raises `IllegalArgumentException` before the balance or history changes.

## Transfers

| Method | Result | Purpose |
|---|---|---|
| `canTransfer(fromId, toId, amount)` / `canTransfer(fromId, toId, currencyId, amount)` | `TransferCheckResult` | Balance-level checks only (no cooldown/tax) |
| `previewTransfer(fromId, toId, amount)` / `previewTransfer(fromId, toId, currencyId, amount)` | `TransferPreviewResult` | Full preflight including cooldown, tax, minimum |
| `transfer(fromId, toId, amount)` / `transfer(fromId, toId, currencyId, amount)` | `TransferResult` | Full transfer path with events |

`TransferResult` fields: `status`, `sent`, `received`, `tax`, `cooldownRemainingMs`.

## History

| Method | Result |
|---|---|
| `getHistory(UUID, page, pageSize)` / `getHistory(UUID, currencyId, page, pageSize)` | `HistoryPage` |
| `getHistory(UUID, page, pageSize, filter)` / `getHistory(UUID, currencyId, page, pageSize, filter)` | `HistoryPage` |
| `logCustomTransaction(UUID, amount, kind)` / `logCustomTransaction(UUID, currencyId, amount, kind)` | `void` |
| `logCustomTransaction(UUID, amount, kind, metadata)` / `logCustomTransaction(UUID, currencyId, amount, kind, metadata)` | `void` |

`HistoryFilter` supports `kind`, `fromMs`, `toMs`, `currencyId`. Use `logCustomTransaction` to record history without changing balance.

## Leaderboard

| Method | Result |
|---|---|
| `getTopAccounts(limit)` / `getTopAccounts(limit, currencyId)` | `List<AccountSnapshot>` |
| `getTopAccounts(page, pageSize)` / `getTopAccounts(page, pageSize, currencyId)` | `LeaderboardPage` |
| `getRankOf(UUID)` / `getRankOf(UUID, currencyId)` | `int` (1-based, `-1` if not found) |
| `getUUIDNameMap()` | `Map<UUID, String>` |

## Currency and formatting

| Method | Result |
|---|---|
| `getRules()` | `EconomyRulesSnapshot` |
| `getCurrencyInfo()` / `getCurrencyInfo(String)` | `CurrencyInfo` |
| `getCurrencies()` | `List<CurrencyInfo>` |
| `hasCurrency(String)` | `boolean` |
| `format(BigDecimal)` / `format(BigDecimal, String)` | `String` |

`EconomyRulesSnapshot.balTopRefreshIntervalMs()` exposes the background leaderboard refresh interval. The legacy `balTopCacheTtlMs()` accessor remains available for binary compatibility.

## Bukkit events

Pre-mutation (cancellable): `AccountRenameEvent`, `AccountDeleteEvent`, `BalanceChangeEvent`, `PayEvent`.

Post-success: `AccountCreateEvent`, `AccountRenamedEvent`, `AccountDeletedEvent`, `BalanceChangedEvent`, `PayCompletedEvent`.

## Practical example

```java
public final class ShopBridge extends JavaPlugin {

    private OpenEcoApi api;

    @Override
    public void onEnable() {
        RegisteredServiceProvider<OpenEcoApi> registration = getServer()
                .getServicesManager()
                .getRegistration(OpenEcoApi.class);
        if (registration == null) {
            throw new IllegalStateException("OpenEco API is not available");
        }
        api = registration.getProvider();
    }

    public boolean charge(Player player, UUID bankId, BigDecimal price) {
        TransferPreviewResult preview = api.previewTransfer(
                player.getUniqueId(), bankId, price);
        if (!preview.isAllowed()) {
            return false;
        }

        TransferResult result = api.transfer(player.getUniqueId(), bankId, price);
        return result.isSuccess();
    }
}
```

For full method signatures, result status enums, and validation rules, see the `api` module source and Javadoc in the repository.


## OpenEco 1.9 addon APIs

- `getBalances` returns a snapshot by currency for an existing account. `getCommandInfo` returns the namespaced label of an enabled core command.
- `getPaymentRules` reports effective settings for one currency. `isPayBlocked` reports whether an account rejects incoming payments. `getPayCooldownRemaining` measures milliseconds on the current backend.
- `previewPayment` accepts a player name and a command amount with numeric suffixes. Its result does not consume confirmation or account for listeners that cancel payment.
- `getHistoryAllCurrencies` supports time and transaction type filters across all currencies. Use the existing history overload for one currency.
- `adjustBalance` attaches `TransactionMetadata` to the balance mutation. Use the named overload when a command targets a player by name.
- `TreasuryFallbackEvent` reports a successful payment whose treasury tax was burned. `auditCurrencyIds` summarizes persisted data and never changes a currency ID.

Run cold data reads off the tick thread. Send player replies through the entity scheduler and use Paper's lifecycle event for addon command registration. [Paper scheduling](https://docs.papermc.io/paper/dev/folia-support/#schedulers) · [Paper command registration](https://docs.papermc.io/paper/dev/command-api/basics/registration/)
