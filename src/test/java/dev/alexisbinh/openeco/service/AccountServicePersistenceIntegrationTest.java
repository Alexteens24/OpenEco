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
import dev.alexisbinh.openeco.listener.PlayerConnectionListener;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.placeholder.OpenEcoPlaceholderExpansion;
import dev.alexisbinh.openeco.storage.AccountRepository;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class AccountServicePersistenceIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void lazyPlaceholdersReadLoadedBalancesImmediatelyWithoutSchedulingStorageReads() throws Exception {
        var repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "placeholders");
        var config = multiCurrencyConfig("openeco");
        config.set("account-loading.mode", "lazy");
        AccountService service = org.mockito.Mockito.spy(newServiceWithConfig(repository, config));
        try {
            UUID id = UUID.randomUUID();
            OfflinePlayer player = org.mockito.Mockito.mock(OfflinePlayer.class);
            org.mockito.Mockito.when(player.getUniqueId()).thenReturn(id);
            assertTrue(service.createAccount(id, "Alice"));
            assertTrue(service.deposit(id, new BigDecimal("120.50")).transactionSuccess());
            var expansion = new OpenEcoPlaceholderExpansion(service, "test");
            org.mockito.Mockito.doThrow(new AssertionError("Account is already loaded"))
                    .when(service).supplyAsync(org.mockito.ArgumentMatchers.any());

            assertEquals("120.50", expansion.onRequest(player, "balance"));
            assertEquals(service.format(new BigDecimal("120.50")), expansion.onRequest(player, "balance_formatted"));
            assertEquals("5", expansion.onRequest(player, "balance_gems"));
            assertEquals(service.formatShort(new BigDecimal("5"), "gems"), expansion.onRequest(player, "balance_short_gems"));
            assertEquals("", expansion.onRequest(player, "balance_unknown"));
            assertTrue(service.withdraw(id, new BigDecimal("120.50")).transactionSuccess());
            assertEquals("0.00", expansion.onRequest(player, "balance"));
        } finally {
            service.shutdown();
            repository.close();
        }
    }

    @Test
    void transactionSourceIsValidatedBeforeAnyBalanceOrHistoryChange() throws Exception {
        var repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "source");
        AccountService service = newServiceWithConfig(repository, multiCurrencyConfig("openeco"));
        try {
            var api = new OpenEcoApiImpl(service);
            UUID id = UUID.randomUUID();
            assertTrue(service.createAccount(id, "Alice"));
            BigDecimal before = api.getBalance(id);
            String limit = "s".repeat(64);
            String invalid = limit + "x";
            assertThrows(IllegalArgumentException.class, () -> api.deposit(id, "openeco", BigDecimal.ONE, invalid));
            assertThrows(IllegalArgumentException.class, () -> service.withdraw(id, "openeco", BigDecimal.ONE, invalid));
            assertThrows(IllegalArgumentException.class, () -> service.set(id, "openeco", BigDecimal.ONE, invalid));
            assertThrows(IllegalArgumentException.class, () -> service.reset(id, "openeco", invalid));
            var custom = new TransactionEntry(TransactionType.GIVE, null, id, BigDecimal.ONE,
                    before, before, 1L, invalid, null);
            assertThrows(IllegalArgumentException.class, () -> service.logCustomTransaction(id, custom));
            assertEquals(0, before.compareTo(api.getBalance(id)));
            assertTrue(api.deposit(id, "openeco", BigDecimal.ONE, " " + limit + " ").isSuccess());
            assertTrue(api.deposit(id, "openeco", BigDecimal.ONE, "   ").isSuccess());
            assertTrue(service.flushDirty());
            var rows = repository.getTransactions(id, 10, 0);
            assertEquals(2, rows.size());
            assertNull(rows.getFirst().getSource());
            assertEquals(limit, rows.getLast().getSource());
        } finally {
            service.shutdown();
            repository.close();
        }
    }

    @Test
    void loadFlushHistoryAndDeleteRoundTripAgainstH2() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "service-test");
        try {
            AccountService writer = newService(repository);
            UUID accountId = UUID.randomUUID();

            assertTrue(writer.createAccount(accountId, "Alice"));
            assertTrue(writer.deposit(accountId, new BigDecimal("7.50")).transactionSuccess());
            writer.shutdown();

            AccountService reader = newService(repository);
            reader.loadAll();

            assertTrue(reader.hasAccount(accountId));
            assertEquals(0, new BigDecimal("12.50").compareTo(reader.getBalance(accountId)));
            assertEquals("Alice", reader.getAccount(accountId).orElseThrow().getLastKnownName());

            List<TransactionEntry> history = reader.getTransactions(accountId, 1, 10);
            assertEquals(1, history.size());
            assertEquals(TransactionType.GIVE, history.getFirst().getType());
            assertEquals(1, reader.countTransactions(accountId));

            assertTrue(reader.deleteAccount(accountId));
            assertFalse(reader.hasAccount(accountId));
            assertEquals(0, reader.countTransactions(accountId));

            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void createAccountSeedsConfiguredStartingBalancesForAllCurrencies() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "multi-starting-balance-test");
        try {
            AccountService writer = newServiceWithConfig(repository, multiCurrencyConfig("openeco"));
            UUID accountId = UUID.randomUUID();

            assertTrue(writer.createAccount(accountId, "Alice"));
            assertEquals(1, writer.getAccountCount());
            assertEquals(2, writer.getCurrencyCount());
            assertEquals(0, BigDecimal.ZERO.compareTo(writer.getBalance(accountId)));
            assertEquals(0, new BigDecimal("5").compareTo(writer.getBalance(accountId, "gems")));
            writer.shutdown();

            AccountService reader = newServiceWithConfig(repository, multiCurrencyConfig("openeco"));
            reader.loadAll();

            assertEquals(1, reader.getAccountCount());
            assertEquals(2, reader.getCurrencyCount());
            assertEquals(0, BigDecimal.ZERO.compareTo(reader.getBalance(accountId)));
            assertEquals(0, new BigDecimal("5").compareTo(reader.getBalance(accountId, "gems")));
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void changingDefaultCurrencyAcrossRestartDoesNotCopyLegacyBalanceIntoNewDefault() throws Exception {
        String filename = "default-currency-restart-test";
        UUID accountId = UUID.randomUUID();

        JdbcAccountRepository writerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename, "openeco");
        try {
            AccountService writer = newServiceWithConfig(writerRepository, testConfig(0.0, -1));

            assertTrue(writer.createAccount(accountId, "Alice"));
            assertTrue(writer.deposit(accountId, new BigDecimal("10.00")).transactionSuccess());
            writer.shutdown();
        } finally {
            writerRepository.close();
        }

        JdbcAccountRepository readerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename, "gems");
        try {
            AccountService reader = newServiceWithConfig(readerRepository, multiCurrencyConfig("gems"));
            reader.loadAll();

            assertEquals(0, BigDecimal.ZERO.compareTo(reader.getBalance(accountId)));
            assertEquals(0, BigDecimal.ZERO.compareTo(reader.getBalance(accountId, "gems")));
            assertEquals(0, new BigDecimal("15.00").compareTo(reader.getBalance(accountId, "openeco")));

            reader.shutdown();
        } finally {
            readerRepository.close();
        }
    }

    @Test
    void loadAllCanonicalizesBalancesWhenCurrencyCaseChangesAcrossRestart() throws Exception {
        String filename = "currency-case-restart-test";
        UUID accountId = UUID.randomUUID();

        JdbcAccountRepository writerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename, "openeco");
        try {
            AccountService writer = newServiceWithConfig(writerRepository, multiCurrencyConfig("openeco", "gems"));

            assertTrue(writer.createAccount(accountId, "Alice"));
            assertTrue(writer.deposit(accountId, "gems", new BigDecimal("7")).transactionSuccess());

            writer.shutdown();
        } finally {
            writerRepository.close();
        }

        JdbcAccountRepository readerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename, "openeco");
        try {
            AccountService reader = newServiceWithConfig(readerRepository, multiCurrencyConfig("openeco", "Gems"));
            reader.loadAll();

            AccountRecord snapshot = reader.getAccount(accountId).orElseThrow();
            assertEquals(0, new BigDecimal("12").compareTo(reader.getBalance(accountId, "Gems")));
            assertTrue(snapshot.getBalancesSnapshot().containsKey("Gems"));
            assertFalse(snapshot.getBalancesSnapshot().containsKey("gems"));
            assertEquals(1, reader.countTransactions(accountId, "Gems"));

            reader.shutdown();
        } finally {
            readerRepository.close();
        }

        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                     DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
             java.sql.PreparedStatement gemsCountPs = connection.prepareStatement(
                     "SELECT COUNT(*) FROM account_balances WHERE account_id=? AND currency_id=?");
             java.sql.PreparedStatement lowerCaseCountPs = connection.prepareStatement(
                     "SELECT COUNT(*) FROM account_balances WHERE account_id=? AND currency_id=?")) {
            gemsCountPs.setString(1, accountId.toString());
            gemsCountPs.setString(2, "Gems");
            try (java.sql.ResultSet rs = gemsCountPs.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }

            lowerCaseCountPs.setString(1, accountId.toString());
            lowerCaseCountPs.setString(2, "gems");
            try (java.sql.ResultSet rs = lowerCaseCountPs.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        }
    }

    @Test
    void reloadConfigSwitchesDefaultCurrencyWithoutLosingNamedBalances() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "reload-default-currency-test");
        try {
            AccountService service = newServiceWithConfig(repository, multiCurrencyConfig("openeco"));
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));
            assertTrue(service.deposit(accountId, new BigDecimal("10.00")).transactionSuccess());
            assertTrue(service.deposit(accountId, "gems", new BigDecimal("2")).transactionSuccess());

            assertEquals(0, new BigDecimal("10.00").compareTo(service.getBalance(accountId)));
            assertEquals(0, new BigDecimal("7").compareTo(service.getBalance(accountId, "gems")));

            service.reloadConfig(multiCurrencyConfig("gems"));

            assertEquals("gems", service.getCurrencyId());
            assertEquals(0, new BigDecimal("7").compareTo(service.getBalance(accountId)));
            assertEquals(0, new BigDecimal("7").compareTo(service.getBalance(accountId, "gems")));
            assertEquals(0, new BigDecimal("10.00").compareTo(service.getBalance(accountId, "openeco")));

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void refreshAccountLoadsAccountCreatedOnAnotherBackendAfterStartup() throws Exception {
        String filename = "cross-server-refresh-test";
        UUID accountId = UUID.randomUUID();

        JdbcAccountRepository writerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        JdbcAccountRepository readerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        try {
            AccountService writer = newService(writerRepository);
            AccountService reader = newService(readerRepository);
            writer.loadAll();
            reader.loadAll();

            assertTrue(writer.createAccount(accountId, "Alice"));
            assertTrue(writer.deposit(accountId, new BigDecimal("7.50")).transactionSuccess());
            writer.flushAccount(accountId);

            reader.refreshAccount(accountId);

            assertTrue(reader.hasAccount(accountId));
            assertEquals("Alice", reader.getAccount(accountId).orElseThrow().getLastKnownName());
            assertEquals(0, new BigDecimal("12.50").compareTo(reader.getBalance(accountId)));

            writer.shutdown();
            reader.shutdown();
        } finally {
            writerRepository.close();
            readerRepository.close();
        }
    }

    @Test
    void refreshAccountKeepsLiveRecordIdentityWhileApplyingFreshSnapshot() throws Exception {
        String filename = "cross-server-refresh-identity-test";
        UUID accountId = UUID.randomUUID();

        JdbcAccountRepository writerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        JdbcAccountRepository readerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        try {
            AccountService writer = newService(writerRepository);
            AccountService reader = newService(readerRepository);
            writer.loadAll();
            reader.loadAll();

            assertTrue(writer.createAccount(accountId, "Alice"));
            writer.flushAccount(accountId);

            reader.refreshAccount(accountId);
            assertTrue(reader.hasAccount(accountId));
            AccountRecord beforeRefresh = getLiveRecord(reader, accountId);
            assertNotNull(beforeRefresh);

            assertTrue(writer.deposit(accountId, new BigDecimal("10.00")).transactionSuccess());
            writer.flushAccount(accountId);

            reader.refreshAccount(accountId);

            AccountRecord afterRefresh = getLiveRecord(reader, accountId);
            assertNotNull(afterRefresh);
            assertSame(beforeRefresh, afterRefresh);
            assertEquals(0, new BigDecimal("15.00").compareTo(reader.getBalance(accountId)));

            writer.shutdown();
            reader.shutdown();
        } finally {
            writerRepository.close();
            readerRepository.close();
        }
    }

    @Test
    void refreshAccountRemovesCleanRecordDeletedOnAnotherServer() throws Exception {
        String filename = "cross-server-delete-refresh-test";
        UUID accountId = UUID.randomUUID();

        JdbcAccountRepository writerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        JdbcAccountRepository readerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        try {
            AccountService writer = newService(writerRepository);
            AccountService reader = newService(readerRepository);
            writer.loadAll();
            assertTrue(writer.createAccount(accountId, "Alice"));
            writer.flushAccount(accountId);

            reader.loadAll();
            assertTrue(reader.hasAccount(accountId));
            writerRepository.delete(accountId);

            reader.refreshAccount(accountId);

            assertFalse(reader.hasAccount(accountId));
            writer.shutdown();
            reader.shutdown();
        } finally {
            writerRepository.close();
            readerRepository.close();
        }
    }

    @Test
    void refreshAccountSkipsIfLocalRecordIsDirty() throws Exception {
        String filename = "cross-server-refresh-dirty-test";
        UUID accountId = UUID.randomUUID();

        JdbcAccountRepository writerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        JdbcAccountRepository readerRepository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        try {
            AccountService writer = newService(writerRepository);
            AccountService reader = newService(readerRepository);
            writer.loadAll();
            reader.loadAll();

            assertTrue(writer.createAccount(accountId, "Alice"));
            writer.flushAccount(accountId);

            reader.refreshAccount(accountId);
            assertTrue(reader.hasAccount(accountId));

            // Modify Alice's balance in memory on reader without flushing to DB (marks dirty)
            assertTrue(reader.deposit(accountId, new BigDecimal("10.00")).transactionSuccess());
            assertTrue(getLiveRecord(reader, accountId).isDirty());

            // Refresh reader — should skip because record is dirty
            reader.refreshAccount(accountId);

            // Balance should still be the dirty memory balance (15.00), not overwritten by database (5.00)
            assertEquals(0, new BigDecimal("15.00").compareTo(reader.getBalance(accountId)));
            assertTrue(getLiveRecord(reader, accountId).isDirty());

            writer.shutdown();
            reader.shutdown();
        } finally {
            writerRepository.close();
            readerRepository.close();
        }
    }

    @Test
    void payRejectsSelfTransferWithoutMutatingBalance() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "self-pay-test");
        try {
            AccountService service = newService(repository);
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));

            var result = service.pay(accountId, accountId, new BigDecimal("2.00"));

            assertEquals(PayResult.Status.SELF_TRANSFER, result.getStatus());
            assertEquals(0, new BigDecimal("5.00").compareTo(service.getBalance(accountId)));
            assertEquals(0, service.countTransactions(accountId));

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void createAccountRejectsDuplicateNamesIgnoringCase() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "duplicate-name-test");
        try {
            AccountService service = newService(repository);
            UUID firstId = UUID.randomUUID();
            UUID secondId = UUID.randomUUID();

            assertTrue(service.createAccount(firstId, "Alice"));
            assertFalse(service.createAccount(secondId, "alice"));
            assertTrue(service.findByName("Alice").isPresent());
            assertFalse(service.hasAccount(secondId));

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void createAccountRejectsNamesLongerThanSixteenCharacters() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "long-name-test");
        try {
            AccountService service = newService(repository);

            assertFalse(service.createAccount(UUID.randomUUID(), "abcdefghijklmnopq"));

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void hasReturnsFalseForNegativeAmounts() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "negative-has-test");
        try {
            AccountService service = newService(repository);
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));
            assertFalse(service.has(accountId, new BigDecimal("-1.00")));

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void hasUsesConfiguredCurrencyScaleForPositiveProbeAmounts() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "scaled-has-test");
        try {
            AccountService service = newService(repository);
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));
            assertTrue(service.deposit(accountId, BigDecimal.ONE).transactionSuccess());

            assertTrue(service.has(accountId, new BigDecimal("1.001")));
            assertFalse(service.has(accountId, new BigDecimal("0.001")));

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void persistenceRejectsStoredNamesThatCollideIgnoringCase() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "load-collision-test");
        try {
            assertThrows(java.sql.SQLException.class, () -> repository.upsertBatch(List.of(
                    new dev.alexisbinh.openeco.model.AccountRecord(UUID.randomUUID(), "Alice", new BigDecimal("1.00"), 1L, 1L),
                    new dev.alexisbinh.openeco.model.AccountRecord(UUID.randomUUID(), "alice", new BigDecimal("2.00"), 2L, 2L))));
            assertTrue(repository.loadAll().isEmpty());
        } finally {
            repository.close();
        }
    }

    @Test
    void lazyModeStartsEmptyAndLoadsAccountsOnDemand() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "lazy-cache-test");
        try {
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();
            AccountService writer = newService(repository);
            assertTrue(writer.createAccount(aliceId, "Alice"));
            assertTrue(writer.createAccount(bobId, "Bob"));
            assertTrue(writer.deposit(aliceId, new BigDecimal("20.00")).transactionSuccess());
            writer.shutdown();

            YamlConfiguration lazyConfig = testConfig(0.0, -1);
            lazyConfig.set("account-loading.mode", "lazy");
            lazyConfig.set("account-loading.lazy.cache.enabled", true);
            lazyConfig.set("account-loading.lazy.cache.maximum-size", 50_000);
            lazyConfig.set("account-loading.lazy.cache.expire-after-access-minutes", 30);
            AccountService reader = newServiceWithConfig(repository, lazyConfig);
            reader.loadAll();

            assertTrue(reader.getCachedAccountNames().isEmpty());
            assertEquals(2, reader.getAccountCount());
            assertEquals(Map.of(aliceId, "Alice", bobId, "Bob"), reader.getUUIDNameMap());
            assertEquals(0, new BigDecimal("25.00").compareTo(reader.getBalance(aliceId)));
            assertEquals(List.of("Alice"), reader.getCachedAccountNames());
            assertEquals("Bob", reader.findByName("bOb").orElseThrow().getLastKnownName());
            assertEquals(2, reader.getLeaderboardPage(0, 10).totalEntries());
            assertEquals(aliceId, reader.getLeaderboardPage(0, 10).entries().getFirst().accountId());
            assertEquals(1, reader.getRankOf(aliceId));
            assertFalse(reader.createAccount(UUID.randomUUID(), "ALICE"));
            assertEquals(AccountService.RenameAccountStatus.RENAMED, reader.renameAccountDetailed(bobId, "Robert"));
            assertTrue(repository.loadAccountByName("robert").isPresent());

            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void baltopExcludedAccountsAreHiddenInEagerModeAndAfterReload() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "baltop-exclusions-eager-test");
        try {
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();
            AccountService writer = newService(repository);
            assertTrue(writer.createAccount(aliceId, "Alice"));
            assertTrue(writer.createAccount(bobId, "Bob"));
            assertTrue(writer.deposit(aliceId, new BigDecimal("20.00")).transactionSuccess());
            writer.shutdown();

            AccountService service = newServiceWithConfig(repository, testConfig(0.0, -1));
            service.loadAll();
            assertEquals(2, service.getLeaderboardPage(0, 10).totalEntries());
            assertEquals(2, service.getRankOf(bobId));

            YamlConfiguration config = testConfig(0.0, -1);
            config.set("baltop.excluded-accounts", List.of("bOb"));
            service.reloadConfig(config);
            service.refreshLeaderboards();

            LeaderboardView view = service.getLeaderboardPage(0, 10);
            assertEquals(1, view.totalEntries());
            assertEquals(aliceId, view.entries().getFirst().accountId());
            assertEquals(1, service.getRankOf(aliceId));
            assertEquals(-1, service.getRankOf(bobId));
            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void baltopExcludedAccountsAreHiddenInLazyMode() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "baltop-exclusions-lazy-test");
        try {
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();
            UUID carolId = UUID.randomUUID();
            AccountService writer = newService(repository);
            assertTrue(writer.createAccount(aliceId, "Alice"));
            assertTrue(writer.createAccount(bobId, "Bob"));
            assertTrue(writer.createAccount(carolId, "Carol"));
            assertTrue(writer.deposit(aliceId, new BigDecimal("20.00")).transactionSuccess());
            assertTrue(writer.deposit(bobId, new BigDecimal("10.00")).transactionSuccess());
            writer.shutdown();

            YamlConfiguration config = testConfig(0.0, -1);
            config.set("account-loading.mode", "lazy");
            config.set("account-loading.lazy.cache.enabled", true);
            config.set("account-loading.lazy.cache.maximum-size", 50_000);
            config.set("account-loading.lazy.cache.expire-after-access-minutes", 30);
            config.set("baltop.excluded-accounts", List.of("Carol", bobId.toString()));
            AccountService reader = newServiceWithConfig(repository, config);
            reader.loadAll();

            LeaderboardView view = reader.getLeaderboardPage(0, 10);
            assertEquals(1, view.totalEntries());
            assertEquals(aliceId, view.entries().getFirst().accountId());
            assertEquals(1, reader.getRankOf(aliceId));
            assertEquals(-1, reader.getRankOf(bobId));
            assertEquals(-1, reader.getRankOf(carolId));
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void lazyModeWithoutRetentionKeepsOnlineAndDirtyRecordsUntilSafeToEvict() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "lazy-no-retention-test");
        try {
            UUID accountId = UUID.randomUUID();
            AccountService writer = newService(repository);
            assertTrue(writer.createAccount(accountId, "Alice"));
            writer.shutdown();

            YamlConfiguration config = testConfig(0.0, -1);
            config.set("account-loading.mode", "lazy");
            config.set("account-loading.lazy.cache.enabled", false);
            AccountService reader = newServiceWithConfig(repository, config);
            reader.loadAll();

            assertEquals(0, new BigDecimal("5.00").compareTo(reader.getBalance(accountId)));
            assertEquals(List.of("Alice"), reader.getCachedAccountNames());
            reader.markAccountOnline(accountId);
            reader.maintainAccountCache();
            assertEquals(List.of("Alice"), reader.getCachedAccountNames());

            reader.markAccountOffline(accountId);
            reader.maintainAccountCache();
            assertTrue(reader.getCachedAccountNames().isEmpty());

            assertTrue(reader.deposit(accountId, new BigDecimal("3.00")).transactionSuccess());
            reader.maintainAccountCache();
            assertEquals(List.of("Alice"), reader.getCachedAccountNames());

            assertTrue(reader.flushDirty());
            reader.maintainAccountCache();
            assertTrue(reader.getCachedAccountNames().isEmpty());
            assertEquals(0, new BigDecimal("8.00")
                    .compareTo(repository.loadAccount(accountId).orElseThrow().getBalance()));

            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void depositAndWithdrawLogTransactionHistory() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "history-log-test");
        try {
            AccountService service = newService(repository);
            UUID id = UUID.randomUUID();
            service.createAccount(id, "Alice");

            service.deposit(id, new BigDecimal("3.00"));
            service.withdraw(id, new BigDecimal("1.00"));
            service.shutdown();

            AccountService reader = newService(repository);
            reader.loadAll();

            List<TransactionEntry> history = reader.getTransactions(id, 1, 10);
            assertEquals(2, history.size());
            // Both entry types must be present; order may vary if ts is identical
            assertTrue(history.stream().anyMatch(e -> e.getType() == TransactionType.GIVE));
            assertTrue(history.stream().anyMatch(e -> e.getType() == TransactionType.TAKE));

            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void flushDirtyWaitsForQueuedHistoryWritesBeforePersistingBalanceBatch() throws Exception {
        BlockingRepository repository = new BlockingRepository();
        AccountService service = newService(repository);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));
            assertTrue(service.deposit(accountId, new BigDecimal("3.00")).transactionSuccess());
            assertTrue(repository.transactionInsertStarted.await(2, TimeUnit.SECONDS));

            Future<?> flushFuture = executor.submit(service::flushDirty);

            assertFalse(repository.upsertStarted.await(200, TimeUnit.MILLISECONDS));

            repository.allowTransactionInsert.countDown();
            flushFuture.get(2, TimeUnit.SECONDS);

            assertTrue(repository.upsertStarted.await(1, TimeUnit.SECONDS));
            assertEquals(1, repository.upsertCalls);
            assertEquals(1, repository.countTransactions(accountId));
            assertEquals(1, repository.lastUpsertedRecords.size());
            assertEquals(0, new BigDecimal("8.00").compareTo(repository.lastUpsertedRecords.getFirst().getBalance()));

            service.shutdown();
        } finally {
            repository.allowTransactionInsert.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void flushAccountWaitsForQueuedHistoryWritesBeforePersistingAccount() throws Exception {
        BlockingRepository repository = new BlockingRepository();
        AccountService service = newService(repository);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));
            assertTrue(service.deposit(accountId, new BigDecimal("3.00")).transactionSuccess());
            assertTrue(repository.transactionInsertStarted.await(2, TimeUnit.SECONDS));

            Future<?> flushFuture = executor.submit(() -> service.flushAccount(accountId));

            assertFalse(repository.upsertStarted.await(200, TimeUnit.MILLISECONDS));

            repository.allowTransactionInsert.countDown();
            flushFuture.get(2, TimeUnit.SECONDS);

            assertTrue(repository.upsertStarted.await(1, TimeUnit.SECONDS));
            assertEquals(1, repository.upsertCalls);
            assertEquals(1, repository.countTransactions(accountId));
            assertEquals(1, repository.lastUpsertedRecords.size());
            assertEquals(0, new BigDecimal("8.00").compareTo(repository.lastUpsertedRecords.getFirst().getBalance()));

            service.shutdown();
        } finally {
            repository.allowTransactionInsert.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void failedDirtyFlushKeepsAccountEligibleForRetry() throws Exception {
        BlockingRepository repository = new BlockingRepository(false, false, false, true);
        AccountService service = newService(repository);
        UUID accountId = UUID.randomUUID();

        assertTrue(service.createAccount(accountId, "Alice"));
        assertFalse(service.flushDirty());
        assertTrue(getLiveRecord(service, accountId).isDirty());

        service.shutdown();
    }

    @Test
    void coldNameLoadDoesNotResurrectConcurrentlyDeletedAccount() throws Exception {
        BlockingRepository repository = new BlockingRepository(false, false, false, false, true);
        UUID accountId = UUID.randomUUID();
        repository.upsertBatch(List.of(new AccountRecord(
                accountId, "Alice", new BigDecimal("5.00"), 1L, 1L)));
        YamlConfiguration config = testConfig(0.0, -1);
        config.set("account-loading.mode", "lazy");
        config.set("account-loading.lazy.cache.enabled", true);
        config.set("account-loading.lazy.cache.maximum-size", 50_000);
        config.set("account-loading.lazy.cache.expire-after-access-minutes", 30);
        AccountService service = newServiceWithConfig(repository, config);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<Optional<AccountRecord>> lookup = executor.submit(() -> service.findByName("Alice"));
            assertTrue(repository.nameLoadStarted.await(2, TimeUnit.SECONDS));
            assertTrue(service.deleteAccount(accountId));
            repository.allowNameLoad.countDown();

            assertTrue(lookup.get(2, TimeUnit.SECONDS).isEmpty());
            assertFalse(service.hasAccount(accountId));
            service.shutdown();
        } finally {
            repository.allowNameLoad.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void synchronousColdNameLookupsShareOneBoundedLoad() throws Exception {
        BlockingRepository repository = new BlockingRepository(false, false, false, false, true);
        UUID accountId = UUID.randomUUID();
        repository.upsertBatch(List.of(new AccountRecord(
                accountId, "Alice", new BigDecimal("5.00"), 1L, 1L)));
        YamlConfiguration config = testConfig(0.0, -1);
        config.set("account-loading.mode", "lazy");
        config.set("account-loading.lazy.cache.enabled", true);
        AccountService service = newServiceWithConfig(repository, config);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch secondLookupEntered = new CountDownLatch(1);

        try {
            Future<Optional<AccountRecord>> first = executor.submit(() -> service.findByName("Alice"));
            assertTrue(repository.nameLoadStarted.await(2, TimeUnit.SECONDS));
            Future<Optional<AccountRecord>> second = executor.submit(() -> {
                secondLookupEntered.countDown();
                return service.findByName("aLiCe");
            });
            assertTrue(secondLookupEntered.await(1, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
            assertEquals(1, repository.nameLoadCalls.get());

            repository.allowNameLoad.countDown();
            assertEquals(accountId, first.get(2, TimeUnit.SECONDS).orElseThrow().getId());
            assertEquals(accountId, second.get(2, TimeUnit.SECONDS).orElseThrow().getId());
            assertEquals(1, repository.nameLoadCalls.get());
            service.shutdown();
        } finally {
            repository.allowNameLoad.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void crossServerLoginRejectsDeferredDirtyAndInUseRefreshes() throws Exception {
        String filename = "cross-server-login-refresh-status-test";
        UUID accountId = UUID.randomUUID();
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), filename);
        try {
            AccountService writer = newService(repository);
            assertTrue(writer.createAccount(accountId, "Alice"));
            writer.flushAccount(accountId);

            YamlConfiguration config = testConfig(0.0, -1);
            config.set("cross-server.enabled", true);
            AccountService reader = newServiceWithConfig(repository, config);
            reader.loadAll();
            assertTrue(reader.deposit(accountId, BigDecimal.ONE).transactionSuccess());

            assertEquals(AccountService.RefreshStatus.DEFERRED_DIRTY, reader.refreshAccount(accountId));
            assertThrows(dev.alexisbinh.openeco.api.OpenEcoApiException.class,
                    () -> reader.prepareLoginAccount(accountId, "Alice"));

            assertTrue(reader.flushDirty());
            try (AccountService.AccountPin ignored = reader.pinAccount(accountId).orElseThrow()) {
                assertEquals(AccountService.RefreshStatus.DEFERRED_IN_USE, reader.refreshAccount(accountId));
                assertThrows(dev.alexisbinh.openeco.api.OpenEcoApiException.class,
                        () -> reader.prepareLoginAccount(accountId, "Alice"));
            }

            writer.shutdown();
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void crossServerReconnectAfterIncompletePreLoginDoesNotLockOutPlayer() throws Exception {
        UUID accountId = UUID.randomUUID();
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "cross-server-reconnect-lockout-test");
        try {
            AccountService writer = newService(repository);
            assertTrue(writer.createAccount(accountId, "Alice"));
            writer.flushAccount(accountId);

            YamlConfiguration config = testConfig(0.0, -1);
            config.set("cross-server.enabled", true);
            config.set("messages.login-storage-error", "<red>storage unavailable");
            config.set("messages.account-name-conflict",
                    "<red>Name conflict for <yellow><player><red>.");
            AccountService reader = newServiceWithConfig(repository, config);
            reader.loadAll();

            PlayerConnectionListener listener = new PlayerConnectionListener(
                    reader, new Messages(config), Logger.getLogger("reconnect-test"), null);

            AsyncPlayerPreLoginEvent firstAttempt = org.mockito.Mockito.mock(AsyncPlayerPreLoginEvent.class);
            org.mockito.Mockito.when(firstAttempt.getUniqueId()).thenReturn(accountId);
            org.mockito.Mockito.when(firstAttempt.getName()).thenReturn("Alice");
            org.mockito.Mockito.when(firstAttempt.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
            listener.onPreLogin(firstAttempt);
            org.mockito.Mockito.verify(firstAttempt, org.mockito.Mockito.never())
                    .disallow(org.mockito.ArgumentMatchers.any(AsyncPlayerPreLoginEvent.Result.class),
                            org.mockito.ArgumentMatchers.any(Component.class));

            // Player aborted or was kicked by another plugin before PlayerJoinEvent, then retries.
            AsyncPlayerPreLoginEvent secondAttempt = org.mockito.Mockito.mock(AsyncPlayerPreLoginEvent.class);
            org.mockito.Mockito.when(secondAttempt.getUniqueId()).thenReturn(accountId);
            org.mockito.Mockito.when(secondAttempt.getName()).thenReturn("Alice");
            org.mockito.Mockito.when(secondAttempt.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
            listener.onPreLogin(secondAttempt);
            org.mockito.Mockito.verify(secondAttempt, org.mockito.Mockito.never())
                    .disallow(org.mockito.ArgumentMatchers.any(AsyncPlayerPreLoginEvent.Result.class),
                            org.mockito.ArgumentMatchers.any(Component.class));

            writer.shutdown();
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void preLoginWithConflictingAccountNameUsesAccountNameConflictMessage() throws Exception {
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "prelogin-name-conflict-message-test");
        try {
            YamlConfiguration config = testConfig(0.0, -1);
            config.set("messages.login-storage-error", "<red>storage unavailable");
            config.set("messages.account-name-conflict",
                    "<red>Your economy account could not use the name <yellow><player><red> because it is already linked to another account.");
            AccountService service = newServiceWithConfig(repository, config);
            assertTrue(service.createAccount(firstId, "Alice"));

            PlayerConnectionListener listener = new PlayerConnectionListener(
                    service, new Messages(config), Logger.getLogger("conflict-test"), null);
            AsyncPlayerPreLoginEvent conflictEvent = org.mockito.Mockito.mock(AsyncPlayerPreLoginEvent.class);
            org.mockito.Mockito.when(conflictEvent.getUniqueId()).thenReturn(secondId);
            org.mockito.Mockito.when(conflictEvent.getName()).thenReturn("Alice");
            org.mockito.Mockito.when(conflictEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);

            listener.onPreLogin(conflictEvent);

            ArgumentCaptor<Component> messageCaptor = ArgumentCaptor.forClass(Component.class);
            org.mockito.Mockito.verify(conflictEvent).disallow(
                    org.mockito.ArgumentMatchers.eq(AsyncPlayerPreLoginEvent.Result.KICK_OTHER),
                    messageCaptor.capture());
            String plain = PlainTextComponentSerializer.plainText().serialize(messageCaptor.getValue());
            assertTrue(plain.contains("Alice"), "Expected player name in conflict message, got: " + plain);
            assertTrue(plain.contains("already linked"),
                    "Expected account-name-conflict message instead of storage error, got: " + plain);

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void flushAccountDoesNotResurrectAccountDeletedWhileFlushIsInFlight() throws Exception {
        BlockingRepository repository = new BlockingRepository(true);
        AccountService service = newService(repository);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            UUID accountId = UUID.randomUUID();

            assertTrue(service.createAccount(accountId, "Alice"));

            Future<?> flushFuture = executor.submit(() -> service.flushAccount(accountId));
            assertTrue(repository.upsertStarted.await(2, TimeUnit.SECONDS));

            Future<Boolean> deleteFuture = executor.submit(() -> service.deleteAccount(accountId));
            assertThrows(TimeoutException.class, () -> deleteFuture.get(200, TimeUnit.MILLISECONDS));

            repository.allowUpsert.countDown();

            flushFuture.get(2, TimeUnit.SECONDS);
            assertTrue(deleteFuture.get(2, TimeUnit.SECONDS));
            assertFalse(repository.loadAccount(accountId).isPresent());

            service.shutdown();
        } finally {
            repository.allowUpsert.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void failedDeleteMarksLeaderboardDirtyAfterRestoringAccount() throws Exception {
        BlockingRepository repository = new BlockingRepository(false, true, true);
        AccountService service = newService(repository);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            UUID accountId = UUID.randomUUID();
            assertTrue(service.createAccount(accountId, "Alice"));
            service.flushDirty();
            service.refreshLeaderboards();
            assertEquals("Alice", service.getLeaderboardPage(0, 10).entries().getFirst().name());

            assertTrue(service.renameAccount(accountId, "Alicia"));
            Future<AccountService.DeleteAccountStatus> deleteFuture =
                    executor.submit(() -> service.deleteAccountDetailed(accountId));
            assertTrue(repository.deleteStarted.await(2, TimeUnit.SECONDS));

            // Rebuild while the account is temporarily absent from the live registry.
            service.refreshLeaderboards();
            assertEquals(0, service.getLeaderboardPage(0, 10).totalEntries());

            repository.allowDelete.countDown();
            assertEquals(AccountService.DeleteAccountStatus.FAILED,
                    deleteFuture.get(2, TimeUnit.SECONDS));

            // The rollback must make another refresh eligible even though no balance changed.
            service.refreshLeaderboards();
            LeaderboardView restored = service.getLeaderboardPage(0, 10);
            assertEquals(1, restored.totalEntries());
            assertEquals("Alicia", restored.entries().getFirst().name());

            service.shutdown();
        } finally {
            repository.allowDelete.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void payWithTaxTransfersCorrectAmountsAndLogsBothEntries() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "pay-tax-test");
        try {
            AccountService service = newServiceWithTax(repository, 10.0);
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();
            service.createAccount(aliceId, "Alice");
            service.createAccount(bobId, "Bob");
            // Give Alice enough balance to pay
            service.deposit(aliceId, new BigDecimal("15.00")); // Alice now has 20.00

            PayResult result = service.pay(aliceId, bobId, new BigDecimal("10.00"));

            assertTrue(result.isSuccess());
            // Alice paid 10.00; after 10% tax Bob receives 9.00
            assertEquals(0, new BigDecimal("10.00").compareTo(service.getBalance(aliceId)));
            assertEquals(0, new BigDecimal("14.00").compareTo(service.getBalance(bobId)));
            assertEquals(0, new BigDecimal("1.00").compareTo(result.getTax()));
            assertEquals(0, new BigDecimal("9.00").compareTo(result.getReceived()));

            service.shutdown();

            // Verify history entries were persisted
            AccountService reader = newServiceWithTax(repository, 10.0);
            reader.loadAll();
            // Alice: GIVE (deposit) + PAY_SENT = 2
            assertEquals(2, reader.countTransactions(aliceId));
            // Bob: PAY_RECEIVED = 1
            assertEquals(1, reader.countTransactions(bobId));
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void balanceSetAndResetArePersistedCorrectly() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "set-reset-test");
        try {
            AccountService service = newService(repository);
            UUID id = UUID.randomUUID();
            service.createAccount(id, "Alice");

            service.set(id, new BigDecimal("42.00"));
            assertEquals(0, new BigDecimal("42.00").compareTo(service.getBalance(id)));

            service.reset(id);
            assertEquals(0, new BigDecimal("5.00").compareTo(service.getBalance(id))); // starting balance

            service.shutdown();

            // Reload and verify persisted value after shutdown flush
            AccountService reader = newService(repository);
            reader.loadAll();
            assertEquals(0, new BigDecimal("5.00").compareTo(reader.getBalance(id)));
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void balanceMutationDoesNotImmediatelyInvalidateBalTopCache() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "baltop-refresh-test");
        try {
            AccountService service = newService(repository);
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();

            service.createAccount(aliceId, "Alice");
            service.createAccount(bobId, "Bob");
            service.deposit(aliceId, new BigDecimal("45.00"));
            service.refreshLeaderboards();

            // Seed the cache: Alice is currently #1
            LeaderboardView first = service.getLeaderboardPage(0, 10);
            assertEquals("Alice", first.entries().getFirst().name());

            // Bob now has more money in memory, but the cache is still fresh (TTL not expired)
            service.deposit(bobId, new BigDecimal("100.00"));

            LeaderboardView cached = service.getLeaderboardPage(0, 10);
            assertEquals("Alice", cached.entries().getFirst().name());

            service.refreshLeaderboards();
            assertEquals("Bob", service.getLeaderboardPage(0, 10).entries().getFirst().name());

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void renameRefreshesBalTopSnapshotOnBackgroundRefresh() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "baltop-rename-test");
        try {
            AccountService service = newService(repository);
            UUID aliceId = UUID.randomUUID();

            service.createAccount(aliceId, "Alice");
            service.refreshLeaderboards();
            LeaderboardView first = service.getLeaderboardPage(0, 10);
            assertEquals("Alice", first.entries().getFirst().name());

            assertTrue(service.renameAccount(aliceId, "Alicia"));

            assertEquals("Alice", service.getLeaderboardPage(0, 10).entries().getFirst().name());
            service.refreshLeaderboards();
            LeaderboardView refreshed = service.getLeaderboardPage(0, 10);
            assertEquals("Alicia", refreshed.entries().getFirst().name());

            service.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void pruneHistoryRemovesTransactionsOlderThanRetentionDays() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "prune-service-test");
        try {
            // Insert transactions directly with old timestamps
            UUID id = UUID.randomUUID();
            repository.upsertBatch(List.of(
                    new dev.alexisbinh.openeco.model.AccountRecord(id, "Alice", new BigDecimal("5.00"), 1L, 1L)));

            long twoDaysAgoMs = System.currentTimeMillis() - 2L * 86_400_000L;
            long oneDayAgoMs = System.currentTimeMillis() - 86_400_000L;
            long nowMs = System.currentTimeMillis();

            repository.insertTransaction(new dev.alexisbinh.openeco.model.TransactionEntry(
                    TransactionType.GIVE, null, id, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, twoDaysAgoMs));
            repository.insertTransaction(new dev.alexisbinh.openeco.model.TransactionEntry(
                    TransactionType.GIVE, null, id, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, oneDayAgoMs));
            repository.insertTransaction(new dev.alexisbinh.openeco.model.TransactionEntry(
                    TransactionType.GIVE, null, id, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, nowMs));

            AccountService service = newServiceWithRetention(repository, 1);
            service.loadAll();

            // Prune: keep only last 1 day → the entry from 2 days ago should be removed
            service.pruneHistory();
            service.shutdown();

            // Verify directly through repository — retention prune uses the transaction executor,
            // so we need to wait for shutdown before checking.
            int remaining = repository.countTransactions(id);
            // The 2-days-old entry is removed; the 1-day-old and now entries remain (2)
            // Note: the exact count depends on timing—at minimum the 2-day-old one should be gone.
            assertTrue(remaining < 3, "Expected fewer than 3 transactions after pruning; got " + remaining);
        } finally {
            repository.close();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static AccountService newService(AccountRepository repository) {
        return newServiceWithConfig(repository, testConfig(0.0, -1));
    }

    private static AccountRecord getLiveRecord(AccountService service, UUID id) throws Exception {
        Field registryField = AccountService.class.getDeclaredField("accountRegistry");
        registryField.setAccessible(true);
        Object registry = registryField.get(service);

        Method getLiveRecord = registry.getClass().getDeclaredMethod("getLiveRecord", UUID.class);
        getLiveRecord.setAccessible(true);
        return (AccountRecord) getLiveRecord.invoke(registry, id);
    }

    private static AccountService newServiceWithConfig(AccountRepository repository, YamlConfiguration config) {
        return new AccountService(
                repository,
                Logger.getLogger("openeco-test"),
                "openeco-test",
                config,
                event -> { }
        );
    }

    private static AccountService newService(JdbcAccountRepository repository) {
        return newService((AccountRepository) repository);
    }

    private static AccountService newServiceWithTax(JdbcAccountRepository repository, double taxPercent) {
        return newServiceWithConfig(repository, testConfig(taxPercent, -1));
    }

    private static AccountService newServiceWithRetention(JdbcAccountRepository repository, int retentionDays) {
        return newServiceWithConfig(repository, testConfig(0.0, retentionDays));
    }

    @Test
    void validatesLazyCacheLimitsOnlyWhenRetentionIsActive() {
        BlockingRepository repository = new BlockingRepository();

        YamlConfiguration eager = testConfig(0.0, -1);
        eager.set("account-loading.mode", "eager");
        eager.set("account-loading.lazy.cache.maximum-size", 0);
        eager.set("account-loading.lazy.cache.expire-after-access-minutes", 0);
        AccountService eagerService = assertDoesNotThrow(() -> newServiceWithConfig(repository, eager));
        eagerService.shutdown();

        YamlConfiguration noRetention = testConfig(0.0, -1);
        noRetention.set("account-loading.mode", "lazy");
        noRetention.set("account-loading.lazy.cache.enabled", false);
        noRetention.set("account-loading.lazy.cache.maximum-size", 0);
        noRetention.set("account-loading.lazy.cache.expire-after-access-minutes", 0);
        AccountService noRetentionService = assertDoesNotThrow(() -> newServiceWithConfig(repository, noRetention));
        noRetentionService.shutdown();

        YamlConfiguration retained = testConfig(0.0, -1);
        retained.set("account-loading.mode", "lazy");
        retained.set("account-loading.lazy.cache.enabled", true);
        retained.set("account-loading.lazy.cache.maximum-size", 0);
        assertThrows(IllegalArgumentException.class, () -> newServiceWithConfig(repository, retained));
    }

    private static YamlConfiguration testConfig(double taxPercent, int retentionDays) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currency.id", "openeco");
        config.set("currency.name-singular", "Dollar");
        config.set("currency.name-plural", "Dollars");
        config.set("currency.decimal-digits", 2);
        config.set("currency.starting-balance", 5.00);
        config.set("currency.max-balance", -1);
        config.set("pay.cooldown-seconds", 0);
        config.set("pay.tax-percent", taxPercent);
        config.set("pay.min-amount", 0.01);
        config.set("baltop.refresh-interval-seconds", 30);
        config.set("history.retention-days", retentionDays);
        config.set("account-loading.mode", "eager");
        return config;
    }

    private static YamlConfiguration multiCurrencyConfig(String defaultCurrencyId) {
        return multiCurrencyConfig(defaultCurrencyId, "gems");
    }

    private static YamlConfiguration multiCurrencyConfig(String defaultCurrencyId, String secondaryCurrencyId) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", defaultCurrencyId);
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.openeco.starting-balance", 0.0);
        config.set("currencies.definitions.openeco.max-balance", -1.0);
        config.set("currencies.definitions." + secondaryCurrencyId + ".name-singular", "Gem");
        config.set("currencies.definitions." + secondaryCurrencyId + ".name-plural", "Gems");
        config.set("currencies.definitions." + secondaryCurrencyId + ".decimal-digits", 0);
        config.set("currencies.definitions." + secondaryCurrencyId + ".starting-balance", 5.0);
        config.set("currencies.definitions." + secondaryCurrencyId + ".max-balance", -1.0);
        config.set("pay.cooldown-seconds", 0);
        config.set("pay.tax-percent", 0.0);
        config.set("pay.min-amount", 0.01);
        config.set("baltop.refresh-interval-seconds", 30);
        config.set("history.retention-days", -1);
        config.set("account-loading.mode", "eager");
        return config;
    }

    private static final class BlockingRepository implements AccountRepository {

        private final CountDownLatch transactionInsertStarted = new CountDownLatch(1);
        private final CountDownLatch allowTransactionInsert = new CountDownLatch(1);
        private final CountDownLatch upsertStarted = new CountDownLatch(1);
        private final CountDownLatch allowUpsert = new CountDownLatch(1);
        private final CountDownLatch deleteStarted = new CountDownLatch(1);
        private final CountDownLatch allowDelete = new CountDownLatch(1);
        private final CountDownLatch nameLoadStarted = new CountDownLatch(1);
        private final CountDownLatch allowNameLoad = new CountDownLatch(1);
        private final AtomicInteger nameLoadCalls = new AtomicInteger();
        private final boolean blockUpsert;
        private final boolean blockDelete;
        private final boolean failDelete;
        private final boolean failUpsert;
        private final boolean blockNameLoad;
        private final List<TransactionEntry> transactions = new ArrayList<>();
        private List<AccountRecord> lastUpsertedRecords = List.of();
        private int upsertCalls;

        private BlockingRepository() {
            this(false, false, false, false, false);
        }

        private BlockingRepository(boolean blockUpsert) {
            this(blockUpsert, false, false, false, false);
        }

        private BlockingRepository(boolean blockUpsert, boolean blockDelete, boolean failDelete) {
            this(blockUpsert, blockDelete, failDelete, false, false);
        }

        private BlockingRepository(boolean blockUpsert, boolean blockDelete, boolean failDelete, boolean failUpsert) {
            this(blockUpsert, blockDelete, failDelete, failUpsert, false);
        }

        private BlockingRepository(boolean blockUpsert, boolean blockDelete, boolean failDelete,
                                   boolean failUpsert, boolean blockNameLoad) {
            this.blockUpsert = blockUpsert;
            this.blockDelete = blockDelete;
            this.failDelete = failDelete;
            this.failUpsert = failUpsert;
            this.blockNameLoad = blockNameLoad;
        }

        @Override
        public synchronized void loadBatches(int batchSize, AccountBatchConsumer consumer) throws SQLException {
            consumer.accept(new ArrayList<>(lastUpsertedRecords));
        }

        @Override
        public java.util.Optional<AccountRecord> loadAccount(UUID id) {
            return lastUpsertedRecords.stream().filter(r -> r.getId().equals(id)).findFirst()
                    .map(AccountRecord::snapshot);
        }

        @Override
        public Optional<AccountRecord> loadAccountByName(String normalizedName) throws SQLException {
            nameLoadCalls.incrementAndGet();
            Optional<AccountRecord> result;
            synchronized (this) {
                result = lastUpsertedRecords.stream()
                        .filter(record -> record.getLastKnownName().equalsIgnoreCase(normalizedName))
                        .findFirst()
                        .map(AccountRecord::snapshot);
            }
            if (blockNameLoad) {
                nameLoadStarted.countDown();
                try {
                    if (!allowNameLoad.await(5, TimeUnit.SECONDS)) {
                        throw new SQLException("Timed out waiting to allow name load");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted while waiting to load by name", e);
                }
            }
            return result;
        }

        @Override
        public void upsertBatch(Collection<AccountRecord> records) throws SQLException {
            upsertStarted.countDown();
            if (failUpsert) throw new SQLException("expected upsert failure");
            if (blockUpsert) {
                try {
                    if (!allowUpsert.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to allow account upsert");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting to allow account upsert", e);
                }
            }

            synchronized (this) {
                lastUpsertedRecords = records.stream()
                        .map(AccountRecord::snapshot)
                        .toList();
                upsertCalls++;
            }
        }

        @Override
        public synchronized void delete(UUID accountId) throws SQLException {
            deleteStarted.countDown();
            if (blockDelete) {
                try {
                    if (!allowDelete.await(5, TimeUnit.SECONDS)) {
                        throw new SQLException("Timed out waiting to delete account");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted while waiting to delete account", e);
                }
            }
            if (failDelete) {
                throw new SQLException("expected delete failure");
            }
            lastUpsertedRecords = lastUpsertedRecords.stream()
                    .filter(record -> !record.getId().equals(accountId))
                    .toList();
        }

        @Override
        public void close() {
            // No-op for this test repository.
        }

        @Override
        public synchronized void insertTransaction(TransactionEntry entry) throws SQLException {
            transactionInsertStarted.countDown();
            try {
                if (!allowTransactionInsert.await(5, TimeUnit.SECONDS)) {
                    throw new SQLException("Timed out waiting to insert transaction");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("Interrupted while waiting to insert transaction", e);
            }
            transactions.add(entry);
        }

        @Override
        public synchronized List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset) {
            return filterTransactions(targetId, null, 0, Long.MAX_VALUE, limit, offset);
        }

        @Override
        public synchronized List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
                TransactionType type, long fromMs, long toMs) {
            return filterTransactions(targetId, type, fromMs, toMs, limit, offset);
        }

        @Override
        public synchronized List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
                TransactionType type, long fromMs, long toMs, String currencyId) {
            return filterTransactions(targetId, type, fromMs, toMs, limit, offset);
        }

        @Override
        public synchronized int countTransactions(UUID targetId) {
            return filterTransactions(targetId, null, 0, Long.MAX_VALUE, Integer.MAX_VALUE, 0).size();
        }

        @Override
        public synchronized int countTransactions(UUID targetId, TransactionType type, long fromMs, long toMs) {
            return filterTransactions(targetId, type, fromMs, toMs, Integer.MAX_VALUE, 0).size();
        }

        @Override
        public synchronized int countTransactions(UUID targetId, TransactionType type,
                long fromMs, long toMs, String currencyId) {
            return filterTransactions(targetId, type, fromMs, toMs, Integer.MAX_VALUE, 0).size();
        }

        @Override
        public synchronized int pruneTransactions(long cutoffMs) {
            int before = transactions.size();
            transactions.removeIf(entry -> entry.getTimestamp() < cutoffMs);
            return before - transactions.size();
        }

        private List<TransactionEntry> filterTransactions(UUID targetId, TransactionType type,
                long fromMs, long toMs, int limit, int offset) {
            return transactions.stream()
                    .filter(entry -> entry.getTargetId().equals(targetId))
                    .filter(entry -> type == null || entry.getType() == type)
                    .filter(entry -> entry.getTimestamp() >= fromMs)
                    .filter(entry -> entry.getTimestamp() <= toMs)
                    .sorted(Comparator.comparingLong(TransactionEntry::getTimestamp).reversed())
                    .skip(offset)
                    .limit(limit)
                    .toList();
        }
    }
}
