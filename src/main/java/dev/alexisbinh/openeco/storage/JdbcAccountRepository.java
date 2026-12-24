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
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import dev.alexisbinh.openeco.service.LeaderboardExclusions;
import dev.alexisbinh.openeco.service.LeaderboardView;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

public class JdbcAccountRepository implements AccountRepository {

    private static final int ACCOUNT_SCAN_FETCH_SIZE = 1_000;
    private static final String ACCOUNT_SCAN_SQL = """
            SELECT a.id AS account_id,
                   a.name AS account_name,
                   a.created_at AS account_created_at,
                   a.updated_at AS account_updated_at,
                   a.frozen AS account_frozen,
                   a.is_system AS account_system,
                   b.currency_id AS balance_currency_id,
                   b.balance AS balance_value,
                   b.updated_at AS balance_updated_at
              FROM accounts a
              LEFT JOIN account_balances b ON b.account_id = a.id
             ORDER BY a.id, b.currency_id
            """;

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
                ensureColumn(conn, stmt, "accounts", "last_seen", "BIGINT");
                ensureColumn(conn, stmt, "accounts", "normalized_name", "VARCHAR(16)");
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
                                rs.getBoolean("account_system"));
                    }

                    String rawCurrencyId = rs.getString("balance_currency_id");
                    if (rawCurrencyId != null) {
                        String currencyId = normalizePersistedCurrencyId(rawCurrencyId);
                        PersistedBalanceRow candidate = new PersistedBalanceRow(
                                currencyId,
                                rs.getBigDecimal("balance_value"),
                                rs.getLong("balance_updated_at"));
                        String lookupKey = normalizeCurrencyLookupKey(currencyId);
                        PersistedBalanceRow existing = currentBalances.get(lookupKey);
                        if (existing == null || candidate.updatedAt() >= existing.updatedAt()) {
                            currentBalances.put(lookupKey, candidate);
                        }
                    }
                }

                if (currentId != null) {
                    batch.add(buildScannedRecord(currentId, currentAccount, currentBalances));
                }
                if (!batch.isEmpty()) {
                    consumer.accept(List.copyOf(batch));
                }
            }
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
                + "a.frozen AS account_frozen,a.is_system AS account_system,b.currency_id AS balance_currency_id,"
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
                        rs.getBoolean("account_system"));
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
                    "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system) VALUES(?,?,?,?,?,?,?,?)");
                 PreparedStatement balancePs = conn.prepareStatement(
                    "INSERT INTO account_balances(account_id,currency_id,normalized_currency_id,balance,updated_at) VALUES(?,?,?,?,?)")) {
                bindAccount(accountPs, record);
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

    private static void bindAccount(PreparedStatement ps, AccountRecord record) throws SQLException {
        ps.setString(1, record.getId().toString());
        ps.setString(2, record.getLastKnownName());
        ps.setString(3, normalizeAccountName(record.getLastKnownName()));
        ps.setBigDecimal(4, record.getBalance());
        ps.setLong(5, record.getCreatedAt());
        ps.setLong(6, record.getUpdatedAt());
        ps.setBoolean(7, record.isFrozen());
        ps.setBoolean(8, record.isSystemAccount());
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
            String name, long createdAt, long updatedAt, boolean frozen, boolean systemAccount) {}

    private record PersistedBalanceRow(String currencyId, BigDecimal balance, long updatedAt) {}

}
