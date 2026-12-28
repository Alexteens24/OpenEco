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

package dev.alexisbinh.openeco;

import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.api.OpenEcoApiImpl;
import dev.alexisbinh.openeco.command.*;
import dev.alexisbinh.openeco.crossserver.CrossServerMessenger;
import dev.alexisbinh.openeco.economy.OpenEcoEconomyProvider;
import dev.alexisbinh.openeco.economy.OpenEcoLegacyEconomyProvider;
import dev.alexisbinh.openeco.listener.PlayerConnectionListener;
import dev.alexisbinh.openeco.listener.ReceivedPaymentNotifier;
import dev.alexisbinh.openeco.placeholder.OpenEcoPlaceholderExpansion;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.storage.AccountRepository;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import dev.alexisbinh.openeco.storage.RemoteStorageDataSource;
import dev.alexisbinh.openeco.ui.UiRouter;
import dev.alexisbinh.openeco.ui.UiSettings;
import dev.alexisbinh.openeco.ui.UiSupport;
import com.zaxxer.hikari.pool.HikariPool;
import dev.faststats.bukkit.BukkitContext;
import dev.faststats.data.Metric;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.milkbowl.vault2.economy.Economy;
import org.bstats.bukkit.Metrics;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class OpenEcoPlugin extends JavaPlugin {

    private static final String FASTSTATS_TOKEN = "83b1ce7d24e774f11a19baa64a90e367";

    private AccountRepository repository;
    private AccountService service;
    private Messages messages;
    private UiRouter uiRouter;
    private OpenEcoApi api;
    private ScheduledTask autoSaveTask;
    private ScheduledTask historyPruneTask;
    private ScheduledTask leaderboardRefreshTask;
    private ScheduledTask onlineAccountRefreshTask;
    private ScheduledTask accountCacheMaintenanceTask;
    private BukkitContext fastStatsContext;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        migrateConfig();
        reloadConfig();

        // ── Storage ──────────────────────────────────────────────────────────
        String dialectStr = getConfig().getString("storage.type", "sqlite");
        DatabaseDialect dialect;
        try {
            dialect = DatabaseDialect.fromConfig(dialectStr);
        } catch (IllegalArgumentException e) {
            getLogger().severe("Invalid config: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (getConfig().getBoolean("cross-server.enabled", false) && dialect.isLocal()) {
            getLogger().severe("Invalid config: cross-server.enabled requires mysql, mariadb, or postgresql storage.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        File dataDir = getDataFolder();
        if (!dataDir.exists() && !dataDir.mkdirs()) {
            getLogger().severe("Could not create data folder! Disabling.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        try {
            if (dialect.isLocal()) {
                String filename = switch (dialect) {
                    case H2 -> getConfig().getString("storage.h2.file", "economy");
                    default -> getConfig().getString("storage.sqlite.file", "economy.db");
                };
                if (filename == null || filename.isBlank()) {
                    String path = dialect == DatabaseDialect.H2 ? "storage.h2.file" : "storage.sqlite.file";
                    throw new IllegalArgumentException(path + " must not be blank");
                }
                repository = new JdbcAccountRepository(
                        dialect,
                        dataDir.getAbsolutePath(),
                        filename.trim(),
                        resolveDefaultCurrencyId(),
                        getLogger());
            } else {
                repository = new JdbcAccountRepository(
                        buildRemoteDataSource(dialect),
                        dialect,
                        resolveDefaultCurrencyId(),
                        getLogger());
            }
        } catch (SQLException | IllegalArgumentException | HikariPool.PoolInitializationException e) {
            // Hikari performs a fail-fast connection attempt, so an unreachable database throws
            // an unchecked PoolInitializationException instead of a SQLException. Without this
            // the plugin showed a raw stack trace instead of the usual controlled disable.
            getLogger().severe("Failed to open database: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // ── Service ───────────────────────────────────────────────────────────
        try {
            validatePluginRuntimeConfig();
            service = new AccountService(repository, this, getConfig());
            service.loadAll();
            service.ensureTreasuryAccount();
        } catch (SQLException | IllegalArgumentException e) {
            getLogger().severe("Invalid configuration or failed account load: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // ── Messages ──────────────────────────────────────────────────────────
        messages = new Messages(getConfig());

        // ── UI: dialog menus on 1.21.7+, chat everywhere ──────────────────────
        uiRouter = new UiRouter(getLogger(), UiSettings.from(getConfig()), UiSupport.createPresenter());
        if (UiSupport.dialogApiAvailable()) {
            getLogger().info("Paper Dialog API detected; player menus are available.");
        } else {
            getLogger().info("Paper Dialog API not available; using chat menus.");
        }

        // ── Public API ────────────────────────────────────────────────────────
        api = new OpenEcoApiImpl(service);
        getServer().getServicesManager().register(
            OpenEcoApi.class, api, this, ServicePriority.Normal);
        getLogger().info("Registered openeco addon API service.");

        // ── VaultUnlocked registration (optional) ─────────────────────────────
        registerVaultUnlockedEconomy(service);

        // ── Legacy Vault v1 registration (for ShopGUI+, SmartSpawner, etc.) ───
        registerLegacyEconomy(service);

        // ── Commands ──────────────────────────────────────────────────────────
        registerCommands();

        // ── Listener ──────────────────────────────────────────────────────────
        getServer().getPluginManager().registerEvents(
            new PlayerConnectionListener(service, messages, getLogger(), this), this);
        service.setReceivedPaymentSink(new ReceivedPaymentNotifier(this, service, messages));

        // ── Cross-server plugin messaging channel ─────────────────────────────
        if (service.isCrossServerEnabled()) {
            new CrossServerMessenger(this, service, getLogger()).register();
        }

        // ── PlaceholderAPI ────────────────────────────────────────────────────
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new OpenEcoPlaceholderExpansion(service, getPluginMeta().getVersion()).register();
            getLogger().info("PlaceholderAPI expansion registered.");
        }

        // ── Auto-save scheduler ───────────────────────────────────────────────
        restartAutoSaveTask();

        // ── Leaderboard refresh scheduler ────────────────────────────────────
        restartLeaderboardRefreshTask();

        // ── Lazy account cache maintenance ─────────────────────────────────
        restartAccountCacheMaintenanceTask();

        // ── Cross-server online account version polling (db-authoritative) ────
        restartOnlineAccountRefreshTask();

        // ── History prune scheduler ───────────────────────────────────────────
        restartPruneTask();

        // ── bStats (optional) ────────────────────────────────────────────────
        try {
            new Metrics(this, 30556);
        } catch (IllegalStateException | LinkageError ex) {
            getLogger().warning("bStats metrics disabled: " + ex.getMessage());
        }

        // ── FastStats (optional) ─────────────────────────────────────────────
        startFastStats(dialect);

        getLogger().info("openeco enabled. Backend: " + dialect.name().toLowerCase());
    }

    private void registerCommands() {
        Map<String, CommandBridge> commands = new LinkedHashMap<>();
        commands.put("balance", new CommandBridge("balance",
                new BalanceCommand(this, service, messages, uiRouter), "openeco.command.balance"));
        commands.put("baltop", new CommandBridge("baltop",
                new BalTopCommand(this, service, messages, uiRouter), "openeco.command.baltop"));
        commands.put("pay", new CommandBridge("pay",
                new PayCommand(this, service, messages, uiRouter), "openeco.command.pay"));
        commands.put("paytoggle", new CommandBridge("paytoggle",
                new PayToggleCommand(this, service, messages), "openeco.command.paytoggle"));
        commands.put("eco", new CommandBridge("eco",
                new EcoCommand(service, this, messages), EcoCommand::hasAnySubcommandPermission));
        commands.put("history", new CommandBridge("history",
                new HistoryCommand(service, this, messages, uiRouter), "openeco.command.history"));
        commands.put("openecomigrate", new CommandBridge("openecomigrate",
                new MigrateCommand(this, service, messages),
                sender -> sender.hasPermission("openeco.migrator.admin")
                        || sender.hasPermission("openeco.command.storage")));
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                CommandConfigurator.registerCommands(event.registrar(), getConfig(),
                        getPluginMeta().getName(), commands, getLogger()));
    }

    public boolean reloadSettings() {
        migrateConfig();
        reloadConfig();
        try {
            validatePluginRuntimeConfig();
            if (service != null) {
                service.reloadConfig(getConfig());
                service.ensureTreasuryAccount();
            }
        } catch (IllegalArgumentException e) {
            getLogger().warning("Config reload rejected: " + e.getMessage());
            return false;
        }
        if (messages != null) {
            messages.reload(getConfig());
        }
        if (uiRouter != null) {
            uiRouter.reload(getConfig());
        }
        restartAutoSaveTask();
        restartLeaderboardRefreshTask();
        restartAccountCacheMaintenanceTask();
        restartOnlineAccountRefreshTask();
        restartPruneTask();
        return true;
    }

    private com.zaxxer.hikari.HikariDataSource buildRemoteDataSource(DatabaseDialect dialect) {
        return RemoteStorageDataSource.create(dialect, getConfig());
    }

    public AccountRepository getRepository() {
        return repository;
    }

    public String resolveDefaultCurrencyId() {
        String configured = getConfig().getString("currencies.default");
        if (configured == null || configured.isBlank()) {
            configured = getConfig().getString("currency.id", "openeco");
        }
        return configured == null || configured.isBlank() ? "openeco" : configured.trim();
    }

    private void migrateConfig() {
        File configFile = new File(getDataFolder(), "config.yml");
        YamlConfiguration currentConfig = YamlConfiguration.loadConfiguration(configFile);
        try (InputStream defaultConfigStream = getResource("config.yml")) {
            if (defaultConfigStream == null) {
                getLogger().warning("Could not load bundled config.yml for migration; skipping config migration.");
                return;
            }

            YamlConfiguration defaultConfig = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(defaultConfigStream, StandardCharsets.UTF_8));

            Set<String> before = ConfigMigrator.keyPaths(currentConfig);
            ConfigMigrator.rewrite(currentConfig, defaultConfig);

            // The migrator works in place and only ever adds keys, so a key-set difference means
            // an upgrade introduced settings this file was missing. Comparing serialised text
            // instead would fire on cosmetic value changes such as 0.00 becoming 0.0 and rewrite
            // the file, discarding the licence header and the operator's own comments.
            if (!ConfigMigrator.keyPaths(currentConfig).equals(before)) {
                currentConfig.save(configFile);
                getLogger().info("Migrated OpenEco config to the latest schema.");
            }
        } catch (IOException e) {
            getLogger().warning("Failed to migrate config.yml: " + e.getMessage());
        }
    }

    private void restartAutoSaveTask() {
        if (autoSaveTask != null) {
            autoSaveTask.cancel();
        }

        long intervalSec = getConfig().getLong("persistence.autosave-interval-seconds", 30);
        autoSaveTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> service.flushDirty(),
                intervalSec,
                intervalSec,
                TimeUnit.SECONDS);
    }

    private void validatePluginRuntimeConfig() {
        long autosaveInterval = getConfig().getLong("persistence.autosave-interval-seconds", 30);
        if (autosaveInterval <= 0) {
            throw new IllegalArgumentException(
                    "persistence.autosave-interval-seconds must be greater than 0");
        }
        String rawWriteMode = getConfig().getString("cross-server.write-mode", "handoff");
        if (rawWriteMode != null && rawWriteMode.trim().equalsIgnoreCase("db-authoritative")) {
            if (!getConfig().getBoolean("cross-server.enabled", false)) {
                throw new IllegalArgumentException(
                        "cross-server.write-mode=db-authoritative requires cross-server.enabled=true");
            }
            if (repository instanceof JdbcAccountRepository jdbc && jdbc.dialect().isLocal()) {
                throw new IllegalArgumentException(
                        "cross-server.write-mode=db-authoritative requires a remote database backend (mysql, mariadb, or postgresql)");
            }
        }
    }

    private void restartPruneTask() {
        if (historyPruneTask != null) {
            historyPruneTask.cancel();
            historyPruneTask = null;
        }
        int retentionDays = getConfig().getInt("history.retention-days", -1);
        if (retentionDays > 0) {
            // Run once shortly after enable/reload, then every 24 h.
            historyPruneTask = getServer().getAsyncScheduler().runAtFixedRate(
                    this,
                    task -> service.pruneHistory(),
                    1,
                    86_400,
                    TimeUnit.SECONDS);
        }
    }

    private void restartLeaderboardRefreshTask() {
        if (leaderboardRefreshTask != null) {
            leaderboardRefreshTask.cancel();
        }
        long intervalSeconds = Math.max(1L, service.getBalTopCacheTtlMs() / 1000L);
        leaderboardRefreshTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> service.refreshLeaderboards(),
                intervalSeconds,
                intervalSeconds,
                TimeUnit.SECONDS);
    }

    private void restartAccountCacheMaintenanceTask() {
        if (accountCacheMaintenanceTask != null) {
            accountCacheMaintenanceTask.cancel();
            accountCacheMaintenanceTask = null;
        }
        if (!service.isLazyAccountModeEnabled()) return;
        long intervalSeconds = service.getAccountCacheMaintenanceIntervalSeconds();
        accountCacheMaintenanceTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> service.maintainAccountCache(),
                intervalSeconds,
                intervalSeconds,
                TimeUnit.SECONDS);
    }

    private void restartOnlineAccountRefreshTask() {
        if (onlineAccountRefreshTask != null) {
            onlineAccountRefreshTask.cancel();
            onlineAccountRefreshTask = null;
        }
        if (!service.isDbAuthoritativeCrossServerEnabled()) return;
        int intervalSeconds = service.getCrossServerRefreshIntervalSeconds();
        if (intervalSeconds <= 0) return;
        onlineAccountRefreshTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> service.refreshOnlineAccountsFromStorage(),
                intervalSeconds,
                intervalSeconds,
                TimeUnit.SECONDS);
    }

    private void startFastStats(DatabaseDialect dialect) {
        String storageBackend = dialect.name().toLowerCase(Locale.ROOT);
        String[] integrations = getServer().getPluginManager().getPlugin("PlaceholderAPI") == null
                ? new String[]{"vault"}
                : new String[]{"vault", "placeholderapi"};
        try {
            fastStatsContext = new BukkitContext.Factory(this, FASTSTATS_TOKEN)
                    .metrics(factory -> factory
                            .addMetric(Metric.string("storage_backend", () -> storageBackend))
                            .addMetric(Metric.number("account_count", service::getAccountCount))
                            .addMetric(Metric.number("currency_count", service::getCurrencyCount))
                            .addMetric(Metric.bool("cross_server_enabled", service::isCrossServerEnabled))
                            .addMetric(Metric.stringArray("integrations", integrations::clone))
                            .create())
                    .create();
            fastStatsContext.ready();
        } catch (RuntimeException | LinkageError ex) {
            shutdownFastStats();
            getLogger().warning("FastStats metrics disabled: " + ex.getMessage());
        }
    }

    private void shutdownFastStats() {
        BukkitContext context = fastStatsContext;
        fastStatsContext = null;
        if (context == null) {
            return;
        }
        try {
            context.shutdown();
        } catch (RuntimeException | LinkageError ex) {
            getLogger().warning("Failed to shut down FastStats metrics: " + ex.getMessage());
        }
    }

    /** Returns the public addon API. Prefer ServicesManager when integrating from other plugins. */
    public OpenEcoApi getApi() { return api; }

    public Messages getMessages() { return messages; }

    @SuppressWarnings("deprecation")
    private void registerLegacyEconomy(AccountService accountService) {
        OpenEcoLegacyEconomyProvider legacyProvider = new OpenEcoLegacyEconomyProvider(accountService);
        getServer().getServicesManager().register(
                net.milkbowl.vault.economy.Economy.class, legacyProvider, this, ServicePriority.Normal);
        getLogger().info("Registered as legacy Vault v1 Economy provider.");

        // eco only registers its Vault-backed integration when a Vault provider exists at its own
        // enable; loadbefore: eco normally guarantees that order. Register directly here as well so
        // eco plugins keep resolving to OpenEco even if eco manages to enable first.
        if (getServer().getPluginManager().getPlugin("eco") != null) {
            try {
                Class<?> ecoManagerClass = Class.forName("com.willfp.eco.core.integrations.economy.EconomyManager");
                Class<?> ecoVaultClass = Class.forName("com.willfp.eco.internal.spigot.integrations.economy.EconomyVault");
                Class<?> ecoIntegrationClass = Class.forName("com.willfp.eco.core.integrations.economy.EconomyIntegration");
                Object ecoVault = ecoVaultClass.getConstructor(net.milkbowl.vault.economy.Economy.class).newInstance(legacyProvider);
                ecoManagerClass.getMethod("register", ecoIntegrationClass).invoke(null, ecoVault);
                getLogger().info("Successfully hooked OpenEco into Auxilor eco (EconomyManager).");
            } catch (Exception | LinkageError ex) {
                getLogger().warning("Failed to hook into Auxilor eco (incompatible eco version?): " + ex);
            }
        }
    }

    private void registerVaultUnlockedEconomy(AccountService accountService) {
        try {
            OpenEcoEconomyProvider provider = new OpenEcoEconomyProvider(accountService);
            getServer().getServicesManager().register(
                    Economy.class, provider, this, ServicePriority.Normal);
            getLogger().info("Registered as VaultUnlocked v2 Economy provider.");
        } catch (LinkageError ex) {
            getLogger().info("VaultUnlocked v2 API not detected; skipping v2 provider registration.");
        }
    }

    @Override
    public void onDisable() {
        shutdownFastStats();
        if (autoSaveTask != null) {
            autoSaveTask.cancel();
        }
        if (historyPruneTask != null) {
            historyPruneTask.cancel();
        }
        if (leaderboardRefreshTask != null) {
            leaderboardRefreshTask.cancel();
        }
        if (accountCacheMaintenanceTask != null) {
            accountCacheMaintenanceTask.cancel();
        }
        if (onlineAccountRefreshTask != null) {
            onlineAccountRefreshTask.cancel();
        }
        getServer().getServicesManager().unregisterAll(this);
        if (service != null) {
            service.shutdown();
        }
        if (repository != null) {
            try {
                repository.close();
            } catch (SQLException e) {
                getLogger().severe("Failed to close database: " + e.getMessage());
            }
        }
        getLogger().info("openeco disabled.");
    }
}
