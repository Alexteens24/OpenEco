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

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.api.OpenEcoApiImpl;
import dev.alexisbinh.openeco.command.PayCommand;
import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.event.PayEvent;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.OptimisticBatchResult;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CrossServerDbAuthoritativeIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void eagerCreationIsImmediatelyAvailableToDatabaseMutations() throws Exception {
        var repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "eager");
        var config = dbAuthoritativeConfig(false);
        config.set("account-loading.mode", "eager");
        var service = new AccountService(repo, Logger.getLogger("eager"), "eager", config, event -> {});
        try {
            service.loadAll();
            var api = new OpenEcoApiImpl(service);
            UUID id = UUID.randomUUID();
            assertTrue(api.ensureAccount(id, "NewPlayer").isSuccess());
            assertTrue(api.setBalance(id, "openeco", BigDecimal.TEN).isSuccess());
            assertEquals(0, repo.loadAccount(id).orElseThrow().getBalance().compareTo(BigDecimal.TEN));
            assertFalse(service.getAccount(id).orElseThrow().isDirty());
        } finally {
            service.shutdown();
            repo.close();
        }
    }

    @Test
    void partialCommitsRefreshSkippedVersionsEvenWithoutPolling() throws Exception {
        var repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "gaps");
        var remote = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "gaps");
        var config = dbAuthoritativeConfig(false);
        config.set("cross-server.refresh-interval-seconds", 0);
        UUID id = UUID.randomUUID();
        var b = new AccountService(remote, Logger.getLogger("B"), "b", config, event -> {});
        var a = new AccountService(repo, Logger.getLogger("A"), "a", config, event -> {
            if (event instanceof BalanceChangeEvent) {
                // Force an unrelated write between the preview read and the local commit.
                assertTrue(b.deposit(id, "gems", BigDecimal.ONE).transactionSuccess());
            }
        });
        try {
            assertTrue(a.createAccount(id, "User"));
            assertTrue(b.deposit(id, BigDecimal.TEN).transactionSuccess());
            assertTrue(a.setPayBlocked(id, true));
            assertEquals(0, a.getBalance(id).compareTo(BigDecimal.TEN));
            assertTrue(b.deposit(id, "gems", BigDecimal.ONE).transactionSuccess());
            assertTrue(a.freezeAccount(id));
            assertEquals(0, a.getBalance(id, "gems").compareTo(BigDecimal.ONE));
            assertTrue(b.unfreezeAccount(id));
            assertTrue(a.renameAccount(id, "NewName"));
            assertFalse(a.isFrozen(id));
            assertTrue(a.findByName("NewName").isPresent());
            assertTrue(a.findByName("User").isEmpty());
            assertTrue(a.deposit(id, BigDecimal.ONE).transactionSuccess());
            assertEquals(0, a.getBalance(id, "gems").compareTo(BigDecimal.TWO));
            assertEquals(0, a.getBalance(id).compareTo(new BigDecimal("11")));
        } finally {
            a.shutdown();
            b.shutdown();
            repo.close();
            remote.close();
        }
    }

    @Test
    void failedGapReloadPreservesCommittedResultAndAllowsPollToRecover() throws Exception {
        var failNextRead = new AtomicBoolean();
        var repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "gap-recovery") {
            @Override
            public Optional<AccountRecord> loadAccount(UUID id) throws SQLException {
                if (failNextRead.getAndSet(false)) throw new SQLException("Simulated refresh failure");
                return super.loadAccount(id);
            }
        };
        var service = new AccountService(repo, Logger.getLogger("gap-recovery"), "a",
                dbAuthoritativeConfig(false), event -> {});
        try {
            UUID id = UUID.randomUUID();
            assertTrue(service.createAccount(id, "User"));
            service.markAccountOnline(id);
            long originalVersion = service.getAccount(id).orElseThrow().getVersion();
            // Simulate a write by another backend, bypassing this service's cache.
            assertTrue(repo.executeSetPayBlocked(id, true, System.currentTimeMillis()).isSuccess());
            failNextRead.set(true);
            assertTrue(service.freezeAccount(id));
            assertFalse(failNextRead.get());
            assertTrue(repo.loadAccount(id).orElseThrow().isFrozen());
            assertEquals(originalVersion, service.getAccount(id).orElseThrow().getVersion());

            assertEquals(1, service.refreshOnlineAccountsFromStorage());
            assertTrue(service.isFrozen(id));
            assertTrue(service.isPayBlocked(id));
            assertEquals(0, service.refreshOnlineAccountsFromStorage());
        } finally {
            service.shutdown();
            repo.close();
        }
    }

    @Test
    void payResolvesCurrentOwnerAndRejectsRenameDuringPreEvent() throws Exception {
        var repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "pay-name");
        var remote = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "pay-name");
        var config = dbAuthoritativeConfig(false);
        config.set("pay.confirm-above", 1.0);
        var a = new AccountService(repo, Logger.getLogger("A"), "a", config, event -> {});
        UUID payer = UUID.randomUUID(), old = UUID.randomUUID(), current = UUID.randomUUID();
        var rename = new AtomicBoolean();
        var b = new AccountService(remote, Logger.getLogger("B"), "b", config, event -> {
            if (event instanceof PayEvent && rename.get()) {
                assertTrue(a.renameAccount(current, "Moved"));
            }
        });
        try {
            assertTrue(a.createAccount(old, "Target"));
            assertTrue(b.createAccount(payer, "Payer"));
            assertTrue(b.deposit(payer, BigDecimal.TEN).transactionSuccess());
            assertEquals(old, b.findByName("Target").orElseThrow().getId());
            Player player = mock(Player.class);
            when(player.hasPermission("openeco.command.pay")).thenReturn(true);
            when(player.getUniqueId()).thenReturn(payer);
            when(player.getServer()).thenReturn(mock(Server.class));
            var pay = new PayCommand(b, new Messages(config));
            var command = mock(Command.class);
            when(command.getName()).thenReturn("pay");
            pay.onCommand(player, command, "pay", new String[]{"Target", "1"});
            assertTrue(a.renameAccount(old, "Former"));
            assertTrue(a.createAccount(current, "Target"));

            // Confirming a name after reassignment must prompt again for the new UUID.
            pay.onCommand(player, command, "pay", new String[]{"Target", "1"});
            assertEquals(0, repo.countTransactions(old));
            assertEquals(0, repo.countTransactions(current));
            pay.onCommand(player, command, "pay", new String[]{"tArGeT", "1"});
            assertEquals(0, repo.loadAccount(old).orElseThrow().getBalance().signum());
            assertEquals(0, repo.loadAccount(current).orElseThrow().getBalance().compareTo(BigDecimal.ONE));

            pay.onCommand(player, command, "pay", new String[]{"Target", "1"});
            rename.set(true);
            pay.onCommand(player, command, "pay", new String[]{"Target", "1"});
            assertEquals("Moved", repo.loadAccount(current).orElseThrow().getLastKnownName());
            assertEquals(1, repo.countTransactions(current));
            assertEquals(0, repo.loadAccount(payer).orElseThrow().getBalance().compareTo(new BigDecimal("9")));
        } finally {
            a.shutdown();
            b.shutdown();
            repo.close();
            remote.close();
        }
    }

    @Test
    void reproIssue102StaleCrossServerWritesNeverLoseUpdates() throws Exception {
        String dbName = "cross-repro";
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
    void roundedTaxCannotConsumeAnEntireIntegerPayment() throws Exception {
        var config = dbAuthoritativeConfig(true);
        config.set("pay.per-currency.gems.tax-percent", 50);
        config.set("pay.per-currency.gems.cooldown-seconds", 60);
        var repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "net-zero");
        var service = new AccountService(repository, Logger.getAnonymousLogger(), "net-zero", config, event -> {});
        try {
            assertTrue(service.ensureTreasuryAccount());
            UUID sender = UUID.randomUUID();
            UUID recipient = UUID.randomUUID();
            service.createAccountDetailed(sender, "Sender");
            service.createAccountDetailed(recipient, "Recipient");
            assertTrue(service.deposit(sender, "gems", BigDecimal.TEN).transactionSuccess());
            var api = new OpenEcoApiImpl(service);
            int rows = repository.countTransactions();
            assertEquals("ZERO_RECEIVED", api.previewTransfer(sender, recipient, "gems", BigDecimal.ONE).status().name());
            assertEquals("ZERO_RECEIVED", api.transfer(sender, recipient, "gems", BigDecimal.ONE).status().name());
            assertEquals(rows, repository.countTransactions());
            assertEquals(0, BigDecimal.TEN.compareTo(service.getBalance(sender, "gems")));
            var valid = api.transfer(sender, recipient, "gems", BigDecimal.TWO);
            assertTrue(valid.isSuccess());
            assertEquals(0, BigDecimal.ONE.compareTo(valid.received()));
            assertEquals(0, BigDecimal.ONE.compareTo(service.getTreasuryBalance("gems")));
        } finally {
            service.shutdown();
            repository.close();
        }
    }

    @Test
    void perCurrencyTreasuryAndConcurrentCooldown() throws Exception {
        var config = dbAuthoritativeConfig(false);
        config.set("pay.cooldown-scope", "per-currency");
        config.set("pay.per-currency.gems.tax-destination", "treasury");
        config.set("pay.per-currency.gems.tax-percent", 10);
        config.set("pay.per-currency.gems.cooldown-seconds", 60);
        var repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "rules", "openeco");
        var server = new AccountService(repo, Logger.getAnonymousLogger(), "rules", config, event -> {});
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        try (var workers = Executors.newFixedThreadPool(2)) {
            assertTrue(server.ensureTreasuryAccount());
            server.createAccountDetailed(alice, "Alice");
            server.createAccountDetailed(bob, "Bob");
            assertTrue(server.deposit(alice, "gems", new BigDecimal("100")).transactionSuccess());
            assertTrue(server.deposit(alice, "openeco", BigDecimal.TEN).transactionSuccess());
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return server.pay(alice, bob, "gems", BigDecimal.TEN).isSuccess();
            };
            var first = workers.submit(attempt);
            var second = workers.submit(attempt);
            assertTrue(first.get() != second.get());
            assertEquals(0, BigDecimal.valueOf(90).compareTo(server.getBalance(alice, "gems")));
            assertEquals(0, BigDecimal.valueOf(9).compareTo(server.getBalance(bob, "gems")));
            assertEquals(0, BigDecimal.ONE.compareTo(server.getBalance(AccountService.TREASURY_ACCOUNT_ID, "gems")));
            assertTrue(server.pay(alice, bob, "openeco", BigDecimal.ONE).isSuccess());
        } finally {
            server.shutdown();
            repo.close();
        }
    }

    @Test
    void concurrentPayWithTreasuryDeltaAndReverseTransfersConserveMoney() throws Exception {
        String dbName = "cross-concurrent";
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-multicurrency";
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-lifecycle";
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-cancel";
        JdbcAccountRepository repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-cfg";
        JdbcAccountRepository repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-paytoggle";
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-stale-reads";
        JdbcAccountRepository repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
        String dbName = "cross-poll-cfg";
        JdbcAccountRepository repo = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), dbName, "openeco");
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
