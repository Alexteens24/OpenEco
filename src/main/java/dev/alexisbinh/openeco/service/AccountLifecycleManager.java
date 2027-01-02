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

import dev.alexisbinh.openeco.api.OpenEcoApiException;
import dev.alexisbinh.openeco.event.AccountCreateEvent;
import dev.alexisbinh.openeco.event.AccountDeleteEvent;
import dev.alexisbinh.openeco.event.AccountDeletedEvent;
import dev.alexisbinh.openeco.event.AccountRenameEvent;
import dev.alexisbinh.openeco.event.AccountRenamedEvent;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.storage.AccountRepository;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.AccountStateOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.Status;

import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Owns account creation, rename, deletion, and treasury provisioning while
 * maintaining lock ordering ({@code flushLock -> lifecycleLock -> persistenceLock -> accountIdentityLock -> record}).
 */
final class AccountLifecycleManager {

    private final AccountRepository repository;
    private final AccountRegistry accountRegistry;
    private final TransactionHistoryService transactionHistoryService;
    private final EventDispatcher eventDispatcher;
    private final Logger log;
    private final Object flushLock;
    private final Object lifecycleLock = new Object();
    private final Object persistenceLock;
    private final Object accountIdentityLock;
    private final AtomicLong accountIdentityVersion;
    private final LazyAccountLoader accountLoader;
    private final PaymentCooldowns cooldowns;
    private final Supplier<EconomyConfigSnapshot> configSupplier;
    private final BooleanSupplier lazyAccountModeSupplier;
    private final BooleanSupplier dbAuthoritativeSupplier;
    private final Runnable leaderboardDirtyMarker;
    private final Function<UUID, Optional<AccountRecord>> accountLookup;
    private final Predicate<UUID> accountFlusher;

    AccountLifecycleManager(AccountRepository repository,
                            AccountRegistry accountRegistry,
                            TransactionHistoryService transactionHistoryService,
                            EventDispatcher eventDispatcher,
                            Logger log,
                            Object flushLock,
                            Object persistenceLock,
                            Object accountIdentityLock,
                            AtomicLong accountIdentityVersion,
                            LazyAccountLoader accountLoader,
                            PaymentCooldowns cooldowns,
                            Supplier<EconomyConfigSnapshot> configSupplier,
                            BooleanSupplier lazyAccountModeSupplier,
                            Runnable leaderboardDirtyMarker,
                            Function<UUID, Optional<AccountRecord>> accountLookup,
                            Predicate<UUID> accountFlusher) {
        this(repository, accountRegistry, transactionHistoryService, eventDispatcher, log,
                flushLock, persistenceLock, accountIdentityLock, accountIdentityVersion, accountLoader,
                cooldowns, configSupplier, lazyAccountModeSupplier, () -> false,
                leaderboardDirtyMarker, accountLookup, accountFlusher);
    }

    AccountLifecycleManager(AccountRepository repository,
                            AccountRegistry accountRegistry,
                            TransactionHistoryService transactionHistoryService,
                            EventDispatcher eventDispatcher,
                            Logger log,
                            Object flushLock,
                            Object persistenceLock,
                            Object accountIdentityLock,
                            AtomicLong accountIdentityVersion,
                            LazyAccountLoader accountLoader,
                            PaymentCooldowns cooldowns,
                            Supplier<EconomyConfigSnapshot> configSupplier,
                            BooleanSupplier lazyAccountModeSupplier,
                            BooleanSupplier dbAuthoritativeSupplier,
                            Runnable leaderboardDirtyMarker,
                            Function<UUID, Optional<AccountRecord>> accountLookup,
                            Predicate<UUID> accountFlusher) {
        this.repository = repository;
        this.accountRegistry = accountRegistry;
        this.transactionHistoryService = transactionHistoryService;
        this.eventDispatcher = eventDispatcher;
        this.log = log;
        this.flushLock = flushLock;
        this.persistenceLock = persistenceLock;
        this.accountIdentityLock = accountIdentityLock;
        this.accountIdentityVersion = accountIdentityVersion;
        this.accountLoader = accountLoader;
        this.cooldowns = cooldowns;
        this.configSupplier = configSupplier;
        this.lazyAccountModeSupplier = lazyAccountModeSupplier;
        this.dbAuthoritativeSupplier = dbAuthoritativeSupplier;
        this.leaderboardDirtyMarker = leaderboardDirtyMarker;
        this.accountLookup = accountLookup;
        this.accountFlusher = accountFlusher;
    }

    AccountService.CreateAccountStatus createAccountDetailed(UUID id, String name) {
        return createAccountDetailed(id, name, false);
    }

    private AccountService.CreateAccountStatus createAccountDetailed(UUID id, String name, boolean systemAccount) {
        String validatedName = sanitizeAccountName(name);
        if (validatedName == null) {
            return AccountService.CreateAccountStatus.INVALID_NAME;
        }

        // DB-authoritative mutations read the row immediately, including for eager API-created accounts.
        boolean persistImmediately = lazyAccountModeSupplier.getAsBoolean() || dbAuthoritativeSupplier.getAsBoolean();
        AccountCreateEvent createdEvent;

        // Serialize create/rename/delete on lifecycleLock so lazy JDBC uniqueness checks and
        // insertAccount do not hold persistenceLock across storage I/O and stall flushes.
        synchronized (lifecycleLock) {
            if (accountLoader.getOrLoadLiveRecord(id) != null) {
                return AccountService.CreateAccountStatus.ALREADY_EXISTS;
            }
            if (isNameClaimedByAnotherIncludingPersistence(id, validatedName, persistImmediately)) {
                return AccountService.CreateAccountStatus.NAME_IN_USE;
            }
            EconomyConfigSnapshot currentConfig = configSupplier.get();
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
            if (persistImmediately) {
                try {
                    if (!repository.insertAccount(record.snapshot())) {
                        return AccountService.CreateAccountStatus.NAME_IN_USE;
                    }
                    record.markPersisted(record.getVersion());
                } catch (SQLException e) {
                    throw new OpenEcoApiException("Failed to create account", e);
                }
            } else {
                record.markDirty();
            }
            synchronized (persistenceLock) {
                synchronized (accountIdentityLock) {
                    if (persistImmediately && accountRegistry.getLiveRecord(id) != null) {
                        // A concurrent cold reader loaded the row we just inserted; keep the live
                        // instance so any concurrent in-memory updates on it are preserved.
                        accountIdentityVersion.incrementAndGet();
                    } else if (!accountRegistry.create(record)) {
                        return AccountService.CreateAccountStatus.NAME_IN_USE;
                    } else {
                        accountIdentityVersion.incrementAndGet();
                    }
                }
            }
            accountLoader.clearMissing(id, AccountRegistry.normalizeName(validatedName));
            leaderboardDirtyMarker.run();
            createdEvent = new AccountCreateEvent(id, validatedName, startingBalance);
        }

        eventDispatcher.dispatchNotification(createdEvent);
        return AccountService.CreateAccountStatus.CREATED;
    }

    /**
     * Creates the hidden treasury account and syncs its name with the config.
     *
     * @return true when tax can be routed to the treasury
     */
    boolean ensureTreasuryAccount() {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        if (!currentConfig.needsTreasury()) {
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
        Optional<AccountRecord> existing = accountLookup.apply(AccountService.TREASURY_ACCOUNT_ID);
        if (existing.isPresent()) {
            AccountRecord record = existing.get();
            if (!record.isSystemAccount()) {
                log.warning("Cannot use the treasury account: id " + AccountService.TREASURY_ACCOUNT_ID
                        + " belongs to the non-system account '" + record.getLastKnownName() + "'.");
                return false;
            }
            if (!record.getLastKnownName().equals(name)) {
                AccountService.RenameAccountStatus status =
                        renameAccountDetailed(AccountService.TREASURY_ACCOUNT_ID, name, true);
                if (status != AccountService.RenameAccountStatus.RENAMED
                        && status != AccountService.RenameAccountStatus.UNCHANGED) {
                    log.warning("Could not rename the treasury account to '" + name + "': " + status
                            + ". Keeping '" + record.getLastKnownName() + "'.");
                    return true;
                }
            }
            return true;
        }

        AccountService.CreateAccountStatus status =
                createAccountDetailed(AccountService.TREASURY_ACCOUNT_ID, name, true);
        if (status != AccountService.CreateAccountStatus.CREATED
                && status != AccountService.CreateAccountStatus.ALREADY_EXISTS) {
            log.warning("Could not create the treasury account '" + name + "': " + status
                    + ". Pay tax will be burned until this is resolved.");
            return false;
        }
        if (!lazyAccountModeSupplier.getAsBoolean() && !accountFlusher.test(AccountService.TREASURY_ACCOUNT_ID)) {
            log.warning("Treasury account was created but could not be written to storage yet.");
        }
        log.info("Treasury account ready: '" + name + "' (" + AccountService.TREASURY_ACCOUNT_ID + ").");
        return true;
    }

    AccountService.RenameAccountStatus renameAccountDetailed(UUID id, String newName) {
        return renameAccountDetailed(id, newName, false);
    }

    private AccountService.RenameAccountStatus renameAccountDetailed(UUID id, String newName, boolean allowSystemAccount) {
        String validatedName = sanitizeAccountName(newName);
        if (validatedName == null) {
            return AccountService.RenameAccountStatus.INVALID_NAME;
        }

        boolean lazyMode = lazyAccountModeSupplier.getAsBoolean();
        AccountRenameEvent event;

        synchronized (lifecycleLock) {
            AccountRecord record = accountLoader.getOrLoadLiveRecord(id);
            if (record == null) {
                return AccountService.RenameAccountStatus.NOT_FOUND;
            }

            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) {
                    return AccountService.RenameAccountStatus.NOT_FOUND;
                }
                if (record.isSystemAccount() && !allowSystemAccount) {
                    return AccountService.RenameAccountStatus.PROTECTED;
                }

                String oldName = record.getLastKnownName();
                if (oldName.equals(validatedName)) {
                    return AccountService.RenameAccountStatus.UNCHANGED;
                }

                if (isNameClaimedByAnotherIncludingPersistence(id, validatedName, lazyMode)) {
                    return AccountService.RenameAccountStatus.NAME_IN_USE;
                }

                event = new AccountRenameEvent(id, oldName, validatedName);
            }
        }

        eventDispatcher.dispatch(event);
        if (event.isCancelled()) {
            return AccountService.RenameAccountStatus.CANCELLED;
        }

        if (dbAuthoritativeSupplier.getAsBoolean()) {
            long now = System.currentTimeMillis();
            AccountStateOutcome outcome;
            try {
                outcome = repository.executeRename(id, validatedName, allowSystemAccount, now);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to rename account", e);
            }
            if (!outcome.isSuccess()) {
                return switch (outcome.status()) {
                    case ACCOUNT_NOT_FOUND -> AccountService.RenameAccountStatus.NOT_FOUND;
                    case PROTECTED -> AccountService.RenameAccountStatus.PROTECTED;
                    case UNCHANGED -> AccountService.RenameAccountStatus.UNCHANGED;
                    case NAME_IN_USE -> AccountService.RenameAccountStatus.NAME_IN_USE;
                    default -> AccountService.RenameAccountStatus.CANCELLED;
                };
            }
            AccountRecord live = accountRegistry.preparePartialUpdate(id, outcome.newVersion());
            synchronized (persistenceLock) {
                synchronized (accountIdentityLock) {
                    if (live != null && accountRegistry.isLive(id, live)) {
                        synchronized (live) {
                            if (outcome.newVersion() > live.getVersion() && accountRegistry.rename(live, validatedName)) {
                                live.applyCommittedName(validatedName, outcome.newVersion(), outcome.updatedAt());
                            }
                        }
                    }
                    accountIdentityVersion.incrementAndGet();
                    accountLoader.clearMissingName(AccountRegistry.normalizeName(validatedName));
                    leaderboardDirtyMarker.run();
                }
            }
            eventDispatcher.dispatchNotification(new AccountRenamedEvent(id, event.getOldName(), validatedName));
            return AccountService.RenameAccountStatus.RENAMED;
        }

        // flushLock serializes rename + clearDirty against flushDirty(), preserving
        // flushLock -> lifecycleLock -> persistenceLock order just like deleteAccountDetailed().
        synchronized (flushLock) {
            synchronized (lifecycleLock) {
                synchronized (persistenceLock) {
                AccountRecord record = accountLoader.getOrLoadLiveRecord(id);
                if (record == null) {
                    return AccountService.RenameAccountStatus.NOT_FOUND;
                }

                synchronized (accountIdentityLock) {
                    synchronized (record) {
                        if (!accountRegistry.isLive(id, record)) {
                            return AccountService.RenameAccountStatus.NOT_FOUND;
                        }
                        if (record.isSystemAccount() && !allowSystemAccount) {
                            return AccountService.RenameAccountStatus.PROTECTED;
                        }

                        String currentName = record.getLastKnownName();
                        if (currentName.equals(validatedName)) {
                            return AccountService.RenameAccountStatus.UNCHANGED;
                        }

                        if (isNameClaimedByAnotherIncludingPersistence(id, validatedName, lazyMode)) {
                            return AccountService.RenameAccountStatus.NAME_IN_USE;
                        }

                        boolean wasDirty = record.isDirty();
                        if (lazyMode) {
                            try {
                                if (!repository.renameAccount(id, validatedName, System.currentTimeMillis())) {
                                    return AccountService.RenameAccountStatus.NAME_IN_USE;
                                }
                            } catch (SQLException e) {
                                throw new OpenEcoApiException("Failed to rename account", e);
                            }
                        }
                        if (!accountRegistry.rename(record, validatedName)) {
                            return AccountService.RenameAccountStatus.NAME_IN_USE;
                        }
                        accountIdentityVersion.incrementAndGet();
                        if (lazyMode && !wasDirty) {
                            record.clearDirty();
                        }
                    }
                    accountLoader.clearMissingName(AccountRegistry.normalizeName(validatedName));
                    leaderboardDirtyMarker.run();
                }
            }
        }
        }
        eventDispatcher.dispatchNotification(new AccountRenamedEvent(id, event.getOldName(), validatedName));
        return AccountService.RenameAccountStatus.RENAMED;
    }

    AccountService.DeleteAccountStatus deleteAccountDetailed(UUID id) {
        return deleteAccountDetailed(id, null);
    }

    AccountService.DeleteAccountStatus deleteAccountDetailed(UUID id, @Nullable AccountRecord expected) {
        AccountDeleteEvent event;
        boolean allowSystemAccount = false;

        synchronized (lifecycleLock) {
            AccountRecord record = accountLoader.getOrLoadLiveRecord(id);
            if (record == null) {
                return AccountService.DeleteAccountStatus.NOT_FOUND;
            }

            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) {
                    return AccountService.DeleteAccountStatus.NOT_FOUND;
                }
                if (record.isSystemAccount() && !allowSystemAccount) {
                    return AccountService.DeleteAccountStatus.PROTECTED;
                }
                event = new AccountDeleteEvent(id, record.getLastKnownName(), record.getBalance());
            }
        }

        eventDispatcher.dispatch(event);
        if (event.isCancelled()) {
            return AccountService.DeleteAccountStatus.FAILED;
        }

        if (dbAuthoritativeSupplier.getAsBoolean()) {
            AccountStateOutcome outcome;
            try {
                outcome = repository.executeDelete(id, allowSystemAccount, expected);
            } catch (SQLException e) {
                log.severe("Failed to delete account " + id + ": " + e.getMessage());
                return AccountService.DeleteAccountStatus.FAILED;
            }
            if (!outcome.isSuccess()) {
                return switch (outcome.status()) {
                    case ACCOUNT_NOT_FOUND -> AccountService.DeleteAccountStatus.NOT_FOUND;
                    case PROTECTED -> AccountService.DeleteAccountStatus.PROTECTED;
                    case CONFLICT -> AccountService.DeleteAccountStatus.CHANGED;
                    default -> AccountService.DeleteAccountStatus.FAILED;
                };
            }
            synchronized (persistenceLock) {
                synchronized (accountIdentityLock) {
                    AccountRecord live = accountRegistry.getLiveRecord(id);
                    if (live != null) {
                        accountRegistry.remove(id, live);
                    }
                    cooldowns.remove(id);
                    accountIdentityVersion.incrementAndGet();
                }
                leaderboardDirtyMarker.run();
            }
            eventDispatcher.dispatchNotification(new AccountDeletedEvent(id, event.getPlayerName(), event.getBalance()));
            return AccountService.DeleteAccountStatus.DELETED;
        }

        // flushLock serializes the destructive phase with autosave: without it, a flush that
        // snapshotted this record before it was removed could upsert the row after
        // repository.delete() and resurrect the deleted account.
        synchronized (flushLock) {
            synchronized (lifecycleLock) {
                synchronized (persistenceLock) {
                AccountRecord record = accountLoader.getOrLoadLiveRecord(id);
                if (record == null) {
                    return AccountService.DeleteAccountStatus.NOT_FOUND;
                }
                synchronized (accountIdentityLock) {
                    synchronized (record) {
                        if (!accountRegistry.isLive(id, record)) {
                            return AccountService.DeleteAccountStatus.NOT_FOUND;
                        }
                        if (record.isSystemAccount() && !allowSystemAccount) {
                            return AccountService.DeleteAccountStatus.PROTECTED;
                        }
                        if (expected != null && (record.getCreatedAt() != expected.getCreatedAt()
                                || !record.getLastKnownName().equals(expected.getLastKnownName())
                                || record.isFrozen() != expected.isFrozen()
                                || record.isPayBlocked() != expected.isPayBlocked()
                                || !record.getBalancesSnapshot().equals(expected.getBalancesSnapshot()))) {
                            return AccountService.DeleteAccountStatus.CHANGED;
                        }
                        if (!accountRegistry.remove(id, record)) {
                            return AccountService.DeleteAccountStatus.FAILED;
                        }
                    }

                    if (!transactionHistoryService.waitForDrain()) {
                        restoreDeletedAccount(record);
                        return AccountService.DeleteAccountStatus.FAILED;
                    }

                    try {
                        repository.delete(id);
                    } catch (SQLException e) {
                        restoreDeletedAccount(record);
                        log.severe("Failed to delete account " + id + ": " + e.getMessage());
                        return AccountService.DeleteAccountStatus.FAILED;
                    }
                    cooldowns.remove(id);
                    accountIdentityVersion.incrementAndGet();
                }
                leaderboardDirtyMarker.run();
            }
        }
        }
        // Dispatched outside persistenceLock: an off-main dispatch blocks for the primary
        // thread, and holding the lock while doing so can stall every login and account
        // creation behind it.
        eventDispatcher.dispatchNotification(new AccountDeletedEvent(id, event.getPlayerName(), event.getBalance()));
        return AccountService.DeleteAccountStatus.DELETED;
    }

    private boolean isNameClaimedByAnotherIncludingPersistence(UUID id, String name, boolean checkStorage) {
        if (accountRegistry.isNameClaimedByAnother(id, name)) {
            return true;
        }
        if (!checkStorage) {
            return false;
        }
        try {
            return repository.isNameClaimedByAnother(id, AccountRegistry.normalizeName(name));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to validate account name", e);
        }
    }

    private void restoreDeletedAccount(AccountRecord record) {
        accountRegistry.restore(record);
        leaderboardDirtyMarker.run();
    }

    static String sanitizeAccountName(String name) {
        if (name == null) {
            return null;
        }

        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > AccountRecord.MAX_NAME_LENGTH) {
            return null;
        }
        return trimmed;
    }
}
