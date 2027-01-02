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

package dev.alexisbinh.openeco.service;

import dev.alexisbinh.openeco.api.BalanceCheckResult;
import dev.alexisbinh.openeco.api.ExchangeResult;
import dev.alexisbinh.openeco.api.OpenEcoApiException;
import dev.alexisbinh.openeco.api.TransactionMetadata;
import dev.alexisbinh.openeco.api.TransferPreviewResult;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.DirectTransferResult;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.api.TransferCheckResult;
import dev.alexisbinh.openeco.storage.AccountRepository;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Logger;

public class AccountService {

    private static final int ACCOUNT_LOAD_BATCH_SIZE = 500;

    /** Deterministic id of the server-owned account that collects pay tax. */
    public static final UUID TREASURY_ACCOUNT_ID =
            UUID.nameUUIDFromBytes("openeco:treasury".getBytes(StandardCharsets.UTF_8));

    public enum CreateAccountStatus {
        CREATED,
        ALREADY_EXISTS,
        NAME_IN_USE,
        INVALID_NAME
    }

    public enum RenameAccountStatus {
        RENAMED,
        NOT_FOUND,
        UNCHANGED,
        NAME_IN_USE,
        INVALID_NAME,
        CANCELLED,
        PROTECTED
    }

    public enum DeleteAccountStatus {
        DELETED,
        NOT_FOUND,
        FAILED,
        PROTECTED,
        CHANGED
    }

    public enum LoginAccountStatus {
        READY,
        READY_WITH_STALE_NAME
    }

    public enum LoginFailureReason {
        DEFERRED_IN_USE,
        DEFERRED_DIRTY,
        NAME_CONFLICT,
        STORAGE_ERROR
    }

    public static final class LoginPreparationException extends OpenEcoApiException {
        private final LoginFailureReason reason;

        public LoginPreparationException(LoginFailureReason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public LoginFailureReason reason() {
            return reason;
        }
    }

    public enum RefreshStatus {
        REFRESHED,
        REMOTE_MISSING,
        DEFERRED_DIRTY,
        DEFERRED_IN_USE,
        NAME_CONFLICT,
        FAILED
    }

    private final AccountRepository repository;
    private final Logger log;
    /**
     * Guards snapshot collection. Never hold this across JDBC I/O - that stalls every
     * caller that needs {@link #persistenceLock} (login, account creation, admin commands).
     */
    private final Object persistenceLock = new Object();

    /**
     * Serialises flushes. A flush clears the dirty flag before writing, so without this a
     * concurrent flush sees the record as clean and reports success while the first write is
     * still in flight (or about to fail). Lock order: flushLock, then persistenceLock.
     */
    private final Object flushLock = new Object();

    private final Object accountIdentityLock = new Object();
    private final AccountRegistry accountRegistry = new AccountRegistry(this::refreshAfterVersionGap);
    private final LeaderboardCache leaderboardCache = new LeaderboardCache();
    private record CachedSupply(BigDecimal value, long loadedAtNanos) {}
    private final java.util.concurrent.ConcurrentHashMap<String, CachedSupply> totalSupplyCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final TransactionHistoryService transactionHistoryService;
    private final EventDispatcher eventDispatcher;
    private final EconomyOperations economyOperations;
    private final AccountPersistenceManager persistenceManager;
    private final LazyAccountLoader lazyAccountLoader;
    private final AccountLifecycleManager lifecycleManager;
    private final CrossServerSyncCoordinator syncCoordinator;
    private volatile EconomyConfigSnapshot config;
    private volatile boolean crossServerEnabled;
    private volatile CrossServerWriteMode crossServerWriteMode = CrossServerWriteMode.HANDOFF;
    private volatile int crossServerRefreshIntervalSeconds = 2;
    private boolean crossServerModeInitialized;
    private final AtomicBoolean leaderboardRefreshRunning = new AtomicBoolean();
    private final AtomicBoolean onlineAccountRefreshRunning = new AtomicBoolean();
    private final ReceivedPaymentTracker receivedPaymentTracker;
    private volatile @Nullable ReceivedPaymentSink receivedPaymentSink;
    private final AtomicBoolean lazyLeaderboardDirty = new AtomicBoolean();
    private final AtomicLong accountIdentityVersion = new AtomicLong();
    private volatile boolean lazyAccountMode;
    private volatile boolean lazyCacheEnabled;
    private volatile int lazyCacheMaximumSize;
    private volatile long lazyCacheExpireNanos;
    private volatile LeaderboardExclusions leaderboardExclusions = LeaderboardExclusions.EMPTY;
    private boolean accountLoadingModeInitialized;

    // Pay cooldown tracker
    private final PaymentCooldowns cooldowns = new PaymentCooldowns(System::currentTimeMillis);

    public AccountService(AccountRepository repository, JavaPlugin plugin, FileConfiguration config) {
        this(repository, plugin.getLogger(), plugin.getName(), config, new BukkitEventDispatcher(plugin));
    }

    AccountService(AccountRepository repository, Logger log, String threadNamePrefix,
                   FileConfiguration config, EventDispatcher eventDispatcher) {
        this.repository = repository;
        this.log = log;
        this.receivedPaymentTracker = new ReceivedPaymentTracker(repository, log);
        this.eventDispatcher = eventDispatcher;
        this.transactionHistoryService = new TransactionHistoryService(repository, threadNamePrefix, this.log);
        this.persistenceManager = new AccountPersistenceManager(
                repository,
                accountRegistry,
                transactionHistoryService,
                this.log,
                flushLock,
                persistenceLock,
                this::isDbAuthoritativeCrossServerEnabled);
        this.lazyAccountLoader = new LazyAccountLoader(
                repository,
                accountRegistry,
                this.log,
                threadNamePrefix,
                flushLock,
                persistenceLock,
                accountIdentityLock,
                accountIdentityVersion,
                () -> this.lazyAccountMode,
                () -> this.lazyCacheEnabled,
                () -> this.lazyCacheMaximumSize,
                () -> this.lazyCacheExpireNanos,
                this::prepareLoadedRecord);
        this.economyOperations = new EconomyOperations(
                accountRegistry,
                () -> this.config,
                cooldowns,
                this::logTransaction,
                eventDispatcher,
                this::markLeaderboardDirty,
                lazyAccountLoader::acquireAccountLease,
                repository,
                this::isDbAuthoritativeCrossServerEnabled,
                this::applyFreshRecordOrKeepCurrent);
        this.lifecycleManager = new AccountLifecycleManager(
                repository,
                accountRegistry,
                transactionHistoryService,
                eventDispatcher,
                this.log,
                flushLock,
                persistenceLock,
                accountIdentityLock,
                accountIdentityVersion,
                lazyAccountLoader,
                cooldowns,
                () -> this.config,
                () -> this.lazyAccountMode,
                this::isDbAuthoritativeCrossServerEnabled,
                this::markAllLeaderboardsDirty,
                this::getAccount,
                this::flushAccount);
        this.syncCoordinator = new CrossServerSyncCoordinator(
                repository,
                accountRegistry,
                this.log,
                flushLock,
                persistenceLock,
                accountIdentityLock,
                accountIdentityVersion,
                lazyAccountLoader,
                persistenceManager,
                () -> this.crossServerEnabled,
                () -> this.lazyAccountMode,
                record -> alignLoadedRecordCurrencies(record, this.config),
                this::markAllLeaderboardsDirty,
                this::getAccount,
                this::createAccountDetailed,
                this::renameAccountDetailed,
                this::pinAccount);
        readConfig(config);
    }

    // ── Config ──────────────────────────────────────────────────────────────

    public void reloadConfig(FileConfiguration config) {
        readConfig(config);
    }

    private void readConfig(FileConfiguration config) {
        parseSettings(config, log, this);
    }

    public static void validateSettings(FileConfiguration config, Logger log) {
        parseSettings(config, log, null);
    }

    private static void parseSettings(FileConfiguration config, Logger log, AccountService target) {
        EconomyConfigSnapshot updated = EconomyConfigSnapshot.from(config);
        String loadingMode = config.getString("account-loading.mode", "lazy");
        if (loadingMode == null || (!loadingMode.equalsIgnoreCase("eager") && !loadingMode.equalsIgnoreCase("lazy"))) {
            throw new IllegalArgumentException("account-loading.mode must be eager or lazy");
        }
        boolean requestedLazyMode = loadingMode.equalsIgnoreCase("lazy");
        boolean requestedCacheEnabled = config.getBoolean("account-loading.lazy.cache.enabled", true);
        int maximumSize = config.getInt("account-loading.lazy.cache.maximum-size", 50_000);
        long expireMinutes = config.getLong("account-loading.lazy.cache.expire-after-access-minutes", 30L);
        if (requestedLazyMode && requestedCacheEnabled && maximumSize <= 0) throw new IllegalArgumentException(
                "account-loading.lazy.cache.maximum-size must be greater than 0");
        if (requestedLazyMode && requestedCacheEnabled && expireMinutes <= 0) throw new IllegalArgumentException(
                "account-loading.lazy.cache.expire-after-access-minutes must be greater than 0");
        boolean requestedCrossServerEnabled = config.getBoolean("cross-server.enabled", false);
        CrossServerWriteMode requestedWriteMode = CrossServerWriteMode.parse(
                config.getString("cross-server.write-mode", "handoff"));
        int requestedRefreshIntervalSeconds = config.getInt("cross-server.refresh-interval-seconds", 2);
        if (requestedRefreshIntervalSeconds < 0) {
            throw new IllegalArgumentException("cross-server.refresh-interval-seconds must be 0 or greater");
        }
        if (requestedWriteMode == CrossServerWriteMode.DB_AUTHORITATIVE && !requestedCrossServerEnabled) {
            throw new IllegalArgumentException(
                    "cross-server.write-mode=db-authoritative requires cross-server.enabled=true");
        }
        if (updated.crossServerPayReceivedNotifications()
                && !(requestedCrossServerEnabled && requestedWriteMode == CrossServerWriteMode.DB_AUTHORITATIVE)) {
            throw new IllegalArgumentException("notifications.pay-received.cross-server requires "
                    + "cross-server.enabled=true and cross-server.write-mode=db-authoritative");
        }
        if (updated.crossServerPayReceivedNotifications() && requestedRefreshIntervalSeconds == 0) {
            log.warning("notifications.pay-received.cross-server has no effect while "
                    + "cross-server.refresh-interval-seconds is 0");
        }
        if (target != null) target.applySettings(updated, config, requestedLazyMode, requestedCacheEnabled,
                maximumSize, expireMinutes, requestedCrossServerEnabled, requestedWriteMode, requestedRefreshIntervalSeconds);
    }

    private void applySettings(EconomyConfigSnapshot updated, FileConfiguration config,
                               boolean requestedLazyMode, boolean requestedCacheEnabled, int maximumSize,
                               long expireMinutes, boolean requestedCrossServerEnabled,
                               CrossServerWriteMode requestedWriteMode, int requestedRefreshIntervalSeconds) {
        if (crossServerModeInitialized && requestedCrossServerEnabled != crossServerEnabled) {
            throw new IllegalArgumentException("cross-server.enabled requires a server restart");
        }
        if (crossServerModeInitialized && requestedWriteMode != crossServerWriteMode) {
            throw new IllegalArgumentException("cross-server.write-mode requires a server restart");
        }
        if (accountLoadingModeInitialized && requestedLazyMode != lazyAccountMode) {
            throw new IllegalArgumentException("account-loading.mode requires a server restart");
        }
        if (accountLoadingModeInitialized && lazyAccountMode && requestedCacheEnabled != lazyCacheEnabled) {
            throw new IllegalArgumentException("account-loading.lazy.cache.enabled requires a server restart");
        }
        this.crossServerEnabled = requestedCrossServerEnabled;
        this.crossServerWriteMode = requestedWriteMode;
        this.crossServerRefreshIntervalSeconds = requestedRefreshIntervalSeconds;
        this.crossServerModeInitialized = true;
        this.lazyAccountMode = requestedLazyMode;
        this.lazyCacheEnabled = requestedCacheEnabled;
        this.accountLoadingModeInitialized = true;
        this.lazyCacheMaximumSize = maximumSize;
        this.lazyCacheExpireNanos = TimeUnit.MINUTES.toNanos(expireMinutes);
        this.config = updated;
        this.leaderboardExclusions = LeaderboardExclusions.of(config.getStringList("baltop.excluded-accounts"));
        syncConfiguredCurrencies(updated);
        leaderboardCache.configureCurrencies(updated.currencies().all().stream().map(CurrencyDefinition::id).toList());
        leaderboardCache.markAllDirty();
        totalSupplyCache.clear();
        syncReceivedPaymentTracking();
    }

    public boolean isCrossServerEnabled() {
        return crossServerEnabled;
    }

    public CrossServerWriteMode getCrossServerWriteMode() {
        return crossServerWriteMode;
    }

    public boolean isDbAuthoritativeCrossServerEnabled() {
        return crossServerEnabled && crossServerWriteMode == CrossServerWriteMode.DB_AUTHORITATIVE;
    }

    public int getCrossServerRefreshIntervalSeconds() {
        return crossServerRefreshIntervalSeconds;
    }

    public boolean isLazyAccountModeEnabled() {
        return lazyAccountMode;
    }

    public boolean isLazyAccountRetentionEnabled() {
        return lazyAccountMode && lazyCacheEnabled;
    }

    public long getAccountCacheMaintenanceIntervalSeconds() {
        return isLazyAccountRetentionEnabled() ? 60L : 1L;
    }

    public long getLeaderboardRefreshIntervalMillis() {
        return config.balTopCacheTtlMs();
    }

    // ── Startup ─────────────────────────────────────────────────────────────

    public void loadAll() throws SQLException {
        clearStartupState();
        if (lazyAccountMode) {
            log.info("Lazy account loading enabled; " + repository.countAccounts()
                    + " stored accounts will be loaded on demand"
                    + (lazyCacheEnabled ? " and retained in the working-set cache." : " without clean-record retention."));
            return;
        }
        try {
            int[] loaded = {0};
            repository.loadBatches(ACCOUNT_LOAD_BATCH_SIZE, records -> {
                for (AccountRecord record : records) {
                    validateLoadedName(record);
                    if (alignLoadedRecordCurrencies(record, config)) {
                        record.markDirty();
                    }
                    if (!accountRegistry.addLoaded(record)) {
                        throw new SQLException("Duplicate stored account id or name for " + record.getId()
                                + " ('" + record.getLastKnownName()
                                + "'). Resolve duplicates before starting openeco.");
                    }
                    loaded[0]++;
                }
            });
            leaderboardCache.rebuildAll(leaderboardRecords());
            log.info("Loaded " + loaded[0] + " economy accounts.");
        } catch (SQLException | RuntimeException e) {
            clearStartupState();
            throw e;
        }
    }

    private void clearStartupState() {
        accountRegistry.clear();
        leaderboardCache.clearSnapshots();
    }

    // ── Account management ───────────────────────────────────────────────────

    public boolean hasAccount(UUID id) {
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            return lease != null;
        }
    }

    public Optional<AccountRecord> getAccount(UUID id) {
        Optional<AccountRecord> snapshot = accountRegistry.getSnapshot(id);
        if (snapshot.isPresent()) {
            return snapshot;
        }

        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            if (lease == null) return Optional.empty();
            synchronized (lease.record()) {
                return Optional.of(lease.record().snapshot());
            }
        }
    }

    public Optional<AccountRecord> findByName(String name) {
        return lazyAccountLoader.findByName(name);
    }

    /** Resolve /pay against current ownership, including offline names absent from the version poll. */
    public Optional<AccountRecord> findPaymentRecipient(String name) {
        if (!isDbAuthoritativeCrossServerEnabled()) return findByName(name);
        String normalized = AccountRegistry.normalizeName(name);
        try {
            return repository.loadAccountByName(normalized)
                    .filter(record -> AccountRegistry.normalizeName(record.getLastKnownName()).equals(normalized));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to resolve payment recipient", e);
        }
    }

    public CompletableFuture<Optional<AccountRecord>> findByNameAsync(String name) {
        return lazyAccountLoader.findByNameAsync(name);
    }

    public Map<UUID, String> loadAccountNames(java.util.Collection<UUID> accountIds) throws SQLException {
        return repository.loadNames(accountIds);
    }

    public <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier) {
        return lazyAccountLoader.supplyAsync(supplier);
    }

    public boolean isAccountNameCached(String name) {
        return accountRegistry.findSnapshotByName(name).isPresent();
    }

    public boolean isAccountNameKnownMissing(String name) {
        return lazyAccountLoader.isAccountNameKnownMissing(name);
    }

    public CompletableFuture<Optional<AccountRecord>> preloadAccount(UUID id) {
        return lazyAccountLoader.preloadAccount(id);
    }

    public interface AccountPin extends AutoCloseable {
        @Override
        void close();
    }

    public Optional<AccountPin> pinAccount(UUID id) {
        AccountLease lease = lazyAccountLoader.acquireAccountLease(id);
        return lease == null ? Optional.empty() : Optional.of(lease::close);
    }

    /** Prepares and pins the account before Bukkit admits the player to the server. */
    public PreparedLoginAccount prepareLoginAccount(UUID id, String name) {
        return syncCoordinator.prepareLoginAccount(id, name);
    }

    public record PreparedLoginAccount(LoginAccountStatus status, AccountPin pin) implements AutoCloseable {
        @Override
        public void close() {
            pin.close();
        }
    }

    /** Creates an account if it doesn't exist yet. Returns true if created. */
    public boolean createAccount(UUID id, String name) {
        return createAccountDetailed(id, name) == CreateAccountStatus.CREATED;
    }

    public CreateAccountStatus createAccountDetailed(UUID id, String name) {
        return lifecycleManager.createAccountDetailed(id, name);
    }

    /**
     * Creates the hidden treasury account and syncs its name with the config.
     *
     * @return true when tax can be routed to the treasury
     */
    public boolean ensureTreasuryAccount() {
        return lifecycleManager.ensureTreasuryAccount();
    }

    /** Updates name in memory; marks dirty so the new name is flushed to DB. */
    public boolean renameAccount(UUID id, String newName) {
        RenameAccountStatus status = renameAccountDetailed(id, newName);
        return status == RenameAccountStatus.RENAMED || status == RenameAccountStatus.UNCHANGED;
    }

    public RenameAccountStatus renameAccountDetailed(UUID id, String newName) {
        return lifecycleManager.renameAccountDetailed(id, newName);
    }

    public boolean deleteAccount(UUID id) {
        return deleteAccountDetailed(id) == DeleteAccountStatus.DELETED;
    }

    public DeleteAccountStatus deleteAccountDetailed(UUID id) {
        return lifecycleManager.deleteAccountDetailed(id);
    }

    public DeleteAccountStatus deleteAccountIfUnchanged(AccountRecord expected) {
        return lifecycleManager.deleteAccountDetailed(expected.getId(), expected);
    }

    private final java.util.concurrent.atomic.AtomicBoolean auditRunning = new java.util.concurrent.atomic.AtomicBoolean();

    public dev.alexisbinh.openeco.api.CurrencyAuditReport auditCurrencyIds(String oldId, String newId) {
        if (!auditRunning.compareAndSet(false, true)) throw new IllegalStateException("A currency audit is already running.");
        try {
            return repository.auditCurrencyIds(oldId, newId);
        } catch (SQLException error) {
            throw new OpenEcoApiException("Unable to inspect stored currency ids", error);
        } finally {
            auditRunning.set(false);
        }
    }

    public Map<UUID, String> getUUIDNameMap() {
        if (!lazyAccountMode) return accountRegistry.getUUIDNameMap();
        try {
            return repository.loadNameMap();
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to load account name map", e);
        }
    }

    public int getAccountCount() {
        if (!lazyAccountMode) {
            int count = 0;
            for (AccountRecord record : accountRegistry.liveRecords()) {
                if (!record.isSystemAccount()) count++;
            }
            return count;
        }
        try {
            return repository.countAccounts();
        } catch (SQLException e) {
            log.warning("Failed to count stored accounts: " + e.getMessage());
            return accountRegistry.size();
        }
    }

    public List<String> getAccountNames() {
        if (lazyAccountMode) return accountRegistry.getCachedAccountNames();
        return new ArrayList<>(getUUIDNameMap().values());
    }

    public List<String> getCachedAccountNames() {
        return accountRegistry.getCachedAccountNames();
    }

    // ── Balance operations ───────────────────────────────────────────────────

    /** Reads memory only. A missing account is distinct from a loaded balance of zero. */
    public @Nullable BigDecimal getCachedBalance(UUID id, @Nullable String currencyId) {
        AccountRecord record = accountRegistry.getLiveRecord(id);
        if (record == null) return null;
        return record.getBalance(currencyId == null ? config.currencyId() : resolveCurrencyIdOrFallback(currencyId));
    }

    public BigDecimal getBalance(UUID id) {
        return getBalance(id, config.currencyId());
    }

    public BigDecimal getBalance(UUID id, String currencyId) {
        String resolvedCurrencyId = resolveCurrencyIdOrFallback(currencyId);
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            return lease == null ? BigDecimal.ZERO : lease.record().getBalance(resolvedCurrencyId);
        }
    }

    public boolean has(UUID id, BigDecimal amount) {
        return has(id, config.currencyId(), amount);
    }

    public boolean has(UUID id, String currencyId, BigDecimal amount) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) < 0) {
            return false;
        }
        if (!AmountBounds.fitsIntegerBudgetQuick(amount)) {
            return false;
        }

        CurrencyDefinition currency = resolveCurrency(currencyId);
        if (currency == null) {
            return false;
        }

        BigDecimal scaled = amount.setScale(currency.fractionalDigits(), RoundingMode.HALF_UP);
        if (amount.compareTo(BigDecimal.ZERO) > 0 && scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }

        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            return lease != null && lease.record().getBalance(currency.id()).compareTo(scaled) >= 0;
        }
    }

    public BalanceCheckResult canDeposit(UUID id, BigDecimal amount) {
        return canDeposit(id, config.currencyId(), amount);
    }

    public BalanceCheckResult canDeposit(UUID id, String currencyId, BigDecimal amount) {
        return economyOperations.canDeposit(id, currencyId, amount);
    }

    public BalanceCheckResult canWithdraw(UUID id, BigDecimal amount) {
        return canWithdraw(id, config.currencyId(), amount);
    }

    public BalanceCheckResult canWithdraw(UUID id, String currencyId, BigDecimal amount) {
        return economyOperations.canWithdraw(id, currencyId, amount);
    }

    public EconomyOperationResponse adjustBalance(dev.alexisbinh.openeco.api.BalanceAdjustment request,
                                                   @Nullable String expectedName) {
        UUID id = request.accountId();
        String currency = request.currencyId();
        if (expectedName != null && findPaymentRecipient(expectedName)
                .filter(record -> record.getId().equals(id)).isEmpty()) {
            return new EconomyOperationResponse(BigDecimal.ZERO, BigDecimal.ZERO,
                    EconomyOperationResponse.ResponseType.FAILURE,
                    EconomyOperationResponse.FailureReason.ACCOUNT_NOT_FOUND, "Account name changed");
        }
        var metadata = request.metadata();
        return switch (request.operation()) {
            case GIVE -> economyOperations.deposit(id, currency, request.amount(), metadata.source(), metadata.note(), expectedName);
            case TAKE -> economyOperations.withdraw(id, currency, request.amount(), metadata.source(), metadata.note(), expectedName);
            case SET -> economyOperations.set(id, currency, request.amount(), metadata.source(), metadata.note(), expectedName);
            case RESET -> economyOperations.reset(id, currency, metadata.source(), metadata.note(), expectedName);
        };
    }

    public EconomyOperationResponse deposit(UUID id, BigDecimal amount) {
        return deposit(id, config.currencyId(), amount);
    }

    public EconomyOperationResponse deposit(UUID id, String currencyId, BigDecimal amount) {
        return deposit(id, currencyId, amount, null);
    }

    /**
     * @param source optional tag recorded on the transaction entry (for example {@code interest})
     */
    public EconomyOperationResponse deposit(UUID id, String currencyId, BigDecimal amount,
                                            @Nullable String source) {
        // EconomyOperations acquires any cold account leases via JDBC on the caller thread before
        // marshalling monitor acquisition and event dispatch onto the dispatch thread.
        return economyOperations.deposit(id, currencyId, amount, TransactionMetadata.normalizeSource(source));
    }

    /**
     * Converts {@code debited} of one currency into {@code credited} of another on one account.
     * Both legs are applied together or not at all.
     */
    public ExchangeResult convertCurrency(UUID id, String fromCurrencyId, String toCurrencyId,
                                          BigDecimal debited, BigDecimal credited) {
        return economyOperations.convertCurrency(id, fromCurrencyId, toCurrencyId, debited, credited);
    }

    public EconomyOperationResponse withdraw(UUID id, BigDecimal amount) {
        return withdraw(id, config.currencyId(), amount);
    }

    public EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount) {
        return withdraw(id, currencyId, amount, null);
    }

    public EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount,
                                             @Nullable String source) {
        return economyOperations.withdraw(id, currencyId, amount, TransactionMetadata.normalizeSource(source));
    }

    public EconomyOperationResponse set(UUID id, BigDecimal amount) {
        return set(id, config.currencyId(), amount);
    }

    public EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount) {
        return set(id, currencyId, amount, null);
    }

    public EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount,
                                        @Nullable String source) {
        return economyOperations.set(id, currencyId, amount, TransactionMetadata.normalizeSource(source));
    }

    public EconomyOperationResponse reset(UUID id) {
        return reset(id, config.currencyId());
    }

    public EconomyOperationResponse reset(UUID id, String currencyId) {
        return reset(id, currencyId, null);
    }

    public EconomyOperationResponse reset(UUID id, String currencyId, @Nullable String source) {
        return economyOperations.reset(id, currencyId, TransactionMetadata.normalizeSource(source));
    }

    /**
     * Atomically transfers money from {@code fromId} to {@code toId}, applying
     * cooldown and tax according to config. Both accounts must already exist.
     */
    public PayResult pay(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return pay(fromId, toId, config.currencyId(), rawAmount);
    }

    public PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        return economyOperations.pay(fromId, toId, currencyId, rawAmount);
    }

    public PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount, boolean bypassPayToggle) {
        return economyOperations.pay(fromId, toId, currencyId, rawAmount, bypassPayToggle);
    }

    /** Bind a command payment to the name that was resolved and confirmed by the sender. */
    public PayResult payNamedRecipient(UUID fromId, AccountRecord recipient, String currencyId,
                                       BigDecimal amount, boolean bypassPayToggle) {
        return economyOperations.pay(fromId, recipient.getId(), currencyId, amount, bypassPayToggle,
                recipient.getLastKnownName());
    }

    public long getPayCooldownRemaining(UUID accountId, String currencyId) {
        var settings = config;
        var currency = settings.currencies().get(currencyId);
        return cooldowns.remaining(accountId, settings.rules(currency.id()).separateCooldown() ? currency.id() : "");
    }

    public PaymentRules getPaymentRules(String currencyId) {
        return config.rules(currencyId);
    }

    public PayResult payNamedRecipient(UUID fromId, UUID recipientId, String recipientName, String currencyId,
                                       BigDecimal amount, boolean bypassPayToggle, PaymentRules expected) {
        return economyOperations.pay(fromId, recipientId, currencyId, amount, bypassPayToggle, recipientName, expected);
    }

    /** Atomic peer transfer without pay cooldown, tax, or cancellable pay events. */
    public DirectTransferResult directTransfer(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return directTransfer(fromId, toId, config.currencyId(), rawAmount);
    }

    public DirectTransferResult directTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        return economyOperations.directTransfer(fromId, toId, currencyId, rawAmount);
    }

    public TransferCheckResult canTransfer(UUID fromId, UUID toId, BigDecimal amount) {
        return canTransfer(fromId, toId, config.currencyId(), amount);
    }

    public TransferCheckResult canTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount) {
        return economyOperations.canTransfer(fromId, toId, currencyId, amount);
    }

    public TransferPreviewResult previewTransfer(UUID fromId, UUID toId, BigDecimal amount) {
        return previewTransfer(fromId, toId, config.currencyId(), amount);
    }

    public TransferPreviewResult previewTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount) {
        return economyOperations.previewTransfer(fromId, toId, currencyId, amount);
    }

    public TransferPreviewResult previewTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount,
                                                 boolean bypassPayToggle) {
        return economyOperations.previewTransfer(fromId, toId, currencyId, amount, bypassPayToggle);
    }

    // ── Transaction history ──────────────────────────────────────────────────

    public List<TransactionEntry> getTransactions(UUID playerId, int page, int pageSize) throws SQLException {
        return getTransactions(playerId, config.currencyId(), page, pageSize);
    }

    public List<TransactionEntry> getTransactions(UUID playerId, String currencyId, int page, int pageSize) throws SQLException {
        return transactionHistoryService.getTransactions(playerId, page, pageSize, resolveCurrencyIdOrFallback(currencyId));
    }

    public List<TransactionEntry> getTransactions(UUID playerId, int page, int pageSize,
            @Nullable TransactionType type, long fromMs, long toMs) throws SQLException {
        return getTransactions(playerId, config.currencyId(), page, pageSize, type, fromMs, toMs);
    }

    public List<TransactionEntry> getTransactions(UUID playerId, String currencyId, int page, int pageSize,
            @Nullable TransactionType type, long fromMs, long toMs) throws SQLException {
        return transactionHistoryService.getTransactions(playerId, page, pageSize, type, fromMs, toMs,
                resolveCurrencyIdOrFallback(currencyId));
    }

    public int countTransactions(UUID playerId) throws SQLException {
        return countTransactions(playerId, config.currencyId());
    }

    public int countTransactions(UUID playerId, String currencyId) throws SQLException {
        return transactionHistoryService.countTransactions(playerId, resolveCurrencyIdOrFallback(currencyId));
    }

    public int countTransactions(UUID playerId, @Nullable TransactionType type,
            long fromMs, long toMs) throws SQLException {
        return countTransactions(playerId, config.currencyId(), type, fromMs, toMs);
    }

    public int countTransactions(UUID playerId, String currencyId, @Nullable TransactionType type,
            long fromMs, long toMs) throws SQLException {
        return transactionHistoryService.countTransactions(playerId, type, fromMs, toMs,
                resolveCurrencyIdOrFallback(currencyId));
    }

    /** Latest payments received by the account since {@code sinceMs}, newest first. */
    public List<TransactionEntry> getRecentReceivedPayments(UUID playerId, long sinceMs, int limit)
            throws SQLException {
        return transactionHistoryService.getTransactions(
                playerId, 1, limit, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null);
    }

    /** Like {@link #getRecentReceivedPayments(UUID, long, int)}, limited to transactions up to {@code maxId}. */
    public List<TransactionEntry> getRecentReceivedPayments(UUID playerId, long sinceMs, int limit, long maxId)
            throws SQLException {
        return repository.getReceivedPaymentsUpTo(playerId, limit, sinceMs, maxId);
    }

    public int countReceivedPayments(UUID playerId, long sinceMs, long maxId) throws SQLException {
        return repository.countReceivedPaymentsUpTo(playerId, sinceMs, maxId);
    }

    public int countReceivedPayments(UUID playerId, long sinceMs) throws SQLException {
        return transactionHistoryService.countTransactions(
                playerId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null);
    }

    public List<TransactionEntry> getTransactionsAllCurrencies(UUID id, int page, int pageSize,
            @Nullable TransactionType type, long fromMs, long toMs) throws SQLException {
        return transactionHistoryService.getTransactions(id, page, pageSize, type, fromMs, toMs, null);
    }

    public int countTransactionsAllCurrencies(UUID id, @Nullable TransactionType type, long fromMs, long toMs)
            throws SQLException {
        return transactionHistoryService.countTransactions(id, type, fromMs, toMs, null);
    }

    public int countAllTransactions(UUID playerId) throws SQLException {
        return transactionHistoryService.countTransactions(playerId, null, 0L, Long.MAX_VALUE, null);
    }

    public long loadLastSeen(UUID playerId) throws SQLException {
        return repository.loadLastSeen(playerId);
    }

    public void recordLastSeen(UUID playerId, long timestampMs) {
        try {
            repository.updateLastSeen(playerId, timestampMs);
        } catch (SQLException e) {
            log.warning("Failed to record last seen for " + playerId + ": " + e.getMessage());
        }
    }

    public void logCustomTransaction(UUID accountId, TransactionEntry entry) {
        if (!accountId.equals(entry.getTargetId())) {
            throw new IllegalArgumentException(
                "entry.targetId must match accountId (got targetId=" + entry.getTargetId() + ")");
        }
        String source = TransactionMetadata.normalizeSource(entry.getSource());
        if (!Objects.equals(source, entry.getSource())) {
            entry = new TransactionEntry(entry.getType(), entry.getCounterpartId(), accountId,
                    entry.getAmount(), entry.getBalanceBefore(), entry.getBalanceAfter(),
                    entry.getTimestamp(), source, entry.getNote(), entry.getCurrencyId());
        }
        transactionHistoryService.log(entry);
    }

    /**
     * Prunes transaction history according to the configured retention period.
     * Does nothing when {@code history.retention-days} is -1 (unlimited).
     */
    public void pruneHistory() {
        int retentionDays = config.historyRetentionDays();
        if (retentionDays > 0) {
            transactionHistoryService.pruneOldTransactions(retentionDays);
        }
    }

    // ── Baltop ───────────────────────────────────────────────────────────────

    public LeaderboardView getLeaderboardPage(int offset, int limit) {
        return getLeaderboardPage(config.currencyId(), offset, limit);
    }

    public LeaderboardView getLeaderboardPage(String currencyId, int offset, int limit) {
        String resolvedCurrencyId = resolveCurrencyIdOrFallback(currencyId);
        if (lazyAccountMode) {
            try {
                return repository.loadLeaderboardPage(resolvedCurrencyId, offset, limit, leaderboardExclusions);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load leaderboard", e);
            }
        }
        return leaderboardCache.page(resolvedCurrencyId, offset, limit);
    }

    public @Nullable LeaderboardEntry getLeaderboardEntry(int rank, String currencyId) {
        if (lazyAccountMode) {
            if (rank < 1) return null;
            LeaderboardView page = getLeaderboardPage(currencyId, Math.max(0, rank - 1), 1);
            return page.entries().isEmpty() ? null : page.entries().getFirst();
        }
        return leaderboardCache.entryAtRank(resolveCurrencyIdOrFallback(currencyId), rank);
    }

    public int getRankOf(UUID accountId) {
        return getRankOf(accountId, config.currencyId());
    }

    public int getRankOf(UUID accountId, String currencyId) {
        if (lazyAccountMode) {
            try {
                return repository.loadLeaderboardRank(resolveCurrencyIdOrFallback(currencyId), accountId,
                        leaderboardExclusions);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load leaderboard rank", e);
            }
        }
        return leaderboardCache.rankOf(resolveCurrencyIdOrFallback(currencyId), accountId);
    }

    private List<AccountRecord> leaderboardRecords() {
        List<AccountRecord> records = new ArrayList<>();
        LeaderboardExclusions exclusions = leaderboardExclusions;
        for (AccountRecord record : accountRegistry.liveRecords()) {
            if (!record.isSystemAccount() && !exclusions.excludes(record.getId(), record.getLastKnownName())) {
                records.add(record);
            }
        }
        return records;
    }

    public void refreshLeaderboards() {
        if (!leaderboardRefreshRunning.compareAndSet(false, true)) return;
        try {
            if (lazyAccountMode) {
                if (lazyLeaderboardDirty.getAndSet(false) && !flushDirty()) {
                    lazyLeaderboardDirty.set(true);
                }
                return;
            }
            leaderboardCache.refreshDirty(leaderboardRecords());
        } finally {
            leaderboardRefreshRunning.set(false);
        }
    }

    // ── Account freeze ────────────────────────────────────────────────────────

    public boolean freezeAccount(UUID id) {
        return setFrozen(id, true);
    }

    public boolean unfreezeAccount(UUID id) {
        return setFrozen(id, false);
    }

    private boolean setFrozen(UUID id, boolean frozen) {
        if (isDbAuthoritativeCrossServerEnabled()) {
            long now = System.currentTimeMillis();
            dev.alexisbinh.openeco.storage.AtomicEconomyOperations.AccountStateOutcome outcome;
            try {
                outcome = repository.executeSetFrozen(id, frozen, now);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to update frozen state for " + id, e);
            }
            if (!outcome.isSuccess()) {
                return false;
            }
            AccountRecord live = accountRegistry.preparePartialUpdate(id, outcome.newVersion());
            if (live != null) {
                live.applyCommittedFrozen(frozen, outcome.newVersion(), outcome.updatedAt());
            }
            return true;
        }
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            if (lease == null) return false;
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) return false;
                if (record.isSystemAccount()) return false;
                record.setFrozen(frozen);
                return true;
            }
        }
    }

    public boolean isFrozen(UUID id) {
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            return lease != null && lease.record().isFrozen();
        }
    }

    // ── Pay toggle ───────────────────────────────────────────────────────────

    public boolean isPayBlocked(UUID id) {
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            return lease != null && lease.record().isPayBlocked();
        }
    }

    public boolean setPayBlocked(UUID id, boolean payBlocked) {
        if (isDbAuthoritativeCrossServerEnabled()) {
            long now = System.currentTimeMillis();
            dev.alexisbinh.openeco.storage.AtomicEconomyOperations.AccountStateOutcome outcome;
            try {
                outcome = repository.executeSetPayBlocked(id, payBlocked, now);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to update pay toggle state for " + id, e);
            }
            if (!outcome.isSuccess()) {
                return false;
            }
            AccountRecord live = accountRegistry.preparePartialUpdate(id, outcome.newVersion());
            if (live != null) {
                live.applyCommittedPayBlocked(payBlocked, outcome.newVersion(), outcome.updatedAt());
            }
            return true;
        }
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            if (lease == null) return false;
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) return false;
                if (record.isSystemAccount()) return false;
                record.setPayBlocked(payBlocked);
                return true;
            }
        }
    }

    /** Toggles {@code pay_blocked} and returns the new state, or empty if the account is missing or protected. */
    public Optional<Boolean> togglePayBlocked(UUID id) {
        if (isDbAuthoritativeCrossServerEnabled()) {
            AccountRecord loaded;
            try {
                loaded = repository.loadAccount(id).orElse(null);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load pay toggle state for " + id, e);
            }
            if (loaded == null || loaded.isSystemAccount()) {
                return Optional.empty();
            }
            boolean nextBlocked = !loaded.isPayBlocked();
            return setPayBlocked(id, nextBlocked) ? Optional.of(nextBlocked) : Optional.empty();
        }
        try (AccountLease lease = lazyAccountLoader.acquireAccountLease(id)) {
            if (lease == null) return Optional.empty();
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record) || record.isSystemAccount()) {
                    return Optional.empty();
                }
                boolean nextBlocked = !record.isPayBlocked();
                record.setPayBlocked(nextBlocked);
                return Optional.of(nextBlocked);
            }
        }
    }

    // ── Formatting / currency ─────────────────────────────────────────────────

    public String format(BigDecimal amount) {
        return format(amount, config.currencyId());
    }

    public String format(BigDecimal amount, String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        if (currency == null) {
            return amount.toPlainString();
        }
        return currency.format(amount);
    }

    public String formatShort(BigDecimal amount) {
        return formatShort(amount, config.currencyId());
    }

    public String formatShort(BigDecimal amount, String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        if (currency == null) {
            return amount.toPlainString();
        }
        return currency.formatShort(amount, config.numberSuffixes());
    }

    public String getCurrencyId() { return config.currencyId(); }
    public NumberSuffixes getNumberSuffixes() { return config.numberSuffixes(); }
    public String getCurrencySingular() { return config.currencySingular(); }
    public String getCurrencyPlural() { return config.currencyPlural(); }
    public int getFractionalDigits() { return config.fractionalDigits(); }
    public BigDecimal getStartingBalance() { return config.startingBalance(); }
    public BigDecimal getMaxBalance() { return config.maxBalance(); }
    public boolean hasCurrency(String currencyId) { return resolveCurrency(currencyId) != null; }
    public @Nullable String getCanonicalCurrencyId(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.id() : null;
    }
    public List<String> getCurrencyIds() { return config.currencies().all().stream().map(CurrencyDefinition::id).toList(); }
    public int getCurrencyCount() { return config.currencies().size(); }
    public String getCurrencySingular(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.singularName() : config.currencySingular();
    }
    public String getCurrencyPlural(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.pluralName() : config.currencyPlural();
    }
    public int getFractionalDigits(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.fractionalDigits() : config.fractionalDigits();
    }
    public BigDecimal getStartingBalance(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.startingBalance() : config.startingBalance();
    }
    public BigDecimal getMaxBalance(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.maxBalance() : config.maxBalance();
    }
    public long getPayCooldownMs() { return config.payCooldownMs(); }
    public BigDecimal getPayTaxRate() { return config.payTaxRate(); }
    public BigDecimal getPayMinAmount() { return config.payMinAmount(); }
    public @Nullable BigDecimal getPayMinAmount(String currencyId) { return config.payMinAmount(currencyId); }
    public boolean isTreasuryTaxRoutingEnabled(String id) {
        var rule = config.rules(id);
        return rule != null && rule.destination() == TaxDestination.TREASURY;
    }

    public boolean isTreasuryTaxRoutingEnabled() { return config.needsTreasury(); }
    public String getTreasuryAccountName() { return config.treasuryAccountName(); }
    public @Nullable BigDecimal getPayConfirmAbove() { return config.payConfirmAbove(); }
    public @Nullable BigDecimal getPayConfirmAbove(String currencyId) { return config.payConfirmAbove(currencyId); }
    public long getPayConfirmTimeoutMs() { return config.payConfirmTimeoutMs(); }
    public boolean isOfflinePaymentNotificationsEnabled() {
        return config.offlinePaymentNotificationsEnabled();
    }
    public int getOfflinePaymentNotificationMaxLines() {
        return config.offlinePaymentNotificationMaxLines();
    }
    public int getOfflinePaymentNotificationMaxAgeDays() {
        return config.offlinePaymentNotificationMaxAgeDays();
    }
    public NotificationSound getPayReceivedSound() {
        return config.payReceivedSound();
    }
    public NotificationSound getPaySentSound() {
        return config.paySentSound();
    }
    public BigDecimal getTotalSupply() {
        return getTotalSupply(config.currencyId());
    }

    /**
     * Returns the total circulating balance held by non-system accounts for {@code currencyId},
     * cached for {@link #getBalTopCacheTtlMs()}.
     */
    public BigDecimal getTotalSupply(String currencyId) {
        String resolvedCurrencyId = resolveCurrencyIdOrFallback(currencyId);
        String cacheKey = resolvedCurrencyId.toLowerCase(java.util.Locale.ROOT);
        long now = System.nanoTime();
        long ttlNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1_000L, config.balTopCacheTtlMs()));
        CachedSupply cached = totalSupplyCache.get(cacheKey);
        if (cached != null && now - cached.loadedAtNanos() < ttlNanos) {
            return cached.value();
        }
        BigDecimal total;
        if (lazyAccountMode) {
            try {
                total = repository.sumBalances(resolvedCurrencyId, false);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to compute total supply", e);
            }
        } else {
            total = BigDecimal.ZERO;
            for (AccountRecord record : accountRegistry.liveRecords()) {
                if (!record.isSystemAccount()) {
                    total = total.add(record.getBalance(resolvedCurrencyId));
                }
            }
        }
        totalSupplyCache.put(cacheKey, new CachedSupply(total, now));
        return total;
    }

    public BigDecimal getTreasuryBalance() {
        return getTreasuryBalance(config.currencyId());
    }

    public BigDecimal getTreasuryBalance(String currencyId) {
        return getBalance(TREASURY_ACCOUNT_ID, resolveCurrencyIdOrFallback(currencyId));
    }

    public long getBalTopCacheTtlMs() { return config.balTopCacheTtlMs(); }
    public int getBalTopPageSize() { return config.balTopPageSize(); }
    public boolean isBalTopShortFormatEnabled() { return config.balTopShortFormat(); }
    public int getHistoryPageSize() { return config.historyPageSize(); }
    public int getHistoryRetentionDays() { return config.historyRetentionDays(); }
    /** Returns the formatted max balance string, or null if unlimited. */
    public String getFormattedMaxBalance() {
        return getFormattedMaxBalance(config.currencyId());
    }

    public String getFormattedMaxBalance(String currencyId) {
        BigDecimal maxBalance = getMaxBalance(currencyId);
        return maxBalance != null ? format(maxBalance, currencyId) : null;
    }

    // ── Flush & cross-server sync ─────────────────────────────────────────────

    /**
     * Flushes all dirty records to the database. Thread-safe: takes a snapshot
     * under per-record lock, clears dirty flag, then batches to DB.
     *
     * <p>A single unwritable account can never block the rest of the economy: if the batch
     * write fails, it is retried one record at a time so healthy accounts are still persisted.
     * Only the records that genuinely failed stay dirty.
     *
     * @return true when every dirty record reached storage
     */
    public boolean flushDirty() {
        cooldowns.prune();
        return persistenceManager.flushDirty();
    }

    /**
     * Immediately flushes a single account to the database.
     * Intended for cross-server use: call async before the player disconnects.
     *
     * <p>The result is meaningful and must not be swallowed by callers. A cross-server
     * handshake that reports success after a failed flush tells the destination server to
     * read a stale balance, silently rolling the player back to whatever was last persisted.
     *
     * @return true when the balance reached storage
     */
    public boolean flushAccount(UUID id) {
        return persistenceManager.flushAccount(id);
    }

    /**
     * Re-reads a single account from the database and refreshes the in-memory record.
     * Intended for cross-server use: call async when a player connects from another server.
     */
    public RefreshStatus refreshAccount(UUID id) {
        return syncCoordinator.refreshAccount(id);
    }

    /**
     * Reads the latest account state from storage and updates the local cached record in place
     * only if clean and not older than the cached version. Safe to call for online accounts in
     * {@code db-authoritative} mode (unlike handoff refresh, does not defer on transient leases).
     */
    public Optional<AccountRecord> refreshAccountFromStorage(UUID id) {
        Optional<AccountRecord> loaded;
        try {
            loaded = repository.loadAccount(id);
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to load account " + id + " from storage", e);
        }
        if (loaded.isEmpty()) {
            removeIfRemotelyDeleted(id);
            return Optional.empty();
        }
        return Optional.of(applyFreshRecordOrKeepCurrent(loaded.get()));
    }

    /**
     * Polls {@code accounts.version} in one batched primary-key query for online accounts (plus
     * the treasury when enabled) and reloads only stale rows into the local cache.
     *
     * @return the number of cached records updated
     */
    private final PollFailureTracker versionPollFailures = new PollFailureTracker(
            "cross-server account version poll", System::currentTimeMillis);
    private final PollFailureTracker accountReloadFailures = new PollFailureTracker(
            "cross-server account reload", System::currentTimeMillis);

    public int refreshOnlineAccountsFromStorage() {
        if (!isDbAuthoritativeCrossServerEnabled() || !onlineAccountRefreshRunning.compareAndSet(false, true)) {
            return 0;
        }
        try {
            List<UUID> candidates = new ArrayList<>(accountRegistry.getOnlineAccountIds());
            if (candidates.isEmpty()) {
                return 0;
            }
            if (isTreasuryTaxRoutingEnabled() && !candidates.contains(TREASURY_ACCOUNT_ID)) {
                candidates.add(TREASURY_ACCOUNT_ID);
            }
            Map<UUID, Long> dbVersions;
            try {
                dbVersions = repository.loadVersions(candidates);
                versionPollFailures.recovered(log);
            } catch (SQLException e) {
                versionPollFailures.failed(log, e);
                return 0;
            }

            List<UUID> staleIds = new ArrayList<>();
            for (UUID id : candidates) {
                Long dbVersion = dbVersions.get(id);
                if (dbVersion == null) {
                    removeIfRemotelyDeleted(id);
                    continue;
                }
                AccountRecord live = accountRegistry.getLiveRecord(id);
                if (live == null) {
                    continue;
                }
                if (!live.isDirty() && (!live.isPersisted() || dbVersion > live.getVersion())) {
                    staleIds.add(id);
                }
            }
            if (staleIds.isEmpty()) {
                notifyRemotePayments(staleIds);
                return 0;
            }

            List<AccountRecord> refreshed;
            try {
                refreshed = repository.loadAccounts(staleIds);
                accountReloadFailures.recovered(log);
            } catch (SQLException e) {
                accountReloadFailures.failed(log, e);
                return 0;
            }
            int updated = 0;
            for (AccountRecord fresh : refreshed) {
                if (applyFreshRecordIfLive(fresh)) {
                    updated++;
                }
            }
            if (updated > 0) {
                markAllLeaderboardsDirty();
            }
            notifyRemotePayments(staleIds);
            return updated;
        } finally {
            onlineAccountRefreshRunning.set(false);
        }
    }

    private void refreshAfterVersionGap(UUID id) {
        try {
            Optional<AccountRecord> fresh = repository.loadAccount(id);
            if (fresh.isPresent() && applyFreshRecordIfLive(fresh.get())) {
                markAllLeaderboardsDirty();
            }
        } catch (SQLException | RuntimeException error) {
            // The write already committed. Leave the older cache version intact for the next poll.
            log.warning("Failed to refresh account " + id + " after a version gap: " + error.getMessage());
        }
    }

    private AccountRecord applyFreshRecordOrKeepCurrent(AccountRecord fresh) {
        alignLoadedRecordCurrencies(fresh, config);
        synchronized (persistenceLock) {
            synchronized (accountIdentityLock) {
                AccountRecord live = accountRegistry.getLiveRecord(fresh.getId());
                if (live == null) {
                    return fresh;
                }
                synchronized (live) {
                    String oldName = live.getLastKnownName();
                    long oldVersion = live.getVersion();
                    if (accountRegistry.refreshInPlaceIfNotStale(fresh)) {
                        if (fresh.getVersion() > oldVersion) {
                            receivedPaymentTracker.markForCheck(fresh.getId());
                        }
                        if (!oldName.equals(fresh.getLastKnownName())) {
                            accountIdentityVersion.incrementAndGet();
                            lazyAccountLoader.clearMissingName(AccountRegistry.normalizeName(fresh.getLastKnownName()));
                        }
                    }
                    return live.snapshot();
                }
            }
        }
    }

    private boolean applyFreshRecordIfLive(AccountRecord fresh) {
        alignLoadedRecordCurrencies(fresh, config);
        synchronized (persistenceLock) {
            synchronized (accountIdentityLock) {
                AccountRecord live = accountRegistry.getLiveRecord(fresh.getId());
                if (live == null) {
                    return false;
                }
                synchronized (live) {
                    String oldName = live.getLastKnownName();
                    long oldVersion = live.getVersion();
                    if (!accountRegistry.refreshInPlaceIfNotStale(fresh)) {
                        return false;
                    }
                    if (fresh.getVersion() > oldVersion) {
                        receivedPaymentTracker.markForCheck(fresh.getId());
                    }
                    if (!oldName.equals(fresh.getLastKnownName())) {
                        accountIdentityVersion.incrementAndGet();
                        lazyAccountLoader.clearMissingName(AccountRegistry.normalizeName(fresh.getLastKnownName()));
                    }
                    return true;
                }
            }
        }
    }

    private void removeIfRemotelyDeleted(UUID id) {
        synchronized (persistenceLock) {
            synchronized (accountIdentityLock) {
                AccountRecord live = accountRegistry.getLiveRecord(id);
                if (live == null) {
                    return;
                }
                synchronized (live) {
                    if (!live.isPersisted() || live.isDirty() || accountRegistry.hasActiveLease(id)) {
                        return;
                    }
                    if (accountRegistry.remove(id, live)) {
                        accountIdentityVersion.incrementAndGet();
                        lazyAccountLoader.markAccountMissingIfCaching(id);
                        markAllLeaderboardsDirty();
                    }
                }
            }
        }
    }

    public void shutdown() {
        lazyAccountLoader.shutdown();
        transactionHistoryService.shutdown();
        flushDirty();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void logTransaction(TransactionEntry entry) {
        transactionHistoryService.log(entry);
    }

    private void markAllLeaderboardsDirty() {
        if (lazyAccountMode) lazyLeaderboardDirty.set(true);
        leaderboardCache.markAllDirty();
    }

    private void markLeaderboardDirty(String currencyId) {
        if (lazyAccountMode) lazyLeaderboardDirty.set(true);
        leaderboardCache.markDirty(currencyId);
    }

    public void markAccountOnline(UUID id) {
        accountRegistry.markOnline(id);
    }

    public void markAccountOffline(UUID id) {
        accountRegistry.markOffline(id);
        receivedPaymentTracker.stop(id);
    }

    /** Sets where payments written by other backends are announced; {@code null} disables it. */
    public void setReceivedPaymentSink(@Nullable ReceivedPaymentSink sink) {
        this.receivedPaymentSink = sink;
    }

    /**
     * True when recipients are told about {@code /pay} payments that another backend wrote. Requires
     * {@code db-authoritative} mode, because it relies on the online-account version poll.
     */
    public boolean isCrossServerPayNotificationEnabled() {
        return config.crossServerPayReceivedNotifications() && isDbAuthoritativeCrossServerEnabled();
    }

    /** Returned by {@link #completeReceivedPaymentTracking} when the session is no longer current. */
    public static final long TRACKING_SUPERSEDED = -1L;

    /** Returned by {@link #completeReceivedPaymentTracking} when payments are not tracked live. */
    public static final long TRACKING_OFF = Long.MAX_VALUE;

    /** One login session of a player whose payments are tracked live. */
    public static final class PaymentTrackingSession {
        private final UUID accountId;
        private final ReceivedPaymentTracker.Cursor cursor;

        private PaymentTrackingSession(UUID accountId, ReceivedPaymentTracker.Cursor cursor) {
            this.accountId = accountId;
            this.cursor = cursor;
        }
    }

    /**
     * Reads the id from which live payment notifications start for a player who is about to join.
     * Call it during the asynchronous pre-login, before the player is online.
     */
    public void prepareReceivedPaymentTracking(UUID id) {
        if (!isCrossServerPayNotificationEnabled()) {
            return;
        }
        try {
            receivedPaymentTracker.prepare(id);
        } catch (SQLException e) {
            log.warning("Failed to read the notification boundary for " + id + ": " + e.getMessage());
        }
    }

    /**
     * Starts the tracking session of a player who just joined. Does no I/O, so it may run on the
     * main thread; returns {@code null} when live notifications are off.
     */
    public @Nullable PaymentTrackingSession beginReceivedPaymentTracking(UUID id) {
        if (!isCrossServerPayNotificationEnabled()) {
            return null;
        }
        return new PaymentTrackingSession(id, receivedPaymentTracker.begin(id));
    }

    /**
     * Finishes the start of a session; call off the main thread. Payments with an id above the
     * returned value are announced live, so the offline summary must stop at it.
     *
     * @return the boundary id, {@link #TRACKING_OFF} when payments are not tracked live, or
     *         {@link #TRACKING_SUPERSEDED} when the player left or reconnected meanwhile
     */
    public long completeReceivedPaymentTracking(@Nullable PaymentTrackingSession session) {
        if (session == null) {
            return TRACKING_OFF;
        }
        try {
            return receivedPaymentTracker.complete(session.accountId, session.cursor);
        } catch (SQLException e) {
            log.warning("Failed to start cross-server payment notifications for " + session.accountId
                    + ": " + e.getMessage());
            receivedPaymentTracker.stopSession(session.accountId, session.cursor);
            return TRACKING_OFF;
        }
    }

    /**
     * Claims the announcement of a payment the {@code /pay} command just wrote, by the id of its
     * {@code PAY_RECEIVED} row. Returns false when the cross-server poll already announced it, so the
     * command must not announce it again; true in every other case, including when the feature is off.
     */
    public boolean claimPayAnnouncement(UUID recipientId, long transactionId) {
        return receivedPaymentTracker.claimLocal(recipientId, transactionId);
    }

    /**
     * Makes the tracked players match the current configuration. Enabling the setting on a reload
     * starts tracking the players who are already online; disabling it drops all cursors.
     */
    private void syncReceivedPaymentTracking() {
        if (!isCrossServerPayNotificationEnabled()) {
            receivedPaymentTracker.stopAll();
            return;
        }
        Collection<UUID> online = accountRegistry.getOnlineAccountIds();
        if (online.isEmpty()) {
            return;
        }
        try {
            receivedPaymentTracker.startAll(online);
        } catch (SQLException e) {
            log.warning("Failed to start cross-server payment notifications for online players: " + e.getMessage());
        }
    }

    private void notifyRemotePayments(Collection<UUID> stale) {
        ReceivedPaymentSink sink = receivedPaymentSink;
        if (sink == null || !isCrossServerPayNotificationEnabled()) {
            return;
        }
        receivedPaymentTracker.onPoll(stale, sink);
    }

    public boolean evictAccountIfClean(UUID id) {
        return lazyAccountLoader.evictAccountIfClean(id);
    }

    public void maintainAccountCache() {
        lazyAccountLoader.maintainAccountCache();
    }

    private AccountRecord prepareLoadedRecord(AccountRecord record) throws SQLException {
        validateLoadedName(record);
        if (alignLoadedRecordCurrencies(record, config)) record.markDirty();
        return record;
    }

    private void syncConfiguredCurrencies(EconomyConfigSnapshot configSnapshot) {
        accountRegistry.syncCurrencies(configSnapshot.currencyId(), currencyId -> {
            CurrencyDefinition currency = configSnapshot.currencies().find(currencyId).orElse(null);
            return currency != null ? currency.id() : null;
        });
    }

    private boolean alignLoadedRecordCurrencies(AccountRecord record, EconomyConfigSnapshot configSnapshot) {
        boolean changed = record.canonicalizeCurrencyIds(currencyId -> {
            CurrencyDefinition currency = configSnapshot.currencies().find(currencyId).orElse(null);
            return currency != null ? currency.id() : null;
        });
        record.setPrimaryCurrencyId(configSnapshot.currencyId());
        record.clearDirty();
        return changed;
    }

    private static void validateLoadedName(AccountRecord record) throws SQLException {
        String sanitized = AccountLifecycleManager.sanitizeAccountName(record.getLastKnownName());
        if (sanitized == null || !sanitized.equals(record.getLastKnownName())) {
            throw new SQLException("Invalid stored account name for " + record.getId()
                    + ": '" + record.getLastKnownName() + "'. Resolve invalid names before starting openeco.");
        }
    }

    private CurrencyDefinition resolveCurrency(String currencyId) {
        return config.currencies().find(currencyId).orElse(null);
    }

    private String resolveCurrencyIdOrFallback(String currencyId) {
        CurrencyDefinition currency = resolveCurrency(currencyId);
        return currency != null ? currency.id() : config.currencyId();
    }
}
