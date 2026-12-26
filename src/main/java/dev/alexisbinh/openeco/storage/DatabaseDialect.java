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

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

public enum DatabaseDialect {

    SQLITE {
        @Override
        public String upsertSql() {
            return "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked) VALUES(?,?,?,?,?,?,?,?,?) "
                 + "ON CONFLICT(id) DO UPDATE SET "
                 + "name=excluded.name, normalized_name=excluded.normalized_name, balance=excluded.balance, updated_at=excluded.updated_at, frozen=excluded.frozen, is_system=excluded.is_system, pay_blocked=excluded.pay_blocked";
        }

        @Override
        public String createNameIndexSql() {
            return "CREATE INDEX IF NOT EXISTS idx_accounts_name_lower ON accounts(LOWER(name))";
        }

        @Override
        public String getJdbcUrl(String dataFolder, String filename) {
            return "jdbc:sqlite:" + dataFolder + "/" + filename;
        }

        @Override
        public String transactionsIdColumnDefinition() {
            return "INTEGER PRIMARY KEY AUTOINCREMENT";
        }

        @Override
        public @Nullable String addTransactionsIdColumnSql() {
            return null;
        }

        @Override
        public @Nullable String addTransactionsPrimaryKeySql() {
            return null;
        }
    },

    H2 {
        @Override
        public String upsertSql() {
            return "MERGE INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked) KEY(id) VALUES(?,?,?,?,?,?,?,?,?)";
        }

        @Override
        public String createNameIndexSql() {
            return "CREATE INDEX IF NOT EXISTS idx_accounts_name ON accounts(name)";
        }

        @Override
        public String getJdbcUrl(String dataFolder, String filename) {
            return "jdbc:h2:" + dataFolder + "/" + filename + ";DB_CLOSE_ON_EXIT=FALSE";
        }
    },

    MYSQL {
        @Override
        public String createTransactionIndexSql() {
            return "CREATE INDEX idx_tx_target_ts ON transactions(target_id, ts DESC)";
        }

        @Override
        public String createTransactionTimestampIndexSql() {
            return "CREATE INDEX idx_tx_ts ON transactions(ts)";
        }

        @Override
        public String createBalanceLeaderboardIndexSql() {
            return "CREATE INDEX idx_account_balances_currency_balance "
                    + "ON account_balances(normalized_currency_id, balance DESC, account_id)";
        }

        @Override
        public String upsertSql() {
            return "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked) VALUES(?,?,?,?,?,?,?,?,?) AS new "
                 + "ON DUPLICATE KEY UPDATE "
                 + "name=new.name, normalized_name=new.normalized_name, balance=new.balance, updated_at=new.updated_at, frozen=new.frozen, is_system=new.is_system, pay_blocked=new.pay_blocked";
        }

        @Override
        public String createNameIndexSql() {
            return "CREATE INDEX idx_accounts_name_lower ON accounts ((LOWER(name)))";
        }

        @Override
        public boolean supportsCreateIndexIfNotExists() {
            return false;
        }

        @Override
        public String transactionsIdColumnDefinition() {
            return "BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY";
        }

        @Override
        public @Nullable String addTransactionsIdColumnSql() {
            return "ALTER TABLE transactions ADD COLUMN id BIGINT NOT NULL AUTO_INCREMENT, ADD PRIMARY KEY (id)";
        }

        @Override
        public @Nullable String addTransactionsPrimaryKeySql() {
            return null;
        }
    },

    MARIADB {
        @Override
        public String upsertSql() {
            return "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked) VALUES(?,?,?,?,?,?,?,?,?) "
                 + "ON DUPLICATE KEY UPDATE "
                 + "name=VALUES(name), normalized_name=VALUES(normalized_name), balance=VALUES(balance), updated_at=VALUES(updated_at), frozen=VALUES(frozen), is_system=VALUES(is_system), pay_blocked=VALUES(pay_blocked)";
        }

        @Override
        public String createNameIndexSql() {
            return "CREATE INDEX IF NOT EXISTS idx_accounts_name ON accounts(name)";
        }

        @Override
        public String transactionsIdColumnDefinition() {
            return "BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY";
        }

        @Override
        public @Nullable String addTransactionsIdColumnSql() {
            return "ALTER TABLE transactions ADD COLUMN id BIGINT NOT NULL AUTO_INCREMENT, ADD PRIMARY KEY (id)";
        }

        @Override
        public @Nullable String addTransactionsPrimaryKeySql() {
            return null;
        }
    },

    POSTGRESQL {
        @Override
        public String upsertSql() {
            return "INSERT INTO accounts(id,name,normalized_name,balance,created_at,updated_at,frozen,is_system,pay_blocked) VALUES(?,?,?,?,?,?,?,?,?) "
                 + "ON CONFLICT(id) DO UPDATE SET "
                 + "name=excluded.name, normalized_name=excluded.normalized_name, balance=excluded.balance, updated_at=excluded.updated_at, frozen=excluded.frozen, is_system=excluded.is_system, pay_blocked=excluded.pay_blocked";
        }

        @Override
        public String createNameIndexSql() {
            return "CREATE INDEX IF NOT EXISTS idx_accounts_name_lower ON accounts(lower(name))";
        }
    };

    public abstract String upsertSql();

    public abstract String createNameIndexSql();

    public String createTransactionIndexSql() {
        return "CREATE INDEX IF NOT EXISTS idx_tx_target_ts ON transactions(target_id, ts DESC)";
    }

    public String createTransactionTimestampIndexSql() {
        return "CREATE INDEX IF NOT EXISTS idx_tx_ts ON transactions(ts)";
    }

    public String createBalanceLeaderboardIndexSql() {
        return "CREATE INDEX IF NOT EXISTS idx_account_balances_currency_balance "
                + "ON account_balances(normalized_currency_id, balance DESC, account_id)";
    }

    public String createTransactionsTableSql() {
        return """
                CREATE TABLE IF NOT EXISTS transactions (
                    type           VARCHAR(16)   NOT NULL,
                    counterpart_id VARCHAR(36),
                    target_id      VARCHAR(36)   NOT NULL,
                    amount         DECIMAL(30,8) NOT NULL,
                    balance_before DECIMAL(30,8) NOT NULL,
                    balance_after  DECIMAL(30,8) NOT NULL,
                    ts             BIGINT        NOT NULL,
                    id             %s
                )
                """.formatted(transactionsIdColumnDefinition());
    }

    public String transactionsIdColumnDefinition() {
        return "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
    }

    public @Nullable String addTransactionsIdColumnSql() {
        return "ALTER TABLE transactions ADD COLUMN id BIGINT GENERATED BY DEFAULT AS IDENTITY";
    }

    public @Nullable String addTransactionsPrimaryKeySql() {
        return "ALTER TABLE transactions ADD PRIMARY KEY (id)";
    }

    public String insertSchemaMetaSql() {
        return switch (this) {
            case H2 -> "MERGE INTO openeco_schema_meta(meta_key, meta_value) KEY(meta_key) VALUES(?, ?)";
            case MYSQL, MARIADB -> "INSERT IGNORE INTO openeco_schema_meta(meta_key, meta_value) VALUES(?, ?)";
            case SQLITE, POSTGRESQL ->
                    "INSERT INTO openeco_schema_meta(meta_key, meta_value) VALUES(?, ?) ON CONFLICT(meta_key) DO NOTHING";
        };
    }

    public String accountsNameIndexName() {
        return switch (this) {
            case SQLITE, POSTGRESQL, MYSQL -> "idx_accounts_name_lower";
            default -> "idx_accounts_name";
        };
    }

    public boolean supportsCreateIndexIfNotExists() {
        return true;
    }

    /**
     * True when the backend supports {@code SELECT ... FOR UPDATE} row locks. SQLite has no
     * such syntax and serializes writers itself, so it is the only dialect that returns false.
     */
    public boolean supportsSelectForUpdate() {
        return this != SQLITE;
    }

    /**
     * Returns the JDBC URL for local file-based backends (SQLite, H2).
     * Not supported for remote backends.
     */
    public String getJdbcUrl(String dataFolder, String filename) {
        throw new UnsupportedOperationException(name() + " is a remote backend; use HikariDataSource instead");
    }

    /** True for local file-based backends (SQLite, H2). */
    public boolean isLocal() {
        return this == SQLITE || this == H2;
    }

    public static DatabaseDialect fromConfig(String value) {
        if (value == null) return SQLITE;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "", "sqlite" -> SQLITE;
            case "h2" -> H2;
            case "mysql" -> MYSQL;
            case "mariadb" -> MARIADB;
            case "postgresql", "postgres" -> POSTGRESQL;
            default -> throw new IllegalArgumentException(
                    "storage.type must be sqlite, h2, mysql, mariadb, or postgresql (was '" + value + "')");
        };
    }
}
