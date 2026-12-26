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

import com.zaxxer.hikari.HikariDataSource;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "OPEN_ECO_REMOTE_TESTS", matches = "true")
class RemoteTransactionsSchemaIntegrationTest {

    @Test
    void freshAndLegacyTransactionsSchemasHavePrimaryKeyOnAllRemoteDialects() throws Exception {
        verifyDialect(DatabaseDialect.MYSQL, 13306, "root", "test");
        verifyDialect(DatabaseDialect.MARIADB, 13307, "root", "test");
        verifyDialect(DatabaseDialect.POSTGRESQL, 15432, "postgres", "test");
    }

    private static void verifyDialect(DatabaseDialect dialect, int port,
                                      String username, String password) throws Exception {
        YamlConfiguration config = remoteConfig(dialect, port, "openeco", username, password);

        // 0. For MySQL/MariaDB: fail loudly if transactions.id exists manually without a PRIMARY KEY (F2),
        //    and verify catalog isolation across multiple databases on the same server (F1).
        if (dialect == DatabaseDialect.MYSQL || dialect == DatabaseDialect.MARIADB) {
            verifyManualIdColumnWithoutPkFailsLoudly(dialect, config);
            verifyIndexAndColumnChecksAreScopedToCatalog(dialect, port, username, password);
        }

        // 1. Fresh table creation includes id PRIMARY KEY
        HikariDataSource freshDs = RemoteStorageDataSource.create(dialect, config);
        dropTransactionsTable(freshDs);
        JdbcAccountRepository freshRepo = new JdbcAccountRepository(freshDs, dialect, "openeco");
        try {
            try (Connection conn = freshDs.getConnection()) {
                assertEquals(List.of("id"), readPrimaryKeyColumns(conn), dialect.name() + " fresh PK");
                assertTrue(hasColumn(conn, "accounts", "pay_blocked"), dialect.name() + " fresh pay_blocked column");
            }
        } finally {
            freshRepo.close();
        }

        // 1b. Legacy accounts table without pay_blocked upgrades cleanly with default FALSE
        HikariDataSource legacyAccountsDs = RemoteStorageDataSource.create(dialect, config);
        UUID legacyAccountId = UUID.randomUUID();
        seedLegacyAccountsWithoutPayBlocked(legacyAccountsDs, legacyAccountId);
        JdbcAccountRepository upgradedAccountsRepo = new JdbcAccountRepository(legacyAccountsDs, dialect, "openeco");
        try {
            assertFalse(upgradedAccountsRepo.loadAccount(legacyAccountId).orElseThrow().isPayBlocked(),
                    dialect.name() + " legacy account pay_blocked must default to false");
        } finally {
            upgradedAccountsRepo.close();
        }

        // 2. Legacy 7-column table without PK upgrades cleanly and preserves existing rows
        HikariDataSource legacyDs = RemoteStorageDataSource.create(dialect, config);
        dropTransactionsTable(legacyDs);
        UUID targetId = UUID.randomUUID();
        seedLegacyTransactionsWithoutPrimaryKey(legacyDs, targetId);

        JdbcAccountRepository upgradedRepo = new JdbcAccountRepository(legacyDs, dialect, "openeco");
        try {
            try (Connection conn = legacyDs.getConnection()) {
                assertEquals(List.of("id"), readPrimaryKeyColumns(conn), dialect.name() + " upgraded PK");
                assertTrue(hasColumn(conn, "accounts", "pay_blocked"), dialect.name() + " upgraded pay_blocked column");
            }
            assertEquals(3, upgradedRepo.countTransactions(), dialect.name());
            assertEquals(3, upgradedRepo.getTransactions(targetId, 10, 0).size(), dialect.name());

            upgradedRepo.insertTransaction(new TransactionEntry(
                    TransactionType.GIVE, null, targetId,
                    new BigDecimal("10.00"), new BigDecimal("30.00"), new BigDecimal("40.00"),
                    400L, "test", "post-upgrade", "openeco"));
            assertEquals(4, upgradedRepo.countTransactions(), dialect.name());
            assertEquals(4, upgradedRepo.getTransactions(targetId, 10, 0).size(), dialect.name());

            // 3. Idempotent: constructing a second repository against the same dataSource succeeds
            assertDoesNotThrow(() -> new JdbcAccountRepository(legacyDs, dialect, "openeco"),
                    dialect.name() + " second startup must be idempotent");
            assertEquals(4, upgradedRepo.countTransactions(), dialect.name());
        } finally {
            upgradedRepo.close();
        }
    }

    private static void verifyManualIdColumnWithoutPkFailsLoudly(DatabaseDialect dialect, YamlConfiguration config)
            throws SQLException {
        HikariDataSource ds = RemoteStorageDataSource.create(dialect, config);
        try {
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("DROP TABLE IF EXISTS transactions");
                stmt.execute("""
                    CREATE TABLE transactions (
                        type           VARCHAR(16)   NOT NULL,
                        counterpart_id VARCHAR(36),
                        target_id      VARCHAR(36)   NOT NULL,
                        amount         DECIMAL(30,8) NOT NULL,
                        balance_before DECIMAL(30,8) NOT NULL,
                        balance_after  DECIMAL(30,8) NOT NULL,
                        ts             BIGINT        NOT NULL,
                        id             BIGINT        NOT NULL
                    )
                    """);
            }
            SQLException error = assertThrows(SQLException.class,
                    () -> new JdbcAccountRepository(ds, dialect, "openeco"),
                    dialect.name() + " must refuse silent no-op when id exists without PK");
            assertTrue(error.getMessage().contains("already exists without a primary key"), error.getMessage());
        } finally {
            ds.close();
        }
    }

    private static void verifyIndexAndColumnChecksAreScopedToCatalog(DatabaseDialect dialect, int port,
                                                                     String username, String password)
            throws Exception {
        String otherDb = "openeco_f1_other";
        String targetDb = "openeco_f1_target";
        HikariDataSource adminDs = RemoteStorageDataSource.create(
                dialect, remoteConfig(dialect, port, "openeco", username, password));
        try (Connection conn = adminDs.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP DATABASE IF EXISTS " + otherDb);
            stmt.execute("DROP DATABASE IF EXISTS " + targetDb);
            stmt.execute("CREATE DATABASE " + otherDb);
            stmt.execute("CREATE DATABASE " + targetDb);
        }

        try {
            HikariDataSource otherDs = RemoteStorageDataSource.create(
                    dialect, remoteConfig(dialect, port, otherDb, username, password));
            JdbcAccountRepository otherRepo = new JdbcAccountRepository(otherDs, dialect, "openeco");
            otherRepo.close();

            HikariDataSource targetDs = RemoteStorageDataSource.create(
                    dialect, remoteConfig(dialect, port, targetDb, username, password));
            JdbcAccountRepository targetRepo = new JdbcAccountRepository(targetDs, dialect, "openeco");
            try (Connection conn = targetDs.getConnection()) {
                assertTrue(hasCatalogIndex(conn, "accounts", "ux_accounts_normalized_name"),
                        dialect.name() + " must still create ux_accounts_normalized_name in target catalog");
                assertTrue(hasCatalogIndex(conn, "transactions", "idx_tx_target_ts"),
                        dialect.name() + " must still create idx_tx_target_ts in target catalog");
                assertTrue(hasCatalogIndex(conn, "transactions", "idx_tx_ts"),
                        dialect.name() + " must still create idx_tx_ts in target catalog");
                assertEquals(List.of("id"), readPrimaryKeyColumns(conn),
                        dialect.name() + " must create transactions PK in target catalog");
            } finally {
                targetRepo.close();
            }
        } finally {
            try (Connection conn = adminDs.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("DROP DATABASE IF EXISTS " + otherDb);
                stmt.execute("DROP DATABASE IF EXISTS " + targetDb);
            } finally {
                adminDs.close();
            }
        }
    }

    private static boolean hasCatalogIndex(Connection conn, String tableName, String indexName) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getIndexInfo(conn.getCatalog(), null, tableName, false, false)) {
            while (rs.next()) {
                if (indexName.equalsIgnoreCase(rs.getString("INDEX_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static YamlConfiguration remoteConfig(DatabaseDialect dialect, int port, String database,
                                                  String username, String password) {
        String section = dialect.name().toLowerCase(Locale.ROOT);
        YamlConfiguration config = new YamlConfiguration();
        config.set("storage." + section + ".host", "127.0.0.1");
        config.set("storage." + section + ".port", port);
        config.set("storage." + section + ".database", database);
        config.set("storage." + section + ".username", username);
        config.set("storage." + section + ".password", password);
        config.set("storage." + section + ".pool-size", 2);
        config.set("storage." + section + ".connection-timeout-seconds", 10);
        return config;
    }

    private static void seedLegacyAccountsWithoutPayBlocked(HikariDataSource dataSource, UUID accountId)
            throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS transactions");
            stmt.execute("DROP TABLE IF EXISTS account_balances");
            stmt.execute("DROP TABLE IF EXISTS accounts");
            stmt.execute("DROP TABLE IF EXISTS openeco_schema_meta");
            stmt.execute("""
                CREATE TABLE accounts (
                    id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                    name       VARCHAR(16)   NOT NULL,
                    balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                    created_at BIGINT        NOT NULL,
                    updated_at BIGINT        NOT NULL
                )
                """);
            stmt.execute("INSERT INTO accounts(id,name,balance,created_at,updated_at) VALUES('"
                    + accountId + "','LegacyUser',12.50,100,200)");
        }
    }

    private static void dropTransactionsTable(HikariDataSource dataSource) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS transactions");
        }
    }

    private static void seedLegacyTransactionsWithoutPrimaryKey(HikariDataSource dataSource, UUID targetId)
            throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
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
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts) "
                            + "VALUES(?,?,?,?,?,?,?)")) {
                for (int i = 0; i < 3; i++) {
                    ps.setString(1, TransactionType.GIVE.name());
                    ps.setNull(2, java.sql.Types.VARCHAR);
                    ps.setString(3, targetId.toString());
                    ps.setBigDecimal(4, new BigDecimal("10.00"));
                    ps.setBigDecimal(5, BigDecimal.valueOf(i * 10L));
                    ps.setBigDecimal(6, BigDecimal.valueOf((i + 1) * 10L));
                    ps.setLong(7, (i + 1) * 100L);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    private static boolean hasColumn(Connection conn, String tableName, String columnName) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = conn.getCatalog();
        for (String t : List.of(tableName, tableName.toUpperCase(Locale.ROOT), tableName.toLowerCase(Locale.ROOT))) {
            for (String c : List.of(columnName, columnName.toUpperCase(Locale.ROOT), columnName.toLowerCase(Locale.ROOT))) {
                try (ResultSet rs = meta.getColumns(catalog, null, t, c)) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<String> readPrimaryKeyColumns(Connection conn) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        List<String> columns = new ArrayList<>();
        try (ResultSet rs = meta.getPrimaryKeys(conn.getCatalog(), null, "transactions")) {
            while (rs.next()) {
                columns.add(rs.getString("COLUMN_NAME"));
            }
        }
        return columns;
    }
}
