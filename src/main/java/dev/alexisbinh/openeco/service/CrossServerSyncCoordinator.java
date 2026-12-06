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
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.storage.AccountRepository;

import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Coordinates cross-server storage refreshes and login account preparation under
 * {@code flushLock -> persistenceLock -> accountIdentityLock -> record monitor}.
 */
final class CrossServerSyncCoordinator {

    private final AccountRepository repository;
    private final AccountRegistry accountRegistry;
    private final Logger log;
    private final Object flushLock;
    private final Object persistenceLock;
    private final Object accountIdentityLock;
    private final AtomicLong accountIdentityVersion;
    private final LazyAccountLoader accountLoader;
    private final AccountPersistenceManager persistenceManager;
    private final BooleanSupplier crossServerEnabledSupplier;
    private final BooleanSupplier lazyAccountModeSupplier;
    private final Consumer<AccountRecord> currencyAligner;
    private final Runnable leaderboardDirtyMarker;
    private final Function<UUID, Optional<AccountRecord>> accountLookup;
    private final BiFunction<UUID, String, AccountService.CreateAccountStatus> accountCreator;
    private final BiFunction<UUID, String, AccountService.RenameAccountStatus> accountRenamer;
    private final Function<UUID, Optional<AccountService.AccountPin>> accountPinner;

    CrossServerSyncCoordinator(AccountRepository repository,
                               AccountRegistry accountRegistry,
                               Logger log,
                               Object flushLock,
                               Object persistenceLock,
                               Object accountIdentityLock,
                               AtomicLong accountIdentityVersion,
                               LazyAccountLoader accountLoader,
                               AccountPersistenceManager persistenceManager,
                               BooleanSupplier crossServerEnabledSupplier,
                               BooleanSupplier lazyAccountModeSupplier,
                               Consumer<AccountRecord> currencyAligner,
                               Runnable leaderboardDirtyMarker,
                               Function<UUID, Optional<AccountRecord>> accountLookup,
                               BiFunction<UUID, String, AccountService.CreateAccountStatus> accountCreator,
                               BiFunction<UUID, String, AccountService.RenameAccountStatus> accountRenamer,
                               Function<UUID, Optional<AccountService.AccountPin>> accountPinner) {
        this.repository = repository;
        this.accountRegistry = accountRegistry;
        this.log = log;
        this.flushLock = flushLock;
        this.persistenceLock = persistenceLock;
        this.accountIdentityLock = accountIdentityLock;
        this.accountIdentityVersion = accountIdentityVersion;
        this.accountLoader = accountLoader;
        this.persistenceManager = persistenceManager;
        this.crossServerEnabledSupplier = crossServerEnabledSupplier;
        this.lazyAccountModeSupplier = lazyAccountModeSupplier;
        this.currencyAligner = currencyAligner;
        this.leaderboardDirtyMarker = leaderboardDirtyMarker;
        this.accountLookup = accountLookup;
        this.accountCreator = accountCreator;
        this.accountRenamer = accountRenamer;
        this.accountPinner = accountPinner;
    }

    AccountService.PreparedLoginAccount prepareLoginAccount(UUID id, String name) {
        if (crossServerEnabledSupplier.getAsBoolean()) {
            AccountService.RefreshStatus refreshStatus = refreshForLogin(id);
            if (refreshStatus == AccountService.RefreshStatus.DEFERRED_IN_USE) {
                throw new AccountService.LoginPreparationException(
                        AccountService.LoginFailureReason.DEFERRED_IN_USE,
                        "Cross-server account refresh did not complete: " + refreshStatus);
            }
            if (refreshStatus == AccountService.RefreshStatus.DEFERRED_DIRTY) {
                throw new AccountService.LoginPreparationException(
                        AccountService.LoginFailureReason.DEFERRED_DIRTY,
                        "Cross-server account refresh did not complete: " + refreshStatus);
            }
            if (refreshStatus == AccountService.RefreshStatus.NAME_CONFLICT) {
                throw new AccountService.LoginPreparationException(
                        AccountService.LoginFailureReason.NAME_CONFLICT,
                        "Cross-server account refresh did not complete: " + refreshStatus);
            }
        }

        Optional<AccountRecord> existing = accountLookup.apply(id);
        AccountService.LoginAccountStatus status = AccountService.LoginAccountStatus.READY;
        if (existing.isEmpty()) {
            createOrThrowForLogin(id, name, "Could not create account for login: ");
        } else if (!existing.get().getLastKnownName().equals(name)) {
            AccountService.RenameAccountStatus renamed = accountRenamer.apply(id, name);
            if (renamed == AccountService.RenameAccountStatus.NOT_FOUND) {
                createOrThrowForLogin(id, name, "Could not restore account for login: ");
            } else if (renamed != AccountService.RenameAccountStatus.RENAMED
                    && renamed != AccountService.RenameAccountStatus.UNCHANGED) {
                status = AccountService.LoginAccountStatus.READY_WITH_STALE_NAME;
                log.warning("Keeping the previous economy account name for " + id
                        + " because login rename returned " + renamed + '.');
            }
        }

        AccountService.AccountPin pin = accountPinner.apply(id)
                .orElseThrow(() -> new AccountService.LoginPreparationException(
                        AccountService.LoginFailureReason.STORAGE_ERROR,
                        "Economy account disappeared during login preparation"));
        try {
            if (!lazyAccountModeSupplier.getAsBoolean()) {
                persistenceManager.flushAccountOrThrow(id);
            }
            return new AccountService.PreparedLoginAccount(status, pin);
        } catch (RuntimeException error) {
            pin.close();
            throw error;
        }
    }

    AccountService.RefreshStatus refreshAccount(UUID id) {
        try {
            return refreshAccountOrThrow(id);
        } catch (OpenEcoApiException error) {
            log.warning("Cross-server refresh failed for " + id + ": " + error.getMessage());
            return AccountService.RefreshStatus.FAILED;
        }
    }

    private void createOrThrowForLogin(UUID id, String name, String messagePrefix) {
        AccountService.CreateAccountStatus created = accountCreator.apply(id, name);
        if (created == AccountService.CreateAccountStatus.NAME_IN_USE) {
            throw new AccountService.LoginPreparationException(
                    AccountService.LoginFailureReason.NAME_CONFLICT, messagePrefix + created);
        }
        if (created != AccountService.CreateAccountStatus.CREATED
                && created != AccountService.CreateAccountStatus.ALREADY_EXISTS) {
            throw new AccountService.LoginPreparationException(
                    AccountService.LoginFailureReason.STORAGE_ERROR, messagePrefix + created);
        }
    }

    private AccountService.RefreshStatus refreshForLogin(UUID id) {
        AccountService.RefreshStatus status = AccountService.RefreshStatus.FAILED;
        for (int attempt = 0; attempt < 3; attempt++) {
            status = refreshAccountOrThrow(id);
            if (status != AccountService.RefreshStatus.DEFERRED_IN_USE
                    && status != AccountService.RefreshStatus.DEFERRED_DIRTY) {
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

    private AccountService.RefreshStatus refreshAccountOrThrow(UUID id) {
        // The DB read and the apply must be serialized with flushes: a flush clears the dirty
        // flag before it writes, so a refresh that read the pre-flush value would pass the
        // dirty check and silently overwrite the newer balance. flushLock gives the same
        // guarantee flushAccountOrThrow already relies on ("a clean flag is not proof that the
        // write reached storage").
        synchronized (flushLock) {
            return refreshAccountLocked(id);
        }
    }

    private AccountService.RefreshStatus refreshAccountLocked(UUID id) {
        try {
            while (true) {
                long observedIdentityVersion = accountIdentityVersion.get();
                Optional<AccountRecord> fresh = repository.loadAccount(id);
                if (fresh.isEmpty()) {
                    synchronized (persistenceLock) {
                        synchronized (accountIdentityLock) {
                            if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                            AccountRecord live = accountRegistry.getLiveRecord(id);
                            if (live == null) return AccountService.RefreshStatus.REMOTE_MISSING;
                            synchronized (live) {
                                if (live.isDirty()) {
                                    log.info("Cross-server deletion refresh deferred for " + id
                                            + " because the local account is dirty.");
                                    return AccountService.RefreshStatus.DEFERRED_DIRTY;
                                }
                                if (accountRegistry.hasActiveLease(id)) {
                                    log.info("Cross-server deletion refresh deferred for " + id
                                            + " because the local account is in use.");
                                    return AccountService.RefreshStatus.DEFERRED_IN_USE;
                                }
                                if (accountRegistry.remove(id, live)) {
                                    accountIdentityVersion.incrementAndGet();
                                    accountLoader.markAccountMissingIfCaching(id);
                                    leaderboardDirtyMarker.run();
                                }
                            }
                        }
                    }
                    return AccountService.RefreshStatus.REMOTE_MISSING;
                }
                AccountRecord freshRecord = fresh.get();
                currencyAligner.accept(freshRecord);

                synchronized (persistenceLock) {
                    synchronized (accountIdentityLock) {
                        if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                        AccountRecord live = accountRegistry.getLiveRecord(id);
                        if (live != null) {
                            synchronized (live) {
                                if (live.isDirty()) {
                                    log.info("Cross-server refresh skipped for " + id
                                            + " because the in-memory account is dirty.");
                                    return AccountService.RefreshStatus.DEFERRED_DIRTY;
                                }
                                if (accountRegistry.hasActiveLease(id)) {
                                    log.info("Cross-server refresh skipped for " + id
                                            + " because the in-memory account is in use.");
                                    return AccountService.RefreshStatus.DEFERRED_IN_USE;
                                }
                                if (!accountRegistry.refreshInPlace(freshRecord)) {
                                    logRefreshNameConflict(id, freshRecord);
                                    return AccountService.RefreshStatus.NAME_CONFLICT;
                                }
                            }
                        } else if (!accountRegistry.refreshInPlace(freshRecord)) {
                            logRefreshNameConflict(id, freshRecord);
                            return AccountService.RefreshStatus.NAME_CONFLICT;
                        }
                        accountIdentityVersion.incrementAndGet();
                    }
                }
                leaderboardDirtyMarker.run();
                return AccountService.RefreshStatus.REFRESHED;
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
}
