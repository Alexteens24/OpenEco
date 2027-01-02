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
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.ui.BalancePanel;
import dev.alexisbinh.openeco.ui.NavButton;
import dev.alexisbinh.openeco.ui.UiRouter;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

public class BalanceCommand implements TabExecutor {

    private final AccountService service;
    private final Messages messages;
    private final JavaPlugin plugin;
    private final @Nullable UiRouter uiRouter;

    public BalanceCommand(AccountService service, Messages messages) {
        this(null, service, messages, null);
    }

    public BalanceCommand(JavaPlugin plugin, AccountService service, Messages messages) {
        this(plugin, service, messages, null);
    }

    public BalanceCommand(JavaPlugin plugin, AccountService service, Messages messages,
                          @Nullable UiRouter uiRouter) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.uiRouter = uiRouter;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length > 2) {
            messages.sendOrDefault(sender, "balance-usage",
                    "<red>Usage: /<command> [player] [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                messages.send(sender, "console-player-only");
                return true;
            }
            if (!player.hasPermission("openeco.command.balance")) {
                messages.send(sender, "no-permission");
                return true;
            }
            showSelfBalance(player, service.getCurrencyId());
            return true;
        }

        if (args.length == 1 && sender instanceof Player player && service.hasCurrency(args[0])
                && sender.hasPermission("openeco.command.balance.others")
                && service.isLazyAccountModeEnabled()
                && !service.isAccountNameCached(args[0])) {
            String currencyId = args[0];
            if (CommandAccountResolver.deferColdLookup(plugin, service, messages, sender, args[0],
                    () -> showSelfBalance(player, currencyId),
                    () -> onCommand(sender, command, label, args.clone()))) return true;
        }

        if (args.length == 1 && sender instanceof Player player && service.hasCurrency(args[0])
                && (!sender.hasPermission("openeco.command.balance.others")
                || service.findByName(args[0]).isEmpty())) {
            if (!player.hasPermission("openeco.command.balance")) {
                messages.send(sender, "no-permission");
                return true;
            }
            showSelfBalance(player, args[0]);
            return true;
        }

        if (!sender.hasPermission("openeco.command.balance.others")) {
            messages.send(sender, "no-permission");
            return true;
        }

        String targetName = args[0];
        String currencyId = service.getCurrencyId();
        if (args.length == 2) {
            currencyId = args[1];
            if (!service.hasCurrency(currencyId)) {
                messages.send(sender, "unknown-currency");
                return true;
            }
        }

        if (CommandAccountResolver.deferColdLookup(plugin, service, messages, sender, targetName,
                () -> onCommand(sender, command, label, args.clone()))) return true;

        var optAccount = service.findByName(targetName);
        if (optAccount.isEmpty()) {
            messages.send(sender, "account-not-found", Placeholder.unparsed("player", targetName));
            return true;
        }
        var account = optAccount.get();
        showOtherBalance(sender, account, targetName, currencyId);
        return true;
    }

    private void showOtherBalance(CommandSender sender, dev.alexisbinh.openeco.model.AccountRecord account,
                                  String requestedName, String currencyId) {
        if (!shouldRefreshAsync()) {
            sendOtherBalanceReply(sender, account, currencyId);
            return;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                Optional<dev.alexisbinh.openeco.model.AccountRecord> fresh =
                        service.refreshAccountFromStorage(account.getId());
                dispatchReply(sender, () -> {
                    if (fresh.isEmpty()) {
                        messages.send(sender, "account-not-found", Placeholder.unparsed("player", requestedName));
                        return;
                    }
                    sendOtherBalanceReply(sender, fresh.get(), currencyId);
                });
            } catch (RuntimeException error) {
                plugin.getLogger().warning("Async /balance lookup failed: " + error.getMessage());
                dispatchReply(sender, () -> messages.send(sender, "storage-error"));
            }
        });
    }

    private void sendOtherBalanceReply(CommandSender sender, dev.alexisbinh.openeco.model.AccountRecord account,
                                       String currencyId) {
        String bal = service.format(account.getBalance(currencyId), currencyId);
        if (sender instanceof Player player && uiRouter != null
                && uiRouter.showBalance(player, otherPanel(account.getLastKnownName(), bal))) {
            return;
        }
        messages.send(sender, "balance-other",
                Placeholder.unparsed("player", account.getLastKnownName()),
                Placeholder.unparsed("balance", bal));
    }

    private void showSelfBalance(Player player, String currencyId) {
        if (!player.hasPermission("openeco.command.balance")) {
            messages.send(player, "no-permission");
            return;
        }
        if (!shouldRefreshAsync()) {
            sendSelfBalanceReply(player, service.getBalance(player.getUniqueId(), currencyId), currencyId);
            return;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                BigDecimal balance = service.refreshAccountFromStorage(player.getUniqueId())
                        .map(record -> record.getBalance(currencyId))
                        .orElse(BigDecimal.ZERO);
                dispatchReply(player, () -> sendSelfBalanceReply(player, balance, currencyId));
            } catch (RuntimeException error) {
                plugin.getLogger().warning("Async /balance failed: " + error.getMessage());
                dispatchReply(player, () -> messages.send(player, "storage-error"));
            }
        });
    }

    private void sendSelfBalanceReply(Player player, BigDecimal balance, String currencyId) {
        String bal = service.format(balance, currencyId);
        if (uiRouter != null && uiRouter.showBalance(player, selfPanel(player, bal, currencyId))) {
            return;
        }
        messages.send(player, "balance-self", Placeholder.unparsed("balance", bal));
    }

    private boolean shouldRefreshAsync() {
        return plugin != null && service.isDbAuthoritativeCrossServerEnabled() && plugin.getServer().isPrimaryThread();
    }

    private void dispatchReply(CommandSender sender, Runnable reply) {
        if (plugin == null) {
            reply.run();
            return;
        }
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, task -> reply.run(), () -> { });
            return;
        }
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> reply.run());
    }

    private BalancePanel selfPanel(Player player, String bal, String currencyId) {
        return new BalancePanel(
                messages.getOrDefault("dialog-balance-title", "<gold><bold>Balance</bold></gold>"),
                messages.get("balance-self", Placeholder.unparsed("balance", bal)),
                shortcuts(player, currencyId),
                closeButton());
    }

    private BalancePanel otherPanel(String targetName, String bal) {
        return new BalancePanel(
                messages.getOrDefault("dialog-balance-title", "<gold><bold>Balance</bold></gold>"),
                messages.get("balance-other",
                        Placeholder.unparsed("player", targetName),
                        Placeholder.unparsed("balance", bal)),
                List.of(),
                closeButton());
    }

    private @Nullable NavButton closeButton() {
        if (uiRouter != null && !uiRouter.settings().closeButton()) {
            return null;
        }
        return new NavButton(
                messages.getOrDefault("dialog-close", "<gray>Close"),
                messages.getOrNull("dialog-close-tooltip"),
                null);
    }

    private List<NavButton> shortcuts(Player player, String currencyId) {
        if (plugin == null || (uiRouter != null && !uiRouter.settings().balanceShortcuts())) {
            return List.of();
        }
        String canonical = service.getCanonicalCurrencyId(currencyId);
        String id = canonical == null ? currencyId : canonical;
        List<NavButton> buttons = new ArrayList<>(2);
        if (player.hasPermission("openeco.command.history") && CommandRefs.commandEnabled(plugin, "history")) {
            buttons.add(new NavButton(
                    messages.getOrDefault("dialog-history-shortcut", "<yellow>History"),
                    messages.getOrNull("dialog-history-shortcut-tooltip"),
                    CommandRefs.runCommand(plugin, CommandRefs.commandName(plugin, "history"), "self", "1", id)));
        }
        if (player.hasPermission("openeco.command.baltop") && CommandRefs.commandEnabled(plugin, "baltop")) {
            buttons.add(new NavButton(
                    messages.getOrDefault("dialog-baltop-shortcut", "<yellow>Top Balances"),
                    messages.getOrNull("dialog-baltop-shortcut-tooltip"),
                    CommandRefs.runCommand(plugin, CommandRefs.commandName(plugin, "baltop"), "1", id)));
        }
        return buttons;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            List<String> suggestions = new java.util.ArrayList<>();
            if (sender.hasPermission("openeco.command.balance.others")) {
                suggestions.addAll(service.getAccountNames().stream()
                        .filter(n -> n.toLowerCase().startsWith(prefix))
                        .sorted()
                        .toList());
            }
            if (sender instanceof Player) {
                suggestions.addAll(service.getCurrencyIds().stream()
                        .filter(id -> id.toLowerCase().startsWith(prefix))
                        .sorted()
                        .filter(id -> !suggestions.contains(id))
                        .toList());
            }
            return suggestions;
        }
        if (args.length == 2 && sender.hasPermission("openeco.command.balance.others")) {
            String prefix = args[1].toLowerCase();
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase().startsWith(prefix))
                    .sorted()
                    .toList();
        }
        return Collections.emptyList();
    }
}
