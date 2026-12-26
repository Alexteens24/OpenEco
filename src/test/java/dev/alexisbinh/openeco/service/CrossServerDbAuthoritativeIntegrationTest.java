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

import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.OptimisticBatchResult;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrossServerDbAuthoritativeIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void reproIssue102StaleCrossServerWritesNeverLoseUpdates() throws Exception {
        String dbFile = tempDir.resolve("cross-repro").toString();
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a",
                dbAuthoritativeConfig(false), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b",
                dbAuthoritativeConfig(false), event -> {});
        try {
            UUID payerId = UUID.randomUUID();
            UUID targetId = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(payerId, "Payer"));
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(targetId, "Target"));
            assertTrue(serverA.deposit(payerId, "openeco", new BigDecimal("100.00")).transactionSuccess());

            // Pre-warm stale balance 0.00 in server B's RAM cache.
            assertEquals(0, serverB.getBalance(targetId, "openeco").compareTo(BigDecimal.ZERO));

            // 1. Server A pays Target 10.00 -> DB has Target = 10.00
            assertTrue(serverA.pay(payerId, targetId, "openeco", new BigDecimal("10.00")).isSuccess());
            // 2. Server B (stale RAM = 0.00) gives Target 5.00 -> DB MUST end at 15.00 (not 5.00)
            assertTrue(serverB.deposit(targetId, "openeco", new BigDecimal("5.00")).transactionSuccess());
            // 3. Server A (stale RAM = 10.00) pays Target 1.00 -> DB MUST end at 16.00 (not 11.00)
            assertTrue(serverA.pay(payerId, targetId, "openeco", new BigDecimal("1.00")).isSuccess());

            BigDecimal persistedTarget = repoA.loadAccount(targetId).orElseThrow().getBalance("openeco");
            BigDecimal persistedPayer = repoA.loadAccount(payerId).orElseThrow().getBalance("openeco");
            assertEquals(0, persistedTarget.compareTo(new BigDecimal("16.00")),
                    "expected 16.00 but got " + persistedTarget);
            assertEquals(0, persistedPayer.compareTo(new BigDecimal("89.00")),
                    "expected 89.00 but got " + persistedPayer);
            assertEquals(3, repoA.getTransactions(targetId, 10, 0).size());
        } finally {
            serverA.shutdown();
            serverB.shutdown();
            repoA.close();
            repoB.close();
        }
    }

    @Test
    void concurrentPayWithTreasuryDeltaAndReverseTransfersConserveMoney() throws Exception {
        String dbFile = tempDir.resolve("cross-concurrent").toString();
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a",
                dbAuthoritativeConfig(true), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b",
                dbAuthoritativeConfig(true), event -> {});
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            assertTrue(serverA.ensureTreasuryAccount());
            UUID alice = UUID.randomUUID();
            UUID bob = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(alice, "Alice"));
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(bob, "Bob"));
            assertTrue(serverA.deposit(alice, "openeco", new BigDecimal("1000.00")).transactionSuccess());
            assertTrue(serverA.deposit(bob, "openeco", new BigDecimal("1000.00")).transactionSuccess());

            // Warm both accounts in both caches.
            serverA.getBalance(alice, "openeco");
            serverA.getBalance(bob, "openeco");
            serverB.getBalance(alice, "openeco");
            serverB.getBalance(bob, "openeco");

            int iterations = 25;
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> runPays(start, serverA, alice, bob, iterations)));
            futures.add(pool.submit(() -> runPays(start, serverB, bob, alice, iterations)));
            futures.add(pool.submit(() -> runPays(start, serverA, bob, alice, iterations)));
            futures.add(pool.submit(() -> runPays(start, serverB, alice, bob, iterations)));
            start.countDown();

            int succeeded = 0;
            for (Future<Integer> future : futures) {
                succeeded += future.get(30, TimeUnit.SECONDS);
            }
            assertEquals(iterations * 4, succeeded);

            BigDecimal aliceBal = repoA.loadAccount(alice).orElseThrow().getBalance("openeco");
            BigDecimal bobBal = repoA.loadAccount(bob).orElseThrow().getBalance("openeco");
            BigDecimal treasuryBal = repoA.loadAccount(AccountService.TREASURY_ACCOUNT_ID)
                    .orElseThrow().getBalance("openeco");
            BigDecimal expectedTreasury = new BigDecimal("1.00").multiply(BigDecimal.valueOf(succeeded));
            assertEquals(0, treasuryBal.compareTo(expectedTreasury),
                    "expected treasury=" + expectedTreasury + " got=" + treasuryBal);
            assertEquals(0, aliceBal.add(bobBal).add(treasuryBal).compareTo(new BigDecimal("2000.00")),
                    "conservation failed: alice=" + aliceBal + " bob=" + bobBal + " treasury=" + treasuryBal);
            assertEquals(succeeded, repoA.getTransactions(AccountService.TREASURY_ACCOUNT_ID, 200, 0).size());
        } finally {
            pool.shutdownNow();
            serverA.shutdown();
            serverB.shutdown();
            repoA.close();
            repoB.close();
        }
    }

    @Test
    void multiCurrencyUpdateDoesNotDropOtherCurrencyAddedByOtherServer() throws Exception {
        String dbFile = tempDir.resolve("cross-multicurrency").toString();
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a",
                dbAuthoritativeConfig(false), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b",
                dbAuthoritativeConfig(false), event -> {});
        try {
            UUID id = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(id, "Multi"));
            serverB.getBalance(id, "openeco"); // stale cache on B without gems row

            assertTrue(serverA.deposit(id, "gems", new BigDecimal("7")).transactionSuccess());
            assertTrue(serverB.deposit(id, "openeco", new BigDecimal("25.00")).transactionSuccess());

            AccountRecord reloaded = repoA.loadAccount(id).orElseThrow();
            assertEquals(0, reloaded.getBalance("gems").compareTo(new BigDecimal("7")));
            assertEquals(0, reloaded.getBalance("openeco").compareTo(new BigDecimal("25.00")));
        } finally {
            serverA.shutdown();
            serverB.shutdown();
            repoA.close();
            repoB.close();
        }
    }

    @Test
    void freezeDeleteOptimisticFlushAndQuitEvictionBehaveCorrectly() throws Exception {
        String dbFile = tempDir.resolve("cross-lifecycle").toString();
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a",
                dbAuthoritativeConfig(false), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b",
                dbAuthoritativeConfig(false), event -> {});
        try {
            UUID id = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(id, "FrozenUser"));
            AccountRecord staleSnapshot = repoB.loadAccount(id).orElseThrow();

            assertTrue(serverA.freezeAccount(id));
            assertFalse(serverB.deposit(id, "openeco", new BigDecimal("10.00")).transactionSuccess());

            // Optimistic flush with stale version must report conflict and not overwrite frozen/version.
            staleSnapshot.setBalance("openeco", new BigDecimal("999.00"));
            OptimisticBatchResult conflictResult = repoB.upsertBatchOptimistic(List.of(staleSnapshot));
            assertTrue(conflictResult.conflictedIds().contains(id));
            assertTrue(repoA.loadAccount(id).orElseThrow().isFrozen());
            assertEquals(0, repoA.loadAccount(id).orElseThrow().getBalance("openeco").compareTo(BigDecimal.ZERO));

            // Evict clean cached record on quit.
            serverB.getBalance(id, "openeco");
            assertTrue(serverB.isAccountNameCached("FrozenUser"));
            serverB.markAccountOffline(id);
            assertTrue(serverB.evictAccountIfClean(id));
            assertFalse(serverB.isAccountNameCached("FrozenUser"));

            // Delete on A prevents subsequent deposit on B from resurrecting the account.
            assertTrue(serverA.deleteAccount(id));
            assertFalse(serverB.deposit(id, "openeco", new BigDecimal("5.00")).transactionSuccess());
            assertTrue(repoA.loadAccount(id).isEmpty());
        } finally {
            serverA.shutdown();
            serverB.shutdown();
            repoA.close();
            repoB.close();
        }
    }

    @Test
    void preEventCancellationPreventsDatabaseWrite() throws Exception {
        String dbFile = tempDir.resolve("cross-cancel").toString();
        JdbcAccountRepository repo = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        EventDispatcher cancellingDispatcher = new EventDispatcher() {
            @Override
            public void dispatch(org.bukkit.event.Event event) {
                if (event instanceof BalanceChangeEvent change) {
                    change.setCancelled(true);
                }
            }
        };
        AccountService service = new AccountService(repo, Logger.getLogger("Cancel"), "cancel",
                dbAuthoritativeConfig(false), cancellingDispatcher);
        try {
            UUID id = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, service.createAccountDetailed(id, "Veto"));
            assertFalse(service.deposit(id, "openeco", new BigDecimal("50.00")).transactionSuccess());
            assertEquals(0, repo.loadAccount(id).orElseThrow().getBalance("openeco").compareTo(BigDecimal.ZERO));
            assertEquals(0, repo.loadAccount(id).orElseThrow().getVersion());
        } finally {
            service.shutdown();
            repo.close();
        }
    }

    @Test
    void configRejectsDbAuthoritativeWithoutCrossServerEnabledAndOnReloadChange() throws Exception {
        String dbFile = tempDir.resolve("cross-cfg").toString();
        JdbcAccountRepository repo = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        try {
            YamlConfiguration invalid = dbAuthoritativeConfig(false);
            invalid.set("cross-server.enabled", false);
            assertThrows(IllegalArgumentException.class,
                    () -> new AccountService(repo, Logger.getLogger("Cfg"), "cfg", invalid, event -> {}));

            AccountService service = new AccountService(repo, Logger.getLogger("Cfg"), "cfg",
                    dbAuthoritativeConfig(false), event -> {});
            try {
                YamlConfiguration changedMode = dbAuthoritativeConfig(false);
                changedMode.set("cross-server.write-mode", "handoff");
                assertThrows(IllegalArgumentException.class, () -> service.reloadConfig(changedMode));
            } finally {
                service.shutdown();
            }
        } finally {
            repo.close();
        }
    }

    @Test
    void optimisticFlushDoesNotRegressNewerCommittedVersion() {
        UUID id = UUID.randomUUID();
        AccountRecord live = new AccountRecord(
                id, "Alice", "openeco", java.util.Map.of("openeco", new BigDecimal("10.00")), 1L, 1L);
        live.markPersisted(1L);
        live.markDirty();

        AccountRegistry registry = new AccountRegistry();
        assertTrue(registry.create(live));

        dev.alexisbinh.openeco.storage.AccountRepository stubRepo =
                new dev.alexisbinh.openeco.storage.AccountRepository() {
                    @Override
                    public void loadBatches(int batchSize, AccountBatchConsumer consumer) {}

                    @Override
                    public java.util.Optional<AccountRecord> loadAccount(UUID accountId) {
                        return java.util.Optional.empty();
                    }

                    @Override
                    public void upsertBatch(java.util.Collection<AccountRecord> records) {}

                    @Override
                    public OptimisticBatchResult upsertBatchOptimistic(java.util.Collection<AccountRecord> records) {
                        // Simulate a concurrent DB-authoritative mutation committing version 3
                        // between this flush's DB commit (version 2) and applyCommittedVersions().
                        assertTrue(live.applyCommittedBalance("openeco", new BigDecimal("25.00"), 3L, 30L));
                        return new OptimisticBatchResult(java.util.Map.of(id, 2L), java.util.Set.of());
                    }

                    @Override
                    public void delete(UUID accountId) {}

                    @Override
                    public void close() {}

                    @Override
                    public void insertTransaction(dev.alexisbinh.openeco.model.TransactionEntry entry) {}

                    @Override
                    public List<dev.alexisbinh.openeco.model.TransactionEntry> getTransactions(
                            UUID targetId, int limit, int offset) {
                        return List.of();
                    }

                    @Override
                    public List<dev.alexisbinh.openeco.model.TransactionEntry> getTransactions(
                            UUID targetId, int limit, int offset,
                            dev.alexisbinh.openeco.model.TransactionType type,
                            long fromMs, long toMs, String currencyId) {
                        return List.of();
                    }

                    @Override
                    public int countTransactions(UUID targetId) {
                        return 0;
                    }

                    @Override
                    public int countTransactions(UUID targetId,
                                                 dev.alexisbinh.openeco.model.TransactionType type,
                                                 long fromMs, long toMs, String currencyId) {
                        return 0;
                    }

                    @Override
                    public int pruneTransactions(long cutoffMs) {
                        return 0;
                    }
                };

        TransactionHistoryService history = new TransactionHistoryService(stubRepo, "test-ver", Logger.getLogger("Ver"));
        AccountPersistenceManager manager = new AccountPersistenceManager(
                stubRepo, registry, history, Logger.getLogger("Ver"), new Object(), new Object(), () -> true);
        try {
            assertTrue(manager.flushAccount(id));
            assertEquals(3L, live.getVersion(), "stale flush version 2 must not regress version 3");
            assertEquals(0, live.getBalance("openeco").compareTo(new BigDecimal("25.00")));
            assertFalse(live.isDirty());
        } finally {
            history.shutdown();
        }
    }

    @Test
    void defaultRepositoryUpsertBatchOptimisticThrowsUnsupported() {
        dev.alexisbinh.openeco.storage.AccountRepository minimalRepo =
                new dev.alexisbinh.openeco.storage.AccountRepository() {
                    @Override public void loadBatches(int batchSize, AccountBatchConsumer consumer) {}
                    @Override public java.util.Optional<AccountRecord> loadAccount(UUID id) { return java.util.Optional.empty(); }
                    @Override public void upsertBatch(java.util.Collection<AccountRecord> records) {}
                    @Override public void delete(UUID accountId) {}
                    @Override public void close() {}
                    @Override public void insertTransaction(dev.alexisbinh.openeco.model.TransactionEntry entry) {}
                    @Override public List<dev.alexisbinh.openeco.model.TransactionEntry> getTransactions(UUID t, int l, int o) { return List.of(); }
                    @Override public List<dev.alexisbinh.openeco.model.TransactionEntry> getTransactions(UUID t, int l, int o, dev.alexisbinh.openeco.model.TransactionType type, long f, long to, String c) { return List.of(); }
                    @Override public int countTransactions(UUID t) { return 0; }
                    @Override public int countTransactions(UUID t, dev.alexisbinh.openeco.model.TransactionType type, long f, long to, String c) { return 0; }
                    @Override public int pruneTransactions(long cutoffMs) { return 0; }
                };
        assertThrows(UnsupportedOperationException.class, () -> minimalRepo.upsertBatchOptimistic(List.of()));
    }

    @Test
    void overwriteIfNotStaleGuardsAgainstVersionRegressionAndDirtyState() {
        UUID id = UUID.randomUUID();
        AccountRecord live = new AccountRecord(
                id, "Alice", "openeco", java.util.Map.of("openeco", new BigDecimal("25.00")), 1L, 20L);
        live.markPersisted(3L);

        AccountRecord older = new AccountRecord(
                id, "OldAlice", "openeco", java.util.Map.of("openeco", new BigDecimal("10.00")), 1L, 10L);
        older.markPersisted(2L);
        assertFalse(live.overwriteIfNotStale(older));
        assertEquals(3L, live.getVersion());
        assertEquals("Alice", live.getLastKnownName());
        assertEquals(0, live.getBalance("openeco").compareTo(new BigDecimal("25.00")));

        AccountRecord newer = new AccountRecord(
                id, "NewAlice", "openeco", java.util.Map.of("openeco", new BigDecimal("40.00")), 1L, 40L);
        newer.markPersisted(4L);
        live.markDirty();
        assertFalse(live.overwriteIfNotStale(newer), "dirty record must not be overwritten");
        live.clearDirty();
        assertTrue(live.overwriteIfNotStale(newer));
        assertEquals(4L, live.getVersion());
        assertEquals("NewAlice", live.getLastKnownName());
        assertEquals(0, live.getBalance("openeco").compareTo(new BigDecimal("40.00")));
    }

    @Test
    void payBlockedSyncsAndBlocksPayAcrossDbAuthoritativeServersAndPreservesInSnapshots() throws Exception {
        String dbFile = tempDir.resolve("cross-paytoggle").toString();
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a",
                dbAuthoritativeConfig(false), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b",
                dbAuthoritativeConfig(false), event -> {});
        try {
            UUID payer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(payer, "Payer"));
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(target, "Target"));
            assertTrue(serverA.deposit(payer, "openeco", new BigDecimal("50.00")).transactionSuccess());

            // Pre-warm target cache on server B with pay_blocked = false.
            assertFalse(serverB.isPayBlocked(target));

            // Server A blocks incoming /pay; server B must observe it in the DB transaction.
            assertTrue(serverA.setPayBlocked(target, true));
            assertEquals(PayResult.Status.RECEIVER_BLOCKED,
                    serverB.pay(payer, target, "openeco", new BigDecimal("10.00"), false).getStatus());
            assertTrue(serverB.pay(payer, target, "openeco", new BigDecimal("10.00"), true).isSuccess());
            assertTrue(serverB.deposit(target, "openeco", new BigDecimal("5.00")).transactionSuccess());

            // Snapshot / overwriteFrom / overwriteIfNotStale preserve payBlocked.
            AccountRecord fromDb = repoA.loadAccount(target).orElseThrow();
            assertTrue(fromDb.isPayBlocked());
            assertTrue(fromDb.snapshot().isPayBlocked());
            AccountRecord copy = new AccountRecord(target, "Target", BigDecimal.ZERO, 1L, 1L);
            copy.overwriteFrom(fromDb);
            assertTrue(copy.isPayBlocked());
            AccountRecord targetLive = new AccountRecord(target, "Target", BigDecimal.ZERO, 1L, 1L);
            assertTrue(targetLive.overwriteIfNotStale(fromDb));
            assertTrue(targetLive.isPayBlocked());

            // Toggle on server B reads fresh DB state (true -> false).
            assertEquals(java.util.Optional.of(false), serverB.togglePayBlocked(target));
            assertTrue(serverA.pay(payer, target, "openeco", new BigDecimal("5.00"), false).isSuccess());
        } finally {
            serverA.shutdown();
            serverB.shutdown();
            repoA.close();
            repoB.close();
        }
    }

    @Test
    void previewTransferReadsFreshDbStateAndOnlinePollingRefreshesRemoteWritesRenamesAndTreasury() throws Exception {
        String dbFile = tempDir.resolve("cross-stale-reads").toString();
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a",
                dbAuthoritativeConfig(true), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b",
                dbAuthoritativeConfig(true), event -> {});
        try {
            assertTrue(serverA.ensureTreasuryAccount());
            UUID payer = UUID.randomUUID();
            UUID receiver = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(payer, "PayerA"));
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(receiver, "RecvB"));
            assertTrue(serverA.deposit(payer, "openeco", new BigDecimal("100.00")).transactionSuccess());

            // Pre-warm receiver and treasury on server B at 0.00 and mark receiver online.
            assertEquals(0, serverB.getBalance(receiver, "openeco").compareTo(BigDecimal.ZERO));
            assertEquals(0, serverB.getTreasuryBalance("openeco").compareTo(BigDecimal.ZERO));
            serverB.markAccountOnline(receiver);

            // Server A sends 10 (9 received, 1 tax) and /eco give 5 -> DB has 14.00 for receiver, 1.00 treasury.
            assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
            assertTrue(serverA.deposit(receiver, "openeco", new BigDecimal("5.00")).transactionSuccess());

            // Before poll: server B RAM is still stale (0.00).
            assertEquals(0, serverB.getBalance(receiver, "openeco").compareTo(BigDecimal.ZERO));

            // previewTransfer MUST read fresh from DB so /pay with confirm-above does not fail with INSUFFICIENT_FUNDS.
            var preview = serverB.previewTransfer(receiver, payer, "openeco", new BigDecimal("12.00"), false);
            assertEquals(dev.alexisbinh.openeco.api.TransferPreviewResult.Status.ALLOWED, preview.status());
            assertEquals(0, serverB.getBalance(receiver, "openeco").compareTo(new BigDecimal("14.00")));

            // Rename + another taxed pay on server A, then online poll on server B picks up both + treasury.
            assertEquals(AccountService.RenameAccountStatus.RENAMED, serverA.renameAccountDetailed(receiver, "RecvRenamed"));
            assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
            assertTrue(serverB.refreshOnlineAccountsFromStorage() >= 2);
            assertEquals(0, serverB.getBalance(receiver, "openeco").compareTo(new BigDecimal("23.00")));
            assertEquals(0, serverB.getTreasuryBalance("openeco").compareTo(new BigDecimal("2.00")));
            assertTrue(serverB.findByName("RecvRenamed").isPresent());
            assertEquals(0, serverB.refreshOnlineAccountsFromStorage(), "steady-state poll should reload nothing");

            // Remote deletion removes the clean persisted record from server B on poll.
            assertTrue(serverA.deleteAccount(receiver));
            serverB.refreshOnlineAccountsFromStorage();
            assertTrue(serverB.findByName("RecvRenamed").isEmpty());
        } finally {
            serverA.shutdown();
            serverB.shutdown();
            repoA.close();
            repoB.close();
        }
    }

    @Test
    void configRejectsNegativeRefreshInterval() throws Exception {
        String dbFile = tempDir.resolve("cross-poll-cfg").toString();
        JdbcAccountRepository repo = new JdbcAccountRepository(DatabaseDialect.H2, "", dbFile, "openeco");
        try {
            YamlConfiguration invalid = dbAuthoritativeConfig(false);
            invalid.set("cross-server.refresh-interval-seconds", -1);
            assertThrows(IllegalArgumentException.class,
                    () -> new AccountService(repo, Logger.getLogger("PollCfg"), "poll-cfg", invalid, event -> {}));
        } finally {
            repo.close();
        }
    }

    private static int runPays(CountDownLatch start, AccountService service,
                               UUID from, UUID to, int count) throws InterruptedException {
        start.await();
        int ok = 0;
        for (int i = 0; i < count; i++) {
            PayResult res = service.pay(from, to, "openeco", new BigDecimal("10.00"));
            if (res.isSuccess()) {
                ok++;
            }
        }
        return ok;
    }

    private static YamlConfiguration dbAuthoritativeConfig(boolean treasuryTax) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "openeco");
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.openeco.starting-balance", 0.0);
        config.set("currencies.definitions.openeco.max-balance", -1.0);
        config.set("currencies.definitions.gems.name-singular", "Gem");
        config.set("currencies.definitions.gems.name-plural", "Gems");
        config.set("currencies.definitions.gems.decimal-digits", 0);
        config.set("currencies.definitions.gems.starting-balance", 0.0);
        config.set("currencies.definitions.gems.max-balance", -1.0);
        config.set("account-loading.mode", "lazy");
        config.set("account-loading.lazy.cache.enabled", true);
        config.set("account-loading.lazy.cache.maximum-size", 1000);
        config.set("account-loading.lazy.cache.expire-after-access-minutes", 30);
        config.set("cross-server.enabled", true);
        config.set("cross-server.write-mode", "db-authoritative");
        config.set("pay.tax-percent", treasuryTax ? 10.0 : 0.0);
        config.set("pay.tax-destination", treasuryTax ? "treasury" : "burn");
        config.set("pay.treasury-account-name", "Server-Treasury");
        config.set("pay.min-amount", 0.01);
        return config;
    }
}
