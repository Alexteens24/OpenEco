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
import java.util.EnumMap;
import java.util.concurrent.TimeUnit;

public class OpenEcoPlugin extends JavaPlugin {

    private static final String FASTSTATS_TOKEN = "83b1ce7d24e774f11a19baa64a90e367";

    private AccountRepository repository;
    private AccountService service;
    private Messages messages;
    private UiRouter uiRouter;
    private OpenEcoApi api;
    private enum Job { SAVE, TOP, CACHE, ONLINE, PRUNE }
    private volatile Map<Job, ScheduledTask> tasks = Map.of();
    private BukkitContext fastStatsContext;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        ConfigReview initial = inspectConfig();
        initial.warnings.forEach(getLogger()::warning);
        if (!initial.errors.isEmpty()) {
            initial.errors.forEach(getLogger()::severe);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (initial.migrated) {
            try {
                var file = new File(getDataFolder(), "config.yml").toPath();
                var temp = java.nio.file.Files.createTempFile(file.getParent(), "config-", ".tmp");
                initial.candidate.save(temp.toFile());
                java.nio.file.Files.move(temp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                getLogger().severe("Could not save migrated config.yml");
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
        }
        activeConfig = initial.candidate;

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
        api = new OpenEcoApiImpl(service, id -> {
            if (!java.util.Set.of("balance", "baltop", "pay", "paytoggle", "eco", "history", "openecomigrate")
                    .contains(id) || !CommandRefs.commandEnabled(this, id)) return java.util.Optional.empty();
            return java.util.Optional.of(CommandRefs.namespace(this) + ":" + CommandRefs.commandName(this, id));
        });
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
            new OpenEcoPlaceholderExpansion(service, getPluginMeta().getVersion(),
                    () -> getServer().getServicesManager().load(
                            dev.alexisbinh.openeco.api.PaymentPlaceholderProvider.class)).register();
            getLogger().info("PlaceholderAPI expansion registered.");
        }

        tasks = prepareTasks(null, activeConfig);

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
        var pay = new PayCommand(this, service, messages, uiRouter);
        commands.put("pay", new CommandBridge("pay", pay, "openeco.command.pay"));
        var eco = new EcoCommand(service, this, messages);
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler
            public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
                var id = event.getPlayer().getUniqueId();
                pay.clearPending(id);
                eco.clearPending(id);
            }
        }, this);
        commands.put("paytoggle", new CommandBridge("paytoggle",
                new PayToggleCommand(this, service, messages), "openeco.command.paytoggle"));
        commands.put("eco", new CommandBridge("eco",
                eco, EcoCommand::hasAnySubcommandPermission));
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

    private volatile YamlConfiguration activeConfig;

    @Override
    public org.bukkit.configuration.file.FileConfiguration getConfig() {
        return activeConfig == null ? super.getConfig() : activeConfig;
    }

    private ConfigReview inspectConfig() {
        try (InputStream stream = getResource("config.yml")) {
            YamlConfiguration defaults = new YamlConfiguration();
            defaults.load(new InputStreamReader(java.util.Objects.requireNonNull(stream), StandardCharsets.UTF_8));
            return ConfigReview.read(new File(getDataFolder(), "config.yml"), defaults, activeConfig);
        } catch (Exception e) {
            ConfigReview failure = new ConfigReview();
            failure.errors.add("Cannot prepare config.yml (" + e.getClass().getSimpleName() + ")");
            return failure;
        }
    }

    public boolean reloadSettings() {
        return reviewSettings(true, getLogger()::info);
    }

    public synchronized boolean describeSettings(java.util.function.Consumer<String> report) {
        var review = inspectConfig();
        review.changes.forEach(report);
        review.warnings.forEach(report);
        review.errors.forEach(report);
        if (review.changes.isEmpty() && review.errors.isEmpty()) report.accept("No configuration changes.");
        return review.errors.isEmpty();
    }

    public synchronized boolean reviewSettings(boolean apply, java.util.function.Consumer<String> report) {
        ConfigReview review = inspectConfig();
        review.warnings.forEach(report);
        review.restart.forEach(path -> report.accept("Restart required: " + path));
        review.errors.forEach(report);
        if (!apply || !review.errors.isEmpty()) return review.errors.isEmpty();
        var next = review.candidate;
        var old = activeConfig;
        if (old.saveToString().equals(next.saveToString())) return true;
        Map<Job, ScheduledTask> prepared;
        try {
            prepared = prepareTasks(old, next);
        } catch (RuntimeException failure) {
            report.accept("Could not prepare background tasks. Keeping current settings.");
            return false;
        }
        var previous = tasks;
        try {
            service.reloadConfig(next);
            activeConfig = next;
            messages.reload(next);
            uiRouter.reload(next);
            tasks = prepared;
        } finally {
            cancelReplaced(prepared, tasks);
        }
        cancelReplaced(previous, tasks);
        if (service.isTreasuryTaxRoutingEnabled() && !service.ensureTreasuryAccount())
            report.accept("Settings applied, but the treasury is unavailable. Check the server log.");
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

    private Map<Job, ScheduledTask> prepareTasks(YamlConfiguration old, YamlConfiguration next) {
        var pending = new EnumMap<Job, ScheduledTask>(Job.class);
        pending.putAll(tasks);
        try {
            for (Job job : Job.values()) {
                long setting = interval(job, next);
                if (old != null && interval(job, old) == setting) continue;
                pending.remove(job);
                if (setting <= 0) continue;
                long delay = switch (job) {
                    case PRUNE -> 1;
                    case ONLINE -> java.util.concurrent.ThreadLocalRandom.current().nextLong(1, setting + 1);
                    default -> setting;
                };
                long period = job == Job.PRUNE ? 86_400 : setting;
                pending.put(job, getServer().getAsyncScheduler().runAtFixedRate(this, task -> {
                    if (tasks.get(job) != task) return;
                    switch (job) {
                        case SAVE -> service.flushDirty();
                        case TOP -> service.refreshLeaderboards();
                        case PRUNE -> service.pruneHistory();
                        case CACHE -> service.maintainAccountCache();
                        case ONLINE -> service.refreshOnlineAccountsFromStorage();
                    }
                }, delay, period, TimeUnit.SECONDS));
            }
            return Map.copyOf(pending);
        } catch (RuntimeException error) {
            cancelReplaced(pending, tasks);
            throw error;
        }
    }

    private long interval(Job job, YamlConfiguration settings) {
        return switch (job) {
            case SAVE -> settings.getLong("persistence.autosave-interval-seconds", 30);
            case TOP -> settings.getLong("baltop.refresh-interval-seconds", 30);
            case PRUNE -> settings.getInt("history.retention-days", -1);
            case CACHE -> service.isLazyAccountModeEnabled() ? service.getAccountCacheMaintenanceIntervalSeconds() : 0;
            case ONLINE -> service.isDbAuthoritativeCrossServerEnabled()
                    ? settings.getInt("cross-server.refresh-interval-seconds", 2) : 0;
        };
    }

    private static void cancelReplaced(Map<Job, ScheduledTask> before,
                                       Map<Job, ScheduledTask> after) {
        before.forEach((job, task) -> {
            if (after.get(job) != task) task.cancel();
        });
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
        cancelReplaced(tasks, Map.of());
        tasks = Map.of();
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
