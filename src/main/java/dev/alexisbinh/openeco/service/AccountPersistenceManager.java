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
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.OptimisticBatchResult;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * Serializes bulk and single-account flushes to storage under {@code flushLock -> persistenceLock}
 * and isolates unwritable records so one bad balance never blocks healthy writes.
 */
final class AccountPersistenceManager {

    private final AccountRepository repository;
    private final AccountRegistry accountRegistry;
    private final TransactionHistoryService transactionHistoryService;
    private final Logger log;
    private final Object flushLock;
    private final Object persistenceLock;
    private final BooleanSupplier optimisticFlushSupplier;
    private final Set<UUID> blockedAccounts = ConcurrentHashMap.newKeySet();

    AccountPersistenceManager(AccountRepository repository,
                              AccountRegistry accountRegistry,
                              TransactionHistoryService transactionHistoryService,
                              Logger log,
                              Object flushLock,
                              Object persistenceLock) {
        this(repository, accountRegistry, transactionHistoryService, log, flushLock, persistenceLock, () -> false);
    }

    AccountPersistenceManager(AccountRepository repository,
                              AccountRegistry accountRegistry,
                              TransactionHistoryService transactionHistoryService,
                              Logger log,
                              Object flushLock,
                              Object persistenceLock,
                              BooleanSupplier optimisticFlushSupplier) {
        this.repository = repository;
        this.accountRegistry = accountRegistry;
        this.transactionHistoryService = transactionHistoryService;
        this.log = log;
        this.flushLock = flushLock;
        this.persistenceLock = persistenceLock;
        this.optimisticFlushSupplier = optimisticFlushSupplier;
    }

    boolean flushDirty() {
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

    boolean flushAccount(UUID id) {
        try {
            flushAccountOrThrow(id);
            return true;
        } catch (OpenEcoApiException error) {
            log.warning("Cross-server flush failed for " + id + ": " + error.getMessage());
            return false;
        }
    }

    void flushAccountOrThrow(UUID id) {
        // Waits for any in-flight flush: a clean flag may only mean another thread is still
        // writing this record, so "not dirty" is not proof that it reached storage.
        synchronized (flushLock) {
            flushAccountLocked(id);
        }
    }

    private void flushAccountLocked(UUID id) {
        AccountRecord snap;
        synchronized (persistenceLock) {
            AccountRecord live = accountRegistry.getLiveRecord(id);
            if (live == null) return;
            synchronized (live) {
                if (!live.isDirty()) return;
                snap = live.snapshot();
                live.clearDirty();
            }
        }

        if (!transactionHistoryService.waitForDrain()) {
            log.warning("Skipping cross-server flush for " + id
                    + " because pending transaction writes did not drain in time.");
            markDirty(id);
            throw new OpenEcoApiException("Pending transaction writes did not drain in time");
        }

        try {
            if (optimisticFlushSupplier.getAsBoolean()) {
                OptimisticBatchResult result = repository.upsertBatchOptimistic(List.of(snap));
                applyCommittedVersions(result.committedVersions());
                if (!result.conflictedIds().isEmpty()) {
                    log.warning("Skipped stale snapshot flush for " + id
                            + " due to a newer remote version in storage.");
                }
            } else {
                repository.upsertBatch(List.of(snap));
            }
            blockedAccounts.remove(id);
        } catch (SQLException e) {
            markDirty(id);
            throw new OpenEcoApiException("Failed to flush account " + id, e);
        }
    }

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

    private List<AccountRecord> persist(List<AccountRecord> snapshots) {
        try {
            if (optimisticFlushSupplier.getAsBoolean()) {
                OptimisticBatchResult result = repository.upsertBatchOptimistic(snapshots);
                applyCommittedVersions(result.committedVersions());
                if (!result.conflictedIds().isEmpty()) {
                    log.warning("Skipped stale snapshot flush for " + result.conflictedIds().size()
                            + " account(s) due to newer remote versions in storage: " + result.conflictedIds());
                }
                snapshots.forEach(snapshot -> blockedAccounts.remove(snapshot.getId()));
                return List.of();
            }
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
                if (optimisticFlushSupplier.getAsBoolean()) {
                    OptimisticBatchResult result = repository.upsertBatchOptimistic(List.of(snapshot));
                    applyCommittedVersions(result.committedVersions());
                    if (!result.conflictedIds().isEmpty()) {
                        log.warning("Skipped stale snapshot flush for " + snapshot.getId()
                                + " due to a newer remote version in storage.");
                    }
                } else {
                    repository.upsertBatch(List.of(snapshot));
                }
                blockedAccounts.remove(snapshot.getId());
            } catch (SQLException single) {
                failed.add(snapshot);
                reportBlockedAccount(snapshot, single, batchFailure);
            }
        }
        return failed;
    }

    private void applyCommittedVersions(Map<UUID, Long> committedVersions) {
        for (Map.Entry<UUID, Long> entry : committedVersions.entrySet()) {
            AccountRecord live = accountRegistry.getLiveRecord(entry.getKey());
            if (live != null) {
                // Atomic monotonic check under live's monitor: ignores a stale flush version if a
                // concurrent DB-authoritative mutation already advanced live.version.
                live.markPersisted(entry.getValue());
            }
        }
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
            markDirty(snapshot.getId());
        }
    }

    private void markDirty(UUID id) {
        AccountRecord live = accountRegistry.getLiveRecord(id);
        if (live != null) live.markDirty();
    }
}
