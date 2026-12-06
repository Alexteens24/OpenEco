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

import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.storage.TransactionRepository;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

final class TransactionHistoryService {

    private static final int PRUNE_BATCH_SIZE = 1_000;

    private final TransactionRepository repository;
    private final Logger log;
    private final ExecutorService transactionExecutor;
    private final AtomicBoolean shuttingDown = new AtomicBoolean();

    TransactionHistoryService(TransactionRepository repository, String threadNamePrefix, Logger log) {
        this.repository = repository;
        this.log = log;
        this.transactionExecutor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, threadNamePrefix + "-transactions");
            thread.setDaemon(true);
            return thread;
        });
    }

    void log(TransactionEntry entry) {
        if (shuttingDown.get()) {
            insert(entry);
            return;
        }

        try {
            transactionExecutor.execute(() -> insert(entry));
        } catch (RejectedExecutionException e) {
            insert(entry);
        }
    }

    List<TransactionEntry> getTransactions(UUID playerId, int page, int pageSize) throws SQLException {
        return repository.getTransactions(playerId, pageSize, pageOffset(page, pageSize));
    }

    List<TransactionEntry> getTransactions(UUID playerId, int page, int pageSize,
            String currencyId) throws SQLException {
        return repository.getTransactions(playerId, pageSize, pageOffset(page, pageSize), currencyId);
    }

    List<TransactionEntry> getTransactions(UUID playerId, int page, int pageSize,
            @Nullable TransactionType type, long fromMs, long toMs) throws SQLException {
        return repository.getTransactions(playerId, pageSize, pageOffset(page, pageSize), type, fromMs, toMs);
    }

    List<TransactionEntry> getTransactions(UUID playerId, int page, int pageSize,
            @Nullable TransactionType type, long fromMs, long toMs,
            String currencyId) throws SQLException {
        return repository.getTransactions(playerId, pageSize, pageOffset(page, pageSize), type, fromMs, toMs, currencyId);
    }

    private static int pageOffset(int page, int pageSize) {
        if (page <= 1 || pageSize <= 0) {
            return 0;
        }
        long raw = (long) (page - 1) * pageSize;
        return raw >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
    }

    int countTransactions(UUID playerId) throws SQLException {
        return repository.countTransactions(playerId);
    }

    int countTransactions(UUID playerId, String currencyId) throws SQLException {
        return repository.countTransactions(playerId, currencyId);
    }

    int countTransactions(UUID playerId, @Nullable TransactionType type,
            long fromMs, long toMs) throws SQLException {
        return repository.countTransactions(playerId, type, fromMs, toMs);
    }

    int countTransactions(UUID playerId, @Nullable TransactionType type,
            long fromMs, long toMs, String currencyId) throws SQLException {
        return repository.countTransactions(playerId, type, fromMs, toMs, currencyId);
    }

    /**
     * Submits bounded prune chunks to the transaction executor so pending writes and
     * {@link #waitForDrain()} can interleave between chunks instead of stalling on one huge delete.
     *
     * @param retentionDays must be > 0
     */
    void pruneOldTransactions(int retentionDays) {
        if (shuttingDown.get()) return;
        long cutoffMs = System.currentTimeMillis() - (long) retentionDays * 86_400_000L;
        schedulePruneBatch(cutoffMs, retentionDays, new AtomicInteger());
    }

    private void schedulePruneBatch(long cutoffMs, int retentionDays, AtomicInteger totalDeleted) {
        if (shuttingDown.get()) return;
        try {
            transactionExecutor.execute(() -> {
                try {
                    int deleted = repository.pruneTransactionsBatch(cutoffMs, PRUNE_BATCH_SIZE);
                    int accumulated = totalDeleted.addAndGet(deleted);
                    if (deleted > 0 && !shuttingDown.get()) {
                        schedulePruneBatch(cutoffMs, retentionDays, totalDeleted);
                    } else if (accumulated > 0) {
                        log.info("Pruned " + accumulated + " transaction(s) older than " + retentionDays + " day(s).");
                    }
                } catch (SQLException e) {
                    log.warning("Failed to prune transaction history: " + e.getMessage());
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Executor already shut down; skip pruning.
        }
    }

    boolean waitForDrain() {
        CompletableFuture<Void> barrier = new CompletableFuture<>();
        try {
            transactionExecutor.execute(() -> barrier.complete(null));
            barrier.get(10, TimeUnit.SECONDS);
            return true;
        } catch (RejectedExecutionException e) {
            return shuttingDown.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warning("Interrupted while waiting for pending transaction writes.");
            return false;
        } catch (ExecutionException | TimeoutException e) {
            log.warning("Failed to wait for pending transaction writes: " + e.getMessage());
            return false;
        }
    }

    void shutdown() {
        if (!shuttingDown.compareAndSet(false, true)) {
            return;
        }

        transactionExecutor.shutdown();
        try {
            if (!transactionExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warning("Timed out waiting for pending transaction writes. Forcing shutdown.");
                transactionExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warning("Interrupted while waiting for pending transaction writes.");
            transactionExecutor.shutdownNow();
        }
    }

    private void insert(TransactionEntry entry) {
        try {
            repository.insertTransaction(entry);
        } catch (SQLException e) {
            log.warning("Failed to log transaction: " + e.getMessage());
        }
    }
}