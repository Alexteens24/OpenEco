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
import org.bukkit.configuration.file.FileConfiguration;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class StorageMigrator {

    private static final int ACCOUNT_BATCH_SIZE = 100;
    private static final int TRANSACTION_BATCH_SIZE = 500;

    private StorageMigrator() {
    }

    public static JdbcAccountRepository openLocalSource(
            FileConfiguration config,
            File dataFolder,
            String defaultCurrencyId) throws SQLException {
        DatabaseDialect dialect = DatabaseDialect.fromConfig(
                config.getString("storage.migration.source-type", "sqlite"));
        if (!dialect.isLocal()) {
            throw new IllegalArgumentException("storage.migration.source-type must be sqlite or h2");
        }

        String folder = config.getString("storage.migration.source-folder", "").trim();
        String dataPath = folder.isEmpty() ? dataFolder.getAbsolutePath() : folder;
        String configuredFile = config.getString("storage.migration.source-file", "").trim();
        String filename = switch (dialect) {
            case H2 -> configuredFile.isEmpty()
                    ? config.getString("storage.h2.file", "economy")
                    : configuredFile;
            default -> configuredFile.isEmpty()
                    ? config.getString("storage.sqlite.file", "economy.db")
                    : configuredFile;
        };
        if (!folder.isEmpty() || !configuredFile.isEmpty()) {
            requireExistingSourceFile(dialect, dataPath, filename);
        }
        return new JdbcAccountRepository(dialect, dataPath, filename, defaultCurrencyId);
    }

    /**
     * SQLite and H2 happily create a brand-new empty database on first connect, so a typo'd
     * source path silently becomes an empty migration source. Check the configured file first
     * and refuse before anything is created or cleared.
     */
    private static void requireExistingSourceFile(DatabaseDialect dialect, String dataPath, String filename) {
        Path file = Path.of(dataPath, filename);
        boolean exists = switch (dialect) {
            case H2 -> Files.isRegularFile(file)
                    || Files.isRegularFile(Path.of(dataPath, filename + ".mv.db"))
                    || Files.isRegularFile(Path.of(dataPath, filename + ".h2.db"));
            default -> Files.isRegularFile(file);
        };
        if (!exists) {
            throw new IllegalArgumentException("storage.migration.source-file does not exist: " + file
                    + ". Point it at the backup copy you want to import from.");
        }
    }

    public static JdbcAccountRepository openRemoteTarget(
            DatabaseDialect dialect,
            FileConfiguration config,
            String defaultCurrencyId) throws SQLException {
        if (dialect.isLocal()) {
            throw new IllegalArgumentException("Target dialect must be mysql, mariadb, or postgresql");
        }
        return new JdbcAccountRepository(
                RemoteStorageDataSource.create(dialect, config),
                dialect,
                defaultCurrencyId);
    }

    public static JdbcAccountRepository openLocalTarget(
            FileConfiguration config,
            File dataFolder,
            String defaultCurrencyId) throws SQLException {
        return openLocalTarget(config, dataFolder, defaultCurrencyId, DatabaseDialect.SQLITE);
    }

    public static JdbcAccountRepository openLocalTarget(
            FileConfiguration config,
            File dataFolder,
            String defaultCurrencyId,
            DatabaseDialect defaultLocalDialect) throws SQLException {
        DatabaseDialect dialect = resolveLocalTargetDialect(config, defaultLocalDialect);
        String filename = switch (dialect) {
            case H2 -> config.getString("storage.h2.file", "economy");
            default -> config.getString("storage.sqlite.file", "economy.db");
        };
        return new JdbcAccountRepository(dialect, dataFolder.getAbsolutePath(), filename, defaultCurrencyId);
    }

    public static DatabaseDialect resolveLocalTargetDialect(
            FileConfiguration config,
            DatabaseDialect defaultLocalDialect) {
        DatabaseDialect fallback = defaultLocalDialect != null && defaultLocalDialect.isLocal()
                ? defaultLocalDialect
                : DatabaseDialect.SQLITE;
        DatabaseDialect dialect = DatabaseDialect.fromConfig(
                config.getString("storage.migration.target-type", fallback.name().toLowerCase(Locale.ROOT)));
        if (!dialect.isLocal()) {
            throw new IllegalArgumentException("storage.migration.target-type must be sqlite or h2");
        }
        return dialect;
    }

    public static StorageMigrationStats scan(JdbcAccountRepository repository) throws SQLException {
        return new StorageMigrationStats(repository.countAllAccounts(), repository.countTransactions());
    }

    public static StorageMigrationReport migrate(
            JdbcAccountRepository source,
            JdbcAccountRepository target,
            DatabaseDialect targetDialect,
            boolean dryRun,
            boolean overwrite) throws SQLException {
        StorageMigrationReport report = new StorageMigrationReport(targetDialect, dryRun);

        String sourceIdentity = source.databaseIdentity();
        String targetIdentity = target.databaseIdentity();
        if (sourceIdentity != null && sourceIdentity.equals(targetIdentity)) {
            report.addError("Source and target are the same database (" + sourceIdentity
                    + "). Copying a database onto itself would erase it, so the migration was"
                    + " cancelled. Point storage.migration.source-* at a copy or a different backend.");
            return report;
        }

        StorageMigrationStats sourceStats = scan(source);
        StorageMigrationStats targetStats = scan(target);
        boolean targetHasData = targetStats.accounts() > 0 || targetStats.transactions() > 0;
        if (targetHasData && !overwrite) {
            report.addError("Target already has "
                    + targetStats.accounts() + " account(s) and "
                    + targetStats.transactions() + " transaction(s). Use --overwrite to replace them.");
            return report;
        }

        // An empty source with --overwrite used to clear the target and report a clean success.
        // That is never what the operator meant, so refuse before anything is destroyed.
        if (targetHasData && sourceStats.accounts() == 0 && sourceStats.transactions() == 0) {
            report.addError("Source has no accounts or transactions, so migrating would only erase the"
                    + " target. Check storage.migration.source-* points at the intended backup file"
                    + " before running again.");
            return report;
        }

        if (dryRun) {
            report.addAccountsCopied(sourceStats.accounts());
            report.addTransactionsCopied(sourceStats.transactions());
            return report;
        }

        // Stream source in bounded batches and defer clearing the target until the first batch
        // from source is read cleanly, avoiding both large heap spikes and premature target wipes.
        boolean[] targetCleared = { !targetHasData };
        try {
            source.loadBatches(ACCOUNT_BATCH_SIZE, batch -> {
                if (batch.isEmpty()) {
                    return;
                }
                if (!targetCleared[0]) {
                    target.clearAllData();
                    targetCleared[0] = true;
                }
                target.upsertBatch(batch);
                report.addAccountsCopied(batch.size());
            });

            JdbcAccountRepository.TransactionPageCursor txCursor = null;
            do {
                JdbcAccountRepository.TransactionPage page =
                        source.loadTransactionsAfter(txCursor, TRANSACTION_BATCH_SIZE);
                List<TransactionEntry> batch = page.entries();
                if (batch.isEmpty()) {
                    break;
                }
                if (!targetCleared[0]) {
                    target.clearAllData();
                    targetCleared[0] = true;
                }
                target.insertTransactionsBatch(batch);
                report.addTransactionsCopied(batch.size());
                txCursor = page.nextCursor();
            } while (txCursor != null);
        } catch (SQLException | RuntimeException error) {
            if (targetCleared[0]) {
                // A half-migrated target is more dangerous than an empty one: missing accounts read
                // as zero. Clear it best-effort so the operator can safely re-run the migration.
                try {
                    target.clearAllData();
                } catch (SQLException cleanupFailure) {
                    error.addSuppressed(cleanupFailure);
                }
            }
            throw error;
        }

        return report;
    }

    public static List<DatabaseDialect> supportedTargets() {
        return List.of(DatabaseDialect.MYSQL, DatabaseDialect.MARIADB, DatabaseDialect.POSTGRESQL);
    }

    public static DatabaseDialect parseTargetDialect(String raw) {
        DatabaseDialect dialect = DatabaseDialect.fromConfig(raw);
        if (dialect.isLocal()) {
            throw new IllegalArgumentException("Target must be mysql, mariadb, or postgresql");
        }
        return dialect;
    }

    public static List<String> formatTargetChoices() {
        List<String> labels = new ArrayList<>(3);
        for (DatabaseDialect dialect : supportedTargets()) {
            labels.add(dialect.name().toLowerCase(Locale.ROOT));
        }
        return labels;
    }
}
