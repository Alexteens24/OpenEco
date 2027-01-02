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

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.ReceivedPayment;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.AmountBounds;
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import dev.alexisbinh.openeco.service.LeaderboardExclusions;
import dev.alexisbinh.openeco.service.LeaderboardView;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.AccountStateOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationKind;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.CurrencyConversionRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.CurrencyConversionResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.DirectTransferOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.DirectTransferRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.OptimisticBatchResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.PayOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.PayRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.Status;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

public class JdbcAccountRepository implements AccountRepository {

    private static final int ACCOUNT_SCAN_FETCH_SIZE = 1_000;
    private static final int MAX_TX_RETRIES = 3;
    private static final BigDecimal MAX_DECIMAL_VALUE = new BigDecimal("9999999999999999999999.99999999");
    private static final String ACCOUNT_SELECT_PREFIX = """
            SELECT a.id AS account_id,
                   a.name AS account_name,
                   a.created_at AS account_created_at,
                   a.updated_at AS account_updated_at,
                   a.frozen AS account_frozen,
                   a.is_system AS account_system,
                   a.pay_blocked AS account_pay_blocked,
                   a.version AS account_version,
                   b.currency_id AS balance_currency_id,
                   b.balance AS balance_value,
                   b.updated_at AS balance_updated_at
              FROM accounts a
              LEFT JOIN account_balances b ON b.account_id = a.id
            """;
    private static final String ACCOUNT_SCAN_SQL = ACCOUNT_SELECT_PREFIX + " ORDER BY a.id, b.currency_id";

    private final HikariDataSource dataSource;
    private final DatabaseDialect dialect;
    private final String defaultCurrencyId;
    private final @Nullable Logger logger;

    // ── Local (SQLite / H2) constructors — backward compatible ──────────────

    public JdbcAccountRepository(DatabaseDialect dialect, String dataFolder, String filename) throws SQLException {
        this(dialect, dataFolder, filename, "openeco", null);
    }

    public JdbcAccountRepository(DatabaseDialect dialect, String dataFolder, String filename,
                                 String defaultCurrencyId) throws SQLException {
        this(dialect, dataFolder, filename, defaultCurrencyId, null);
    }

    public JdbcAccountRepository(DatabaseDialect dialect, String dataFolder, String filename,
                                 String defaultCurrencyId, @Nullable Logger logger) throws SQLException {
        this(buildLocalDataSource(dialect, dataFolder, filename), dialect, defaultCurrencyId, logger);
    }

    // ── Remote (MySQL / MariaDB / PostgreSQL) constructors ──────────────────

    public JdbcAccountRepository(HikariDataSource dataSource, DatabaseDialect dialect,
                                 String defaultCurrencyId) throws SQLException {
        this(dataSource, dialect, defaultCurrencyId, null);
    }

    public JdbcAccountRepository(HikariDataSource dataSource, DatabaseDialect dialect,
                                 String defaultCurrencyId, @Nullable Logger logger) throws SQLException {
        this.dataSource = dataSource;
        this.dialect = dialect;
        this.defaultCurrencyId = normalizeCurrencyId(defaultCurrencyId);
        this.logger = logger;
        try {
            createSchema();
        } catch (SQLException e) {
            dataSource.close();
            throw e;
        }
    }

    private static HikariDataSource buildLocalDataSource(DatabaseDialect dialect,
                                                         String dataFolder, String filename) {
        HikariConfig cfg = new HikariConfig();
        switch (dialect) {
            case SQLITE -> {
                cfg.setJdbcUrl("jdbc:sqlite:" + dataFolder + "/" + filename);
                cfg.addDataSourceProperty("journal_mode", "WAL");
                cfg.addDataSourceProperty("synchronous", "NORMAL");
                cfg.addDataSourceProperty("foreign_keys", "ON");
            }
            case H2 -> cfg.setJdbcUrl("jdbc:h2:" + dataFolder + "/" + filename + ";DB_CLOSE_ON_EXIT=FALSE");
            default -> throw new IllegalArgumentException("Not a local dialect: " + dialect);
        }
        cfg.setMaximumPoolSize(1);
        cfg.setMinimumIdle(1);
        cfg.setPoolName("OpenEco-" + dialect.name());
        return new HikariDataSource(cfg);
    }

    // ── Schema ────────────────────────────────────────────────────────────────

    private void createSchema() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS accounts (
                        id         VARCHAR(36)   NOT NULL PRIMARY KEY,
                        name       VARCHAR(16)   NOT NULL,
                        normalized_name VARCHAR(16),
                        balance    DECIMAL(30,8) NOT NULL DEFAULT 0,
                        created_at BIGINT        NOT NULL,
                        updated_at BIGINT        NOT NULL
                    )
                    """);
                createIndexIfMissing(conn, stmt, "accounts", dialect.accountsNameIndexName(),
                        dialect.createNameIndexSql());
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS account_balances (
                        account_id             VARCHAR(36)   NOT NULL,
                        currency_id            VARCHAR(32)   NOT NULL,
                        normalized_currency_id VARCHAR(32),
                        balance                DECIMAL(30,8) NOT NULL DEFAULT 0,
                        updated_at             BIGINT        NOT NULL,
                        PRIMARY KEY (account_id, currency_id)
                    )
                    """);
                stmt.execute(dialect.createTransactionsTableSql());
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS openeco_schema_meta (
                        meta_key   VARCHAR(64)  NOT NULL PRIMARY KEY,
                        meta_value VARCHAR(128) NOT NULL
                    )
                    """);
                ensureTransactionsPrimaryKey(conn, stmt);
                ensureColumn(conn, stmt, "transactions", "source", "VARCHAR(64)");
                ensureColumn(conn, stmt, "transactions", "note", "VARCHAR(255)");
                // Nullable on purpose: the default is applied by the parameterized backfill
                // below, so a config-derived value never becomes part of the DDL text (which
                // would allow quote/backslash escapes to break the statement).
                ensureColumn(conn, stmt, "transactions", "currency_id", "VARCHAR(32)");
                ensureColumn(conn, stmt, "accounts", "frozen", "BOOLEAN NOT NULL DEFAULT FALSE");
                ensureColumn(conn, stmt, "accounts", "is_system", "BOOLEAN NOT NULL DEFAULT FALSE");
                ensureColumn(conn, stmt, "accounts", "pay_blocked", "BOOLEAN NOT NULL DEFAULT FALSE");
                ensureColumn(conn, stmt, "accounts", "last_seen", "BIGINT");
                ensureColumn(conn, stmt, "accounts", "normalized_name", "VARCHAR(16)");
                ensureColumn(conn, stmt, "accounts", "version", "BIGINT NOT NULL DEFAULT 0");
                ensureColumn(conn, stmt, "account_balances", "normalized_currency_id", "VARCHAR(32)");
                if (!indexExists(conn, "accounts", "ux_accounts_normalized_name")) {
                    stmt.executeUpdate("UPDATE accounts SET normalized_name=LOWER(TRIM(name)) "
                            + "WHERE normalized_name IS NULL OR normalized_name=''");
                    failOnDuplicateNormalizedNames(conn);
                    createIndexIfMissing(conn, stmt, "accounts", "ux_accounts_normalized_name",
                            uniqueNormalizedNameIndexSql());
                }
                createIndexIfMissing(conn, stmt, "transactions", "idx_tx_target_ts",
                        dialect.createTransactionIndexSql());
                createIndexIfMissing(conn, stmt, "transactions", "idx_tx_ts",
                        dialect.createTransactionTimestampIndexSql());
                if (!hasSchemaMarker(conn, "backfill_v1")) {
                    backfillDefaultBalances(conn);
                    backfillTransactionCurrencies(conn);
                    recordSchemaMarker(conn, "backfill_v1", "1");
                }
                if (!hasSchemaMarker(conn, "backfill_v2")) {
                    stmt.executeUpdate("UPDATE account_balances SET normalized_currency_id=LOWER(TRIM(currency_id)) "
                            + "WHERE normalized_currency_id IS NULL OR normalized_currency_id=''");
                    recordSchemaMarker(conn, "backfill_v2", "1");
                }
                createIndexIfMissing(conn, stmt, "account_balances", "idx_account_balances_currency_balance",
                        dialect.createBalanceLeaderboardIndexSql());
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    private String uniqueNormalizedNameIndexSql() {
        return switch (dialect) {
            case MYSQL -> "CREATE UNIQUE INDEX ux_accounts_normalized_name ON accounts(normalized_name)";
            default -> "CREATE UNIQUE INDEX IF NOT EXISTS ux_accounts_normalized_name ON accounts(normalized_name)";
        };
    }

    private void failOnDuplicateNormalizedNames(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT normalized_name,COUNT(*) AS duplicate_count FROM accounts "
                        + "GROUP BY normalized_name HAVING COUNT(*) > 1");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                throw new SQLException("Duplicate stored account name '" + rs.getString("normalized_name")
                        + "' prevents case-insensitive name indexing (" + rs.getLong("duplicate_count")
                        + " accounts). Resolve the duplicate before starting OpenEco.");
            }
        }
    }

    private void createIndexIfMissing(Connection conn, Statement stmt, String tableName,
                                      String indexName, String createIndexSql) throws SQLException {
        if (!dialect.supportsCreateIndexIfNotExists() && indexExists(conn, tableName, indexName)) {
            return;
        }
        stmt.execute(createIndexSql);
    }

    private boolean indexExists(Connection conn, String tableName, String indexName) throws SQLException {
        return anyTableNameVariant(conn, tableName,
                (metaData, catalog, table) -> hasIndex(metaData, catalog, table, indexName));
    }

    private static boolean hasIndex(DatabaseMetaData metaData, @Nullable String catalog,
                                    String tableName, String indexName) throws SQLException {
        try (ResultSet rs = metaData.getIndexInfo(catalog, null, tableName, false, false)) {
            while (rs.next()) {
                String found = rs.getString("INDEX_NAME");
                if (found != null && found.equalsIgnoreCase(indexName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void ensureTransactionsPrimaryKey(Connection conn, Statement stmt) throws SQLException {
        String addColumn = dialect.addTransactionsIdColumnSql();
        String addPk = dialect.addTransactionsPrimaryKeySql();
        if (addColumn == null && addPk == null) {
            return;
        }
        if (primaryKeyExists(conn, "transactions")) {
            return;
        }
        boolean hasIdColumn = columnExists(conn, "transactions", "id");
        // MySQL/MariaDB add the column and the key in a single ALTER, so "id without a key" can
        // only come from an operator and never from an interrupted upgrade: fail loudly instead of
        // leaving the table without a primary key. H2/PostgreSQL use two statements, so the same
        // state is a recoverable interruption and must keep falling through to addPk below.
        if (hasIdColumn && addPk == null) {
            throw new SQLException(
                    "Cannot add PRIMARY KEY to transactions on " + dialect.name()
                            + ": column 'id' already exists without a primary key. "
                            + "Drop or promote 'transactions.id' to an AUTO_INCREMENT PRIMARY KEY before starting OpenEco.");
        }
        long startNanos = System.nanoTime();
        logInfo("Upgrading transactions table on " + dialect
                + " to add primary key 'id' (large tables may take a while)...");
        if (!hasIdColumn && addColumn != null) {
            stmt.execute(addColumn);
        }
        if (addPk != null) {
            stmt.execute(addPk);
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        logInfo("Upgraded transactions table primary key on " + dialect + " in " + elapsedMs + " ms.");
    }

    private void logInfo(String message) {
        if (logger != null) {
            logger.info(message);
        }
    }

    private void ensureColumn(Connection conn, Statement stmt, String tableName,
                               String columnName, String definition) throws SQLException {
        if (columnExists(conn, tableName, columnName)) {
            return;
        }
        stmt.execute("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + definition);
    }

    private boolean columnExists(Connection conn, String tableName, String columnName) throws SQLException {
        DatabaseMetaData metaData = conn.getMetaData();
        String catalog = conn.getCatalog();
        return hasColumn(metaData, catalog, tableName, columnName)
                || hasColumn(metaData, catalog, tableName.toUpperCase(Locale.ROOT), columnName.toUpperCase(Locale.ROOT))
                || hasColumn(metaData, catalog, tableName.toLowerCase(Locale.ROOT), columnName.toLowerCase(Locale.ROOT));
    }

    private static boolean hasColumn(DatabaseMetaData metaData, @Nullable String catalog,
                                     String tableName, String columnName) throws SQLException {
        try (ResultSet rs = metaData.getColumns(catalog, null, tableName, columnName)) {
            return rs.next();
        }
    }

    private boolean primaryKeyExists(Connection conn, String tableName) throws SQLException {
        return anyTableNameVariant(conn, tableName, JdbcAccountRepository::hasPrimaryKey);
    }

    private static boolean hasPrimaryKey(DatabaseMetaData metaData, @Nullable String catalog,
                                         String tableName) throws SQLException {
        try (ResultSet rs = metaData.getPrimaryKeys(catalog, null, tableName)) {
            return rs.next();
        }
    }

    private boolean anyTableNameVariant(Connection conn, String tableName, MetadataCheck check)
            throws SQLException {
        DatabaseMetaData metaData = conn.getMetaData();
        String catalog = conn.getCatalog();
        return check.matches(metaData, catalog, tableName)
                || check.matches(metaData, catalog, tableName.toUpperCase(Locale.ROOT))
                || check.matches(metaData, catalog, tableName.toLowerCase(Locale.ROOT));
    }

    @FunctionalInterface
    private interface MetadataCheck {
        boolean matches(DatabaseMetaData metaData, @Nullable String catalog, String tableName)
                throws SQLException;
    }

    // ── AccountRepository ─────────────────────────────────────────────────────

    @Override
    public void loadBatches(int batchSize, AccountBatchConsumer consumer) throws SQLException {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be greater than 0");
        }
        try (Connection conn = dataSource.getConnection()) {
            scanAccountRows(conn, batchSize, consumer);
        }
    }

    private void scanAccountRows(Connection conn, int batchSize, AccountBatchConsumer consumer) throws SQLException {
        boolean postgresTransaction = dialect == DatabaseDialect.POSTGRESQL;
        boolean restoreAutoCommit = postgresTransaction && conn.getAutoCommit();
        boolean h2Lazy = dialect == DatabaseDialect.H2;
        SQLException primaryFailure = null;

        try {
            if (restoreAutoCommit) {
                conn.setAutoCommit(false);
            }
            if (h2Lazy) {
                setH2LazyQueryExecution(conn, true);
            }
            scanAccountRowsConfigured(conn, batchSize, consumer);
        } catch (SQLException e) {
            primaryFailure = e;
            throw e;
        } finally {
            SQLException cleanupFailure = null;
            if (postgresTransaction) {
                try {
                    conn.rollback();
                } catch (SQLException e) {
                    cleanupFailure = e;
                }
                if (restoreAutoCommit) {
                    try {
                        conn.setAutoCommit(true);
                    } catch (SQLException e) {
                        if (cleanupFailure == null) cleanupFailure = e;
                        else cleanupFailure.addSuppressed(e);
                    }
                }
            }
            if (h2Lazy) {
                try {
                    setH2LazyQueryExecution(conn, false);
                } catch (SQLException e) {
                    if (cleanupFailure == null) cleanupFailure = e;
                    else cleanupFailure.addSuppressed(e);
                }
            }
            if (cleanupFailure != null) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
    }

    private void scanAccountRowsConfigured(
            Connection conn, int batchSize, AccountBatchConsumer consumer) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                ACCOUNT_SCAN_SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            if (dialect != DatabaseDialect.SQLITE) {
                ps.setFetchSize(ACCOUNT_SCAN_FETCH_SIZE);
            }
            try (ResultSet rs = ps.executeQuery()) {
                readAccountRows(rs, batchSize, consumer);
            }
        }
    }

    private void readAccountRows(ResultSet rs, int batchSize, AccountBatchConsumer consumer) throws SQLException {
        List<AccountRecord> batch = new ArrayList<>(batchSize);
        UUID currentId = null;
        PersistedAccountRow currentAccount = null;
        Map<String, PersistedBalanceRow> currentBalances = new LinkedHashMap<>();

        while (rs.next()) {
            UUID rowId = UUID.fromString(rs.getString("account_id"));
            if (currentId != null && !currentId.equals(rowId)) {
                batch.add(buildScannedRecord(currentId, currentAccount, currentBalances));
                if (batch.size() == batchSize) {
                    consumer.accept(List.copyOf(batch));
                    batch.clear();
                }
                currentBalances = new LinkedHashMap<>();
            }
            if (!rowId.equals(currentId)) {
                currentId = rowId;
                currentAccount = new PersistedAccountRow(
                        rs.getString("account_name"),
                        rs.getLong("account_created_at"),
                        rs.getLong("account_updated_at"),
                        rs.getBoolean("account_frozen"),
                        rs.getBoolean("account_system"),
                        rs.getBoolean("account_pay_blocked"),
                        rs.getLong("account_version"));
            }

            addPersistedBalance(rs, currentBalances);
        }

        if (currentId != null) {
            batch.add(buildScannedRecord(currentId, currentAccount, currentBalances));
        }
        if (!batch.isEmpty()) {
            consumer.accept(List.copyOf(batch));
        }
    }

    private AccountRecord buildScannedRecord(UUID id, PersistedAccountRow account,
                                             Map<String, PersistedBalanceRow> balanceRows) {
        Map<String, BigDecimal> balances = new LinkedHashMap<>();
        for (PersistedBalanceRow row : balanceRows.values()) {
            balances.put(row.currencyId(), row.balance());
        }
        if (balances.isEmpty()) {
            balances.put(defaultCurrencyId, BigDecimal.ZERO);
        }
        AccountRecord record = new AccountRecord(
                id, account.name(), defaultCurrencyId, balances, account.createdAt(), account.updatedAt(),
                account.systemAccount());
        record.setFrozen(account.frozen());
        record.setPayBlocked(account.payBlocked());
        record.markPersisted(account.version());
        record.clearDirty();
        return record;
    }

    private static void setH2LazyQueryExecution(Connection conn, boolean enabled) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.execute("SET LAZY_QUERY_EXECUTION " + (enabled ? "TRUE" : "FALSE"));
        }
    }

    @Override
    public Optional<AccountRecord> loadAccount(UUID id) throws SQLException {
        return loadPointAccount("a.id=?", id.toString());
    }

    @Override
    public Optional<AccountRecord> loadAccountByName(String normalizedName) throws SQLException {
        return loadPointAccount("a.normalized_name=?", normalizeAccountName(normalizedName));
    }

    private Optional<AccountRecord> loadPointAccount(String predicate, String value) throws SQLException {
        String sql = "SELECT a.id AS account_id,a.name AS account_name,"
                + "a.created_at AS account_created_at,a.updated_at AS account_updated_at,"
                + "a.frozen AS account_frozen,a.is_system AS account_system,"
                + "a.pay_blocked AS account_pay_blocked,a.version AS account_version,"
                + "b.currency_id AS balance_currency_id,"
                + "b.balance AS balance_value,b.updated_at AS balance_updated_at "
                + "FROM accounts a LEFT JOIN account_balances b ON b.account_id=a.id "
                + "WHERE " + predicate + " ORDER BY b.currency_id";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                UUID id = UUID.fromString(rs.getString("account_id"));
                PersistedAccountRow account = new PersistedAccountRow(
                        rs.getString("account_name"),
                        rs.getLong("account_created_at"),
                        rs.getLong("account_updated_at"),
                        rs.getBoolean("account_frozen"),
                        rs.getBoolean("account_system"),
                        rs.getBoolean("account_pay_blocked"),
                        rs.getLong("account_version"));
                Map<String, PersistedBalanceRow> balances = new LinkedHashMap<>();
                do {
                    addPersistedBalance(rs, balances);
                } while (rs.next());
                return Optional.of(buildScannedRecord(id, account, balances));
            }
        }
    }

    private void addPersistedBalance(
            ResultSet rs, Map<String, PersistedBalanceRow> balances) throws SQLException {
        String rawCurrencyId = rs.getString("balance_currency_id");
        if (rawCurrencyId == null) return;
        String currencyId = normalizePersistedCurrencyId(rawCurrencyId);
        PersistedBalanceRow candidate = new PersistedBalanceRow(
                currencyId,
                rs.getBigDecimal("balance_value"),
                rs.getLong("balance_updated_at"));
        String lookupKey = normalizeCurrencyLookupKey(currencyId);
        PersistedBalanceRow existing = balances.get(lookupKey);
        if (existing == null || candidate.updatedAt() >= existing.updatedAt()) {
            balances.put(lookupKey, candidate);
        }
    }

    @Override
    public Map<UUID, String> loadNameMap() throws SQLException {
        Map<UUID, String> names = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id,name FROM accounts WHERE is_system=FALSE ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) names.put(UUID.fromString(rs.getString("id")), rs.getString("name"));
        }
        return Map.copyOf(names);
    }

    @Override
    public Map<UUID, String> loadNames(Collection<UUID> accountIds) throws SQLException {
        if (accountIds.isEmpty()) return Map.of();
        List<UUID> ids = List.copyOf(accountIds);
        Map<UUID, String> names = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection()) {
            for (int start = 0; start < ids.size(); start += 500) {
                List<UUID> batch = ids.subList(start, Math.min(ids.size(), start + 500));
                String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id,name FROM accounts WHERE id IN (" + placeholders + ')')) {
                    for (int i = 0; i < batch.size(); i++) ps.setString(i + 1, batch.get(i).toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) names.put(UUID.fromString(rs.getString("id")), rs.getString("name"));
                    }
                }
            }
        }
        return Map.copyOf(names);
    }

    @Override
    public Map<UUID, Long> loadVersions(Collection<UUID> accountIds) throws SQLException {
        if (accountIds.isEmpty()) return Map.of();
        List<UUID> ids = accountIds.stream().distinct().toList();
        Map<UUID, Long> versions = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection()) {
            for (int start = 0; start < ids.size(); start += 500) {
                List<UUID> batch = ids.subList(start, Math.min(ids.size(), start + 500));
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id,version FROM accounts WHERE id IN (" + placeholders + ')')) {
                    for (int i = 0; i < batch.size(); i++) ps.setString(i + 1, batch.get(i).toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) versions.put(UUID.fromString(rs.getString("id")), rs.getLong("version"));
                    }
                }
            }
        }
        return Map.copyOf(versions);
    }

    @Override
    public long loadMaxTransactionId() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COALESCE(MAX(id), 0) FROM transactions");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    @Override
    public List<ReceivedPayment> loadReceivedPaymentsAfter(Collection<UUID> targetIds, long afterId)
            throws SQLException {
        if (targetIds.isEmpty()) return List.of();
        List<UUID> ids = targetIds.stream().distinct().toList();
        List<ReceivedPayment> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            for (int start = 0; start < ids.size(); start += 500) {
                List<UUID> batch = ids.subList(start, Math.min(ids.size(), start + 500));
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                String sql = "SELECT id,target_id,counterpart_id,amount,currency_id,ts FROM transactions"
                        + " WHERE type=? AND id>? AND target_id IN (" + placeholders + ") ORDER BY id";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    int idx = 1;
                    ps.setString(idx++, TransactionType.PAY_RECEIVED.name());
                    ps.setLong(idx++, afterId);
                    for (UUID id : batch) ps.setString(idx++, id.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String counterpart = rs.getString("counterpart_id");
                            result.add(new ReceivedPayment(
                                    rs.getLong("id"),
                                    UUID.fromString(rs.getString("target_id")),
                                    counterpart != null ? UUID.fromString(counterpart) : null,
                                    rs.getBigDecimal("amount"),
                                    rs.getString("currency_id"),
                                    rs.getLong("ts")));
                        }
                    }
                }
            }
        }
        result.sort(java.util.Comparator.comparingLong(ReceivedPayment::id));
        return result;
    }

    @Override
    public List<AccountRecord> loadAccounts(Collection<UUID> accountIds) throws SQLException {
        if (accountIds.isEmpty()) return List.of();
        List<UUID> ids = accountIds.stream().distinct().toList();
        List<AccountRecord> records = new ArrayList<>(ids.size());
        try (Connection conn = dataSource.getConnection()) {
            for (int start = 0; start < ids.size(); start += 500) {
                List<UUID> batch = ids.subList(start, Math.min(ids.size(), start + 500));
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                String sql = ACCOUNT_SELECT_PREFIX + " WHERE a.id IN (" + placeholders + ") ORDER BY a.id, b.currency_id";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (int i = 0; i < batch.size(); i++) ps.setString(i + 1, batch.get(i).toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        readAccountRows(rs, batch.size(), records::addAll);
                    }
                }
            }
        }
        return List.copyOf(records);
    }

    @Override
    public int countAccounts() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM accounts WHERE is_system=FALSE");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** Counts every row in {@code accounts}, including system accounts copied during migration. */
    public int countAllAccounts() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM accounts");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    @Override
    public long loadLastSeen(UUID accountId) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT last_seen FROM accounts WHERE id=?")) {
            ps.setString(1, accountId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return 0L;
                long timestamp = rs.getLong(1);
                return rs.wasNull() ? 0L : timestamp;
            }
        }
    }

    @Override
    public boolean updateLastSeen(UUID accountId, long timestampMs) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE accounts SET last_seen=? WHERE id=? AND (last_seen IS NULL OR last_seen< ?)")) {
            ps.setLong(1, timestampMs);
            ps.setString(2, accountId.toString());
            ps.setLong(3, timestampMs);
            return ps.executeUpdate() > 0;
        }
    }

    @Override
    public boolean isNameClaimedByAnother(UUID accountId, String normalizedName) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM accounts WHERE normalized_name=? AND id<>?")) {
            ps.setString(1, normalizeAccountName(normalizedName));
            ps.setString(2, accountId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public boolean insertAccount(AccountRecord record) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement accountPs = conn.prepareStatement(
                    "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked,version) VALUES(?,?,?,?,?,?,?,?,?,?)");
                 PreparedStatement balancePs = conn.prepareStatement(
                    "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
                bindAccount(accountPs, record);
                accountPs.setLong(10, record.getVersion());
                accountPs.executeUpdate();
                for (Map.Entry<String, BigDecimal> entry : record.getBalancesSnapshot().entrySet()) {
                    balancePs.setString(1, record.getId().toString());
                    balancePs.setString(2, entry.getKey());
                    balancePs.setString(3, normalizeCurrencyLookupKey(entry.getKey()));
                    balancePs.setBigDecimal(4, entry.getValue());
                    balancePs.setLong(5, record.getUpdatedAt());
                    balancePs.addBatch();
                }
                balancePs.executeBatch();
                conn.commit();
                return true;
            } catch (SQLIntegrityConstraintViolationException e) {
                conn.rollback();
                return false;
            } catch (SQLException e) {
                conn.rollback();
                if (isConstraintViolation(e)) return false;
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    @Override
    public boolean renameAccount(UUID accountId, String newName, long updatedAt) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE accounts SET name=?,normalized_name=?,updated_at=? WHERE id=?")) {
            ps.setString(1, newName);
            ps.setString(2, normalizeAccountName(newName));
            ps.setLong(3, updatedAt);
            ps.setString(4, accountId.toString());
            try {
                return ps.executeUpdate() == 1;
            } catch (SQLIntegrityConstraintViolationException e) {
                return false;
            } catch (SQLException e) {
                if (isConstraintViolation(e)) return false;
                throw e;
            }
        }
    }

    private static final String NORMALIZED_CURRENCY_BALANCES_JOIN = "LEFT JOIN ("
            + "SELECT account_id,balance FROM ("
            + "SELECT account_id,balance,ROW_NUMBER() OVER ("
            + "PARTITION BY account_id,normalized_currency_id ORDER BY updated_at DESC,currency_id"
            + ") AS currency_position FROM account_balances WHERE normalized_currency_id=?"
            + ") currency_balances WHERE currency_position=1"
            + ") b ON b.account_id=a.id ";

    @Override
    public LeaderboardView loadLeaderboardPage(String currencyId, int offset, int limit,
                                               LeaderboardExclusions exclusions) throws SQLException {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(0, limit);
        List<LeaderboardEntry> entries = new ArrayList<>(safeLimit);
        String normalizedCurrency = normalizeCurrencyLookupKey(currencyId == null ? "" : currencyId);
        String sql = "SELECT a.id,a.name,COALESCE(b.balance,0) AS leaderboard_balance "
                + "FROM accounts a " + NORMALIZED_CURRENCY_BALANCES_JOIN
                + "WHERE a.is_system=FALSE" + exclusionClause(exclusions)
                + " ORDER BY leaderboard_balance DESC,LOWER(a.name),a.id LIMIT ? OFFSET ?";
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int total = countAccounts(conn, exclusions);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    int index = 1;
                    ps.setString(index++, normalizedCurrency);
                    index = bindExclusions(ps, index, exclusions);
                    ps.setInt(index++, safeLimit);
                    ps.setInt(index, safeOffset);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            entries.add(new LeaderboardEntry(UUID.fromString(rs.getString("id")),
                                    rs.getString("name"), rs.getBigDecimal("leaderboard_balance")));
                        }
                    }
                }
                conn.commit();
                return new LeaderboardView(total, entries);
            } catch (SQLException error) {
                conn.rollback();
                throw error;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        }
    }

    @Override
    public int loadLeaderboardRank(String currencyId, UUID accountId,
                                   LeaderboardExclusions exclusions) throws SQLException {
        String normalizedCurrency = normalizeCurrencyLookupKey(currencyId == null ? "" : currencyId);
        String sql = "SELECT ranked_position FROM ("
                + "SELECT a.id,ROW_NUMBER() OVER (ORDER BY COALESCE(b.balance,0) DESC,LOWER(a.name),a.id) AS ranked_position "
                + "FROM accounts a " + NORMALIZED_CURRENCY_BALANCES_JOIN
                + "WHERE a.is_system=FALSE" + exclusionClause(exclusions)
                + ") ranked WHERE id=?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, normalizedCurrency);
            index = bindExclusions(ps, index, exclusions);
            ps.setString(index, accountId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }
    }

    private static String exclusionClause(LeaderboardExclusions exclusions) {
        if (exclusions.isEmpty()) {
            return "";
        }
        StringBuilder clause = new StringBuilder();
        if (!exclusions.accountIds().isEmpty()) {
            clause.append(" AND a.id NOT IN (")
                    .append(String.join(",", Collections.nCopies(exclusions.accountIds().size(), "?")))
                    .append(")");
        }
        if (!exclusions.lowerCaseNames().isEmpty()) {
            clause.append(" AND LOWER(a.name) NOT IN (")
                    .append(String.join(",", Collections.nCopies(exclusions.lowerCaseNames().size(), "?")))
                    .append(")");
        }
        return clause.toString();
    }

    private static int bindExclusions(PreparedStatement ps, int index,
                                      LeaderboardExclusions exclusions) throws SQLException {
        if (exclusions.isEmpty()) {
            return index;
        }
        for (UUID accountId : exclusions.accountIds()) {
            ps.setString(index++, accountId.toString());
        }
        for (String name : exclusions.lowerCaseNames()) {
            ps.setString(index++, name);
        }
        return index;
    }

    @Override
    public BigDecimal sumBalances(String currencyId, boolean includeSystemAccounts) throws SQLException {
        String normalizedCurrency = normalizeCurrencyLookupKey(currencyId == null ? "" : currencyId);
        String sql = "SELECT COALESCE(SUM(COALESCE(b.balance,0)),0) FROM accounts a "
                + NORMALIZED_CURRENCY_BALANCES_JOIN
                + (includeSystemAccounts ? "" : "WHERE a.is_system=FALSE");
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalizedCurrency);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return BigDecimal.ZERO;
                }
                BigDecimal sum = rs.getBigDecimal(1);
                return sum != null ? sum : BigDecimal.ZERO;
            }
        }
    }

    private static int countAccounts(Connection conn, LeaderboardExclusions exclusions) throws SQLException {
        String sql = "SELECT COUNT(*) FROM accounts a WHERE a.is_system=FALSE"
                + exclusionClause(exclusions);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindExclusions(ps, 1, exclusions);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    @Override
    public void upsertBatch(Collection<AccountRecord> records) throws SQLException {
        if (records.isEmpty()) {
            return;
        }
        // Sort by account id so concurrent multi-row upserts acquire primary-key locks in one order.
        List<AccountRecord> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparing(AccountRecord::getId));
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement accountPs = conn.prepareStatement(dialect.upsertSql());
                 PreparedStatement deleteBalancesPs = conn.prepareStatement(
                         "DELETE FROM account_balances WHERE account_id=?");
                 PreparedStatement insertBalancePs = conn.prepareStatement(
                         "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
                for (AccountRecord r : ordered) {
                    bindAccount(accountPs, r);
                    accountPs.addBatch();

                    deleteBalancesPs.setString(1, r.getId().toString());
                    deleteBalancesPs.addBatch();
                }

                accountPs.executeBatch();
                deleteBalancesPs.executeBatch();

                for (AccountRecord r : ordered) {
                    for (Map.Entry<String, BigDecimal> balanceEntry : r.getBalancesSnapshot().entrySet()) {
                        insertBalancePs.setString(1, r.getId().toString());
                        insertBalancePs.setString(2, balanceEntry.getKey());
                        insertBalancePs.setString(3, normalizeCurrencyLookupKey(balanceEntry.getKey()));
                        insertBalancePs.setBigDecimal(4, balanceEntry.getValue());
                        insertBalancePs.setLong(5, r.getUpdatedAt());
                        insertBalancePs.addBatch();
                    }
                }
                insertBalancePs.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    @Override
    public OptimisticBatchResult upsertBatchOptimistic(Collection<AccountRecord> records) throws SQLException {
        if (records.isEmpty()) {
            return new OptimisticBatchResult(Map.of(), Set.of());
        }
        List<AccountRecord> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparing(AccountRecord::getId));
        return withTransactionRetry(conn -> {
            Map<UUID, Long> committedVersions = new LinkedHashMap<>();
            Set<UUID> conflictedIds = new LinkedHashSet<>();
            try (PreparedStatement updatePs = conn.prepareStatement(
                    "UPDATE accounts SET name=?,normalized_name=?,balance=?,updated_at=?,frozen=?,is_system=?,pay_blocked=?,version=version+1 "
                            + "WHERE id=? AND version=?");
                 PreparedStatement checkExistsPs = conn.prepareStatement(
                         "SELECT version FROM accounts WHERE id=?");
                 PreparedStatement insertPs = conn.prepareStatement(
                         "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked,version) "
                                 + "VALUES(?,?,?,?,?,?,?,?,?,?)");
                 PreparedStatement deleteBalancesPs = conn.prepareStatement(
                         "DELETE FROM account_balances WHERE account_id=?");
                 PreparedStatement insertBalancePs = conn.prepareStatement(
                         "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) "
                                 + "VALUES(?,?,?,?,?)")) {
                for (AccountRecord r : ordered) {
                    updatePs.setString(1, r.getLastKnownName());
                    updatePs.setString(2, normalizeAccountName(r.getLastKnownName()));
                    updatePs.setBigDecimal(3, r.getBalance());
                    updatePs.setLong(4, r.getUpdatedAt());
                    updatePs.setBoolean(5, r.isFrozen());
                    updatePs.setBoolean(6, r.isSystemAccount());
                    updatePs.setBoolean(7, r.isPayBlocked());
                    updatePs.setString(8, r.getId().toString());
                    updatePs.setLong(9, r.getVersion());
                    int updated = updatePs.executeUpdate();
                    long nextVersion;
                    if (updated > 0) {
                        nextVersion = r.getVersion() + 1L;
                    } else {
                        checkExistsPs.setString(1, r.getId().toString());
                        boolean exists;
                        try (ResultSet rs = checkExistsPs.executeQuery()) {
                            exists = rs.next();
                        }
                        if (exists || r.isPersisted()) {
                            conflictedIds.add(r.getId());
                            continue;
                        }
                        bindAccount(insertPs, r);
                        insertPs.setLong(10, r.getVersion());
                        insertPs.executeUpdate();
                        nextVersion = r.getVersion();
                    }
                    deleteBalancesPs.setString(1, r.getId().toString());
                    deleteBalancesPs.executeUpdate();
                    for (Map.Entry<String, BigDecimal> balanceEntry : r.getBalancesSnapshot().entrySet()) {
                        insertBalancePs.setString(1, r.getId().toString());
                        insertBalancePs.setString(2, balanceEntry.getKey());
                        insertBalancePs.setString(3, normalizeCurrencyLookupKey(balanceEntry.getKey()));
                        insertBalancePs.setBigDecimal(4, balanceEntry.getValue());
                        insertBalancePs.setLong(5, r.getUpdatedAt());
                        insertBalancePs.addBatch();
                    }
                    insertBalancePs.executeBatch();
                    committedVersions.put(r.getId(), nextVersion);
                }
            }
            return new OptimisticBatchResult(Map.copyOf(committedVersions), Set.copyOf(conflictedIds));
        });
    }

    @Override
    public BalanceMutationResult executeBalanceMutation(BalanceMutationRequest request) throws SQLException {
        String normalizedCurrency = normalizeCurrencyLookupKey(request.currencyId());
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(request.accountId()));
            LockedAccount account = locked.get(request.accountId());
            if (account == null || request.expectedName() != null
                    && !request.expectedName().equalsIgnoreCase(account.name())) {
                return new BalanceMutationResult(Status.ACCOUNT_NOT_FOUND, request.amount(),
                        BigDecimal.ZERO, BigDecimal.ZERO, 0L, 0L);
            }
            if (account.frozen()) {
                BigDecimal current = loadBalanceForUpdate(conn, request.accountId(), normalizedCurrency).balance();
                return new BalanceMutationResult(Status.FROZEN, request.amount(), current, current,
                        account.version(), account.updatedAt());
            }
            LockedBalance currentBalance = loadBalanceForUpdate(conn, request.accountId(), normalizedCurrency);
            BigDecimal before = currentBalance.balance();
            BigDecimal after = switch (request.kind()) {
                case DEPOSIT -> before.add(request.amount());
                case WITHDRAW -> before.subtract(request.amount());
                case SET, RESET -> request.amount();
            };
            if (request.kind() == BalanceMutationKind.WITHDRAW && before.compareTo(request.amount()) < 0) {
                return new BalanceMutationResult(Status.INSUFFICIENT_FUNDS, request.amount(), before, before,
                        account.version(), account.updatedAt());
            }
            if ((request.kind() == BalanceMutationKind.DEPOSIT || request.kind() == BalanceMutationKind.SET)
                    && exceedsLimit(after, request.maxBalance())) {
                return new BalanceMutationResult(Status.BALANCE_LIMIT, request.amount(), before, before,
                        account.version(), account.updatedAt());
            }
            long now = request.timestampMs();
            long nextVersion = account.version() + 1L;
            upsertSingleCurrencyBalance(conn, request.accountId(), request.currencyId(), currentBalance.storedCurrencyId(),
                    after, now);
            updateAccountAfterMutation(conn, request.accountId(), request.currencyId(), after, now, nextVersion);
            insertTransactionOnConnection(conn, new TransactionEntry(
                    request.transactionType(), null, request.accountId(), request.amount(), before, after,
                    now, request.source(), request.note(), request.currencyId()));
            return new BalanceMutationResult(Status.SUCCESS, request.amount(), before, after, nextVersion, now);
        });
    }

    @Override
    public CurrencyConversionResult executeCurrencyConversion(CurrencyConversionRequest request) throws SQLException {
        String normalizedFrom = normalizeCurrencyLookupKey(request.fromCurrencyId());
        String normalizedTo = normalizeCurrencyLookupKey(request.toCurrencyId());
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(request.accountId()));
            LockedAccount account = locked.get(request.accountId());
            if (account == null) {
                return new CurrencyConversionResult(Status.ACCOUNT_NOT_FOUND,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L, 0L);
            }
            if (account.frozen()) {
                return new CurrencyConversionResult(Status.FROZEN,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        account.version(), account.updatedAt());
            }
            LockedBalance fromBalance = loadBalanceForUpdate(conn, request.accountId(), normalizedFrom);
            LockedBalance toBalance = loadBalanceForUpdate(conn, request.accountId(), normalizedTo);
            BigDecimal fromBefore = fromBalance.balance();
            BigDecimal toBefore = toBalance.balance();
            if (fromBefore.compareTo(request.debited()) < 0) {
                return new CurrencyConversionResult(Status.INSUFFICIENT_FUNDS,
                        fromBefore, fromBefore, toBefore, toBefore, account.version(), account.updatedAt());
            }
            BigDecimal toAfter = toBefore.add(request.credited());
            if (exceedsLimit(toAfter, request.toMaxBalance())) {
                return new CurrencyConversionResult(Status.BALANCE_LIMIT,
                        fromBefore, fromBefore, toBefore, toBefore, account.version(), account.updatedAt());
            }
            BigDecimal fromAfter = fromBefore.subtract(request.debited());
            long now = request.timestampMs();
            long nextVersion = account.version() + 1L;
            upsertSingleCurrencyBalance(conn, request.accountId(), request.fromCurrencyId(),
                    fromBalance.storedCurrencyId(), fromAfter, now);
            upsertSingleCurrencyBalance(conn, request.accountId(), request.toCurrencyId(),
                    toBalance.storedCurrencyId(), toAfter, now);
            BigDecimal primaryAfter = isDefaultCurrency(request.fromCurrencyId())
                    ? fromAfter
                    : isDefaultCurrency(request.toCurrencyId()) ? toAfter : null;
            updateAccountVersionAndOptionalPrimaryBalance(conn, request.accountId(), primaryAfter, now, nextVersion);
            insertTransactionOnConnection(conn, new TransactionEntry(
                    TransactionType.EXCHANGE_OUT, null, request.accountId(), request.debited(),
                    fromBefore, fromAfter, now, null, "to " + request.toCurrencyId(), request.fromCurrencyId()));
            insertTransactionOnConnection(conn, new TransactionEntry(
                    TransactionType.EXCHANGE_IN, null, request.accountId(), request.credited(),
                    toBefore, toAfter, now, null, "from " + request.fromCurrencyId(), request.toCurrencyId()));
            return new CurrencyConversionResult(Status.SUCCESS,
                    fromBefore, fromAfter, toBefore, toAfter, nextVersion, now);
        });
    }

    @Override
    public DirectTransferOutcome executeDirectTransfer(DirectTransferRequest request) throws SQLException {
        String normalizedCurrency = normalizeCurrencyLookupKey(request.currencyId());
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(request.fromId(), request.toId()));
            LockedAccount from = locked.get(request.fromId());
            LockedAccount to = locked.get(request.toId());
            if (from == null || to == null) {
                return new DirectTransferOutcome(Status.ACCOUNT_NOT_FOUND,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L, 0L, 0L);
            }
            if (from.frozen() || to.frozen()) {
                return new DirectTransferOutcome(Status.FROZEN,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        from.version(), to.version(), 0L);
            }
            LockedBalance fromBalance = loadBalanceForUpdate(conn, request.fromId(), normalizedCurrency);
            LockedBalance toBalance = loadBalanceForUpdate(conn, request.toId(), normalizedCurrency);
            BigDecimal fromBefore = fromBalance.balance();
            BigDecimal toBefore = toBalance.balance();
            if (fromBefore.compareTo(request.amount()) < 0) {
                return new DirectTransferOutcome(Status.INSUFFICIENT_FUNDS,
                        fromBefore, fromBefore, toBefore, toBefore, from.version(), to.version(), 0L);
            }
            BigDecimal toAfter = toBefore.add(request.amount());
            if (exceedsLimit(toAfter, request.toMaxBalance())) {
                return new DirectTransferOutcome(Status.BALANCE_LIMIT,
                        fromBefore, fromBefore, toBefore, toBefore, from.version(), to.version(), 0L);
            }
            BigDecimal fromAfter = fromBefore.subtract(request.amount());
            long now = request.timestampMs();
            long fromNextVersion = from.version() + 1L;
            long toNextVersion = to.version() + 1L;
            upsertSingleCurrencyBalance(conn, request.fromId(), request.currencyId(),
                    fromBalance.storedCurrencyId(), fromAfter, now);
            upsertSingleCurrencyBalance(conn, request.toId(), request.currencyId(),
                    toBalance.storedCurrencyId(), toAfter, now);
            updateAccountAfterMutation(conn, request.fromId(), request.currencyId(), fromAfter, now, fromNextVersion);
            updateAccountAfterMutation(conn, request.toId(), request.currencyId(), toAfter, now, toNextVersion);
            insertTransactionOnConnection(conn, new TransactionEntry(
                    TransactionType.PAY_SENT, request.toId(), request.fromId(), request.amount(),
                    fromBefore, fromAfter, now, null, null, request.currencyId()));
            insertTransactionOnConnection(conn, new TransactionEntry(
                    TransactionType.PAY_RECEIVED, request.fromId(), request.toId(), request.amount(),
                    toBefore, toAfter, now, null, null, request.currencyId()));
            return new DirectTransferOutcome(Status.SUCCESS,
                    fromBefore, fromAfter, toBefore, toAfter, fromNextVersion, toNextVersion, now);
        });
    }

    @Override
    public PayOutcome executePay(PayRequest request) throws SQLException {
        String normalizedCurrency = normalizeCurrencyLookupKey(request.currencyId());
        return withTransactionRetry(conn -> {
            // Lock only {from, to} up front; Server-Treasury uses a tail-end delta UPDATE
            // inside a Savepoint so player validation never waits on the shared treasury row.
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(request.fromId(), request.toId()));
            LockedAccount from = locked.get(request.fromId());
            LockedAccount to = locked.get(request.toId());
            // A rename may have committed since command lookup, even during a PayEvent.
            // UUID-only API transfers deliberately have no name constraint.
            if (from == null || to == null || (request.expectedRecipientName() != null
                    && !normalizeAccountName(to.name()).equals(normalizeAccountName(request.expectedRecipientName())))) {
                return new PayOutcome(Status.ACCOUNT_NOT_FOUND,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        0L, 0L, false, null, null, 0L, 0L);
            }
            if (from.frozen() || to.frozen()) {
                return new PayOutcome(Status.FROZEN,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        from.version(), to.version(), false, null, null, 0L, 0L);
            }
            if (to.payBlocked() && !request.bypassPayToggle()) {
                return new PayOutcome(Status.RECEIVER_BLOCKED,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        from.version(), to.version(), false, null, null, 0L, 0L);
            }
            LockedBalance fromBalance = loadBalanceForUpdate(conn, request.fromId(), normalizedCurrency);
            LockedBalance toBalance = loadBalanceForUpdate(conn, request.toId(), normalizedCurrency);
            BigDecimal fromBefore = fromBalance.balance();
            BigDecimal toBefore = toBalance.balance();
            if (fromBefore.compareTo(request.amount()) < 0) {
                return new PayOutcome(Status.INSUFFICIENT_FUNDS,
                        fromBefore, fromBefore, toBefore, toBefore,
                        from.version(), to.version(), false, null, null, 0L, 0L);
            }
            BigDecimal toAfter = toBefore.add(request.received());
            if (exceedsLimit(toAfter, request.maxBalance())) {
                return new PayOutcome(Status.BALANCE_LIMIT,
                        fromBefore, fromBefore, toBefore, toBefore,
                        from.version(), to.version(), false, null, null, 0L, 0L);
            }
            BigDecimal fromAfter = fromBefore.subtract(request.amount());
            long now = request.timestampMs();
            long fromNextVersion = from.version() + 1L;
            long toNextVersion = to.version() + 1L;
            upsertSingleCurrencyBalance(conn, request.fromId(), request.currencyId(),
                    fromBalance.storedCurrencyId(), fromAfter, now);
            upsertSingleCurrencyBalance(conn, request.toId(), request.currencyId(),
                    toBalance.storedCurrencyId(), toAfter, now);
            updateAccountAfterMutation(conn, request.fromId(), request.currencyId(), fromAfter, now, fromNextVersion);
            updateAccountAfterMutation(conn, request.toId(), request.currencyId(), toAfter, now, toNextVersion);
            insertTransactionOnConnection(conn, new TransactionEntry(
                    TransactionType.PAY_SENT, request.toId(), request.fromId(), request.amount(),
                    fromBefore, fromAfter, now, null, null, request.currencyId()));
            long receivedTransactionId = insertTransactionOnConnection(conn, new TransactionEntry(
                    TransactionType.PAY_RECEIVED, request.fromId(), request.toId(), request.received(),
                    toBefore, toAfter, now, null, null, request.currencyId()));

            TreasuryCreditResult treasury = null;
            if (request.treasuryId() != null && request.tax().signum() > 0) {
                treasury = creditTreasuryDelta(conn, request.treasuryId(), request.fromId(),
                        request.currencyId(), normalizedCurrency, request.tax(), request.maxBalance(), now);
            }
            boolean treasuryCredited = treasury != null && treasury.credited();
            return new PayOutcome(Status.SUCCESS,
                    fromBefore, fromAfter, toBefore, toAfter,
                    fromNextVersion, toNextVersion,
                    treasuryCredited,
                    treasuryCredited ? treasury.before() : null,
                    treasuryCredited ? treasury.after() : null,
                    treasuryCredited ? treasury.newVersion() : 0L,
                    now, receivedTransactionId);
        });
    }

    @Override
    public AccountStateOutcome executeSetFrozen(UUID accountId, boolean frozen, long timestampMs) throws SQLException {
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(accountId));
            LockedAccount account = locked.get(accountId);
            if (account == null) {
                return new AccountStateOutcome(Status.ACCOUNT_NOT_FOUND, 0L, 0L);
            }
            if (account.systemAccount()) {
                return new AccountStateOutcome(Status.PROTECTED, account.version(), account.updatedAt());
            }
            long nextVersion = account.version() + 1L;
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE accounts SET frozen=?, updated_at=?, version=? WHERE id=?")) {
                ps.setBoolean(1, frozen);
                ps.setLong(2, timestampMs);
                ps.setLong(3, nextVersion);
                ps.setString(4, accountId.toString());
                ps.executeUpdate();
            }
            return new AccountStateOutcome(Status.SUCCESS, nextVersion, timestampMs);
        });
    }

    @Override
    public AccountStateOutcome executeSetPayBlocked(UUID accountId, boolean payBlocked, long timestampMs) throws SQLException {
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(accountId));
            LockedAccount account = locked.get(accountId);
            if (account == null) {
                return new AccountStateOutcome(Status.ACCOUNT_NOT_FOUND, 0L, 0L);
            }
            if (account.systemAccount()) {
                return new AccountStateOutcome(Status.PROTECTED, account.version(), account.updatedAt());
            }
            long nextVersion = account.version() + 1L;
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE accounts SET pay_blocked=?, updated_at=?, version=? WHERE id=?")) {
                ps.setBoolean(1, payBlocked);
                ps.setLong(2, timestampMs);
                ps.setLong(3, nextVersion);
                ps.setString(4, accountId.toString());
                ps.executeUpdate();
            }
            return new AccountStateOutcome(Status.SUCCESS, nextVersion, timestampMs);
        });
    }

    @Override
    public AccountStateOutcome executeRename(UUID accountId, String newName, boolean allowSystemAccount,
                                             long timestampMs) throws SQLException {
        String normalizedNewName = normalizeAccountName(newName);
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(accountId));
            LockedAccount account = locked.get(accountId);
            if (account == null) {
                return new AccountStateOutcome(Status.ACCOUNT_NOT_FOUND, 0L, 0L);
            }
            if (account.systemAccount() && !allowSystemAccount) {
                return new AccountStateOutcome(Status.PROTECTED, account.version(), account.updatedAt());
            }
            if (account.name().equals(newName)) {
                return new AccountStateOutcome(Status.UNCHANGED, account.version(), account.updatedAt());
            }
            try (PreparedStatement checkPs = conn.prepareStatement(
                    "SELECT id FROM accounts WHERE normalized_name=? AND id<>?")) {
                checkPs.setString(1, normalizedNewName);
                checkPs.setString(2, accountId.toString());
                try (ResultSet rs = checkPs.executeQuery()) {
                    if (rs.next()) {
                        return new AccountStateOutcome(Status.NAME_IN_USE, account.version(), account.updatedAt());
                    }
                }
            }
            long nextVersion = account.version() + 1L;
            try (PreparedStatement updatePs = conn.prepareStatement(
                    "UPDATE accounts SET name=?, normalized_name=?, updated_at=?, version=? WHERE id=?")) {
                updatePs.setString(1, newName);
                updatePs.setString(2, normalizedNewName);
                updatePs.setLong(3, timestampMs);
                updatePs.setLong(4, nextVersion);
                updatePs.setString(5, accountId.toString());
                updatePs.executeUpdate();
            } catch (SQLException e) {
                if (isConstraintViolation(e)) {
                    return new AccountStateOutcome(Status.NAME_IN_USE, account.version(), account.updatedAt());
                }
                throw e;
            }
            return new AccountStateOutcome(Status.SUCCESS, nextVersion, timestampMs);
        });
    }

    @Override
    public AccountStateOutcome executeDelete(UUID accountId, boolean allowSystemAccount) throws SQLException {
        return executeDelete(accountId, allowSystemAccount, null);
    }

    @Override
    public AccountStateOutcome executeDelete(UUID accountId, boolean allowSystemAccount,
                                             @Nullable AccountRecord expected) throws SQLException {
        return withTransactionRetry(conn -> {
            Map<UUID, LockedAccount> locked = lockAccounts(conn, List.of(accountId));
            LockedAccount account = locked.get(accountId);
            if (account == null) {
                return new AccountStateOutcome(Status.ACCOUNT_NOT_FOUND, 0L, 0L);
            }
            if (account.systemAccount() && !allowSystemAccount) {
                return new AccountStateOutcome(Status.PROTECTED, account.version(), account.updatedAt());
            }
            if (expected != null && (account.createdAt() != expected.getCreatedAt()
                    || account.version() != expected.getVersion() || !account.name().equals(expected.getLastKnownName())
                    || account.frozen() != expected.isFrozen() || account.payBlocked() != expected.isPayBlocked()
                    || !hasExpectedBalances(conn, expected))) {
                return new AccountStateOutcome(Status.CONFLICT, account.version(), account.updatedAt());
            }
            try (PreparedStatement deleteTx = conn.prepareStatement("DELETE FROM transactions WHERE target_id=?");
                 PreparedStatement deleteBal = conn.prepareStatement("DELETE FROM account_balances WHERE account_id=?");
                 PreparedStatement deleteAcc = conn.prepareStatement("DELETE FROM accounts WHERE id=?")) {
                deleteTx.setString(1, accountId.toString());
                deleteTx.executeUpdate();
                deleteBal.setString(1, accountId.toString());
                deleteBal.executeUpdate();
                deleteAcc.setString(1, accountId.toString());
                deleteAcc.executeUpdate();
            }
            return new AccountStateOutcome(Status.SUCCESS, account.version(), account.updatedAt());
        });
    }

    private static boolean hasExpectedBalances(Connection conn, AccountRecord expected) throws SQLException {
        var expectedBalances = new HashMap<String, BigDecimal>();
        expected.getBalancesSnapshot().forEach((currency, balance) -> {
            if (balance.signum() != 0) expectedBalances.put(normalizeCurrencyLookupKey(currency), balance);
        });
        try (var select = conn.prepareStatement("SELECT currency_id,balance FROM account_balances WHERE account_id=?")) {
            select.setString(1, expected.getId().toString());
            try (var rows = select.executeQuery()) {
                while (rows.next()) {
                    BigDecimal stored = rows.getBigDecimal("balance");
                    if (stored.signum() == 0) continue;
                    var balance = expectedBalances.remove(normalizeCurrencyLookupKey(rows.getString("currency_id")));
                    if (balance == null || balance.compareTo(stored) != 0) return false;
                }
            }
        }
        return expectedBalances.isEmpty();
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    private <T> T withTransactionRetry(SqlWork<T> work) throws SQLException {
        SQLException lastDeadlock = null;
        for (int attempt = 0; attempt <= MAX_TX_RETRIES; attempt++) {
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (SQLException e) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackError) {
                        e.addSuppressed(rollbackError);
                    }
                    if (isRetryableDeadlock(e) && attempt < MAX_TX_RETRIES) {
                        lastDeadlock = e;
                        sleepBeforeRetry(attempt);
                        continue;
                    }
                    throw e;
                } finally {
                    conn.setAutoCommit(true);
                }
            }
        }
        throw lastDeadlock != null ? lastDeadlock : new SQLException("Transaction retry exhausted");
    }

    static boolean isRetryableDeadlock(SQLException e) {
        String state = e.getSQLState();
        // Covers SQLState class 40 (e.g. 40001 serialization failure, 40P01 PostgreSQL deadlock_detected)
        // plus MySQL/MariaDB vendor deadlock error 1213.
        return (state != null && state.startsWith("40")) || e.getErrorCode() == 1213;
    }

    private static void sleepBeforeRetry(int attempt) {
        long delayMs = (10L << attempt) + ThreadLocalRandom.current().nextLong(1, 20);
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private Map<UUID, LockedAccount> lockAccounts(Connection conn, List<UUID> rawIds) throws SQLException {
        List<UUID> sortedIds = rawIds.stream()
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        if (sortedIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(sortedIds.size(), "?"));
        String sql = "SELECT id,name,created_at,updated_at,frozen,is_system,pay_blocked,version FROM accounts WHERE id IN ("
                + placeholders + ") ORDER BY id"
                + (dialect.supportsSelectForUpdate() ? " FOR UPDATE" : "");
        Map<UUID, LockedAccount> result = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < sortedIds.size(); i++) {
                ps.setString(i + 1, sortedIds.get(i).toString());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID id = UUID.fromString(rs.getString("id"));
                    result.put(id, new LockedAccount(
                            id,
                            rs.getString("name"),
                            rs.getLong("created_at"),
                            rs.getLong("updated_at"),
                            rs.getBoolean("frozen"),
                            rs.getBoolean("is_system"),
                            rs.getBoolean("pay_blocked"),
                            rs.getLong("version")));
                }
            }
        }
        return result;
    }

    private LockedBalance loadBalanceForUpdate(Connection conn, UUID accountId,
                                               String normalizedCurrencyId) throws SQLException {
        String sql = "SELECT currency_id,balance,updated_at FROM account_balances "
                + "WHERE account_id=? AND normalized_currency_id=? ORDER BY updated_at DESC,currency_id"
                + (dialect.supportsSelectForUpdate() ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, accountId.toString());
            ps.setString(2, normalizedCurrencyId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new LockedBalance(null, BigDecimal.ZERO);
                }
                BigDecimal balance = rs.getBigDecimal("balance");
                return new LockedBalance(rs.getString("currency_id"), balance != null ? balance : BigDecimal.ZERO);
            }
        }
    }

    private void upsertSingleCurrencyBalance(Connection conn, UUID accountId, String canonicalCurrencyId,
                                             @Nullable String existingStoredCurrencyId,
                                             BigDecimal balance, long updatedAt) throws SQLException {
        String normalizedCurrency = normalizeCurrencyLookupKey(canonicalCurrencyId);
        if (existingStoredCurrencyId == null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
                ps.setString(1, accountId.toString());
                ps.setString(2, canonicalCurrencyId);
                ps.setString(3, normalizedCurrency);
                ps.setBigDecimal(4, balance);
                ps.setLong(5, updatedAt);
                ps.executeUpdate();
            }
            return;
        }
        if (existingStoredCurrencyId.equals(canonicalCurrencyId)) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE account_balances SET balance=?,normalized_currency_id=?,updated_at=? WHERE account_id=? AND currency_id=?")) {
                ps.setBigDecimal(1, balance);
                ps.setString(2, normalizedCurrency);
                ps.setLong(3, updatedAt);
                ps.setString(4, accountId.toString());
                ps.setString(5, canonicalCurrencyId);
                ps.executeUpdate();
            }
            return;
        }
        // Replace legacy casing row with canonical currency_id.
        try (PreparedStatement deletePs = conn.prepareStatement(
                "DELETE FROM account_balances WHERE account_id=? AND currency_id=?");
             PreparedStatement insertPs = conn.prepareStatement(
                "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
            deletePs.setString(1, accountId.toString());
            deletePs.setString(2, existingStoredCurrencyId);
            deletePs.executeUpdate();
            insertPs.setString(1, accountId.toString());
            insertPs.setString(2, canonicalCurrencyId);
            insertPs.setString(3, normalizedCurrency);
            insertPs.setBigDecimal(4, balance);
            insertPs.setLong(5, updatedAt);
            insertPs.executeUpdate();
        }
    }

    private void updateAccountAfterMutation(Connection conn, UUID accountId, String currencyId,
                                            BigDecimal balance, long updatedAt, long nextVersion) throws SQLException {
        BigDecimal primaryAfter = isDefaultCurrency(currencyId) ? balance : null;
        updateAccountVersionAndOptionalPrimaryBalance(conn, accountId, primaryAfter, updatedAt, nextVersion);
    }

    private void updateAccountVersionAndOptionalPrimaryBalance(Connection conn, UUID accountId,
                                                               @Nullable BigDecimal primaryBalance,
                                                               long updatedAt, long nextVersion) throws SQLException {
        if (primaryBalance != null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE accounts SET balance=?,updated_at=?,version=? WHERE id=?")) {
                ps.setBigDecimal(1, primaryBalance);
                ps.setLong(2, updatedAt);
                ps.setLong(3, nextVersion);
                ps.setString(4, accountId.toString());
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE accounts SET updated_at=?,version=? WHERE id=?")) {
                ps.setLong(1, updatedAt);
                ps.setLong(2, nextVersion);
                ps.setString(3, accountId.toString());
                ps.executeUpdate();
            }
        }
    }

    private TreasuryCreditResult creditTreasuryDelta(Connection conn, UUID treasuryId, UUID payerId,
                                                     String canonicalCurrencyId, String normalizedCurrency,
                                                     BigDecimal tax, @Nullable BigDecimal maxBalance,
                                                     long now) throws SQLException {
        Savepoint sp = conn.setSavepoint("treasury_tax");
        // Acquire the X-lock directly on accounts (avoiding S->X lock upgrade deadlocks).
        int bumped;
        try (PreparedStatement bumpPs = conn.prepareStatement(
                "UPDATE accounts SET version=version+1,updated_at=? WHERE id=? AND frozen=FALSE")) {
            bumpPs.setLong(1, now);
            bumpPs.setString(2, treasuryId.toString());
            bumped = bumpPs.executeUpdate();
        }
        if (bumped == 0) {
            conn.rollback(sp);
            releaseSavepointQuietly(conn, sp);
            return TreasuryCreditResult.NOT_CREDITED;
        }

        BigDecimal effectiveCap = maxBalance != null && maxBalance.compareTo(MAX_DECIMAL_VALUE) < 0
                ? maxBalance
                : MAX_DECIMAL_VALUE;
        BigDecimal treasuryAfter;
        if (dialect == DatabaseDialect.SQLITE) {
            // Compute in BigDecimal for SQLite so huge DECIMAL(30,8) caps avoid IEEE-754 rounding.
            LockedBalance current = loadBalanceForUpdate(conn, treasuryId, normalizedCurrency);
            BigDecimal candidate = current.balance().add(tax);
            if (exceedsLimit(candidate, maxBalance)) {
                conn.rollback(sp);
                releaseSavepointQuietly(conn, sp);
                return TreasuryCreditResult.NOT_CREDITED;
            }
            upsertSingleCurrencyBalance(conn, treasuryId, canonicalCurrencyId, current.storedCurrencyId(),
                    candidate, now);
            treasuryAfter = candidate;
        } else {
            int updated;
            try (PreparedStatement deltaPs = conn.prepareStatement(
                    "UPDATE account_balances SET balance=balance+?,updated_at=? "
                            + "WHERE account_id=? AND currency_id=? AND balance+?<=?")) {
                deltaPs.setBigDecimal(1, tax);
                deltaPs.setLong(2, now);
                deltaPs.setString(3, treasuryId.toString());
                deltaPs.setString(4, canonicalCurrencyId);
                deltaPs.setBigDecimal(5, tax);
                deltaPs.setBigDecimal(6, effectiveCap);
                updated = deltaPs.executeUpdate();
            }
            if (updated == 0) {
                LockedBalance current = loadBalanceForUpdate(conn, treasuryId, normalizedCurrency);
                BigDecimal candidate = current.balance().add(tax);
                if (exceedsLimit(candidate, maxBalance)) {
                    conn.rollback(sp);
                    releaseSavepointQuietly(conn, sp);
                    return TreasuryCreditResult.NOT_CREDITED;
                }
                upsertSingleCurrencyBalance(conn, treasuryId, canonicalCurrencyId, current.storedCurrencyId(),
                        candidate, now);
                treasuryAfter = candidate;
            } else {
                try (PreparedStatement readPs = conn.prepareStatement(
                        "SELECT balance FROM account_balances WHERE account_id=? AND currency_id=?")) {
                    readPs.setString(1, treasuryId.toString());
                    readPs.setString(2, canonicalCurrencyId);
                    try (ResultSet rs = readPs.executeQuery()) {
                        if (!rs.next()) {
                            conn.rollback(sp);
                            releaseSavepointQuietly(conn, sp);
                            return TreasuryCreditResult.NOT_CREDITED;
                        }
                        treasuryAfter = rs.getBigDecimal(1);
                    }
                }
            }
        }

        if (isDefaultCurrency(canonicalCurrencyId)) {
            try (PreparedStatement syncPs = conn.prepareStatement("UPDATE accounts SET balance=? WHERE id=?")) {
                syncPs.setBigDecimal(1, treasuryAfter);
                syncPs.setString(2, treasuryId.toString());
                syncPs.executeUpdate();
            }
        }
        long newVersion;
        try (PreparedStatement verPs = conn.prepareStatement("SELECT version FROM accounts WHERE id=?")) {
            verPs.setString(1, treasuryId.toString());
            try (ResultSet rs = verPs.executeQuery()) {
                newVersion = rs.next() ? rs.getLong(1) : 0L;
            }
        }
        BigDecimal treasuryBefore = treasuryAfter.subtract(tax);
        insertTransactionOnConnection(conn, new TransactionEntry(
                TransactionType.TAX, payerId, treasuryId, tax, treasuryBefore, treasuryAfter,
                now, null, null, canonicalCurrencyId));
        releaseSavepointQuietly(conn, sp);
        return new TreasuryCreditResult(true, treasuryBefore, treasuryAfter, newVersion);
    }

    private static void releaseSavepointQuietly(Connection conn, Savepoint sp) {
        try {
            conn.releaseSavepoint(sp);
        } catch (SQLException ignored) {
            // Some JDBC drivers auto-release on commit/rollback.
        }
    }

    /** Inserts one history row inside the caller's transaction and returns its generated id (0 if unavailable). */
    private long insertTransactionOnConnection(Connection conn, TransactionEntry entry) throws SQLException {
        long persistedTimestamp = resolvePersistedTimestamp(conn, entry.getTargetId(), entry.getTimestamp());
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts,source,note,currency_id) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?)", new String[] {"id"})) {
            // Ask for the id column by name: PostgreSQL otherwise returns every column in table order,
            // and on tables that got "id" through an ALTER it is not the first one.
            ps.setString(1, entry.getType().name());
            if (entry.getCounterpartId() != null) {
                ps.setString(2, entry.getCounterpartId().toString());
            } else {
                ps.setNull(2, Types.VARCHAR);
            }
            ps.setString(3, entry.getTargetId().toString());
            ps.setBigDecimal(4, entry.getAmount());
            ps.setBigDecimal(5, entry.getBalanceBefore());
            ps.setBigDecimal(6, entry.getBalanceAfter());
            ps.setLong(7, persistedTimestamp);
            if (entry.getSource() != null) {
                ps.setString(8, entry.getSource());
            } else {
                ps.setNull(8, Types.VARCHAR);
            }
            if (entry.getNote() != null) {
                ps.setString(9, entry.getNote());
            } else {
                ps.setNull(9, Types.VARCHAR);
            }
            if (entry.getCurrencyId() != null) {
                ps.setString(10, entry.getCurrencyId());
            } else {
                ps.setNull(10, Types.VARCHAR);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0L;
            }
        }
    }

    private boolean isDefaultCurrency(String currencyId) {
        return normalizeCurrencyLookupKey(currencyId).equals(normalizeCurrencyLookupKey(defaultCurrencyId));
    }

    private static boolean exceedsLimit(BigDecimal candidate, @Nullable BigDecimal maxBalance) {
        return !AmountBounds.fitsColumn(candidate)
                || (maxBalance != null && candidate.compareTo(maxBalance) > 0);
    }

    private record LockedAccount(
            UUID id, String name, long createdAt, long updatedAt, boolean frozen, boolean systemAccount,
            boolean payBlocked, long version) {}

    private record LockedBalance(@Nullable String storedCurrencyId, BigDecimal balance) {}

    private record TreasuryCreditResult(
            boolean credited, @Nullable BigDecimal before, @Nullable BigDecimal after, long newVersion) {
        static final TreasuryCreditResult NOT_CREDITED = new TreasuryCreditResult(false, null, null, 0L);
    }

    private static void bindAccount(PreparedStatement ps, AccountRecord record) throws SQLException {
        ps.setString(1, record.getId().toString());
        ps.setString(2, record.getLastKnownName());
        ps.setString(3, normalizeAccountName(record.getLastKnownName()));
        ps.setBigDecimal(4, record.getBalance());
        ps.setLong(5, record.getCreatedAt());
        ps.setLong(6, record.getUpdatedAt());
        ps.setBoolean(7, record.isFrozen());
        ps.setBoolean(8, record.isSystemAccount());
        ps.setBoolean(9, record.isPayBlocked());
    }

    private static String normalizeAccountName(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isConstraintViolation(SQLException exception) {
        String state = exception.getSQLState();
        return (state != null && state.startsWith("23"))
                || exception.getErrorCode() == 19; // SQLite SQLITE_CONSTRAINT
    }

    @Override
    public void delete(UUID accountId) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement deleteTransactions = conn.prepareStatement(
                         "DELETE FROM transactions WHERE target_id=?");
                 PreparedStatement deleteBalances = conn.prepareStatement(
                     "DELETE FROM account_balances WHERE account_id=?");
                 PreparedStatement deleteAccount = conn.prepareStatement(
                         "DELETE FROM accounts WHERE id=?")) {
                deleteTransactions.setString(1, accountId.toString());
                deleteTransactions.executeUpdate();

                deleteBalances.setString(1, accountId.toString());
                deleteBalances.executeUpdate();

                deleteAccount.setString(1, accountId.toString());
                deleteAccount.executeUpdate();

                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    @Override
    public void close() throws SQLException {
        dataSource.close();
    }

    /**
     * Stable identifier for the database this repository is attached to, used to refuse
     * operations that would read and write the same store at once.
     *
     * @return the JDBC URL, or {@code null} when the pool does not expose one
     */
    public String databaseIdentity() {
        return dataSource.getJdbcUrl();
    }

    public DatabaseDialect dialect() {
        return dialect;
    }

    public int countTransactions() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM transactions")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    public void clearAllData() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("DELETE FROM transactions");
                stmt.execute("DELETE FROM account_balances");
                stmt.execute("DELETE FROM accounts");
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    private static final String TRANSACTION_SELECT_COLUMNS =
            "SELECT type,counterpart_id,target_id,amount,balance_before,balance_after,ts,source,note,currency_id "
                    + "FROM transactions ";
    private static final String TRANSACTION_MIGRATION_ORDER_BY =
            "ORDER BY ts ASC, type ASC, target_id ASC, amount ASC, balance_before ASC, balance_after ASC,"
                    + " COALESCE(counterpart_id, '') ASC, COALESCE(currency_id, '') ASC,"
                    + " COALESCE(source, '') ASC, COALESCE(note, '') ASC ";

    record TransactionPageCursor(long timestamp, int skipAtTimestamp) {
    }

    record TransactionPage(List<TransactionEntry> entries, @Nullable TransactionPageCursor nextCursor) {
    }

    public List<TransactionEntry> loadTransactions(int limit, long offset) throws SQLException {
        // Paginated migration reads need a deterministic total order. ORDER BY ts alone is not
        // stable when rows share a timestamp, which lets a row appear on two pages or none.
        // Identical rows are interchangeable, so the full row is a safe tiebreaker.
        String sql = TRANSACTION_SELECT_COLUMNS + TRANSACTION_MIGRATION_ORDER_BY + "LIMIT ? OFFSET ?";
        List<TransactionEntry> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit);
            ps.setLong(2, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
        }
        return result;
    }

    /**
     * Keyset-cursor pagination for transaction migration. Uses an index-only {@code ts} probe
     * via {@code idx_tx_ts} to bound the sorted window so repeated pages do not rescan earlier
     * rows with large SQL {@code OFFSET}s, while breaking identical-timestamp ties deterministically.
     */
    TransactionPage loadTransactionsAfter(@Nullable TransactionPageCursor cursor, int limit) throws SQLException {
        if (limit <= 0) {
            return new TransactionPage(List.of(), null);
        }
        try (Connection conn = dataSource.getConnection()) {
            long maxTs = 0L;
            int probedCount = 0;
            String probeSql = cursor == null
                    ? "SELECT ts FROM transactions ORDER BY ts ASC LIMIT ?"
                    : "SELECT ts FROM transactions WHERE ts >= ? ORDER BY ts ASC LIMIT ? OFFSET ?";
            try (PreparedStatement probe = conn.prepareStatement(probeSql)) {
                int param = 1;
                if (cursor != null) {
                    probe.setLong(param++, cursor.timestamp());
                }
                probe.setInt(param++, limit + 1);
                if (cursor != null) {
                    probe.setInt(param, cursor.skipAtTimestamp());
                }
                try (ResultSet rs = probe.executeQuery()) {
                    while (rs.next()) {
                        probedCount++;
                        if (probedCount <= limit) {
                            maxTs = rs.getLong(1);
                        }
                    }
                }
            }
            if (probedCount == 0) {
                return new TransactionPage(List.of(), null);
            }

            boolean hasMore = probedCount > limit;
            String pageSql = cursor == null
                    ? TRANSACTION_SELECT_COLUMNS + "WHERE ts <= ? " + TRANSACTION_MIGRATION_ORDER_BY + "LIMIT ?"
                    : TRANSACTION_SELECT_COLUMNS + "WHERE ts >= ? AND ts <= ? "
                            + TRANSACTION_MIGRATION_ORDER_BY + "LIMIT ? OFFSET ?";
            List<TransactionEntry> entries = new ArrayList<>();
            try (PreparedStatement fetch = conn.prepareStatement(pageSql)) {
                int param = 1;
                if (cursor != null) {
                    fetch.setLong(param++, cursor.timestamp());
                }
                fetch.setLong(param++, maxTs);
                fetch.setInt(param++, limit);
                if (cursor != null) {
                    fetch.setInt(param, cursor.skipAtTimestamp());
                }
                try (ResultSet rs = fetch.executeQuery()) {
                    while (rs.next()) {
                        entries.add(mapRow(rs));
                    }
                }
            }
            if (!hasMore || entries.isEmpty()) {
                return new TransactionPage(entries, null);
            }

            long lastTs = entries.getLast().getTimestamp();
            int trailingAtLastTs = 0;
            for (int i = entries.size() - 1; i >= 0; i--) {
                if (entries.get(i).getTimestamp() != lastTs) {
                    break;
                }
                trailingAtLastTs++;
            }
            int nextSkipAtTs = (cursor != null && lastTs == cursor.timestamp())
                    ? cursor.skipAtTimestamp() + trailingAtLastTs
                    : trailingAtLastTs;
            return new TransactionPage(entries, new TransactionPageCursor(lastTs, nextSkipAtTs));
        }
    }

    public void insertTransactionsBatch(List<TransactionEntry> entries) throws SQLException {
        if (entries.isEmpty()) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts,source,note,currency_id) "
                             + "VALUES(?,?,?,?,?,?,?,?,?,?)")) {
            for (TransactionEntry entry : entries) {
                ps.setString(1, entry.getType().name());
                if (entry.getCounterpartId() != null) {
                    ps.setString(2, entry.getCounterpartId().toString());
                } else {
                    ps.setNull(2, Types.VARCHAR);
                }
                ps.setString(3, entry.getTargetId().toString());
                ps.setBigDecimal(4, entry.getAmount());
                ps.setBigDecimal(5, entry.getBalanceBefore());
                ps.setBigDecimal(6, entry.getBalanceAfter());
                ps.setLong(7, entry.getTimestamp());
                if (entry.getSource() != null) {
                    ps.setString(8, entry.getSource());
                } else {
                    ps.setNull(8, Types.VARCHAR);
                }
                if (entry.getNote() != null) {
                    ps.setString(9, entry.getNote());
                } else {
                    ps.setNull(9, Types.VARCHAR);
                }
                ps.setString(10, normalizePersistedCurrencyId(
                        entry.getCurrencyId() != null ? entry.getCurrencyId() : defaultCurrencyId));
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
        }
    }

    // ── TransactionRepository ─────────────────────────────────────────────────

    @Override
    public synchronized void insertTransaction(TransactionEntry entry) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // Serialize the MAX(ts) read-modify-write against every other writer, including
                // other backend servers sharing the same remote database. Without the row lock
                // two servers can compute the same timestamp and write non-monotonic history.
                lockAccountForHistoryWrite(conn, entry.getTargetId());
                long persistedTimestamp = resolvePersistedTimestamp(conn, entry.getTargetId(), entry.getTimestamp());
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO transactions(type,counterpart_id,target_id,amount,balance_before,balance_after,ts,source,note,currency_id) "
                      + "VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                    ps.setString(1, entry.getType().name());
                    if (entry.getCounterpartId() != null) {
                        ps.setString(2, entry.getCounterpartId().toString());
                    } else {
                        ps.setNull(2, Types.VARCHAR);
                    }
                    ps.setString(3, entry.getTargetId().toString());
                    ps.setBigDecimal(4, entry.getAmount());
                    ps.setBigDecimal(5, entry.getBalanceBefore());
                    ps.setBigDecimal(6, entry.getBalanceAfter());
                    ps.setLong(7, persistedTimestamp);
                    if (entry.getSource() != null) {
                        ps.setString(8, entry.getSource());
                    } else {
                        ps.setNull(8, Types.VARCHAR);
                    }
                    if (entry.getNote() != null) {
                        ps.setString(9, entry.getNote());
                    } else {
                        ps.setNull(9, Types.VARCHAR);
                    }
                    ps.setString(10, normalizePersistedCurrencyId(
                            entry.getCurrencyId() != null ? entry.getCurrencyId() : defaultCurrencyId));
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    /**
     * Takes a row lock on the account so concurrent history writers serialize their timestamp
     * computation. SQLite has no {@code FOR UPDATE} and already serializes writers itself.
     */
    private void lockAccountForHistoryWrite(Connection conn, UUID targetId) throws SQLException {
        if (!dialect.supportsSelectForUpdate()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE id=? FOR UPDATE")) {
            ps.setString(1, targetId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                // Empty result: the account row does not exist, so there is nothing to lock.
            }
        }
    }

    private boolean hasSchemaMarker(Connection conn, String key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM openeco_schema_meta WHERE meta_key=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void recordSchemaMarker(Connection conn, String key, String value) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(dialect.insertSchemaMetaSql())) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    private void backfillDefaultBalances(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO account_balances(account_id, currency_id, normalized_currency_id, balance, updated_at)
                SELECT a.id, ?, ?, a.balance, a.updated_at
                FROM accounts a
                LEFT JOIN account_balances b ON b.account_id = a.id
                WHERE b.account_id IS NULL
                """)) {
            ps.setString(1, defaultCurrencyId);
            ps.setString(2, normalizeCurrencyLookupKey(defaultCurrencyId));
            ps.executeUpdate();
        }
    }

    private void backfillTransactionCurrencies(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE transactions SET currency_id=? WHERE currency_id IS NULL OR TRIM(currency_id) = ''")) {
            ps.setString(1, defaultCurrencyId);
            ps.executeUpdate();
        }
    }

    @Override
    public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset)
            throws SQLException {
        return getTransactions(targetId, limit, offset, null, 0L, Long.MAX_VALUE, null);
    }

    @Override
    public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
            @Nullable String currencyId) throws SQLException {
        return getTransactions(targetId, limit, offset, null, 0L, Long.MAX_VALUE, currencyId);
    }

    @Override
    public int countTransactions(UUID targetId) throws SQLException {
        return countTransactions(targetId, null, 0L, Long.MAX_VALUE, null);
    }

    @Override
    public int countTransactions(UUID targetId, @Nullable String currencyId) throws SQLException {
        return countTransactions(targetId, null, 0L, Long.MAX_VALUE, currencyId);
    }

    @Override
    public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
            @Nullable TransactionType type, long fromMs, long toMs) throws SQLException {
        return getTransactions(targetId, limit, offset, type, fromMs, toMs, null);
    }

    @Override
    public List<TransactionEntry> getTransactions(UUID targetId, int limit, int offset,
            @Nullable TransactionType type, long fromMs, long toMs, @Nullable String currencyId) throws SQLException {
        String sql = buildFilteredSql(
                "SELECT type,counterpart_id,target_id,amount,balance_before,balance_after,ts,source,note,currency_id "
                + "FROM transactions", targetId, type, fromMs, toMs, currencyId)
            + " ORDER BY ts DESC, amount DESC, balance_after DESC, balance_before DESC, type DESC,"
            + " COALESCE(counterpart_id, '') DESC, COALESCE(source, '') DESC, COALESCE(note, '') DESC"
            + " LIMIT ? OFFSET ?";
        List<TransactionEntry> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = bindFilterParams(ps, targetId, type, fromMs, toMs, currencyId, 1);
            ps.setInt(idx++, limit);
            ps.setInt(idx, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
        }
        return result;
    }

    @Override
    public int countTransactions(UUID targetId, @Nullable TransactionType type,
            long fromMs, long toMs) throws SQLException {
        return countTransactions(targetId, type, fromMs, toMs, null);
    }

    @Override
    public int countTransactions(UUID targetId, @Nullable TransactionType type,
            long fromMs, long toMs, @Nullable String currencyId) throws SQLException {
        String sql = buildFilteredSql("SELECT COUNT(*) FROM transactions",
                targetId, type, fromMs, toMs, currencyId);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            bindFilterParams(ps, targetId, type, fromMs, toMs, currencyId, 1);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    @Override
    public List<TransactionEntry> getReceivedPaymentsUpTo(UUID targetId, int limit, long sinceMs, long maxId)
            throws SQLException {
        if (maxId == Long.MAX_VALUE) {
            // No bound: SQLite databases from before 1.8 have no transactions.id, so do not name it.
            return getTransactions(targetId, limit, 0, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null);
        }
        String sql = buildFilteredSql(
                "SELECT type,counterpart_id,target_id,amount,balance_before,balance_after,ts,source,note,currency_id "
                + "FROM transactions", targetId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null)
            + " AND id<=? ORDER BY ts DESC, amount DESC, balance_after DESC, balance_before DESC, type DESC,"
            + " COALESCE(counterpart_id, '') DESC, COALESCE(source, '') DESC, COALESCE(note, '') DESC"
            + " LIMIT ?";
        List<TransactionEntry> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = bindFilterParams(ps, targetId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null, 1);
            ps.setLong(idx++, maxId);
            ps.setInt(idx, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapRow(rs));
                }
            }
        }
        return result;
    }

    @Override
    public int countReceivedPaymentsUpTo(UUID targetId, long sinceMs, long maxId) throws SQLException {
        if (maxId == Long.MAX_VALUE) {
            return countTransactions(targetId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null);
        }
        String sql = buildFilteredSql("SELECT COUNT(*) FROM transactions",
                targetId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null) + " AND id<=?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = bindFilterParams(ps, targetId, TransactionType.PAY_RECEIVED, sinceMs, Long.MAX_VALUE, null, 1);
            ps.setLong(idx, maxId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static String buildFilteredSql(String select, UUID targetId,
            @Nullable TransactionType type, long fromMs, long toMs, @Nullable String currencyId) {
        StringBuilder sb = new StringBuilder(select)
                .append(" WHERE target_id=?");
        if (type != null) sb.append(" AND type=?");
        if (fromMs > 0) sb.append(" AND ts>=?");
        if (toMs < Long.MAX_VALUE) sb.append(" AND ts<=?");
        if (currencyId != null && !currencyId.isBlank()) sb.append(" AND LOWER(currency_id)=?");
        return sb.toString();
    }

    private static int bindFilterParams(PreparedStatement ps, UUID targetId,
            @Nullable TransactionType type, long fromMs, long toMs,
            @Nullable String currencyId, int startIdx) throws SQLException {
        int idx = startIdx;
        ps.setString(idx++, targetId.toString());
        if (type != null) ps.setString(idx++, type.name());
        if (fromMs > 0) ps.setLong(idx++, fromMs);
        if (toMs < Long.MAX_VALUE) ps.setLong(idx++, toMs);
        if (currencyId != null && !currencyId.isBlank()) ps.setString(idx++, normalizeCurrencyLookupKey(currencyId));
        return idx;
    }

    private static TransactionEntry mapRow(ResultSet rs) throws SQLException {
        TransactionType type = TransactionType.valueOf(rs.getString("type"));
        String cpStr = rs.getString("counterpart_id");
        UUID counterpartId = cpStr != null ? UUID.fromString(cpStr) : null;
        UUID tgtId = UUID.fromString(rs.getString("target_id"));
        BigDecimal amount = rs.getBigDecimal("amount");
        BigDecimal before = rs.getBigDecimal("balance_before");
        BigDecimal after = rs.getBigDecimal("balance_after");
        long ts = rs.getLong("ts");
        String source = rs.getString("source");
        String note = rs.getString("note");
        String currencyId = null;
        try {
            currencyId = rs.getString("currency_id");
        } catch (SQLException ignored) {
            // Legacy queries/tests without the new column in the select list still map correctly.
        }
        return new TransactionEntry(type, counterpartId, tgtId, amount, before, after, ts, source, note, currencyId);
    }

    private static final int DEFAULT_PRUNE_BATCH_SIZE = 5_000;

    @Override
    public int pruneTransactions(long cutoffMs) throws SQLException {
        int totalDeleted = 0;
        int deleted;
        while ((deleted = pruneTransactionsBatch(cutoffMs, DEFAULT_PRUNE_BATCH_SIZE)) > 0) {
            totalDeleted += deleted;
        }
        return totalDeleted;
    }

    @Override
    public int pruneTransactionsBatch(long cutoffMs, int batchSize) throws SQLException {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        try (Connection conn = dataSource.getConnection()) {
            long maxChunkTs = Long.MIN_VALUE;
            boolean found = false;
            try (PreparedStatement select = conn.prepareStatement(
                    "SELECT ts FROM transactions WHERE ts < ? ORDER BY ts ASC")) {
                select.setLong(1, cutoffMs);
                select.setMaxRows(batchSize);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        maxChunkTs = rs.getLong(1);
                        found = true;
                    }
                }
            }
            if (!found) {
                return 0;
            }
            try (PreparedStatement delete = conn.prepareStatement(
                    "DELETE FROM transactions WHERE ts <= ?")) {
                delete.setLong(1, maxChunkTs);
                return delete.executeUpdate();
            }
        }
    }

    @Override
    public dev.alexisbinh.openeco.api.CurrencyAuditReport auditCurrencyIds(String oldId, String newId)
            throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            switch (dialect) {
                case H2 -> conn.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                case MYSQL, MARIADB, POSTGRESQL ->
                        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                case SQLITE -> { }
            }
            conn.setAutoCommit(false);
            // Hikari restores connection settings and rolls back an unfinished read transaction on close.
            var report = readCurrencyAudit(conn, oldId, newId);
            conn.commit();
            return report;
        }
    }

    private dev.alexisbinh.openeco.api.CurrencyAuditReport readCurrencyAudit(
            Connection conn, String oldId, String newId) throws SQLException {
        String matching = """
                FROM account_balances
                WHERE LOWER(TRIM(currency_id)) IN (?, ?)
                GROUP BY account_id
                HAVING COUNT(DISTINCT LOWER(TRIM(currency_id))) = 2
                """;
        long conflictCount;
        try (var count = conn.prepareStatement("SELECT COUNT(*) FROM (SELECT account_id " + matching + ") conflicts")) {
            count.setString(1, oldId);
            count.setString(2, newId);
            count.setQueryTimeout(10);
            try (var rows = count.executeQuery()) {
                rows.next();
                conflictCount = rows.getLong(1);
            }
        }
        List<UUID> sample = new ArrayList<>();
        if (conflictCount > 0) {
            try (var query = conn.prepareStatement("SELECT account_id " + matching + " ORDER BY account_id LIMIT 10")) {
                query.setString(1, oldId);
                query.setString(2, newId);
                query.setQueryTimeout(10);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) sample.add(UUID.fromString(rows.getString(1)));
                }
            }
        }
        return new dev.alexisbinh.openeco.api.CurrencyAuditReport(auditCurrency(conn, oldId),
                auditCurrency(conn, newId), conflictCount, sample, auditHistoryCount(conn, null));
    }

    private dev.alexisbinh.openeco.api.CurrencyAuditReport.CurrencyStats auditCurrency(
            Connection conn, String id) throws SQLException {
        // MySQL and MariaDB commonly use case-insensitive, space-padding collations.
        String normalized = switch (dialect) {
            case MYSQL, MARIADB -> "CAST(normalized_currency_id AS BINARY)";
            default -> "normalized_currency_id";
        };
        long historyRows = auditHistoryCount(conn, id);
        try (var query = conn.prepareStatement("""
                SELECT COUNT(DISTINCT account_id), COUNT(*), COALESCE(SUM(balance), 0),
                       COALESCE(SUM(CASE WHEN normalized_currency_id IS NULL OR %s <> ?
                                     THEN 1 ELSE 0 END), 0)
                FROM account_balances WHERE LOWER(TRIM(currency_id)) = ?
                """.formatted(normalized))) {
            query.setString(1, id);
            query.setString(2, id);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                rows.next();
                long accounts = rows.getLong(1);
                long balances = rows.getLong(2);
                var sum = rows.getBigDecimal(3);
                long malformed = rows.getLong(4);
                return new dev.alexisbinh.openeco.api.CurrencyAuditReport.CurrencyStats(id, accounts, balances,
                        sum, historyRows, malformed);
            }
        }
    }

    private static long auditHistoryCount(Connection conn, @Nullable String id) throws SQLException {
        String condition = id == null ? "currency_id IS NULL OR TRIM(currency_id) = ''" : "LOWER(TRIM(currency_id)) = ?";
        try (var query = conn.prepareStatement("SELECT COUNT(*) FROM transactions WHERE " + condition)) {
            if (id != null) query.setString(1, id);
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static String normalizeCurrencyId(String currencyId) {
        if (currencyId == null) {
            return "openeco";
        }
        String trimmed = currencyId.trim();
        return trimmed.isEmpty() ? "openeco" : trimmed;
    }

    private String normalizePersistedCurrencyId(String currencyId) {
        if (currencyId == null) {
            return defaultCurrencyId;
        }
        String trimmed = currencyId.trim();
        return trimmed.isEmpty() ? defaultCurrencyId : trimmed;
    }

    private static String normalizeCurrencyLookupKey(String currencyId) {
        return currencyId.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeNameLookupKey(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static long resolvePersistedTimestamp(Connection conn, UUID targetId, long requestedTimestamp) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT MAX(ts) FROM transactions WHERE target_id=?")) {
            ps.setString(1, targetId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return requestedTimestamp;
                }
                long latestTimestamp = rs.getLong(1);
                if (rs.wasNull() || latestTimestamp < requestedTimestamp) {
                    return requestedTimestamp;
                }
                return latestTimestamp == Long.MAX_VALUE ? Long.MAX_VALUE : latestTimestamp + 1;
            }
        }
    }

    private record PersistedAccountRow(
            String name, long createdAt, long updatedAt, boolean frozen, boolean systemAccount,
            boolean payBlocked, long version) {}

    private record PersistedBalanceRow(String currencyId, BigDecimal balance, long updatedAt) {}

}
