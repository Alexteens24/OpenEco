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

package dev.alexisbinh.openeco.command;

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.OpenEcoPlugin;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import dev.alexisbinh.openeco.storage.StorageMigrationReport;
import dev.alexisbinh.openeco.storage.StorageMigrationStats;
import dev.alexisbinh.openeco.storage.StorageMigrator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

public final class MigrateCommand implements TabExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    /**
     * Dynamic text (exception messages, migration errors, command labels) is inserted with
     * {@link Placeholder#unparsed}: concatenating it into the template would let legacy
     * formatting codes crash the parse and tags in imported data render as components.
     */
    private static final String UNKNOWN_ERROR = "unknown error";
    private static final String VAULT_SOURCE = "vault";
    private static final List<String> STORAGE_SOURCES = List.of(
            "sqlitetomysql", "mysqltosqlite",
            "sqlitetomariadb", "mariadbtosqlite",
            "sqlitetopostgresql", "postgresqltosqlite");
    private static final List<String> FLAGS = List.of("--scan", "--dry-run", "--overwrite");

    record StorageRoute(DatabaseDialect localDialect, DatabaseDialect remoteDialect, boolean localToRemote) {
    }

    static @Nullable StorageRoute parseStorageRoute(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sqlitetomysql" -> new StorageRoute(DatabaseDialect.SQLITE, DatabaseDialect.MYSQL, true);
            case "mysqltosqlite" -> new StorageRoute(DatabaseDialect.SQLITE, DatabaseDialect.MYSQL, false);
            case "sqlitetomariadb" -> new StorageRoute(DatabaseDialect.SQLITE, DatabaseDialect.MARIADB, true);
            case "mariadbtosqlite" -> new StorageRoute(DatabaseDialect.SQLITE, DatabaseDialect.MARIADB, false);
            case "sqlitetopostgresql", "sqlitetopostgres" ->
                    new StorageRoute(DatabaseDialect.SQLITE, DatabaseDialect.POSTGRESQL, true);
            case "postgresqltosqlite", "postgrestosqlite" ->
                    new StorageRoute(DatabaseDialect.SQLITE, DatabaseDialect.POSTGRESQL, false);
            case "h2tomysql" -> new StorageRoute(DatabaseDialect.H2, DatabaseDialect.MYSQL, true);
            case "mysqltoh2" -> new StorageRoute(DatabaseDialect.H2, DatabaseDialect.MYSQL, false);
            case "h2tomariadb" -> new StorageRoute(DatabaseDialect.H2, DatabaseDialect.MARIADB, true);
            case "mariadbtoh2" -> new StorageRoute(DatabaseDialect.H2, DatabaseDialect.MARIADB, false);
            case "h2topostgresql", "h2topostgres" ->
                    new StorageRoute(DatabaseDialect.H2, DatabaseDialect.POSTGRESQL, true);
            case "postgresqltoh2", "postgrestoh2" ->
                    new StorageRoute(DatabaseDialect.H2, DatabaseDialect.POSTGRESQL, false);
            default -> null;
        };
    }

    interface MigrationBridge {
        boolean isAvailable();
        List<String> sourceIds();
        void sendSourceList(CommandSender sender) throws ReflectiveOperationException;
        void scan(CommandSender sender, String sourceId) throws ReflectiveOperationException;
        void migrate(CommandSender sender, String sourceId, boolean dryRun, boolean overwrite)
                throws ReflectiveOperationException;
    }

    private static final MigrationBridge DEFAULT_BRIDGE = new MigrationBridge() {
        @Override
        public boolean isAvailable() {
            return EconomyMigrationInvoker.isAvailable();
        }

        @Override
        public List<String> sourceIds() {
            return EconomyMigrationInvoker.sourceIds();
        }

        @Override
        public void sendSourceList(CommandSender sender) throws ReflectiveOperationException {
            EconomyMigrationInvoker.sendSourceList(sender);
        }

        @Override
        public void scan(CommandSender sender, String sourceId) throws ReflectiveOperationException {
            EconomyMigrationInvoker.scan(sender, sourceId);
        }

        @Override
        public void migrate(CommandSender sender, String sourceId, boolean dryRun, boolean overwrite)
                throws ReflectiveOperationException {
            EconomyMigrationInvoker.migrate(sender, sourceId, dryRun, overwrite);
        }
    };

    private final OpenEcoPlugin plugin;
    private final AccountService service;
    private final Messages messages;
    private final MigrationBridge bridge;
    private final AtomicBoolean migrationRunning = new AtomicBoolean();

    public MigrateCommand(OpenEcoPlugin plugin, AccountService service) {
        this(plugin, service, plugin != null ? plugin.getMessages() : null);
    }

    public MigrateCommand(OpenEcoPlugin plugin, AccountService service, Messages messages) {
        this(plugin, service, messages, DEFAULT_BRIDGE);
    }

    MigrateCommand(OpenEcoPlugin plugin, AccountService service, Messages messages, MigrationBridge bridge) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.bridge = bridge;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                               @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("openeco.migrator.admin")
                && !sender.hasPermission("openeco.command.storage")) {
            if (messages != null) {
                messages.send(sender, "no-permission");
            } else {
                sender.sendMessage(MM.deserialize("<red>You don't have permission to do that."));
            }
            return true;
        }

        if (args.length == 0) {
            sendUsage(sender, label);
            return true;
        }

        String source = args[0].toLowerCase(Locale.ROOT);
        boolean scan = hasFlag(args, "--scan");
        boolean dryRun = hasFlag(args, "--dry-run");
        boolean overwrite = hasFlag(args, "--overwrite");

        if (unknownFlag(args)) {
            sender.sendMessage(MM.deserialize("<red>Unknown flag. Use: --scan, --dry-run, --overwrite"));
            return true;
        }

        StorageRoute route = parseStorageRoute(source);
        if (route != null) {
            return handleStorageAsync(sender, route, scan, dryRun, overwrite);
        }

        if (!bridge.isAvailable()) {
            sender.sendMessage(MM.deserialize("<red>Economy plugin import requires the <white>OpenEcoMigrator <red>addon."));
            sender.sendMessage(MM.deserialize(
                    "<gray>Storage migration: <white>/<label> <sqlitetomysql|sqlitetomariadb|sqlitetopostgresql|...>",
                    Placeholder.unparsed("label", label)));
            return true;
        }

        // Vault providers frequently require main-thread access, so only Vault runs synchronously;
        // file and SQLite readers run on the async scheduler to avoid stalling ticks.
        if (VAULT_SOURCE.equals(source)) {
            if (!migrationRunning.compareAndSet(false, true)) {
                sender.sendMessage(MM.deserialize("<red>A migration is already running."));
                return true;
            }
            try {
                runEconomyMigration(sender, source, scan, dryRun, overwrite, false);
            } finally {
                migrationRunning.set(false);
            }
            return true;
        }

        if (!migrationRunning.compareAndSet(false, true)) {
            sender.sendMessage(MM.deserialize("<red>A migration is already running."));
            return true;
        }
        sender.sendMessage(MM.deserialize("<gray>Economy migration started; the result will be reported when it finishes."));
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                runEconomyMigration(sender, source, scan, dryRun, overwrite, true);
            } finally {
                migrationRunning.set(false);
            }
        });
        return true;
    }

    private void runEconomyMigration(CommandSender sender, String source, boolean scan,
                                     boolean dryRun, boolean overwrite, boolean async) {
        try {
            if (scan) {
                bridge.scan(sender, source);
            } else {
                bridge.migrate(sender, source, dryRun, overwrite);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Component failure = migrationFailed(rootMessage(e));
            if (async) {
                reply(sender, failure);
            } else {
                sender.sendMessage(failure);
            }
            plugin.getLogger().warning("Economy migration failed: " + rootMessage(e));
        }
    }

    /**
     * Storage migration copies every account and transaction through JDBC, which can take
     * minutes on large databases. Running that on the main thread froze the entire server;
     * it now runs on the async scheduler and only the replies hop back to the main thread.
     */
    private boolean handleStorageAsync(CommandSender sender, StorageRoute route,
                                       boolean scan, boolean dryRun, boolean overwrite) {
        if (!migrationRunning.compareAndSet(false, true)) {
            sender.sendMessage(MM.deserialize("<red>A migration is already running."));
            return true;
        }
        sender.sendMessage(MM.deserialize("<gray>Storage migration started; the result will be reported when it finishes."));
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                handleStorage(sender, route, scan, dryRun, overwrite);
            } finally {
                migrationRunning.set(false);
            }
        });
        return true;
    }

    private void reply(CommandSender sender, Component message) {
        try {
            plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> sender.sendMessage(message));
        } catch (IllegalStateException ignored) {
            // Plugin disabled while the migration was running; nothing left to report to.
        }
    }

    private boolean handleStorage(CommandSender sender, StorageRoute route,
                                  boolean scan, boolean dryRun, boolean overwrite) {
        try {
            if (route.localToRemote()) {
                return handleLocalToRemote(sender, route, scan, dryRun, overwrite);
            }
            return handleRemoteToLocal(sender, route, scan, dryRun, overwrite);
        } catch (Exception e) {
            reply(sender, migrationFailed(e.getMessage()));
            plugin.getLogger().severe("Storage migration failed: " + e.getMessage());
            return true;
        }
    }

    private boolean handleLocalToRemote(CommandSender sender, StorageRoute route, boolean scan,
                                        boolean dryRun, boolean overwrite) throws Exception {
        DatabaseDialect active = activeDialect();
        if (!active.isLocal() && !usesBackupSource()) {
            reply(sender, MM.deserialize(
                    "<red>Active storage is already remote. Configure storage.migration.source-* for a local backup file."));
            return true;
        }

        JdbcAccountRepository source = openLocalSource();
        JdbcAccountRepository target = StorageMigrator.openRemoteTarget(
                route.remoteDialect(), plugin.getConfig(), plugin.resolveDefaultCurrencyId());
        try {
            return runStorageMigration(sender, source, target, route.remoteDialect(), scan, dryRun, overwrite);
        } finally {
            closeIfNotLive(source);
            target.close();
        }
    }

    private boolean handleRemoteToLocal(CommandSender sender, StorageRoute route, boolean scan,
                                        boolean dryRun, boolean overwrite) throws Exception {
        DatabaseDialect active = activeDialect();
        if (active.isLocal()) {
            if (!usesBackupSource()) {
                String remoteName = route.remoteDialect().name().toLowerCase(Locale.ROOT);
                reply(sender, MM.deserialize(
                        "<red>Active storage is already local. Use <white>/openecomigrate "
                                + active.name().toLowerCase(Locale.ROOT) + "to" + remoteName
                                + " <red>to upload to " + remoteName + "."));
                return true;
            }
            DatabaseDialect targetDialect = StorageMigrator.resolveLocalTargetDialect(
                    plugin.getConfig(), route.localDialect());
            if (targetDialect == active) {
                reply(sender, migrationFailed(
                        "Cannot overwrite the active local database while the server is running. "
                                + "Stop the server or switch storage.type before importing into "
                                + targetDialect.name().toLowerCase(Locale.ROOT) + "."));
                return true;
            }
        }

        JdbcAccountRepository source = openRemoteSource(route.remoteDialect());
        JdbcAccountRepository target = StorageMigrator.openLocalTarget(
                plugin.getConfig(), plugin.getDataFolder(), plugin.resolveDefaultCurrencyId(), route.localDialect());
        try {
            return runStorageMigration(sender, source, target, target.dialect(), scan, dryRun, overwrite);
        } finally {
            closeIfNotLive(source);
            if (target != plugin.getRepository()) {
                target.close();
            }
        }
    }

    boolean runStorageMigration(CommandSender sender,
                                          JdbcAccountRepository source,
                                          JdbcAccountRepository target,
                                          DatabaseDialect targetDialect,
                                          boolean scan,
                                          boolean dryRun,
                                          boolean overwrite) throws Exception {
        StorageMigrationStats sourceStats = StorageMigrator.scan(source);
        if (scan) {
            reply(sender, MM.deserialize("<gold>Source <gray>(" + source.dialect().name().toLowerCase(Locale.ROOT) + "<gray>): <white>"
                    + sourceStats.accounts() + " <gray>account(s), <white>"
                    + sourceStats.transactions() + " <gray>transaction(s)"));
            StorageMigrationStats targetStats = StorageMigrator.scan(target);
            reply(sender, MM.deserialize("<gold>Target <gray>(" + targetDialect.name().toLowerCase(Locale.ROOT) + "<gray>): <white>"
                    + targetStats.accounts() + " <gray>account(s), <white>"
                    + targetStats.transactions() + " <gray>transaction(s)"));
            return true;
        }

        if (!service.flushDirty()) {
            reply(sender, migrationFailed(
                    "Failed to flush dirty economy accounts before migration. Check the server console and resolve storage errors first."));
            return true;
        }
        StorageMigrationReport report = StorageMigrator.migrate(source, target, targetDialect, dryRun, overwrite);
        String mode = dryRun ? "<yellow>(dry-run)" : "<green>(completed)";
        reply(sender, MM.deserialize("<gold>Storage migration " + mode));
        reply(sender, MM.deserialize("<gray>Accounts: <white>" + report.accountsCopied()));
        reply(sender, MM.deserialize("<gray>Transactions: <white>" + report.transactionsCopied()));
        if (!report.errors().isEmpty()) {
            reply(sender, MM.deserialize("<red>Errors:"));
            for (String error : report.errors()) {
                reply(sender, migrationErrorLine(error));
            }
            return true;
        }
        if (!dryRun) {
            String hint = "storage.type: " + targetDialect.name().toLowerCase(Locale.ROOT);
            reply(sender, MM.deserialize("<green>Migration finished. Set <white>" + hint + " <green>in config.yml, then restart."));
        }
        return true;
    }

    private JdbcAccountRepository openLocalSource() throws Exception {
        if (usesBackupSource()) {
            return StorageMigrator.openLocalSource(
                    plugin.getConfig(), plugin.getDataFolder(), plugin.resolveDefaultCurrencyId());
        }
        if (!(plugin.getRepository() instanceof JdbcAccountRepository jdbc)) {
            throw new IllegalStateException("Active repository is not JDBC-backed");
        }
        return jdbc;
    }

    private JdbcAccountRepository openRemoteSource(DatabaseDialect remoteDialect) throws Exception {
        if (activeDialect() == remoteDialect
                && plugin.getRepository() instanceof JdbcAccountRepository jdbc) {
            return jdbc;
        }
        return StorageMigrator.openRemoteTarget(
                remoteDialect, plugin.getConfig(), plugin.resolveDefaultCurrencyId());
    }

    private DatabaseDialect activeDialect() {
        return DatabaseDialect.fromConfig(plugin.getConfig().getString("storage.type", "sqlite"));
    }

    private boolean usesBackupSource() {
        String folder = plugin.getConfig().getString("storage.migration.source-folder", "").trim();
        String file = plugin.getConfig().getString("storage.migration.source-file", "").trim();
        return !folder.isEmpty() || !file.isEmpty();
    }

    private void closeIfNotLive(JdbcAccountRepository source) throws Exception {
        if (source != plugin.getRepository()) {
            source.close();
        }
    }

    private static String rootMessage(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    static Component migrationFailed(String reason) {
        return MM.deserialize("<red>Migration failed: <gray><reason>",
                Placeholder.unparsed("reason", reason == null ? UNKNOWN_ERROR : reason));
    }

    static Component migrationErrorLine(String error) {
        return MM.deserialize("<red>- <error>",
                Placeholder.unparsed("error", error == null ? UNKNOWN_ERROR : error));
    }

    private static boolean hasFlag(String[] args, String flag) {
        return Arrays.stream(args).anyMatch(arg -> arg.equalsIgnoreCase(flag));
    }

    private static boolean unknownFlag(String[] args) {
        for (int i = 1; i < args.length; i++) {
            String arg = args[i].toLowerCase(Locale.ROOT);
            if (!FLAGS.contains(arg)) {
                return true;
            }
        }
        return false;
    }

    private void sendUsage(CommandSender sender, String label) {
        sender.sendMessage(MM.deserialize("<gold>/<label> <source> [flags]",
                Placeholder.unparsed("label", label)));
        sender.sendMessage(MM.deserialize("<gray>Flags: <white>--scan <gray>preview, <white>--dry-run <gray>preview import, <white>--overwrite <gray>replace target data"));
        sender.sendMessage(MM.deserialize(
                "<gray>Storage: <white>" + String.join("<gray>, <white>", STORAGE_SOURCES)));
        if (bridge.isAvailable()) {
            try {
                bridge.sendSourceList(sender);
            } catch (ReflectiveOperationException ignored) {
                sender.sendMessage(MM.deserialize("<gray>Economy sources: <dark_gray>(OpenEcoMigrator failed to list sources)"));
            }
        } else {
            sender.sendMessage(MM.deserialize("<gray>Economy sources: <dark_gray>(install OpenEcoMigrator addon)"));
        }
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                                  @NotNull String alias, @NotNull String[] args) {
        if (!sender.hasPermission("openeco.migrator.admin")
                && !sender.hasPermission("openeco.command.storage")) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            List<String> options = new ArrayList<>(STORAGE_SOURCES);
            if (bridge.isAvailable()) {
                options.addAll(bridge.sourceIds());
            }
            return filterPrefix(options, args[0]);
        }
        if (args.length >= 2) {
            return filterPrefix(FLAGS, args[args.length - 1]);
        }
        return Collections.emptyList();
    }

    private static List<String> filterPrefix(List<String> options, String prefix) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        return options.stream()
                .filter(option -> option.toLowerCase(Locale.ROOT).startsWith(lower))
                .collect(Collectors.toCollection(ArrayList::new));
    }
}
