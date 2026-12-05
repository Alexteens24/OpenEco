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
import dev.alexisbinh.openeco.api.TransferPreviewResult;
import dev.alexisbinh.openeco.event.AccountCreateEvent;
import dev.alexisbinh.openeco.event.AccountDeleteEvent;
import dev.alexisbinh.openeco.event.AccountDeletedEvent;
import dev.alexisbinh.openeco.event.AccountRenameEvent;
import dev.alexisbinh.openeco.event.AccountRenamedEvent;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Logger;

public class AccountService {

    private static final int ACCOUNT_LOAD_BATCH_SIZE = 500;
    private static final long NEGATIVE_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);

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
        PROTECTED
    }

    public enum LoginAccountStatus {
        READY,
        READY_WITH_STALE_NAME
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

    /**
     * Accounts whose balance cannot be written to storage, used to report each offender once
     * instead of flooding the console on every autosave cycle.
     */
    private final Set<UUID> blockedAccounts = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object accountIdentityLock = new Object();
    private final AccountRegistry accountRegistry = new AccountRegistry();
    private final LeaderboardCache leaderboardCache = new LeaderboardCache();
    private final TransactionHistoryService transactionHistoryService;
    private final EventDispatcher eventDispatcher;
    private final EconomyOperations economyOperations;
    private volatile EconomyConfigSnapshot config;
    private volatile boolean crossServerEnabled;
    private final AtomicBoolean leaderboardRefreshRunning = new AtomicBoolean();
    private final AtomicBoolean lazyLeaderboardDirty = new AtomicBoolean();
    private final AtomicLong accountIdentityVersion = new AtomicLong();
    private final ConcurrentHashMap<UUID, CompletableFuture<Optional<AccountRecord>>> accountLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Optional<AccountRecord>>> nameLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> missingAccounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> missingNames = new ConcurrentHashMap<>();
    private final ExecutorService accountLoader;
    private final ExecutorService integrationExecutor;
    private volatile boolean lazyAccountMode;
    private volatile boolean lazyCacheEnabled;
    private volatile int lazyCacheMaximumSize;
    private volatile long lazyCacheExpireNanos;
    private volatile LeaderboardExclusions leaderboardExclusions = LeaderboardExclusions.EMPTY;
    private boolean accountLoadingModeInitialized;

    // Pay cooldown tracker
    private final ConcurrentHashMap<UUID, Long> lastPayTime = new ConcurrentHashMap<>();

    public AccountService(AccountRepository repository, JavaPlugin plugin, FileConfiguration config) {
        this(repository, plugin.getLogger(), plugin.getName(), config, new BukkitEventDispatcher(plugin));
    }

    AccountService(AccountRepository repository, Logger log, String threadNamePrefix,
                   FileConfiguration config, EventDispatcher eventDispatcher) {
        this.repository = repository;
        this.log = log;
        this.eventDispatcher = eventDispatcher;
        this.accountLoader = boundedExecutor(threadNamePrefix + "-account-loader", 512);
        this.integrationExecutor = boundedExecutor(threadNamePrefix + "-integration", 256);
        this.transactionHistoryService = new TransactionHistoryService(repository, threadNamePrefix, this.log);
        this.economyOperations = new EconomyOperations(
                accountRegistry,
                () -> this.config,
                lastPayTime,
                this::logTransaction,
                eventDispatcher,
                this::markLeaderboardDirty,
                this::acquireAccountLease);
        readConfig(config);
        this.crossServerEnabled = config.getBoolean("cross-server.enabled", false);
    }

    // ── Config ──────────────────────────────────────────────────────────────

    public void reloadConfig(FileConfiguration config) {
        readConfig(config);
    }

    private void readConfig(FileConfiguration config) {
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
        if (accountLoadingModeInitialized && requestedLazyMode != lazyAccountMode) {
            throw new IllegalArgumentException("account-loading.mode requires a server restart");
        }
        if (accountLoadingModeInitialized && lazyAccountMode && requestedCacheEnabled != lazyCacheEnabled) {
            throw new IllegalArgumentException("account-loading.lazy.cache.enabled requires a server restart");
        }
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
    }

    public boolean isCrossServerEnabled() {
        return crossServerEnabled;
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
        try (AccountLease lease = acquireAccountLease(id)) {
            return lease != null;
        }
    }

    public Optional<AccountRecord> getAccount(UUID id) {
        Optional<AccountRecord> snapshot = accountRegistry.getSnapshot(id);
        if (snapshot.isPresent()) {
            return snapshot;
        }

        try (AccountLease lease = acquireAccountLease(id)) {
            if (lease == null) return Optional.empty();
            synchronized (lease.record()) {
                return Optional.of(lease.record().snapshot());
            }
        }
    }

    public Optional<AccountRecord> findByName(String name) {
        try {
            return loadByNameAsync(name).join();
        } catch (CompletionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof OpenEcoApiException apiError) throw apiError;
            throw new OpenEcoApiException("Failed to load account by name", cause != null ? cause : error);
        }
    }

    public CompletableFuture<Optional<AccountRecord>> findByNameAsync(String name) {
        return loadByNameAsync(name);
    }

    private CompletableFuture<Optional<AccountRecord>> loadByNameAsync(String name) {
        Optional<AccountRecord> cached = accountRegistry.findSnapshotByName(name);
        if (cached.isPresent() || !lazyAccountMode || name == null) {
            return CompletableFuture.completedFuture(cached);
        }
        String normalized = AccountRegistry.normalizeName(name);
        if (lazyCacheEnabled && isNegativeCached(missingNames, normalized)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        CompletableFuture<Optional<AccountRecord>> future = nameLoads.computeIfAbsent(normalized,
                ignored -> submit(accountLoader, () -> loadNameFromRepository(normalized),
                        "account name lookup queue is full"));
        future.whenComplete((ignoredResult, ignoredError) -> nameLoads.remove(normalized, future));
        return future;
    }

    private Optional<AccountRecord> loadNameFromRepository(String normalized) {
        while (true) {
            long observedIdentityVersion = accountIdentityVersion.get();
            try {
                Optional<AccountRecord> loaded = repository.loadAccountByName(normalized);
                synchronized (accountIdentityLock) {
                    Optional<AccountRecord> live = accountRegistry.findSnapshotByName(normalized);
                    if (live.isPresent()) return live;
                    if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                    if (loaded.isEmpty()) {
                        if (lazyCacheEnabled) missingNames.put(normalized, System.nanoTime());
                        return Optional.empty();
                    }
                    AccountRecord record = prepareLoadedRecord(loaded.get());
                    if (!accountRegistry.addLoaded(record)) {
                        return accountRegistry.findSnapshotByName(normalized)
                                .or(() -> accountRegistry.getSnapshot(record.getId()));
                    }
                    missingAccounts.remove(record.getId());
                    missingNames.remove(normalized);
                    return accountRegistry.getSnapshot(record.getId());
                }
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load account by name", e);
            }
        }
    }

    public Map<UUID, String> loadAccountNames(java.util.Collection<UUID> accountIds) throws SQLException {
        return repository.loadNames(accountIds);
    }

    public <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier) {
        return submit(integrationExecutor, supplier, "async integration queue is full");
    }

    public boolean isAccountNameCached(String name) {
        return accountRegistry.findSnapshotByName(name).isPresent();
    }

    public boolean isAccountNameKnownMissing(String name) {
        return name != null && lazyCacheEnabled
                && isNegativeCached(missingNames, AccountRegistry.normalizeName(name));
    }

    public CompletableFuture<Optional<AccountRecord>> preloadAccount(UUID id) {
        return loadAccountAsync(id).thenApply(optional -> optional.map(AccountRecord::snapshot));
    }

    public interface AccountPin extends AutoCloseable {
        @Override
        void close();
    }

    public Optional<AccountPin> pinAccount(UUID id) {
        AccountLease lease = acquireAccountLease(id);
        return lease == null ? Optional.empty() : Optional.of(lease::close);
    }

    /** Prepares and pins the account before Bukkit admits the player to the server. */
    public PreparedLoginAccount prepareLoginAccount(UUID id, String name) {
        if (crossServerEnabled) {
            RefreshStatus refreshStatus = refreshForLogin(id);
            if (refreshStatus == RefreshStatus.DEFERRED_DIRTY
                    || refreshStatus == RefreshStatus.DEFERRED_IN_USE
                    || refreshStatus == RefreshStatus.NAME_CONFLICT) {
                throw new OpenEcoApiException("Cross-server account refresh did not complete: " + refreshStatus);
            }
        }

        Optional<AccountRecord> existing = getAccount(id);
        LoginAccountStatus status = LoginAccountStatus.READY;
        if (existing.isEmpty()) {
            CreateAccountStatus created = createAccountDetailed(id, name);
            if (created != CreateAccountStatus.CREATED && created != CreateAccountStatus.ALREADY_EXISTS) {
                throw new OpenEcoApiException("Could not create account for login: " + created);
            }
        } else if (!existing.get().getLastKnownName().equals(name)) {
            RenameAccountStatus renamed = renameAccountDetailed(id, name);
            if (renamed == RenameAccountStatus.NOT_FOUND) {
                CreateAccountStatus created = createAccountDetailed(id, name);
                if (created != CreateAccountStatus.CREATED && created != CreateAccountStatus.ALREADY_EXISTS) {
                    throw new OpenEcoApiException("Could not restore account for login: " + created);
                }
            } else if (renamed != RenameAccountStatus.RENAMED && renamed != RenameAccountStatus.UNCHANGED) {
                status = LoginAccountStatus.READY_WITH_STALE_NAME;
                log.warning("Keeping the previous economy account name for " + id
                        + " because login rename returned " + renamed + '.');
            }
        }

        AccountPin pin = pinAccount(id)
                .orElseThrow(() -> new OpenEcoApiException("Economy account disappeared during login preparation"));
        try {
            if (!lazyAccountMode) flushAccountOrThrow(id);
            return new PreparedLoginAccount(status, pin);
        } catch (RuntimeException error) {
            pin.close();
            throw error;
        }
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
        return createAccountDetailed(id, name, false);
    }

    private CreateAccountStatus createAccountDetailed(UUID id, String name, boolean systemAccount) {
        String validatedName = sanitizeAccountName(name);
        if (validatedName == null) {
            return CreateAccountStatus.INVALID_NAME;
        }

        AccountCreateEvent createdEvent;

        synchronized (persistenceLock) {
            if (getOrLoadLiveRecord(id) != null) {
                return CreateAccountStatus.ALREADY_EXISTS;
            }
            if (isNameClaimedByAnotherIncludingPersistence(id, validatedName)) {
                return CreateAccountStatus.NAME_IN_USE;
            }
            EconomyConfigSnapshot currentConfig = config;
            long now = System.currentTimeMillis();
            // System accounts must not inject hidden supply through the starting balance.
            BigDecimal startingBalance = systemAccount ? BigDecimal.ZERO : currentConfig.startingBalance();
            Map<String, BigDecimal> startingBalances = new HashMap<>();
            for (CurrencyDefinition currency : currentConfig.currencies().all()) {
                startingBalances.put(currency.id(),
                        systemAccount ? BigDecimal.ZERO : currency.startingBalance());
            }
            AccountRecord record = new AccountRecord(
                    id,
                    validatedName,
                    currentConfig.currencyId(),
                    startingBalances,
                    now,
                    now,
                    systemAccount);
            record.markDirty();
            synchronized (accountIdentityLock) {
                if (lazyAccountMode) {
                    try {
                        if (!repository.insertAccount(record.snapshot())) return CreateAccountStatus.NAME_IN_USE;
                        record.clearDirty();
                    } catch (SQLException e) {
                        throw new OpenEcoApiException("Failed to create account", e);
                    }
                }
                if (!accountRegistry.create(record)) {
                    return CreateAccountStatus.NAME_IN_USE;
                }
                accountIdentityVersion.incrementAndGet();
            }
            missingAccounts.remove(id);
            missingNames.remove(AccountRegistry.normalizeName(validatedName));
            markAllLeaderboardsDirty();
            createdEvent = new AccountCreateEvent(id, validatedName, startingBalance);
        }

        eventDispatcher.dispatchNotification(createdEvent);
        return CreateAccountStatus.CREATED;
    }

    /**
     * Creates the hidden treasury account and syncs its name with the config.
     *
     * @return true when tax can be routed to the treasury
     */
    public boolean ensureTreasuryAccount() {
        EconomyConfigSnapshot currentConfig = config;
        if (currentConfig.taxDestination() != TaxDestination.TREASURY) {
            return false;
        }
        try {
            return ensureTreasuryAccount(currentConfig);
        } catch (OpenEcoApiException error) {
            // Fail open: a storage problem must not prevent the server from starting; pay tax is
            // burned until the treasury can be prepared.
            log.warning("Could not prepare the treasury account: " + error.getMessage()
                    + ". Pay tax will be burned until this is resolved.");
            return false;
        }
    }

    private boolean ensureTreasuryAccount(EconomyConfigSnapshot currentConfig) {
        String name = currentConfig.treasuryAccountName();
        Optional<AccountRecord> existing = getAccount(TREASURY_ACCOUNT_ID);
        if (existing.isPresent()) {
            AccountRecord record = existing.get();
            if (!record.isSystemAccount()) {
                log.warning("Cannot use the treasury account: id " + TREASURY_ACCOUNT_ID
                        + " belongs to the non-system account '" + record.getLastKnownName() + "'.");
                return false;
            }
            if (!record.getLastKnownName().equals(name)) {
                RenameAccountStatus status = renameAccountDetailed(TREASURY_ACCOUNT_ID, name, true);
                if (status != RenameAccountStatus.RENAMED && status != RenameAccountStatus.UNCHANGED) {
                    log.warning("Could not rename the treasury account to '" + name + "': " + status
                            + ". Keeping '" + record.getLastKnownName() + "'.");
                    return true;
                }
            }
            return true;
        }

        CreateAccountStatus status = createAccountDetailed(TREASURY_ACCOUNT_ID, name, true);
        if (status != CreateAccountStatus.CREATED && status != CreateAccountStatus.ALREADY_EXISTS) {
            log.warning("Could not create the treasury account '" + name + "': " + status
                    + ". Pay tax will be burned until this is resolved.");
            return false;
        }
        if (!lazyAccountMode && !flushAccount(TREASURY_ACCOUNT_ID)) {
            log.warning("Treasury account was created but could not be written to storage yet.");
        }
        log.info("Treasury account ready: '" + name + "' (" + TREASURY_ACCOUNT_ID + ").");
        return true;
    }

    /** Updates name in memory; marks dirty so the new name is flushed to DB. */
    public boolean renameAccount(UUID id, String newName) {
        RenameAccountStatus status = renameAccountDetailed(id, newName);
        return status == RenameAccountStatus.RENAMED || status == RenameAccountStatus.UNCHANGED;
    }

    public RenameAccountStatus renameAccountDetailed(UUID id, String newName) {
        return renameAccountDetailed(id, newName, false);
    }

    private RenameAccountStatus renameAccountDetailed(UUID id, String newName, boolean allowSystemAccount) {
        String validatedName = sanitizeAccountName(newName);
        if (validatedName == null) {
            return RenameAccountStatus.INVALID_NAME;
        }

        AccountRenameEvent event;

        synchronized (persistenceLock) {
            AccountRecord record = getOrLoadLiveRecord(id);
            if (record == null) return RenameAccountStatus.NOT_FOUND;

            synchronized (record) {
                if (!hasLiveRecord(id, record)) {
                    return RenameAccountStatus.NOT_FOUND;
                }
                if (record.isSystemAccount() && !allowSystemAccount) {
                    return RenameAccountStatus.PROTECTED;
                }

                String oldName = record.getLastKnownName();
                if (oldName.equals(validatedName)) {
                    return RenameAccountStatus.UNCHANGED;
                }

                if (isNameClaimedByAnotherIncludingPersistence(id, validatedName)) {
                    return RenameAccountStatus.NAME_IN_USE;
                }

                event = new AccountRenameEvent(id, oldName, validatedName);
            }
        }

        eventDispatcher.dispatch(event);
        if (event.isCancelled()) {
            return RenameAccountStatus.CANCELLED;
        }

        synchronized (persistenceLock) {
            AccountRecord record = getOrLoadLiveRecord(id);
            if (record == null) return RenameAccountStatus.NOT_FOUND;

            synchronized (accountIdentityLock) {
                synchronized (record) {
                    if (!hasLiveRecord(id, record)) {
                        return RenameAccountStatus.NOT_FOUND;
                    }
                    if (record.isSystemAccount() && !allowSystemAccount) {
                        return RenameAccountStatus.PROTECTED;
                    }

                    String currentName = record.getLastKnownName();
                    if (currentName.equals(validatedName)) {
                        return RenameAccountStatus.UNCHANGED;
                    }

                    if (isNameClaimedByAnotherIncludingPersistence(id, validatedName)) {
                        return RenameAccountStatus.NAME_IN_USE;
                    }

                    boolean wasDirty = record.isDirty();
                    if (lazyAccountMode) {
                        try {
                            if (!repository.renameAccount(id, validatedName, System.currentTimeMillis())) {
                                return RenameAccountStatus.NAME_IN_USE;
                            }
                        } catch (SQLException e) {
                            throw new OpenEcoApiException("Failed to rename account", e);
                        }
                    }
                    if (!accountRegistry.rename(record, validatedName)) {
                        return RenameAccountStatus.NAME_IN_USE;
                    }
                    accountIdentityVersion.incrementAndGet();
                    if (lazyAccountMode && !wasDirty) record.clearDirty();
                }
                missingNames.remove(AccountRegistry.normalizeName(validatedName));
                markAllLeaderboardsDirty();
            }
        }
        eventDispatcher.dispatchNotification(new AccountRenamedEvent(id, event.getOldName(), validatedName));
        return RenameAccountStatus.RENAMED;
    }

    public boolean deleteAccount(UUID id) {
        return deleteAccountDetailed(id) == DeleteAccountStatus.DELETED;
    }

    public DeleteAccountStatus deleteAccountDetailed(UUID id) {
        return deleteAccountDetailed(id, false);
    }

    private DeleteAccountStatus deleteAccountDetailed(UUID id, boolean allowSystemAccount) {
        AccountDeleteEvent event;

        synchronized (persistenceLock) {
            AccountRecord record = getOrLoadLiveRecord(id);
            if (record == null) return DeleteAccountStatus.NOT_FOUND;

            synchronized (record) {
                if (!hasLiveRecord(id, record)) {
                    return DeleteAccountStatus.NOT_FOUND;
                }
                if (record.isSystemAccount() && !allowSystemAccount) {
                    return DeleteAccountStatus.PROTECTED;
                }
                event = new AccountDeleteEvent(id, record.getLastKnownName(), record.getBalance());
            }
        }

        eventDispatcher.dispatch(event);
        if (event.isCancelled()) {
            return DeleteAccountStatus.FAILED;
        }

        // flushLock serializes the destructive phase with autosave: without it, a flush that
        // snapshotted this record before it was removed could upsert the row after
        // repository.delete() and resurrect the deleted account.
        synchronized (flushLock) {
            synchronized (persistenceLock) {
                AccountRecord record = getOrLoadLiveRecord(id);
                if (record == null) return DeleteAccountStatus.NOT_FOUND;
                Long previousPayTime;

                synchronized (accountIdentityLock) {
                    synchronized (record) {
                        if (!hasLiveRecord(id, record)) {
                            return DeleteAccountStatus.NOT_FOUND;
                        }
                        if (record.isSystemAccount() && !allowSystemAccount) {
                            return DeleteAccountStatus.PROTECTED;
                        }
                        if (!accountRegistry.remove(id, record)) {
                            return DeleteAccountStatus.FAILED;
                        }
                        previousPayTime = lastPayTime.remove(id);
                    }

                    if (!transactionHistoryService.waitForDrain()) {
                        restoreDeletedAccount(id, record, previousPayTime);
                        return DeleteAccountStatus.FAILED;
                    }

                    try {
                        repository.delete(id);
                    } catch (SQLException e) {
                        restoreDeletedAccount(id, record, previousPayTime);
                        log.severe("Failed to delete account " + id + ": " + e.getMessage());
                        return DeleteAccountStatus.FAILED;
                    }
                    accountIdentityVersion.incrementAndGet();
                }
                markAllLeaderboardsDirty();
            }
        }
        // Dispatched outside persistenceLock: an off-main dispatch blocks for the primary
        // thread, and holding the lock while doing so can stall every login and account
        // creation behind it.
        eventDispatcher.dispatchNotification(new AccountDeletedEvent(id, event.getPlayerName(), event.getBalance()));
        return DeleteAccountStatus.DELETED;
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

    public BigDecimal getBalance(UUID id) {
        return getBalance(id, config.currencyId());
    }

    public BigDecimal getBalance(UUID id, String currencyId) {
        String resolvedCurrencyId = resolveCurrencyIdOrFallback(currencyId);
        try (AccountLease lease = acquireAccountLease(id)) {
            return lease == null ? BigDecimal.ZERO : lease.record().getBalance(resolvedCurrencyId);
        }
    }

    public boolean has(UUID id, BigDecimal amount) {
        return has(id, config.currencyId(), amount);
    }

    public boolean has(UUID id, String currencyId, BigDecimal amount) {
        if (amount.compareTo(BigDecimal.ZERO) < 0) {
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

        try (AccountLease lease = acquireAccountLease(id)) {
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
        // Balance mutations dispatch Bukkit events, so they must run on the dispatch thread:
        // acquiring the account monitors here and then blocking for that thread would invert
        // the lock order and freeze the server (see EventDispatcher#runOnDispatchThread).
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.deposit(id, currencyId, amount, source));
    }

    /**
     * Converts {@code debited} of one currency into {@code credited} of another on one account.
     * Both legs are applied together or not at all.
     */
    public ExchangeResult convertCurrency(UUID id, String fromCurrencyId, String toCurrencyId,
                                          BigDecimal debited, BigDecimal credited) {
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.convertCurrency(id, fromCurrencyId, toCurrencyId, debited, credited));
    }

    public EconomyOperationResponse withdraw(UUID id, BigDecimal amount) {
        return withdraw(id, config.currencyId(), amount);
    }

    public EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount) {
        return withdraw(id, currencyId, amount, null);
    }

    public EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount,
                                             @Nullable String source) {
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.withdraw(id, currencyId, amount, source));
    }

    public EconomyOperationResponse set(UUID id, BigDecimal amount) {
        return set(id, config.currencyId(), amount);
    }

    public EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount) {
        return set(id, currencyId, amount, null);
    }

    public EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount,
                                        @Nullable String source) {
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.set(id, currencyId, amount, source));
    }

    public EconomyOperationResponse reset(UUID id) {
        return reset(id, config.currencyId());
    }

    public EconomyOperationResponse reset(UUID id, String currencyId) {
        return reset(id, currencyId, null);
    }

    public EconomyOperationResponse reset(UUID id, String currencyId, @Nullable String source) {
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.reset(id, currencyId, source));
    }

    /**
     * Atomically transfers money from {@code fromId} to {@code toId}, applying
     * cooldown and tax according to config. Both accounts must already exist.
     */
    public PayResult pay(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return pay(fromId, toId, config.currencyId(), rawAmount);
    }

    public PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.pay(fromId, toId, currencyId, rawAmount));
    }

    /** Atomic peer transfer without pay cooldown, tax, or cancellable pay events. */
    public DirectTransferResult directTransfer(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return directTransfer(fromId, toId, config.currencyId(), rawAmount);
    }

    public DirectTransferResult directTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        return eventDispatcher.runOnDispatchThread(
                () -> economyOperations.directTransfer(fromId, toId, currencyId, rawAmount));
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

    public int countReceivedPayments(UUID playerId, long sinceMs) throws SQLException {
        return transactionHistoryService.countTransactions(
                playerId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null);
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
        try (AccountLease lease = acquireAccountLease(id)) {
            if (lease == null) return false;
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) return false;
                if (record.isSystemAccount()) return false;
                record.setFrozen(true);
                return true;
            }
        }
    }

    public boolean unfreezeAccount(UUID id) {
        try (AccountLease lease = acquireAccountLease(id)) {
            if (lease == null) return false;
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) return false;
                if (record.isSystemAccount()) return false;
                record.setFrozen(false);
                return true;
            }
        }
    }

    public boolean isFrozen(UUID id) {
        try (AccountLease lease = acquireAccountLease(id)) {
            return lease != null && lease.record().isFrozen();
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

    public String getCurrencyId() { return config.currencyId(); }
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
    public boolean isTreasuryTaxRoutingEnabled() { return config.taxDestination() == TaxDestination.TREASURY; }
    public String getTreasuryAccountName() { return config.treasuryAccountName(); }
    public @Nullable BigDecimal getPayConfirmAbove() { return config.payConfirmAbove(); }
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
    public long getBalTopCacheTtlMs() { return config.balTopCacheTtlMs(); }
    public int getBalTopPageSize() { return config.balTopPageSize(); }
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

    // ── Flush ─────────────────────────────────────────────────────────────────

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
        synchronized (flushLock) {
            List<AccountRecord> snapshots = collectDirtySnapshots();
            if (snapshots.isEmpty()) return true;

            if (!transactionHistoryService.waitForDrain()) {
                log.warning("Skipping balance flush because pending transaction writes did not drain in time.");
                markDirty(snapshots);
                return false;
            }

            List<AccountRecord> failed = persist(snapshots);
            if (!failed.isEmpty()) {
                markDirty(failed);
                return false;
            }
            return true;
        }
    }

    /** Snapshots every dirty record and clears its flag. Safe: no JDBC under the lock. */
    private List<AccountRecord> collectDirtySnapshots() {
        List<AccountRecord> snapshots = new ArrayList<>();
        synchronized (persistenceLock) {
            for (AccountRecord record : accountRegistry.liveRecords()) {
                if (!record.isDirty()) continue;
                AccountRecord snap;
                synchronized (record) {
                    if (!record.isDirty()) continue;
                    snap = record.snapshot();
                    record.clearDirty();
                }
                snapshots.add(snap);
            }
        }
        return snapshots;
    }

    /**
     * Writes the batch, degrading to per-record writes when the batch is rejected.
     *
     * @return the records that could not be written; empty when the batch succeeded
     */
    private List<AccountRecord> persist(List<AccountRecord> snapshots) {
        try {
            repository.upsertBatch(snapshots);
            snapshots.forEach(snapshot -> blockedAccounts.remove(snapshot.getId()));
            return List.of();
        } catch (SQLException batchFailure) {
            return persistIndividually(snapshots, batchFailure);
        }
    }

    private List<AccountRecord> persistIndividually(List<AccountRecord> snapshots, SQLException batchFailure) {
        List<AccountRecord> failed = new ArrayList<>();
        for (AccountRecord snapshot : snapshots) {
            try {
                repository.upsertBatch(List.of(snapshot));
                blockedAccounts.remove(snapshot.getId());
            } catch (SQLException single) {
                failed.add(snapshot);
                reportBlockedAccount(snapshot, single, batchFailure);
            }
        }
        return failed;
    }

    private void reportBlockedAccount(AccountRecord snapshot, SQLException cause, SQLException batchFailure) {
        if (!blockedAccounts.add(snapshot.getId())) return;
        log.severe("Economy account " + snapshot.getId() + " ('" + snapshot.getLastKnownName()
                + "') cannot be written to storage and will be retried on every autosave cycle.");
        log.severe("  cause       : " + cause.getMessage());
        log.severe("  batch cause : " + batchFailure.getMessage());
        log.severe("  remedy      : /eco set " + snapshot.getLastKnownName()
                + " <amount> to bring the value back into the supported range.");
    }

    private void markDirty(List<AccountRecord> snapshots) {
        for (AccountRecord snapshot : snapshots) {
            AccountRecord live = accountRegistry.getLiveRecord(snapshot.getId());
            if (live != null) live.markDirty();
        }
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
        try {
            flushAccountOrThrow(id);
            return true;
        } catch (OpenEcoApiException error) {
            log.warning("Cross-server flush failed for " + id + ": " + error.getMessage());
            return false;
        }
    }

    private RefreshStatus refreshForLogin(UUID id) {
        RefreshStatus status = RefreshStatus.FAILED;
        for (int attempt = 0; attempt < 3; attempt++) {
            status = refreshAccountOrThrow(id);
            if (status != RefreshStatus.DEFERRED_IN_USE && status != RefreshStatus.DEFERRED_DIRTY) {
                return status;
            }
            if (attempt < 2) {
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new OpenEcoApiException("Interrupted while waiting to refresh login account", error);
                }
            }
        }
        return status;
    }

    private void flushAccountOrThrow(UUID id) {
        // Waits for any in-flight flush: a clean flag may only mean another thread is still
        // writing this record, so "not dirty" is not proof that it reached storage.
        synchronized (flushLock) {
            flushAccountLocked(id);
        }
    }

    private void flushAccountLocked(UUID id) {
        synchronized (persistenceLock) {
            AccountRecord live = accountRegistry.getLiveRecord(id);
            if (live == null) return;
            AccountRecord snap;
            synchronized (live) {
                if (!live.isDirty()) return;
                snap = live.snapshot();
                live.clearDirty();
            }

            if (!transactionHistoryService.waitForDrain()) {
                log.warning("Skipping cross-server flush for " + id
                        + " because pending transaction writes did not drain in time.");
                AccountRecord current = accountRegistry.getLiveRecord(id);
                if (current != null) {
                    current.markDirty();
                }
                throw new OpenEcoApiException("Pending transaction writes did not drain in time");
            }

            try {
                repository.upsertBatch(List.of(snap));
            } catch (SQLException e) {
                AccountRecord current = accountRegistry.getLiveRecord(id);
                if (current != null) {
                    current.markDirty();
                }
                throw new OpenEcoApiException("Failed to flush account " + id, e);
            }
        }
    }

    /**
     * Re-reads a single account from the database and refreshes the in-memory record.
     * Intended for cross-server use: call async when a player connects from another server.
     */
    public RefreshStatus refreshAccount(UUID id) {
        try {
            return refreshAccountOrThrow(id);
        } catch (OpenEcoApiException error) {
            log.warning("Cross-server refresh failed for " + id + ": " + error.getMessage());
            return RefreshStatus.FAILED;
        }
    }

    private RefreshStatus refreshAccountOrThrow(UUID id) {
        // The DB read and the apply must be serialized with flushes: a flush clears the dirty
        // flag before it writes, so a refresh that read the pre-flush value would pass the
        // dirty check and silently overwrite the newer balance. flushLock gives the same
        // guarantee flushAccountOrThrow already relies on ("a clean flag is not proof that the
        // write reached storage").
        synchronized (flushLock) {
            return refreshAccountLocked(id);
        }
    }

    private RefreshStatus refreshAccountLocked(UUID id) {
        try {
            while (true) {
                long observedIdentityVersion = accountIdentityVersion.get();
                Optional<AccountRecord> fresh = repository.loadAccount(id);
                if (fresh.isEmpty()) {
                    synchronized (persistenceLock) {
                        synchronized (accountIdentityLock) {
                            if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                            AccountRecord live = accountRegistry.getLiveRecord(id);
                            if (live == null) return RefreshStatus.REMOTE_MISSING;
                            synchronized (live) {
                                if (live.isDirty()) {
                                    log.info("Cross-server deletion refresh deferred for " + id
                                            + " because the local account is dirty.");
                                    return RefreshStatus.DEFERRED_DIRTY;
                                }
                                if (accountRegistry.hasActiveLease(id)) {
                                    log.info("Cross-server deletion refresh deferred for " + id
                                            + " because the local account is in use.");
                                    return RefreshStatus.DEFERRED_IN_USE;
                                }
                                if (accountRegistry.remove(id, live)) {
                                    accountIdentityVersion.incrementAndGet();
                                    if (lazyCacheEnabled) missingAccounts.put(id, System.nanoTime());
                                    markAllLeaderboardsDirty();
                                }
                            }
                        }
                    }
                    return RefreshStatus.REMOTE_MISSING;
                }
                AccountRecord freshRecord = fresh.get();
                alignLoadedRecordCurrencies(freshRecord, config);

                synchronized (persistenceLock) {
                    synchronized (accountIdentityLock) {
                        if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                        AccountRecord live = accountRegistry.getLiveRecord(id);
                        if (live != null) {
                            synchronized (live) {
                                if (live.isDirty()) {
                                    log.info("Cross-server refresh skipped for " + id
                                            + " because the in-memory account is dirty.");
                                    return RefreshStatus.DEFERRED_DIRTY;
                                }
                                if (accountRegistry.hasActiveLease(id)) {
                                    log.info("Cross-server refresh skipped for " + id
                                            + " because the in-memory account is in use.");
                                    return RefreshStatus.DEFERRED_IN_USE;
                                }
                                if (!accountRegistry.refreshInPlace(freshRecord)) {
                                    logRefreshNameConflict(id, freshRecord);
                                    return RefreshStatus.NAME_CONFLICT;
                                }
                            }
                        } else if (!accountRegistry.refreshInPlace(freshRecord)) {
                            logRefreshNameConflict(id, freshRecord);
                            return RefreshStatus.NAME_CONFLICT;
                        }
                        accountIdentityVersion.incrementAndGet();
                    }
                }
                markAllLeaderboardsDirty();
                return RefreshStatus.REFRESHED;
            }
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to refresh account " + id, e);
        }
    }

    private void logRefreshNameConflict(UUID id, AccountRecord freshRecord) {
        log.warning("Cross-server refresh skipped for " + id
                + " because refreshed account name '" + freshRecord.getLastKnownName()
                + "' is already claimed by another in-memory account.");
    }

    public void shutdown() {
        shutdownExecutor(integrationExecutor);
        shutdownExecutor(accountLoader);
        transactionHistoryService.shutdown();
        flushDirty();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private @Nullable AccountRecord getOrLoadLiveRecord(UUID id) {
        AccountRecord cached = accountRegistry.getLiveRecord(id);
        if (cached != null || !lazyAccountMode) return cached;
        if (lazyCacheEnabled && isNegativeCached(missingAccounts, id)) return null;
        try {
            return loadAccountAsync(id).join().orElse(null);
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            throw new OpenEcoApiException("Failed to load account " + id, cause != null ? cause : e);
        }
    }

    private @Nullable AccountLease acquireAccountLease(UUID id) {
        while (true) {
            AccountRecord record = getOrLoadLiveRecord(id);
            if (record == null) return null;
            AccountLease lease = accountRegistry.tryAcquireLease(id, record);
            if (lease != null) return lease;
        }
    }

    private boolean isNameClaimedByAnotherIncludingPersistence(UUID id, String name) {
        if (accountRegistry.isNameClaimedByAnother(id, name)) {
            return true;
        }
        if (!lazyAccountMode) return false;
        try {
            return repository.isNameClaimedByAnother(id, AccountRegistry.normalizeName(name));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to validate account name", e);
        }
    }

    private void logTransaction(TransactionEntry entry) {
        transactionHistoryService.log(entry);
    }

    private boolean hasLiveRecord(UUID id, AccountRecord record) {
        return accountRegistry.isLive(id, record);
    }

    private void restoreDeletedAccount(UUID id, AccountRecord record, Long previousPayTime) {
        accountRegistry.restore(record);
        if (previousPayTime != null) {
            lastPayTime.put(id, previousPayTime);
        } else {
            lastPayTime.remove(id);
        }
        markAllLeaderboardsDirty();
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
    }

    public void maintainAccountCache() {
        if (!lazyAccountMode) return;
        int evicted;
        // Every path that clears a record's dirty flag runs under flushLock, so holding it
        // here means an evictable record was truly persisted; otherwise a flush that already
        // snapshotted the record could lose the write when the record leaves the registry.
        synchronized (flushLock) {
            synchronized (persistenceLock) {
                long expiry = lazyCacheEnabled ? lazyCacheExpireNanos : 0L;
                int maximumSize = lazyCacheEnabled ? lazyCacheMaximumSize : 0;
                evicted = accountRegistry.evict(expiry, maximumSize);
            }
        }
        long cutoff = System.nanoTime() - NEGATIVE_CACHE_TTL_NANOS;
        missingAccounts.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        missingNames.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        if (evicted > 0) log.fine("Evicted " + evicted + " inactive economy accounts from cache.");
    }

    private CompletableFuture<Optional<AccountRecord>> loadAccountAsync(UUID id) {
        AccountRecord cached = accountRegistry.getLiveRecord(id);
        if (cached != null) return CompletableFuture.completedFuture(Optional.of(cached));
        if (lazyCacheEnabled && isNegativeCached(missingAccounts, id)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        CompletableFuture<Optional<AccountRecord>> future = accountLoads.computeIfAbsent(id,
                ignored -> submit(accountLoader, () -> {
            while (true) {
                long observedIdentityVersion = accountIdentityVersion.get();
                try {
                    Optional<AccountRecord> loaded = repository.loadAccount(id);
                    synchronized (accountIdentityLock) {
                        AccountRecord live = accountRegistry.getLiveRecord(id);
                        if (live != null) return Optional.of(live);
                        if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                        if (loaded.isEmpty()) {
                            if (lazyCacheEnabled) missingAccounts.put(id, System.nanoTime());
                            return Optional.<AccountRecord>empty();
                        }
                        AccountRecord record = prepareLoadedRecord(loaded.get());
                        if (!accountRegistry.addLoaded(record)) {
                            return Optional.ofNullable(accountRegistry.getLiveRecord(id));
                        }
                        missingAccounts.remove(id);
                        missingNames.remove(AccountRegistry.normalizeName(record.getLastKnownName()));
                        return Optional.of(record);
                    }
                } catch (SQLException e) {
                    throw new CompletionException(e);
                }
            }
        }, "account load queue is full"));
        future.whenComplete((ignoredResult, ignoredError) -> accountLoads.remove(id, future));
        return future;
    }

    private static ExecutorService boundedExecutor(String threadName, int queueCapacity) {
        return new ThreadPoolExecutor(
                4,
                4,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, threadName);
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static <T> CompletableFuture<T> submit(
            ExecutorService executor, Supplier<T> supplier, String rejectionMessage) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    future.complete(supplier.get());
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException error) {
            future.completeExceptionally(new OpenEcoApiException(rejectionMessage, error));
        }
        return future;
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    private AccountRecord prepareLoadedRecord(AccountRecord record) throws SQLException {
        validateLoadedName(record);
        if (alignLoadedRecordCurrencies(record, config)) record.markDirty();
        return record;
    }

    private static <K> boolean isNegativeCached(ConcurrentHashMap<K, Long> cache, K key) {
        Long cachedAt = cache.get(key);
        if (cachedAt == null) return false;
        if (System.nanoTime() - cachedAt < NEGATIVE_CACHE_TTL_NANOS) return true;
        cache.remove(key, cachedAt);
        return false;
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

    private static String sanitizeAccountName(String name) {
        if (name == null) {
            return null;
        }

        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > AccountRecord.MAX_NAME_LENGTH) {
            return null;
        }
        return trimmed;
    }

    private static void validateLoadedName(AccountRecord record) throws SQLException {
        String sanitized = sanitizeAccountName(record.getLastKnownName());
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
