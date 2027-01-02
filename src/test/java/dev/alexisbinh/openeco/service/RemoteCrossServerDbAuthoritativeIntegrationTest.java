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

import com.zaxxer.hikari.HikariDataSource;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.OptimisticBatchResult;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import dev.alexisbinh.openeco.storage.RemoteStorageDataSource;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "OPEN_ECO_REMOTE_TESTS", matches = "true")
class RemoteCrossServerDbAuthoritativeIntegrationTest {

    @Test
    void dbAuthoritativeWorksAcrossAllRemoteDialects() throws Exception {
        verifyDialect(DatabaseDialect.MYSQL, 13306, "root", "test");
        verifyDialect(DatabaseDialect.MARIADB, 13307, "root", "test");
        verifyDialect(DatabaseDialect.POSTGRESQL, 15432, "postgres", "test");
    }

    private static void verifyDialect(DatabaseDialect dialect, int port,
                                      String username, String password) throws Exception {
        YamlConfiguration storageConfig = remoteStorageConfig(dialect, port, "openeco", username, password);
        HikariDataSource dsA = RemoteStorageDataSource.create(dialect, storageConfig);
        HikariDataSource dsB = RemoteStorageDataSource.create(dialect, storageConfig);
        resetTables(dsA);

        JdbcAccountRepository repoA = new JdbcAccountRepository(dsA, dialect, "openeco");
        JdbcAccountRepository repoB = new JdbcAccountRepository(dsB, dialect, "openeco");
        AccountService serverA = new AccountService(repoA, Logger.getLogger("RemoteA-" + dialect), "ra",
                dbAuthoritativeConfig(true), event -> {});
        AccountService serverB = new AccountService(repoB, Logger.getLogger("RemoteB-" + dialect), "rb",
                dbAuthoritativeConfig(true), event -> {});
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            assertTrue(serverA.ensureTreasuryAccount(), dialect.name() + " treasury");

            // 1. Exact SergiSvK repro with zero tax on secondary currency gems
            UUID payer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(payer, "Payer"));
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(target, "Target"));
            assertTrue(serverA.deposit(payer, "openeco", new BigDecimal("100.00")).transactionSuccess());
            assertEquals(0, serverB.getBalance(target, "openeco").compareTo(BigDecimal.ZERO));

            // 10% tax: 10 sent -> 9 received, 1 tax; give 5 -> 14; 1 sent -> 0.90 received, 0.10 tax -> 14.90
            assertTrue(serverA.pay(payer, target, "openeco", new BigDecimal("10.00")).isSuccess());
            assertTrue(serverB.deposit(target, "openeco", new BigDecimal("5.00")).transactionSuccess());
            assertTrue(serverA.pay(payer, target, "openeco", new BigDecimal("1.00")).isSuccess());

            assertEquals(0, repoA.loadAccount(target).orElseThrow().getBalance("openeco").compareTo(new BigDecimal("14.90")),
                    dialect.name() + " target balance");
            assertEquals(0, repoA.loadAccount(payer).orElseThrow().getBalance("openeco").compareTo(new BigDecimal("89.00")),
                    dialect.name() + " payer balance");
            assertEquals(0, repoA.loadAccount(AccountService.TREASURY_ACCOUNT_ID)
                            .orElseThrow().getBalance("openeco").compareTo(new BigDecimal("1.10")),
                    dialect.name() + " treasury balance");

            // 2. Multi-currency isolation (B adds gems while A mutates openeco)
            serverB.getBalance(target, "openeco");
            assertTrue(serverB.deposit(target, "gems", new BigDecimal("7")).transactionSuccess());
            assertTrue(serverA.deposit(target, "openeco", new BigDecimal("0.10")).transactionSuccess());
            AccountRecord reloadedTarget = repoA.loadAccount(target).orElseThrow();
            assertEquals(0, reloadedTarget.getBalance("gems").compareTo(new BigDecimal("7")), dialect.name() + " gems kept");
            assertEquals(0, reloadedTarget.getBalance("openeco").compareTo(new BigDecimal("15.00")), dialect.name() + " openeco");

            // 3. Optimistic conflict + freeze + treasury fail-open when frozen
            AccountRecord stale = repoB.loadAccount(target).orElseThrow();
            assertTrue(serverA.freezeAccount(target), dialect.name() + " freeze");
            assertFalse(serverB.deposit(target, "openeco", new BigDecimal("1.00")).transactionSuccess(),
                    dialect.name() + " frozen deposit rejected");
            stale.setBalance("openeco", new BigDecimal("999.00"));
            OptimisticBatchResult conflict = repoB.upsertBatchOptimistic(List.of(stale));
            assertTrue(conflict.conflictedIds().contains(target), dialect.name() + " optimistic conflict");
            assertTrue(repoA.loadAccount(target).orElseThrow().isFrozen(), dialect.name() + " frozen preserved");
            assertTrue(serverA.unfreezeAccount(target), dialect.name() + " unfreeze");

            // 4. Online polling refreshes serverA's remote writes before serverB's own rename syncs the cache
            serverB.markAccountOnline(target);
            assertTrue(serverB.refreshOnlineAccountsFromStorage() >= 1, dialect.name() + " online poll");
            assertEquals(0, serverB.getBalance(target, "openeco").compareTo(new BigDecimal("15.00")),
                    dialect.name() + " polled balance");
            assertEquals(0, serverB.refreshOnlineAccountsFromStorage(), dialect.name() + " steady poll");
            assertEquals(AccountService.RenameAccountStatus.RENAMED, serverB.renameAccountDetailed(target, "TargetNew"));
            assertEquals("TargetNew", repoA.loadAccount(target).orElseThrow().getLastKnownName(), dialect.name() + " rename");
            assertTrue(serverA.findPaymentRecipient("Target").isEmpty(), dialect.name() + " old name");
            assertEquals(target, serverA.findPaymentRecipient("targetnew").orElseThrow().getId());
            assertTrue(serverA.setPayBlocked(target, true), dialect.name() + " setPayBlocked true");
            assertEquals("TargetNew", serverA.getAccount(target).orElseThrow().getLastKnownName(),
                    dialect.name() + " version gap refreshed the name");
            assertEquals(PayResult.Status.RECEIVER_BLOCKED,
                    serverB.pay(payer, target, "openeco", new BigDecimal("1.00"), false).getStatus(),
                    dialect.name() + " blocked pay rejected");
            assertEquals(dev.alexisbinh.openeco.api.TransferPreviewResult.Status.RECEIVER_BLOCKED,
                    serverB.previewTransfer(payer, target, "openeco", new BigDecimal("1.00"), false).status(),
                    dialect.name() + " previewTransfer fresh blocked check");
            assertTrue(serverB.pay(payer, target, "openeco", new BigDecimal("1.00"), true).isSuccess(),
                    dialect.name() + " bypass pay allowed");
            assertEquals(java.util.Optional.of(false), serverB.togglePayBlocked(target),
                    dialect.name() + " togglePayBlocked back to false");

            // 5. Concurrent reverse pays + shared Server-Treasury delta credits
            UUID alice = UUID.randomUUID();
            UUID bob = UUID.randomUUID();
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(alice, "Alice"));
            assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(bob, "Bob"));
            assertTrue(serverA.deposit(alice, "openeco", new BigDecimal("1000.00")).transactionSuccess());
            assertTrue(serverA.deposit(bob, "openeco", new BigDecimal("1000.00")).transactionSuccess());
            BigDecimal treasuryBefore = repoA.loadAccount(AccountService.TREASURY_ACCOUNT_ID)
                    .orElseThrow().getBalance("openeco");

            int perWorker = 20;
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> runPays(start, serverA, alice, bob, perWorker)));
            futures.add(pool.submit(() -> runPays(start, serverB, bob, alice, perWorker)));
            futures.add(pool.submit(() -> runPays(start, serverA, bob, alice, perWorker)));
            futures.add(pool.submit(() -> runPays(start, serverB, alice, bob, perWorker)));
            start.countDown();

            int succeeded = 0;
            for (Future<Integer> future : futures) {
                succeeded += future.get(30, TimeUnit.SECONDS);
            }
            assertEquals(perWorker * 4, succeeded, dialect.name() + " all pays succeeded");

            BigDecimal aliceBal = repoA.loadAccount(alice).orElseThrow().getBalance("openeco");
            BigDecimal bobBal = repoA.loadAccount(bob).orElseThrow().getBalance("openeco");
            BigDecimal treasuryAfter = repoA.loadAccount(AccountService.TREASURY_ACCOUNT_ID)
                    .orElseThrow().getBalance("openeco");
            BigDecimal taxDelta = treasuryAfter.subtract(treasuryBefore);
            BigDecimal expectedTax = new BigDecimal("1.00").multiply(BigDecimal.valueOf(succeeded));
            assertEquals(0, taxDelta.compareTo(expectedTax),
                    dialect.name() + " expected tax=" + expectedTax + " got=" + taxDelta);
            assertEquals(0, aliceBal.add(bobBal).add(taxDelta).compareTo(new BigDecimal("2000.00")),
                    dialect.name() + " conservation failed");

            // 6. Treasury cap fail-open (burns tax instead of failing /pay)
            assertTrue(serverA.deleteAccount(target), dialect.name() + " delete");
            assertFalse(serverB.deposit(target, "openeco", new BigDecimal("5.00")).transactionSuccess(),
                    dialect.name() + " deleted account cannot be resurrected");
            assertTrue(repoA.loadAccount(target).isEmpty(), dialect.name() + " still deleted");
            var api = new dev.alexisbinh.openeco.api.OpenEcoApiImpl(serverA);
            UUID auditPlayer = UUID.randomUUID();
            assertTrue(api.createAccount(auditPlayer, "AuditPlayer").isSuccess());
            var expected = repoA.loadAccount(auditPlayer).orElseThrow();
            var adjustment = new dev.alexisbinh.openeco.api.BalanceAdjustment(
                    dev.alexisbinh.openeco.api.BalanceAdjustment.Operation.GIVE, auditPlayer, "gems", BigDecimal.ONE,
                    new dev.alexisbinh.openeco.api.TransactionMetadata("admin:Test", "dialect audit"));
            assertTrue(api.adjustBalance(adjustment, "AuditPlayer").isSuccess());
            assertEquals(AccountService.DeleteAccountStatus.CHANGED, serverB.deleteAccountIfUnchanged(expected));
            assertEquals("dialect audit", api.getHistoryAllCurrencies(auditPlayer, 1, 10, null).entries().getFirst().note());
            try (var conn = dsA.getConnection();
                 var update = conn.prepareStatement("""
                         UPDATE account_balances SET normalized_currency_id = 'GEMS '
                         WHERE account_id = ? AND currency_id = 'gems'
                         """)) {
                update.setString(1, auditPlayer.toString());
                assertEquals(1, update.executeUpdate());
            }
            var audit = api.auditCurrencyIds("openeco", "gems");
            assertTrue(audit.newCurrency().balanceRows() > 0);
            assertEquals(1, audit.newCurrency().nonCanonicalBalanceRows());
            assertEquals(audit.conflictingAccounts(), audit.conflictSample().size());
        } finally {
            pool.shutdownNow();
            serverA.shutdown();
            serverB.shutdown();
            resetTables(dsA);
            repoA.close();
            repoB.close();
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

    private static void resetTables(HikariDataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS transactions");
            stmt.execute("DROP TABLE IF EXISTS account_balances");
            stmt.execute("DROP TABLE IF EXISTS accounts");
            stmt.execute("DROP TABLE IF EXISTS openeco_schema_meta");
        }
    }

    private static YamlConfiguration remoteStorageConfig(DatabaseDialect dialect, int port,
                                                         String database, String username, String password) {
        String root = "storage." + dialect.name().toLowerCase(Locale.ROOT) + ".";
        YamlConfiguration config = new YamlConfiguration();
        config.set(root + "host", "127.0.0.1");
        config.set(root + "port", port);
        config.set(root + "database", database);
        config.set(root + "username", username);
        config.set(root + "password", password);
        config.set(root + "pool-size", 8);
        config.set(root + "connection-timeout-seconds", 10);
        config.set(root + "ssl-mode", dialect == DatabaseDialect.POSTGRESQL ? "disable" : "disabled");
        return config;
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
