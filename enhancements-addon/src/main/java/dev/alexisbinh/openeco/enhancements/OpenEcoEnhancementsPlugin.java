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

package dev.alexisbinh.openeco.enhancements;

import dev.alexisbinh.openeco.api.CurrencyInfo;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.enhancements.exchange.ExchangeCommand;
import dev.alexisbinh.openeco.enhancements.interest.InterestTask;
import dev.alexisbinh.openeco.enhancements.paylimit.PayLimitListener;
import dev.alexisbinh.openeco.enhancements.permcap.PermCapListener;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public class OpenEcoEnhancementsPlugin extends JavaPlugin {

    private OpenEcoApi api;
    private ScheduledTask interestTask;
    private ScheduledTask alertTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        RegisteredServiceProvider<OpenEcoApi> rsp =
                getServer().getServicesManager().getRegistration(OpenEcoApi.class);
        if (rsp == null) {
            getLogger().severe("OpenEcoApi not found — is OpenEco loaded and enabled?");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        api = rsp.getProvider();

        // ── Pay Limit ────────────────────────────────────────────────────────
        if (getConfig().getBoolean("pay-limit.enabled", false)) {
            getServer().getPluginManager().registerEvents(new PayLimitListener(api, this), this);
            getLogger().info("Pay limit enabled.");
        }

        // ── Permission Balance Cap ────────────────────────────────────────────
        if (getConfig().getBoolean("perm-cap.enabled", false)) {
            warnIfPermCapExceedsGlobalLimit(getConfig().getMapList("perm-cap.tiers"), api, getLogger());
            getServer().getPluginManager().registerEvents(new PermCapListener(api, this), this);
            getLogger().info("Permission balance cap enabled.");
        }

        // ── Interest ─────────────────────────────────────────────────────────
        if (getConfig().getBoolean("interest.enabled", false)) {
            startInterestTask();
        }

        // ── Currency Exchange ─────────────────────────────────────────────────
        if (getConfig().getBoolean("exchange.enabled", false)) {
            ExchangeCommand exchangeCommand = new ExchangeCommand(api, this);
            var cmd = getCommand("exchange");
            if (cmd != null) {
                cmd.setExecutor(exchangeCommand);
                cmd.setTabCompleter(exchangeCommand);
            }
            getLogger().info("Currency exchange enabled.");
        }

        enableOptionalFeatures();
        getLogger().info("OpenEcoEnhancements enabled.");
    }

    private void enableOptionalFeatures() {
        boolean alerts = getConfig().getBoolean("alerts.treasury-fallback")
                || getConfig().getBoolean("alerts.large-transfers.enabled");
        boolean commands = java.util.stream.Stream.of("wallet", "pay-preview", "pay-rules", "transactions", "admin-reason")
                .anyMatch(feature -> getConfig().getBoolean(feature + ".enabled"));
        if (!commands && !alerts && !getConfig().getBoolean("placeholders.enabled")) return;
        try {
            api.getCommandInfo("eco");
        } catch (UnsupportedOperationException | LinkageError unavailable) {
            getLogger().warning("Update OpenEco to enable the new Enhancements modules.");
            return;
        }
        if (commands) registerOptionalCommands();
        registerProviders();
        if (alerts) startAlerts();
    }

    private void startAlerts() {
        var listener = new AlertListener(this, api);
        getServer().getPluginManager().registerEvents(listener, this);
        alertTask = getServer().getGlobalRegionScheduler().runAtFixedRate(this, task -> listener.flush(), 200, 200);
    }

    private void registerProviders() {
        var services = getServer().getServicesManager();
        if (getConfig().getBoolean("placeholders.enabled")) {
            services.register(dev.alexisbinh.openeco.api.PaymentPlaceholderProvider.class,
                    new EnhancementPlaceholders(this, api), this, org.bukkit.plugin.ServicePriority.Normal);
        }
        if (getConfig().getBoolean("transactions.enabled")) {
            services.register(dev.alexisbinh.openeco.api.OfflineHistoryLinkProvider.class, (player, since, until) -> {
                if (!player.hasPermission("openeco.command.history")
                        || !player.hasPermission("openeco.enhancements.transactions")
                        || api.getCommandInfo("history").isEmpty()) return null;
                var query = new HistoryQuery("self", null, true, 1,
                        dev.alexisbinh.openeco.api.TransactionKind.PAY_RECEIVED, since, until);
                return net.kyori.adventure.text.Component.text("[View received payments]")
                        .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand(query.command(1)));
            }, this, org.bukkit.plugin.ServicePriority.Normal);
        }
    }

    private void registerOptionalCommands() {
        var wallet = new WalletCommand(api, getConfig().getBoolean("wallet.hide-zero-balances", true));
        var payments = new PaymentCommands(api);
        var adjustments = new EcoAdjustCommand(api);
        var history = new TransactionsCommand(api, getConfig().getInt("transactions.page-size", 10));
        getLifecycleManager().registerEventHandler(io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents.COMMANDS,
                event -> {
                    registerOptional(event.registrar(), "wallet", "wallet", "balance", wallet::run);
                    registerOptional(event.registrar(), "pay-preview", "paypreview", "pay", payments::preview);
                    registerOptional(event.registrar(), "pay-rules", "payrules", "pay", payments::rules);
                    registerOptional(event.registrar(), "transactions", "transactions", "history", history::run);
                    registerOptional(event.registrar(), "admin-reason", "ecoadjust", "eco", adjustments::run);
                });
    }

    private void registerOptional(io.papermc.paper.command.brigadier.Commands commands,
                                  String feature, String name, String coreCommand,
                                  AddonCommandRunner.Handler handler) {
        if (!getConfig().getBoolean(feature + ".enabled")) return;
        commands.register(name, new AddonCommandRunner(this,
                sender -> sender.hasPermission("openeco.enhancements." + name)
                        && (sender.hasPermission("openeco.command." + coreCommand)
                            || name.equals("transactions") && AddonCommandRunner.mayViewOthers(sender)
                            || name.equals("ecoadjust") && java.util.stream.Stream.of("give", "take", "set", "reset")
                                      .anyMatch(operation -> sender.hasPermission("openeco.command.eco." + operation)))
                        && api.getCommandInfo(coreCommand).isPresent(), handler, completionOptions(name),
                getConfig().getString("messages." + feature + ".title")));
    }

    private List<String> completionOptions(String command) {
        return switch (command) {
            case "payrules" -> api.getCurrencies().stream().map(dev.alexisbinh.openeco.api.CurrencyInfo::id).toList();
            case "transactions" -> List.of("self", "--all-currencies");
            case "ecoadjust" -> List.of("give", "take", "set", "reset");
            default -> List.of();
        };
    }

    @Override
    public void onDisable() {
        getServer().getServicesManager().unregisterAll(this);
        if (alertTask != null) alertTask.cancel();
        if (interestTask != null) {
            interestTask.cancel();
        }
    }

    private void startInterestTask() {
        if (interestTask != null) interestTask.cancel();
        long intervalSeconds = getConfig().getLong("interest.interval-seconds", 3600);
        if (intervalSeconds <= 0) {
            getLogger().warning("Interest task disabled because interest.interval-seconds must be > 0.");
            return;
        }
        String configuredCurrencyId = getConfig().getString("interest.currency");
        if (configuredCurrencyId != null && !configuredCurrencyId.isBlank() && !api.hasCurrency(configuredCurrencyId)) {
            getLogger().warning("Interest task disabled because interest.currency '" + configuredCurrencyId + "' is unknown.");
            return;
        }
        long intervalMs = intervalSeconds * 1000L;
        InterestTask task = new InterestTask(api, this);
        interestTask = getServer().getAsyncScheduler().runAtFixedRate(
                this, st -> task.run(), intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        getLogger().info("Interest task scheduled every " + intervalSeconds + "s.");
    }

    static void warnIfPermCapExceedsGlobalLimit(List<Map<?, ?>> tiers, OpenEcoApi api, Logger logger) {
        List<CurrencyInfo> currencies = api.getCurrencies();
        if (currencies == null || currencies.isEmpty()) {
            currencies = List.of(api.getRules().currency());
        }

        for (Map<?, ?> entry : tiers) {
            String permission = entry.get("permission") instanceof String value ? value : null;
            if (!(entry.get("cap") instanceof Number capNumber)) {
                continue;
            }
            String label = permission != null && !permission.isBlank() ? permission : "<unknown permission>";
            for (CurrencyInfo currency : currencies) {
                if (currency == null || currency.maxBalance() == null) {
                    continue;
                }
                BigDecimal tierCap = BigDecimal.valueOf(capNumber.doubleValue())
                        .setScale(currency.fractionalDigits(), RoundingMode.HALF_UP);
                if (tierCap.compareTo(currency.maxBalance()) <= 0) {
                    continue;
                }

                logger.warning("perm-cap tier '" + label + "' configures " + tierCap.toPlainString()
                        + " above OpenEco max-balance " + currency.maxBalance().toPlainString()
                        + " for currency '" + currency.id() + "'; core will still enforce the currency limit.");
            }
        }
    }
}
