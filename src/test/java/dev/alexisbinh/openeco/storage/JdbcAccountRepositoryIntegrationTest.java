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

package dev.alexisbinh.openeco.storage;

import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.LeaderboardExclusions;
import dev.alexisbinh.openeco.service.LeaderboardView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class JdbcAccountRepositoryIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void legacySchemaRejectsCaseInsensitiveDuplicateNamesBeforeAddingUniqueIndex() throws Exception {
        String filename = "legacy-duplicate-name-test";
        try (Connection connection = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
             Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id VARCHAR(36) NOT NULL PRIMARY KEY,
                    name VARCHAR(16) NOT NULL,
                    balance DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT NOT NULL,
                    updated_at BIGINT NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type VARCHAR(16) NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id VARCHAR(36) NOT NULL,
                    amount DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after DECIMAL(30,8) NOT NULL,
                    ts BIGINT NOT NULL
                )
                """);
            stmt.execute("INSERT INTO accounts VALUES('" + UUID.randomUUID() + "','Alice',0,1,1)");
            stmt.execute("INSERT INTO accounts VALUES('" + UUID.randomUUID() + "','alice',0,1,1)");
        }

        SQLException error = assertThrows(SQLException.class,
                () -> new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename));
        assertTrue(error.getMessage().contains("Duplicate stored account name"));
    }

    @Test
    void lazyLookupAndLeaderboardQueriesWorkOnLocalDialects() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "lazy-query-" + dialect.name().toLowerCase() + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            JdbcAccountRepository repository = new JdbcAccountRepository(
                    dialect, tempDir.toString(), filename, "openeco");
            try {
                UUID aliceId = UUID.randomUUID();
                UUID bobId = UUID.randomUUID();
                AccountRecord alice = new AccountRecord(aliceId, "Alice", new BigDecimal("20.00"), 1L, 1L);
                AccountRecord bob = new AccountRecord(bobId, "Bob", new BigDecimal("10.00"), 1L, 1L);
                repository.upsertBatch(List.of(alice, bob));

                if (dialect == DatabaseDialect.H2) {
                    try (Connection connection = DriverManager.getConnection(
                            dialect.getJdbcUrl(tempDir.toString(), filename));
                         PreparedStatement duplicate = connection.prepareStatement(
                                 "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
                        duplicate.setString(1, aliceId.toString());
                        duplicate.setString(2, "OpenEco");
                        duplicate.setString(3, "openeco");
                        duplicate.setBigDecimal(4, BigDecimal.ONE);
                        duplicate.setLong(5, 2L);
                        duplicate.executeUpdate();
                    }
                    assertEquals(List.of(bobId, aliceId), repository.loadLeaderboardPage("OPENeco", 0, 10)
                            .entries().stream().map(entry -> entry.accountId()).toList());
                    assertEquals(2, repository.loadLeaderboardPage("openeco", 0, 10).entries().size());
                    assertEquals(2, repository.loadLeaderboardRank("openeco", aliceId));
                }

                assertEquals(aliceId, repository.loadAccountByName("aLiCe").orElseThrow().getId());
                assertTrue(repository.isNameClaimedByAnother(bobId, "alice"));
                assertFalse(repository.insertAccount(
                        new AccountRecord(UUID.randomUUID(), "ALICE", BigDecimal.ZERO, 1L, 1L)));
                if (dialect == DatabaseDialect.SQLITE) {
                    assertEquals(List.of(aliceId, bobId), repository.loadLeaderboardPage("openeco", 0, 10)
                            .entries().stream().map(entry -> entry.accountId()).toList());
                    assertEquals(1, repository.loadLeaderboardRank("openeco", aliceId));
                    assertEquals(2, repository.loadLeaderboardRank("openeco", bobId));
                }
                assertEquals(-1, repository.loadLeaderboardRank("openeco", UUID.randomUUID()));
            } finally {
                repository.close();
            }
        }
    }

    @Test
    void leaderboardExclusionsFilterPagesTotalsAndRanksOnLocalDialects() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "leaderboard-exclusions-" + dialect.name().toLowerCase()
                    + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            JdbcAccountRepository repository = new JdbcAccountRepository(
                    dialect, tempDir.toString(), filename, "openeco");
            try {
                UUID aliceId = UUID.randomUUID();
                UUID bobId = UUID.randomUUID();
                UUID carolId = UUID.randomUUID();
                repository.upsertBatch(List.of(
                        new AccountRecord(aliceId, "Alice", new BigDecimal("30.00"), 1L, 1L),
                        new AccountRecord(bobId, "Bob", new BigDecimal("20.00"), 1L, 1L),
                        new AccountRecord(carolId, "Carol", new BigDecimal("10.00"), 1L, 1L)));

                LeaderboardExclusions exclusions =
                        LeaderboardExclusions.of(List.of("bob", carolId.toString()));
                LeaderboardView page = repository.loadLeaderboardPage("openeco", 0, 10, exclusions);

                assertEquals(1, page.totalEntries(), dialect.name());
                assertEquals(List.of(aliceId), page.entries().stream()
                        .map(entry -> entry.accountId()).toList(), dialect.name());
                assertEquals(1, repository.loadLeaderboardRank("openeco", aliceId, exclusions), dialect.name());
                assertEquals(-1, repository.loadLeaderboardRank("openeco", bobId, exclusions), dialect.name());
                assertEquals(3, repository.loadLeaderboardPage("openeco", 0, 10).totalEntries(), dialect.name());
            } finally {
                repository.close();
            }
        }
    }

    @Test
    void sumBalancesDeduplicatesCaseVariantsAndExcludesSystemAccounts() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "sum-balances-" + dialect.name().toLowerCase(Locale.ROOT)
                    + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            JdbcAccountRepository repository = new JdbcAccountRepository(
                    dialect, tempDir.toString(), filename, "openeco");
            try {
                UUID aliceId = UUID.randomUUID();
                UUID bobId = UUID.randomUUID();
                UUID treasuryId = UUID.randomUUID();
                AccountRecord alice = new AccountRecord(aliceId, "Alice", new BigDecimal("20.00"), 1L, 1L);
                AccountRecord bob = new AccountRecord(bobId, "Bob", new BigDecimal("10.50"), 1L, 1L);
                AccountRecord treasury = new AccountRecord(treasuryId, "Server-Treasury", "openeco",
                        java.util.Map.of("openeco", new BigDecimal("500.00")), 1L, 1L, true);
                repository.upsertBatch(List.of(alice, bob, treasury));

                if (dialect == DatabaseDialect.H2) {
                    try (Connection connection = DriverManager.getConnection(
                            dialect.getJdbcUrl(tempDir.toString(), filename));
                         PreparedStatement duplicate = connection.prepareStatement(
                                 "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
                        duplicate.setString(1, aliceId.toString());
                        duplicate.setString(2, "OpenEco");
                        duplicate.setString(3, "openeco");
                        duplicate.setBigDecimal(4, new BigDecimal("99.00"));
                        duplicate.setLong(5, 2L);
                        duplicate.executeUpdate();
                    }
                    // Latest row (99.00) wins over 20.00; no double-counting (99.00 + 10.50 = 109.50)
                    assertEquals(0, new BigDecimal("109.50").compareTo(repository.sumBalances("OPENeco", false)));
                    assertEquals(0, new BigDecimal("609.50").compareTo(repository.sumBalances("OPENeco", true)));
                } else {
                    assertEquals(0, new BigDecimal("30.50").compareTo(repository.sumBalances("openeco", false)));
                    assertEquals(0, new BigDecimal("530.50").compareTo(repository.sumBalances("openeco", true)));
                }
                assertEquals(0, BigDecimal.ZERO.compareTo(repository.sumBalances("gems", false)));
            } finally {
                repository.close();
            }
        }
    }

    @Test
    void upsertLoadHistoryAndDeleteWorkAgainstH2() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "economy-test");
        try {
            UUID accountId = UUID.randomUUID();
            AccountRecord account = new AccountRecord(accountId, "Alice", new BigDecimal("10.00"), 100L, 200L);
            TransactionEntry transaction = new TransactionEntry(
                    TransactionType.GIVE,
                    null,
                    accountId,
                    new BigDecimal("5.00"),
                    new BigDecimal("10.00"),
                    new BigDecimal("15.00"),
                    300L);

            repository.upsertBatch(List.of(account));
            repository.insertTransaction(transaction);

            List<AccountRecord> loadedAccounts = repository.loadAll();
            assertEquals(1, loadedAccounts.size());
            assertEquals("Alice", loadedAccounts.getFirst().getLastKnownName());
            assertEquals(0, new BigDecimal("10.00").compareTo(loadedAccounts.getFirst().getBalance()));

            List<TransactionEntry> history = repository.getTransactions(accountId, 10, 0);
            assertEquals(1, history.size());
            assertEquals(TransactionType.GIVE, history.getFirst().getType());
            assertEquals(1, repository.countTransactions(accountId));

            repository.delete(accountId);

            assertTrue(repository.loadAll().isEmpty());
            assertEquals(0, repository.countTransactions(accountId));
        } finally {
            repository.close();
        }
    }

    @Test
    void pruneTransactionsDeletesEntriesOlderThanCutoff() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "prune-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Alice", BigDecimal.ZERO, 1L, 1L)));

            long old = 1_000L;
            long recent = System.currentTimeMillis();
            long cutoff = recent - 1_000L; // everything before 1 second ago is "old"

            repository.insertTransaction(txAt(accountId, old));
            repository.insertTransaction(txAt(accountId, recent));

            int deleted = repository.pruneTransactions(cutoff);

            assertEquals(1, deleted);
            List<TransactionEntry> remaining = repository.getTransactions(accountId, 10, 0);
            assertEquals(1, remaining.size());
            assertEquals(recent, remaining.getFirst().getTimestamp());
        } finally {
            repository.close();
        }
    }

    @Test
    void pruneTransactionsReturnsZeroWhenNothingMatches() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "prune-empty-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Bob", BigDecimal.ZERO, 1L, 1L)));
            repository.insertTransaction(txAt(accountId, System.currentTimeMillis()));

            int deleted = repository.pruneTransactions(1L); // cutoff = epoch start, nothing matches

            assertEquals(0, deleted);
            assertEquals(1, repository.countTransactions(accountId));
        } finally {
            repository.close();
        }
    }

    @Test
    void pruneTransactionsDeletesAllEntriesWhenCutoffIsInFuture() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "prune-all-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Carol", BigDecimal.ZERO, 1L, 1L)));
            repository.insertTransaction(txAt(accountId, 1_000L));
            repository.insertTransaction(txAt(accountId, 2_000L));
            repository.insertTransaction(txAt(accountId, 3_000L));

            int deleted = repository.pruneTransactions(Long.MAX_VALUE);

            assertEquals(3, deleted);
            assertEquals(0, repository.countTransactions(accountId));
        } finally {
            repository.close();
        }
    }

    @Test
    void historyPaginationReturnsCorrectSlice() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "pagination-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Dave", BigDecimal.ZERO, 1L, 1L)));

            for (int i = 1; i <= 5; i++) {
                repository.insertTransaction(txAt(accountId, (long) i * 1_000L));
            }

            // Page size 2: page 1 → the 2 newest entries (ts=5000, ts=4000)
            List<TransactionEntry> page1 = repository.getTransactions(accountId, 2, 0);
            assertEquals(2, page1.size());
            assertEquals(5_000L, page1.get(0).getTimestamp());
            assertEquals(4_000L, page1.get(1).getTimestamp());

            // Page 2: offset 2 → ts=3000, ts=2000
            List<TransactionEntry> page2 = repository.getTransactions(accountId, 2, 2);
            assertEquals(2, page2.size());
            assertEquals(3_000L, page2.get(0).getTimestamp());

            // Offset past all entries → empty
            List<TransactionEntry> empty = repository.getTransactions(accountId, 2, 100);
            assertTrue(empty.isEmpty());
        } finally {
            repository.close();
        }
    }

    @Test
    void loadAllPreservesUpdatedAtWhenPersistedBalancesExist() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "updated-at-load-test");
        try {
            UUID accountId = UUID.randomUUID();
            AccountRecord account = new AccountRecord(
                    accountId,
                    "Eli",
                    "openeco",
                    java.util.Map.of("openeco", new BigDecimal("10.00"), "gems", new BigDecimal("3")),
                    100L,
                    200L);
            account.setFrozen(true);

            repository.upsertBatch(List.of(account));

            AccountRecord loaded = repository.loadAll().getFirst();
            assertEquals(200L, loaded.getUpdatedAt());
            assertTrue(loaded.isFrozen());
            assertEquals(0, new BigDecimal("10.00").compareTo(loaded.getBalance("openeco")));
            assertEquals(0, new BigDecimal("3").compareTo(loaded.getBalance("gems")));
        } finally {
            repository.close();
        }
    }

    @Test
    void historyCurrencyFiltersIgnoreStoredCase() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "history-case-filter-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Finn", BigDecimal.ZERO, 1L, 1L)));
            repository.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE,
                    null,
                    accountId,
                    BigDecimal.ONE,
                    BigDecimal.ZERO,
                    BigDecimal.ONE,
                    1_000L,
                    null,
                    null,
                    "gems"));

            assertEquals(1, repository.countTransactions(accountId, "GEMS"));
            assertEquals(1, repository.getTransactions(accountId, 10, 0, "GEMS").size());
        } finally {
            repository.close();
        }
    }

    @Test
    void insertTransactionMakesSameMillisecondEntriesMonotonicPerAccount() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "history-monotonic-ts-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Gina", BigDecimal.ZERO, 1L, 1L)));

            repository.insertTransaction(txAt(accountId, 1_000L, TransactionType.GIVE));
            repository.insertTransaction(txAt(accountId, 1_000L, TransactionType.TAKE));
            repository.insertTransaction(txAt(accountId, 1_000L, TransactionType.RESET));

            List<Long> timestamps = repository.getTransactions(accountId, 10, 0).stream()
                    .map(TransactionEntry::getTimestamp)
                    .toList();

            assertEquals(List.of(1_002L, 1_001L, 1_000L), timestamps);
            assertEquals(List.of(1_002L, 1_001L), repository.getTransactions(accountId, 2, 0).stream()
                    .map(TransactionEntry::getTimestamp)
                    .toList());
            assertEquals(List.of(1_000L), repository.getTransactions(accountId, 2, 2).stream()
                    .map(TransactionEntry::getTimestamp)
                    .toList());
        } finally {
            repository.close();
        }
    }

    @Test
    void upsertBatchOnNoOpIsIdempotent() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "upsert-empty-test");
        try {
            // Should not throw even with empty collection
            repository.upsertBatch(List.of());
            assertTrue(repository.loadAll().isEmpty());
        } finally {
            repository.close();
        }
    }

    private static TransactionEntry txAt(UUID accountId, long ts) {
        return new TransactionEntry(TransactionType.GIVE, null, accountId,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, ts);
    }

    private static TransactionEntry txAt(UUID accountId, long ts, TransactionType type) {
        return new TransactionEntry(type, null, accountId,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, ts);
    }

    @Test
    void filteredGetTransactionsByType() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "filter-type-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Eve", BigDecimal.ZERO, 1L, 1L)));

            repository.insertTransaction(txAt(accountId, 1000L, TransactionType.GIVE));
            repository.insertTransaction(txAt(accountId, 2000L, TransactionType.TAKE));
            repository.insertTransaction(txAt(accountId, 3000L, TransactionType.GIVE));

            List<TransactionEntry> onlyGive = repository.getTransactions(
                    accountId, 10, 0, TransactionType.GIVE, 0, Long.MAX_VALUE);
            assertEquals(2, onlyGive.size());
            assertTrue(onlyGive.stream().allMatch(e -> e.getType() == TransactionType.GIVE));

            int countGive = repository.countTransactions(accountId, TransactionType.GIVE, 0, Long.MAX_VALUE);
            assertEquals(2, countGive);

            int countTake = repository.countTransactions(accountId, TransactionType.TAKE, 0, Long.MAX_VALUE);
            assertEquals(1, countTake);
        } finally {
            repository.close();
        }
    }

    @Test
    void filteredGetTransactionsByTimeRange() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "filter-time-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Frank", BigDecimal.ZERO, 1L, 1L)));

            repository.insertTransaction(txAt(accountId, 1000L));
            repository.insertTransaction(txAt(accountId, 2000L));
            repository.insertTransaction(txAt(accountId, 3000L));
            repository.insertTransaction(txAt(accountId, 4000L));

            List<TransactionEntry> range = repository.getTransactions(
                    accountId, 10, 0, null, 2000L, 3000L);
            assertEquals(2, range.size());
            assertTrue(range.stream().allMatch(e -> e.getTimestamp() >= 2000L && e.getTimestamp() <= 3000L));

            int count = repository.countTransactions(accountId, null, 2000L, 3000L);
            assertEquals(2, count);
        } finally {
            repository.close();
        }
    }

    @Test
    void filteredGetTransactionsWithNoFilterReturnsAll() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "filter-none-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Grace", BigDecimal.ZERO, 1L, 1L)));

            repository.insertTransaction(txAt(accountId, 1000L, TransactionType.GIVE));
            repository.insertTransaction(txAt(accountId, 2000L, TransactionType.TAKE));

            List<TransactionEntry> all = repository.getTransactions(
                    accountId, 10, 0, null, 0, Long.MAX_VALUE);
            assertEquals(2, all.size());

            int count = repository.countTransactions(accountId, null, 0, Long.MAX_VALUE);
            assertEquals(2, count);
        } finally {
            repository.close();
        }
    }

    @Test
    void metadataRoundTripsThroughHistoryStorage() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "metadata-roundtrip-test");
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Helen", BigDecimal.ZERO, 1L, 1L)));
            repository.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE,
                    null,
                    accountId,
                    BigDecimal.ONE,
                    BigDecimal.ZERO,
                    BigDecimal.ONE,
                    1_000L,
                    "QuestAddon",
                    "Daily reward"));

            TransactionEntry stored = repository.getTransactions(accountId, 10, 0).getFirst();

            assertEquals("QuestAddon", stored.getSource());
            assertEquals("Daily reward", stored.getNote());
        } finally {
            repository.close();
        }
    }

    @Test
    void existingTransactionsTableIsUpgradedWithMetadataColumns() throws Exception {
        String filename = "legacy-metadata-schema-test";
        try (Connection connection = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
             Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL
                )
                """);
        }

        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename);
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Iris", BigDecimal.ZERO, 1L, 1L)));
            repository.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE,
                    null,
                    accountId,
                    BigDecimal.ONE,
                    BigDecimal.ZERO,
                    BigDecimal.ONE,
                    2_000L,
                    "QuestAddon",
                    "Migrated schema still stores metadata"));

            TransactionEntry stored = repository.getTransactions(accountId, 10, 0).getFirst();

            assertEquals("QuestAddon", stored.getSource());
            assertEquals("Migrated schema still stores metadata", stored.getNote());
        } finally {
            repository.close();
        }
    }

    @Test
    void existingSqliteTransactionsTableIsUpgradedWithMetadataColumns() throws Exception {
        String filename = "legacy-sqlite-metadata-schema-test.db";
        try (Connection connection = DriverManager.getConnection(DatabaseDialect.SQLITE.getJdbcUrl(tempDir.toString(), filename));
             Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL
                )
                """);
        }

        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.SQLITE, tempDir.toString(), filename);
        try {
            UUID accountId = UUID.randomUUID();
            repository.upsertBatch(List.of(new AccountRecord(accountId, "Judy", BigDecimal.ZERO, 1L, 1L)));
            repository.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE,
                    null,
                    accountId,
                    BigDecimal.ONE,
                    BigDecimal.ZERO,
                    BigDecimal.ONE,
                    2_500L,
                    "QuestAddon",
                    "SQLite schema still stores metadata"));

            TransactionEntry stored = repository.getTransactions(accountId, 10, 0).getFirst();

            assertEquals("QuestAddon", stored.getSource());
            assertEquals("SQLite schema still stores metadata", stored.getNote());
        } finally {
            repository.close();
        }
    }

    @Test
    void legacyH2SchemaBackfillsDefaultCurrencyBalancesAndHistory() throws Exception {
        String filename = "legacy-h2-currency-backfill-test";
        UUID accountId = UUID.randomUUID();
        try (Connection connection = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
             Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                INSERT INTO accounts(id,name,balance,created_at,updated_at)
                VALUES('%s','Alice',42.50,100,200)
                """.formatted(accountId));
            stmt.execute("""
                INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts)
                VALUES('GIVE',NULL,'%s',2.50,40.00,42.50,300)
                """.formatted(accountId));
        }

        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), filename, "gems");
        try {
            List<AccountRecord> loadedAccounts = repository.loadAll();
            assertEquals(1, loadedAccounts.size());
            assertEquals(0, new BigDecimal("42.50").compareTo(loadedAccounts.getFirst().getBalance()));

            try (Connection connection = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
                 PreparedStatement balancePs = connection.prepareStatement(
                         "SELECT balance FROM account_balances WHERE account_id=? AND currency_id=?");
                 PreparedStatement currencyPs = connection.prepareStatement(
                         "SELECT currency_id FROM transactions WHERE target_id=?")) {
                balancePs.setString(1, accountId.toString());
                balancePs.setString(2, "gems");
                try (ResultSet balanceRs = balancePs.executeQuery()) {
                    assertTrue(balanceRs.next());
                    assertEquals(0, new BigDecimal("42.50").compareTo(balanceRs.getBigDecimal(1)));
                }

                currencyPs.setString(1, accountId.toString());
                try (ResultSet currencyRs = currencyPs.executeQuery()) {
                    assertTrue(currencyRs.next());
                    assertEquals("gems", currencyRs.getString(1));
                }
            }
        } finally {
            repository.close();
        }
    }

    @Test
    void legacySqliteSchemaBackfillsDefaultCurrencyBalancesAndHistory() throws Exception {
        String filename = "legacy-sqlite-currency-backfill-test.db";
        UUID accountId = UUID.randomUUID();
        try (Connection connection = DriverManager.getConnection(DatabaseDialect.SQLITE.getJdbcUrl(tempDir.toString(), filename));
             Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                INSERT INTO accounts(id,name,balance,created_at,updated_at)
                VALUES('%s','Alice',42.50,100,200)
                """.formatted(accountId));
            stmt.execute("""
                INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts)
                VALUES('GIVE',NULL,'%s',2.50,40.00,42.50,300)
                """.formatted(accountId));
        }

        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.SQLITE, tempDir.toString(), filename, "gems");
        try {
            List<AccountRecord> loadedAccounts = repository.loadAll();
            assertEquals(1, loadedAccounts.size());
            assertEquals(0, new BigDecimal("42.50").compareTo(loadedAccounts.getFirst().getBalance()));

            try (Connection connection = DriverManager.getConnection(DatabaseDialect.SQLITE.getJdbcUrl(tempDir.toString(), filename));
                 PreparedStatement balancePs = connection.prepareStatement(
                         "SELECT balance FROM account_balances WHERE account_id=? AND currency_id=?");
                 PreparedStatement currencyPs = connection.prepareStatement(
                         "SELECT currency_id FROM transactions WHERE target_id=?")) {
                balancePs.setString(1, accountId.toString());
                balancePs.setString(2, "gems");
                try (ResultSet balanceRs = balancePs.executeQuery()) {
                    assertTrue(balanceRs.next());
                    assertEquals(0, new BigDecimal("42.50").compareTo(balanceRs.getBigDecimal(1)));
                }

                currencyPs.setString(1, accountId.toString());
                try (ResultSet currencyRs = currencyPs.executeQuery()) {
                    assertTrue(currencyRs.next());
                    assertEquals("gems", currencyRs.getString(1));
                }
            }
        } finally {
            repository.close();
        }
    }

    @Test
    void loadsAccountsInBoundedBatchesWithoutDuplicates() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "batch-load-test");
        try {
            List<AccountRecord> records = List.of(
                    new AccountRecord(UUID.randomUUID(), "Alice", new BigDecimal("1.00"), 1L, 1L),
                    new AccountRecord(UUID.randomUUID(), "Bob", new BigDecimal("2.00"), 1L, 1L),
                    new AccountRecord(UUID.randomUUID(), "Carol", new BigDecimal("3.00"), 1L, 1L));
            repository.upsertBatch(records);

            List<Integer> batchSizes = new java.util.ArrayList<>();
            List<AccountRecord> loaded = new java.util.ArrayList<>();
            repository.loadBatches(2, batch -> {
                batchSizes.add(batch.size());
                loaded.addAll(batch);
            });

            assertEquals(List.of(2, 1), batchSizes);
            assertEquals(3, loaded.size());
            assertEquals(3, loaded.stream().map(AccountRecord::getId).distinct().count());
        } finally {
            repository.close();
        }
    }

    @Test
    void failedBatchConsumerDoesNotPoisonTheConnectionForLaterScans() throws Exception {
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "failed-stream-consumer-test");
        try {
            repository.upsertBatch(List.of(
                    new AccountRecord(UUID.randomUUID(), "Alice", BigDecimal.ONE, 1L, 1L),
                    new AccountRecord(UUID.randomUUID(), "Bob", BigDecimal.TEN, 1L, 1L)));

            assertThrows(java.sql.SQLException.class, () -> repository.loadBatches(1, batch -> {
                throw new java.sql.SQLException("expected consumer failure");
            }));

            assertEquals(2, repository.loadAll().size());
        } finally {
            repository.close();
        }
    }

    @Test
    void schemaBackfillUsesSetBasedInsertAndDoesNotRescanOnSubsequentStartups() throws Exception {
        String filename = "startup-backfill-set-based-test";
        try (Connection connection = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
             Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL
                )
                """);
            for (int i = 0; i < 20; i++) {
                UUID id = UUID.randomUUID();
                stmt.execute("INSERT INTO accounts(id,name,balance,created_at,updated_at) VALUES('"
                        + id + "','Player" + i + "',10.00,100,200)");
                stmt.execute("INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts) VALUES('GIVE',NULL,'"
                        + id + "',10.00,0.00,10.00,300)");
            }
        }

        List<String> firstStartupSql = new java.util.concurrent.CopyOnWriteArrayList<>();
        JdbcAccountRepository firstRepo = new JdbcAccountRepository(
                recordingH2DataSource(filename, firstStartupSql), DatabaseDialect.H2, "openeco");
        try {
            assertEquals(20, firstRepo.loadAll().size());
            long perAccountBalanceLookups = firstStartupSql.stream()
                    .filter(sql -> sql.contains("SELECT 1 FROM account_balances"))
                    .count();
            assertEquals(0L, perAccountBalanceLookups,
                    "Initial backfill must not perform N+1 SELECT 1 queries per account: " + firstStartupSql);
            assertTrue(firstStartupSql.stream().anyMatch(sql -> sql.contains("ADD COLUMN id")),
                    "First startup on legacy H2 schema must add transactions.id column: " + firstStartupSql);
            assertTrue(firstStartupSql.stream().anyMatch(sql -> sql.contains("ADD PRIMARY KEY (id)")),
                    "First startup on legacy H2 schema must add transactions primary key: " + firstStartupSql);
        } finally {
            firstRepo.close();
        }

        List<String> secondStartupSql = new java.util.concurrent.CopyOnWriteArrayList<>();
        JdbcAccountRepository secondRepo = new JdbcAccountRepository(
                recordingH2DataSource(filename, secondStartupSql), DatabaseDialect.H2, "openeco");
        try {
            assertTrue(secondStartupSql.stream().noneMatch(sql -> sql.contains("INSERT INTO account_balances")),
                    "Subsequent startups must not re-run account_balances backfill: " + secondStartupSql);
            assertTrue(secondStartupSql.stream().noneMatch(sql -> sql.contains("UPDATE transactions SET currency_id")),
                    "Subsequent startups must not re-scan transactions table: " + secondStartupSql);
            assertTrue(secondStartupSql.stream().noneMatch(sql -> sql.contains("HAVING COUNT(*) > 1")),
                    "Subsequent startups must not re-run duplicate normalized_name scan when unique index exists: " + secondStartupSql);
            assertTrue(secondStartupSql.stream().noneMatch(sql -> sql.contains("ADD COLUMN id")),
                    "Subsequent startups must not re-add transactions.id column: " + secondStartupSql);
            assertTrue(secondStartupSql.stream().noneMatch(sql -> sql.contains("ADD PRIMARY KEY")),
                    "Subsequent startups must not re-add transactions primary key: " + secondStartupSql);
        } finally {
            secondRepo.close();
        }
    }

    @Test
    void createsTransactionTimestampIndexAndPrunesInBoundedBatches() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "tx-ts-index-prune-" + dialect.name().toLowerCase()
                    + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            JdbcAccountRepository repository = new JdbcAccountRepository(dialect, tempDir.toString(), filename);
            try {
                try (Connection conn = DriverManager.getConnection(dialect.getJdbcUrl(tempDir.toString(), filename))) {
                    assertTrue(transactionsHasPrimaryKey(conn), "Expected PRIMARY KEY on transactions for " + dialect);
                    DatabaseMetaData meta = conn.getMetaData();
                    boolean foundIndex = false;
                    for (String tableName : List.of("transactions", "TRANSACTIONS")) {
                        try (ResultSet rs = meta.getIndexInfo(null, null, tableName, false, false)) {
                            while (rs.next()) {
                                String indexName = rs.getString("INDEX_NAME");
                                if ("idx_tx_ts".equalsIgnoreCase(indexName)) {
                                    foundIndex = true;
                                }
                            }
                        }
                    }
                    assertTrue(foundIndex, "Expected idx_tx_ts on transactions for " + dialect);
                }

                UUID accountId = UUID.randomUUID();
                repository.upsertBatch(List.of(new AccountRecord(accountId, "Alice", BigDecimal.TEN, 1L, 1L)));
                for (int i = 0; i < 15; i++) {
                    repository.insertTransaction(new TransactionEntry(
                            TransactionType.GIVE, null, accountId, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE,
                            100L + i, null, null, "openeco"));
                }
                for (int i = 0; i < 3; i++) {
                    repository.insertTransaction(new TransactionEntry(
                            TransactionType.GIVE, null, accountId, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE,
                            2_000L + i, null, null, "openeco"));
                }

                int firstChunk = repository.pruneTransactionsBatch(1_000L, 6);
                assertTrue(firstChunk >= 6 && firstChunk < 15,
                        "Expected bounded batch prune (~6 rows), deleted " + firstChunk + " on " + dialect);

                int remainingTotal = repository.pruneTransactions(1_000L);
                assertEquals(15 - firstChunk, remainingTotal, dialect.name());
                assertEquals(3, repository.countTransactions(accountId), dialect.name());
            } finally {
                repository.close();
            }
        }
    }

    @Test
    void createsNormalizedCurrencyBalanceIndexAndBackfillsLegacyRowsOnce() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "legacy-balances-" + dialect.name().toLowerCase()
                    + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();
            try (Connection raw = DriverManager.getConnection(dialect.getJdbcUrl(tempDir.toString(), filename));
                 Statement stmt = raw.createStatement()) {
                stmt.execute("""
                    CREATE TABLE accounts (
                        id VARCHAR(36) NOT NULL PRIMARY KEY,
                        name VARCHAR(16) NOT NULL,
                        balance DECIMAL(30,8) NOT NULL DEFAULT 0,
                        created_at BIGINT NOT NULL,
                        updated_at BIGINT NOT NULL
                    )
                    """);
                stmt.execute("""
                    CREATE TABLE account_balances (
                        account_id VARCHAR(36) NOT NULL,
                        currency_id VARCHAR(32) NOT NULL,
                        balance DECIMAL(30,8) NOT NULL DEFAULT 0,
                        updated_at BIGINT NOT NULL,
                        PRIMARY KEY (account_id, currency_id)
                    )
                    """);
                stmt.execute("INSERT INTO accounts(id,name,balance,created_at,updated_at) VALUES('"
                        + aliceId + "','Alice',20.00,1,2)");
                stmt.execute("INSERT INTO accounts(id,name,balance,created_at,updated_at) VALUES('"
                        + bobId + "','Bob',50.00,1,2)");
                stmt.execute("INSERT INTO account_balances(account_id,currency_id,balance,updated_at) VALUES('"
                        + aliceId + "','OpenEco',20.00,2)");
                stmt.execute("INSERT INTO account_balances(account_id,currency_id,balance,updated_at) VALUES('"
                        + bobId + "','OPENECO',50.00,2)");
                stmt.execute("INSERT INTO account_balances(account_id,currency_id,balance,updated_at) VALUES('"
                        + aliceId + "','Gems',99.00,2)");
            }

            JdbcAccountRepository repo = new JdbcAccountRepository(dialect, tempDir.toString(), filename, "openeco");
            try {
                try (Connection conn = DriverManager.getConnection(dialect.getJdbcUrl(tempDir.toString(), filename))) {
                    java.sql.DatabaseMetaData meta = conn.getMetaData();
                    boolean foundIndex = false;
                    for (String table : List.of("account_balances", "ACCOUNT_BALANCES")) {
                        try (ResultSet rs = meta.getIndexInfo(null, null, table, false, false)) {
                            while (rs.next()) {
                                if ("idx_account_balances_currency_balance".equalsIgnoreCase(rs.getString("INDEX_NAME"))) {
                                    foundIndex = true;
                                }
                            }
                        }
                    }
                    assertTrue(foundIndex, "Expected idx_account_balances_currency_balance on " + dialect);
                }

                LeaderboardView page = repo.loadLeaderboardPage("openeco", 0, 10);
                assertEquals(List.of(bobId, aliceId), page.entries().stream().map(e -> e.accountId()).toList());
                assertEquals(1, repo.loadLeaderboardRank("GEMS", aliceId));
            } finally {
                repo.close();
            }
        }

        String h2Name = "legacy-balances-h2";
        List<String> secondStartupSql = new java.util.concurrent.CopyOnWriteArrayList<>();
        JdbcAccountRepository secondRepo = new JdbcAccountRepository(
                recordingH2DataSource(h2Name, secondStartupSql), DatabaseDialect.H2, "openeco");
        try {
            assertTrue(secondStartupSql.stream().noneMatch(sql -> sql.contains("UPDATE account_balances SET normalized_currency_id")),
                    "Subsequent startups must not re-run account_balances normalized_currency_id backfill: " + secondStartupSql);
        } finally {
            secondRepo.close();
        }
    }

    @Test
    void freshSchemaCreatesTransactionsPrimaryKeyNamedIdOnLocalDialects() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "fresh-tx-pk-" + dialect.name().toLowerCase(Locale.ROOT)
                    + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            JdbcAccountRepository repository = new JdbcAccountRepository(dialect, tempDir.toString(), filename);
            try (Connection conn = DriverManager.getConnection(dialect.getJdbcUrl(tempDir.toString(), filename))) {
                assertEquals(List.of("id"), transactionsPrimaryKeyColumns(conn), dialect.name());
            } finally {
                repository.close();
            }
        }
    }

    @Test
    void legacyH2TransactionsTableGetsPrimaryKeyAndPreservesExistingRows() throws Exception {
        String filename = "legacy-h2-tx-pk-test";
        UUID accountId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename))) {
            seedLegacySchemaWithoutTransactionsPrimaryKey(conn, accountId);
            assertFalse(transactionsHasPrimaryKey(conn));
        }

        List<String> upgradeLogs = new ArrayList<>();
        java.util.logging.Logger upgradeLogger = recordingLogger("legacy-h2-tx-pk-upgrade", upgradeLogs);
        JdbcAccountRepository repository = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), filename, "openeco", upgradeLogger);
        try {
            try (Connection conn = DriverManager.getConnection(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename))) {
                assertEquals(List.of("id"), transactionsPrimaryKeyColumns(conn));
            }
            assertEquals(1, repository.countTransactions(accountId));
            assertEquals(1, repository.getTransactions(accountId, 10, 0).size());
            assertTrue(upgradeLogs.stream().anyMatch(msg -> msg.contains("Upgrading transactions table on H2")),
                    "Expected upgrade start log, got: " + upgradeLogs);
            assertTrue(upgradeLogs.stream().anyMatch(msg -> msg.contains("Upgraded transactions table primary key on H2")),
                    "Expected upgrade completion log, got: " + upgradeLogs);

            repository.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE, null, accountId,
                    new BigDecimal("5.00"), new BigDecimal("42.50"), new BigDecimal("47.50"),
                    400L, "test", "after upgrade", "openeco"));

            assertEquals(2, repository.countTransactions(accountId));
            assertEquals(2, repository.getTransactions(accountId, 10, 0).size());
        } finally {
            repository.close();
        }

        List<String> secondBootLogs = new ArrayList<>();
        JdbcAccountRepository secondRepo = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), filename, "openeco",
                recordingLogger("legacy-h2-tx-pk-second", secondBootLogs));
        try {
            assertTrue(secondBootLogs.isEmpty(),
                    "Subsequent startup must not log transactions PK migration: " + secondBootLogs);
        } finally {
            secondRepo.close();
        }
    }

    private static java.util.logging.Logger recordingLogger(String name, List<String> messages) {
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(name);
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    @Test
    void legacySqliteTransactionsTableSkipsPrimaryKeyAlterAndStillReadsAndWrites() throws Exception {
        String filename = "legacy-sqlite-tx-pk-test.db";
        UUID accountId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(DatabaseDialect.SQLITE.getJdbcUrl(tempDir.toString(), filename))) {
            seedLegacySchemaWithoutTransactionsPrimaryKey(conn, accountId);
            assertFalse(transactionsHasPrimaryKey(conn));
        }

        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.SQLITE, tempDir.toString(), filename);
        try {
            try (Connection conn = DriverManager.getConnection(DatabaseDialect.SQLITE.getJdbcUrl(tempDir.toString(), filename))) {
                // Intentional no-op: SQLite does not support ALTER TABLE ... ADD PRIMARY KEY
                // and has no replication requirement.
                assertFalse(transactionsHasPrimaryKey(conn));
            }
            assertEquals(1, repository.countTransactions(accountId));
            assertEquals(1, repository.getTransactions(accountId, 10, 0).size());

            repository.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE, null, accountId,
                    new BigDecimal("5.00"), new BigDecimal("42.50"), new BigDecimal("47.50"),
                    400L, "test", "after upgrade", "openeco"));

            assertEquals(2, repository.countTransactions(accountId));
            assertEquals(2, repository.getTransactions(accountId, 10, 0).size());
        } finally {
            repository.close();
        }
    }

    @Test
    void unboundedReceivedPaymentQueriesWorkOnLegacySqliteWithoutTransactionsId() throws Exception {
        String filename = "legacy-sqlite-received.db";
        UUID accountId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(DatabaseDialect.SQLITE.getJdbcUrl(tempDir.toString(), filename))) {
            seedLegacySchemaWithoutTransactionsPrimaryKey(conn, accountId);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts)"
                        + " VALUES('PAY_RECEIVED',NULL,'" + accountId + "',7.00,42.50,49.50,500)");
            }
        }

        JdbcAccountRepository repository = new JdbcAccountRepository(DatabaseDialect.SQLITE, tempDir.toString(), filename);
        try {
            assertEquals(1, repository.countReceivedPaymentsUpTo(accountId, 0L, Long.MAX_VALUE));
            assertEquals(1, repository.getReceivedPaymentsUpTo(accountId, 10, 0L, Long.MAX_VALUE).size());
        } finally {
            repository.close();
        }
    }

    @Test
    void payBlockedUpgradesLegacyAccountsAndRoundTripsAcrossLocalDialects() throws Exception {
        for (DatabaseDialect dialect : List.of(DatabaseDialect.SQLITE, DatabaseDialect.H2)) {
            String filename = "pay-blocked-" + dialect.name().toLowerCase(Locale.ROOT)
                    + (dialect == DatabaseDialect.SQLITE ? ".db" : "");
            UUID legacyId = UUID.randomUUID();
            try (Connection connection = DriverManager.getConnection(dialect.getJdbcUrl(tempDir.toString(), filename))) {
                seedLegacySchemaWithoutTransactionsPrimaryKey(connection, legacyId);
            }

            JdbcAccountRepository repo = new JdbcAccountRepository(dialect, tempDir.toString(), filename, "openeco");
            try {
                AccountRecord legacy = repo.loadAccount(legacyId).orElseThrow();
                assertFalse(legacy.isPayBlocked(), dialect.name() + " legacy default must be false");

                legacy.setPayBlocked(true);
                repo.upsertBatch(List.of(legacy.snapshot()));
                assertTrue(repo.loadAccount(legacyId).orElseThrow().isPayBlocked(), dialect.name() + " upsertBatch");

                var outcome = repo.executeSetPayBlocked(legacyId, false, 999L);
                assertTrue(outcome.isSuccess(), dialect.name() + " executeSetPayBlocked");
                assertFalse(repo.loadAccount(legacyId).orElseThrow().isPayBlocked(), dialect.name() + " cleared");

                UUID insertedId = UUID.randomUUID();
                AccountRecord fresh = new AccountRecord(insertedId, "Blocked", new BigDecimal("5.00"), 1L, 1L);
                fresh.setPayBlocked(true);
                assertTrue(repo.insertAccount(fresh), dialect.name() + " insertAccount");
                assertTrue(repo.loadAccount(insertedId).orElseThrow().isPayBlocked(), dialect.name() + " inserted flag");

                List<AccountRecord> scanned = repo.loadAll();
                assertTrue(scanned.stream().filter(r -> r.getId().equals(insertedId)).findFirst().orElseThrow().isPayBlocked());

                AccountRecord optimistic = repo.loadAccount(insertedId).orElseThrow();
                optimistic.setPayBlocked(false);
                var batch = repo.upsertBatchOptimistic(List.of(optimistic));
                assertTrue(batch.conflictedIds().isEmpty());
                assertFalse(repo.loadAccount(insertedId).orElseThrow().isPayBlocked(), dialect.name() + " optimistic update");
            } finally {
                repo.close();
            }
        }
    }

    private static void seedLegacySchemaWithoutTransactionsPrimaryKey(Connection connection, UUID accountId)
            throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                CREATE TABLE transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL
                )
                """);
            stmt.execute("""
                INSERT INTO accounts(id,name,balance,created_at,updated_at)
                VALUES('%s','Alice',42.50,100,200)
                """.formatted(accountId));
            stmt.execute("""
                INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts)
                VALUES('GIVE',NULL,'%s',2.50,40.00,42.50,300)
                """.formatted(accountId));
        }
    }

    private static boolean transactionsHasPrimaryKey(Connection conn) throws SQLException {
        return !transactionsPrimaryKeyColumns(conn).isEmpty();
    }

    private static List<String> transactionsPrimaryKeyColumns(Connection conn) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = conn.getCatalog();
        for (String tableName : List.of("transactions", "TRANSACTIONS")) {
            List<String> columns = new ArrayList<>();
            try (ResultSet rs = meta.getPrimaryKeys(catalog, null, tableName)) {
                while (rs.next()) {
                    String col = rs.getString("COLUMN_NAME");
                    if (col != null) {
                        columns.add(col.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (!columns.isEmpty()) {
                return columns;
            }
        }
        return List.of();
    }

    private com.zaxxer.hikari.HikariDataSource recordingH2DataSource(String filename, List<String> executedSql) {
        com.zaxxer.hikari.HikariConfig cfg = new com.zaxxer.hikari.HikariConfig();
        cfg.setJdbcUrl(DatabaseDialect.H2.getJdbcUrl(tempDir.toString(), filename));
        cfg.setMaximumPoolSize(1);
        cfg.setMinimumIdle(1);
        return new com.zaxxer.hikari.HikariDataSource(cfg) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection delegate = super.getConnection();
                return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class},
                        (proxy, method, args) -> {
                            if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0
                                    && args[0] instanceof String sql) {
                                executedSql.add(sql);
                            } else if ("createStatement".equals(method.getName())) {
                                Statement realStmt = (Statement) method.invoke(delegate, args);
                                return java.lang.reflect.Proxy.newProxyInstance(
                                        Statement.class.getClassLoader(),
                                        new Class<?>[]{Statement.class},
                                        (stmtProxy, stmtMethod, stmtArgs) -> {
                                            if (stmtArgs != null && stmtArgs.length > 0 && stmtArgs[0] instanceof String sql
                                                    && stmtMethod.getName().startsWith("execute")) {
                                                executedSql.add(sql);
                                            }
                                            return stmtMethod.invoke(realStmt, stmtArgs);
                                        });
                            }
                            try {
                                return method.invoke(delegate, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }
}
