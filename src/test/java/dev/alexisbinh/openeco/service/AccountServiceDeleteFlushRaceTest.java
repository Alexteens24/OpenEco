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

import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flush snapshots a record (clearing its dirty flag) and only later writes the row.
 * A delete that slips into that window removes the row first, and the pending upsert then
 * resurrects the deleted account in storage. The flush lock must serialize both sides.
 */
class AccountServiceDeleteFlushRaceTest {

    @TempDir
    Path tempDir;

    @Test
    void deleteWaitsForAnInFlightFlushSoTheAccountIsNotResurrected() throws Exception {
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicBoolean armed = new AtomicBoolean();
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "delete-race") {
            @Override
            public void upsertBatch(Collection<AccountRecord> records) throws SQLException {
                if (armed.compareAndSet(true, false)) {
                    writeStarted.countDown();
                    try {
                        releaseWrite.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.upsertBatch(records);
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            AccountService service = newService(repository);
            UUID id = UUID.randomUUID();
            assertTrue(service.createAccount(id, "Player"));
            service.set(id, new BigDecimal("100.00"));
            assertTrue(service.flushDirty());

            service.set(id, new BigDecimal("150.00"));

            armed.set(true);
            Future<Boolean> bulk = pool.submit(service::flushDirty);
            assertTrue(writeStarted.await(5, TimeUnit.SECONDS), "bulk write must be in flight");

            Future<AccountService.DeleteAccountStatus> delete = pool.submit(() -> service.deleteAccountDetailed(id));
            assertThrows(TimeoutException.class, () -> delete.get(300, TimeUnit.MILLISECONDS),
                    "delete must wait for the in-flight flush instead of racing it");

            releaseWrite.countDown();
            assertTrue(bulk.get(5, TimeUnit.SECONDS));
            assertEquals(AccountService.DeleteAccountStatus.DELETED, delete.get(5, TimeUnit.SECONDS));
            assertTrue(repository.loadAccount(id).isEmpty(),
                    "the deleted account must not be resurrected by the flush");
            service.shutdown();
        } finally {
            releaseWrite.countDown();
            pool.shutdownNow();
            repository.close();
        }
    }

    private static AccountService newService(JdbcAccountRepository repository) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "openeco");
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.openeco.starting-balance", 0);
        config.set("currencies.definitions.openeco.max-balance", -1);
        config.set("pay.cooldown-seconds", 0);
        config.set("pay.tax-percent", 0);
        config.set("pay.min-amount", 0.01);
        config.set("baltop.refresh-interval-seconds", 30);
        config.set("history.retention-days", -1);
        return new AccountService(repository, Logger.getLogger("openeco-delete-race-test"), "openeco-test", config, event -> { });
    }
}
