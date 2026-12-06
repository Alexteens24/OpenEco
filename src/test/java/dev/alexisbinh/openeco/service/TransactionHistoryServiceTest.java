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
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransactionHistoryServiceTest {

    @Test
    void pruneOldTransactionsRunsInBoundedChunksAndYieldsToWaitForDrain() throws Exception {
        CountDownLatch firstBatchStarted = new CountDownLatch(1);
        CountDownLatch allowSecondBatch = new CountDownLatch(1);
        AtomicInteger remainingToPrune = new AtomicInteger(250);
        AtomicInteger pruneBatches = new AtomicInteger();

        TransactionRepository repository = new TransactionRepository() {
            @Override
            public void insertTransaction(TransactionEntry entry) {
            }

            @Override
            public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset) {
                return List.of();
            }

            @Override
            public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
                    @Nullable TransactionType type, long fromMs, long toMs, @Nullable String currencyId) {
                return List.of();
            }

            @Override
            public int countTransactions(UUID targetId) {
                return 0;
            }

            @Override
            public int countTransactions(UUID targetId, @Nullable TransactionType type,
                    long fromMs, long toMs, @Nullable String currencyId) {
                return 0;
            }

            @Override
            public int pruneTransactions(long cutoffMs) throws SQLException {
                return pruneTransactionsBatch(cutoffMs, Integer.MAX_VALUE);
            }

            @Override
            public int pruneTransactionsBatch(long cutoffMs, int batchSize) {
                int batch = pruneBatches.incrementAndGet();
                if (batch == 1) {
                    firstBatchStarted.countDown();
                } else if (batch == 2) {
                    try {
                        allowSecondBatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                int before = remainingToPrune.get();
                if (before <= 0) {
                    return 0;
                }
                int removed = Math.min(100, before);
                remainingToPrune.addAndGet(-removed);
                return removed;
            }
        };

        TransactionHistoryService service = new TransactionHistoryService(
                repository, "tx-prune-test", Logger.getLogger("tx-prune-test"));
        try {
            service.pruneOldTransactions(30);
            assertTrue(firstBatchStarted.await(5, TimeUnit.SECONDS));

            // Allow chunk 2 to wait only after drain has interleaved if queued before chunk 2?
            // Once chunk 1 finishes, chunk 2 runs before waitForDrain, then releases waitForDrain
            // cleanly BEFORE chunks 3 and 4 execute!
            allowSecondBatch.countDown();
            assertTrue(service.waitForDrain());
            assertTrue(service.waitForDrain());
            service.shutdown();
            assertEquals(0, remainingToPrune.get());
            assertTrue(pruneBatches.get() >= 3);
        } finally {
            allowSecondBatch.countDown();
            service.shutdown();
        }
    }

    @Test
    void paginationOffsetClampsNegativePagesAndPreventsIntOverflow() throws Exception {
        java.util.List<Integer> capturedOffsets = new java.util.ArrayList<>();
        TransactionRepository repository = new TransactionRepository() {
            @Override
            public void insertTransaction(TransactionEntry entry) { }

            @Override
            public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset) {
                capturedOffsets.add(offset);
                return List.of();
            }

            @Override
            public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
                    @Nullable TransactionType type, long fromMs, long toMs, @Nullable String currencyId) {
                capturedOffsets.add(offset);
                return List.of();
            }

            @Override
            public int countTransactions(UUID targetId) {
                return 0;
            }

            @Override
            public int countTransactions(UUID targetId, @Nullable TransactionType type, long fromMs, long toMs,
                    @Nullable String currencyId) {
                return 0;
            }

            @Override
            public int pruneTransactions(long cutoffMs) {
                return 0;
            }
        };

        TransactionHistoryService service = new TransactionHistoryService(
                repository, "tx-offset-test", Logger.getLogger("tx-offset-test"));
        try {
            UUID id = UUID.randomUUID();
            service.getTransactions(id, -3, 20);
            service.getTransactions(id, Integer.MAX_VALUE, 20);
            service.getTransactions(id, Integer.MAX_VALUE, 20, "openeco");
            assertEquals(List.of(0, Integer.MAX_VALUE, Integer.MAX_VALUE), capturedOffsets);
        } finally {
            service.shutdown();
        }
    }
}
