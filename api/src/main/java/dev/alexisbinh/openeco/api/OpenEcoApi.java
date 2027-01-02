/*
 * Copyright 2026 alexisbinh
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.alexisbinh.openeco.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Synchronous OpenEco integration API.
 *
 * <p>When the server enables lazy account caching, an operation that references a cold
 * account may wait for JDBC I/O. Integrations should avoid cold calls from latency-sensitive
 * server threads; callers that need non-blocking behavior should schedule those calls on
 * their own executor.</p>
 */
public interface OpenEcoApi {

    /** Empty when the account is missing. Keys are canonical configured currency ids. */
    default Optional<Map<String, BigDecimal>> getBalances(UUID accountId) {
        throw new UnsupportedOperationException("Balance snapshots are unavailable");
    }

    /** The active namespaced label, without a leading slash, if the core command is enabled. */
    default Optional<String> getCommandInfo(String commandId) {
        throw new UnsupportedOperationException("Command information is unavailable");
    }

    default PaymentRulesSnapshot getPaymentRules(String currencyId) {
        throw new UnsupportedOperationException("Per-currency payment rules are unavailable");
    }

    default Optional<Boolean> isPayBlocked(UUID accountId) {
        throw new UnsupportedOperationException("Payment preference is unavailable");
    }

    /** Remaining milliseconds on this backend. */
    default long getPayCooldownRemaining(UUID accountId, String currencyId) {
        throw new UnsupportedOperationException("Payment cooldown is unavailable");
    }

    /** Preview the command input without creating a pending confirmation. */
    default PaymentPreviewSnapshot previewPayment(UUID fromId, String recipient, String rawAmount,
                                                   String currencyId, boolean bypassPayToggle) {
        throw new UnsupportedOperationException("Named payment preview is unavailable");
    }

    default HistoryPage getHistoryAllCurrencies(UUID accountId, int page, int pageSize, HistoryFilter filter) {
        throw new UnsupportedOperationException("Multi-currency history is unavailable");
    }

    default BalanceChangeResult adjustBalance(BalanceAdjustment adjustment) {
        throw new UnsupportedOperationException("Balance adjustment metadata is unavailable");
    }

    default BalanceChangeResult adjustBalance(BalanceAdjustment adjustment, String expectedName) {
        throw new UnsupportedOperationException("Named balance adjustment is unavailable");
    }

    /** Parse currency command input with the active numeric suffixes. */
    default BigDecimal parseAmount(String input, boolean allowZero) {
        throw new UnsupportedOperationException("Amount parsing is unavailable");
    }

    default CurrencyAuditReport auditCurrencyIds(String oldId, String newId) {
        throw new UnsupportedOperationException("Currency audit is unavailable");
    }

    /** Resolve a bounded set of account ids without scanning the account registry. */
    default Map<UUID, String> getAccountNames(java.util.Collection<UUID> accountIds) {
        var names = new java.util.HashMap<UUID, String>();
        for (UUID id : accountIds) getAccount(id).ifPresent(account -> names.put(id, account.lastKnownName()));
        return Map.copyOf(names);
    }

    boolean hasAccount(UUID accountId);

    Optional<AccountSnapshot> getAccount(UUID accountId);

    Optional<AccountSnapshot> findByName(String name);

    AccountOperationResult createAccount(UUID accountId, String name);

    /**
     * Ensures the account exists with the supplied name.
     *
     * <p>If the account does not exist yet, it is created. If it already exists
     * with a different name, a rename is attempted. If it already exists with the
     * same name, the result is {@link AccountOperationResult.Status#UNCHANGED}.</p>
     */
    AccountOperationResult ensureAccount(UUID accountId, String name);

    AccountOperationResult renameAccount(UUID accountId, String newName);

    AccountOperationResult deleteAccount(UUID accountId);

    BigDecimal getBalance(UUID accountId);

    BigDecimal getBalance(UUID accountId, String currencyId);

    /**
     * Returns whether the account has at least {@code amount} available.
     *
     * @param amount must be >= 0
     */
    boolean has(UUID accountId, BigDecimal amount);

    boolean has(UUID accountId, String currencyId, BigDecimal amount);

    BalanceCheckResult canDeposit(UUID accountId, BigDecimal amount);

    BalanceCheckResult canDeposit(UUID accountId, String currencyId, BigDecimal amount);

    BalanceCheckResult canWithdraw(UUID accountId, BigDecimal amount);

    BalanceCheckResult canWithdraw(UUID accountId, String currencyId, BigDecimal amount);

    BalanceChangeResult deposit(UUID accountId, BigDecimal amount);

    BalanceChangeResult deposit(UUID accountId, String currencyId, BigDecimal amount);

    /**
     * Deposits {@code amount} and records {@code source} on the resulting transaction entry,
     * so integrations such as interest can be recognised in player history.
     *
     * Blank tags are treated as absent. The trimmed tag must fit
     * {@link TransactionMetadata#SOURCE_MAX_LENGTH} characters.
     *
     * <p>The default ignores the tag for implementations that predate it.
     */
    default BalanceChangeResult deposit(UUID accountId, String currencyId, BigDecimal amount, String source) {
        return deposit(accountId, currencyId, amount);
    }

    BalanceChangeResult withdraw(UUID accountId, BigDecimal amount);

    BalanceChangeResult withdraw(UUID accountId, String currencyId, BigDecimal amount);

    BalanceChangeResult setBalance(UUID accountId, BigDecimal amount);

    BalanceChangeResult setBalance(UUID accountId, String currencyId, BigDecimal amount);

    BalanceChangeResult reset(UUID accountId);

    BalanceChangeResult reset(UUID accountId, String currencyId);

    TransferResult transfer(UUID fromId, UUID toId, BigDecimal amount);

    TransferResult transfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount);

    /**
     * Returns a preview of what a transfer would do without mutating any state.
     *
     * <p>Unlike {@link #canTransfer(UUID, UUID, BigDecimal)}, this preview also
     * evaluates pay cooldown and minimum pay amount and includes tax and received
     * amount calculations. It does not account for cancellable plugin events.</p>
     */
    TransferPreviewResult previewTransfer(UUID fromId, UUID toId, BigDecimal amount);

    TransferPreviewResult previewTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount);

    HistoryPage getHistory(UUID accountId, int page, int pageSize);

    HistoryPage getHistory(UUID accountId, String currencyId, int page, int pageSize);

    HistoryPage getHistory(UUID accountId, int page, int pageSize, HistoryFilter filter);

    HistoryPage getHistory(UUID accountId, String currencyId, int page, int pageSize, HistoryFilter filter);

    /**
     * Returns the 1-based leaderboard rank of the given account, or -1 if the
     * account does not exist.
     */
    int getRankOf(UUID accountId);

    int getRankOf(UUID accountId, String currencyId);

    /**
     * Returns an unmodifiable snapshot of all known account UUIDs mapped to their
     * last-known display names.
     */
    Map<UUID, String> getUUIDNameMap();

    /**
     * Checks whether a transfer from {@code fromId} to {@code toId} of {@code amount}
     * would succeed without actually executing it.
     *
     * <p>Only balance-level constraints are checked (account existence, sufficient
     * funds, balance cap, self-transfer). Cooldown and tax are not evaluated.</p>
     */
    TransferCheckResult canTransfer(UUID fromId, UUID toId, BigDecimal amount);

    TransferCheckResult canTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount);

    /**
     * Writes a custom transaction entry to the history log without modifying any
     * balance. Useful for addon-initiated operations that should appear in a
     * player's transaction history.
     *
     * @param accountId the account whose history will receive the entry
     * @param amount    the amount to record (must be positive)
     * @param kind      the kind to record; must not be {@code null}
     */
    void logCustomTransaction(UUID accountId, BigDecimal amount, TransactionKind kind);

    void logCustomTransaction(UUID accountId, String currencyId, BigDecimal amount, TransactionKind kind);

    /**
     * Writes a custom history entry with addon-supplied metadata.
     *
     * <p>{@code metadata.source()} should usually identify the addon or feature
     * that emitted the entry. {@code metadata.note()} can carry a short human-readable
     * explanation such as a quest name or payout reason.</p>
     */
    void logCustomTransaction(UUID accountId, BigDecimal amount, TransactionKind kind, TransactionMetadata metadata);

    void logCustomTransaction(UUID accountId, String currencyId, BigDecimal amount, TransactionKind kind, TransactionMetadata metadata);

    List<AccountSnapshot> getTopAccounts(int limit);

    List<AccountSnapshot> getTopAccounts(int limit, String currencyId);

    /**
     * Returns a page from the leaderboard, ordered by balance descending.
     *
     * @param page     1-based page number
     * @param pageSize number of entries per page
     */
    LeaderboardPage getTopAccounts(int page, int pageSize);

    LeaderboardPage getTopAccounts(int page, int pageSize, String currencyId);

    /** Returns the current configured operational rules exposed by the plugin. */
    EconomyRulesSnapshot getRules();

    /**
     * Freezes the account. A frozen account cannot deposit, withdraw, or pay.
     *
     * @return {@code true} if the account existed and was frozen; {@code false} if not found
     */
    boolean freezeAccount(UUID accountId);

    /**
     * Unfreezes the account, restoring normal operation.
     *
     * @return {@code true} if the account existed and was unfrozen; {@code false} if not found
     */
    boolean unfreezeAccount(UUID accountId);

    /** Returns {@code true} if the account exists and is currently frozen. */
    boolean isFrozen(UUID accountId);

    CurrencyInfo getCurrencyInfo();

    /**
     * Returns the currency with the given id, or {@code null} when no such currency exists.
     */
    CurrencyInfo getCurrencyInfo(String currencyId);

    List<CurrencyInfo> getCurrencies();

    boolean hasCurrency(String currencyId);

    String format(BigDecimal amount);

    String format(BigDecimal amount, String currencyId);

    /**
     * Returns whether {@code amount} fits in OpenEco's persistent {@code DECIMAL(30,8)} balance column.
     */
    default boolean isPersistableAmount(BigDecimal amount) {
        if (amount == null) {
            return false;
        }
        if (amount.signum() == 0) {
            return true;
        }
        long intDigitsUpper = (long) amount.precision() - (long) amount.scale();
        if (intDigitsUpper > 23L) {
            return false;
        }
        if (intDigitsUpper < -8L) {
            return true;
        }
        if (amount.scale() <= 8) {
            return intDigitsUpper <= 22L;
        }
        BigDecimal stored = amount.setScale(8, RoundingMode.HALF_UP);
        return Math.max(0, stored.precision() - 8) <= 22;
    }

    /**
     * Converts an amount of one currency into another on a single account.
     *
     * <p>Both legs are applied together or not at all. Composing {@link #withdraw} and
     * {@link #deposit} is <em>not</em> equivalent: a plugin can veto the deposit in between, and
     * compensating with a second deposit is itself a deposit that the same listener may reject,
     * at which point the withdrawn amount is lost. This call has no such intermediate state.
     *
     * <p>The caller owns the rate and any fee: this method only applies the two amounts it is
     * given, atomically. A conversion that would break the target currency's configured maximum
     * balance is rejected outright.
     *
     * @param debited amount to remove from {@code fromCurrencyId}; must be positive
     * @param credited amount to add to {@code toCurrencyId}; must be positive
     * @return the outcome; inspect {@link ExchangeResult#status()} before using the balances
     * @throws OpenEcoApiException if the account does not exist
     */
    ExchangeResult convertCurrency(UUID accountId, String fromCurrencyId, String toCurrencyId,
                                   BigDecimal debited, BigDecimal credited);

    /**
     * Returns the total circulating balance held by non-system player accounts for
     * {@code currencyId}. System accounts (such as the tax treasury) are excluded.
     *
     * @throws IllegalArgumentException if {@code currencyId} is unknown
     */
    default BigDecimal getTotalSupply(String currencyId) {
        throw new UnsupportedOperationException("getTotalSupply is not implemented by this provider");
    }

    /**
     * Returns the balance held by the server-owned treasury account for {@code currencyId},
     * or {@link BigDecimal#ZERO} if no treasury account exists.
     *
     * @throws IllegalArgumentException if {@code currencyId} is unknown
     */
    default BigDecimal getTreasuryBalance(String currencyId) {
        throw new UnsupportedOperationException("getTreasuryBalance is not implemented by this provider");
    }
}
