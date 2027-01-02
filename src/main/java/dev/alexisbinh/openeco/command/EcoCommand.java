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
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.EconomyOperationResponse;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class EcoCommand implements TabExecutor {

    private static final DateTimeFormatter LAST_SEEN_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final List<String> SUBCOMMANDS = Arrays.asList(
            "give", "take", "set", "reset", "delete", "freeze", "unfreeze", "rename", "info", "supply", "config", "reload");

    private final AccountService service;
    private final OpenEcoPlugin plugin;
    private final Messages messages;
    private final java.util.concurrent.ConcurrentHashMap<Object, DeleteConfirmation> deletions =
            new java.util.concurrent.ConcurrentHashMap<>();

    private record DeleteConfirmation(java.util.UUID token, long expiresAt, Player session, AccountRecord account) {}


    public EcoCommand(AccountService service, OpenEcoPlugin plugin, Messages messages) {
        this.service = service;
        this.plugin = plugin;
        this.messages = messages;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) {
            messages.sendOrDefault(sender, "eco-usage",
                    "<red>Usage: /<command> <give|take|set|reset|delete|freeze|unfreeze|rename|info|supply|config|reload> <player> [amount] [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("config")) {
            boolean diff = args.length == 2 && args[1].equalsIgnoreCase("diff");
            String permission = "openeco.command.eco.config." + (diff ? "diff" : "check");
            if (!sender.hasPermission(permission)) messages.send(sender, "no-permission");
            else if (diff) plugin.describeSettings(sender::sendMessage);
            else if (args.length != 2 || !args[1].equalsIgnoreCase("check")) sender.sendMessage("/eco config <check|diff>");
            else messages.send(sender, plugin.reviewSettings(false, sender::sendMessage)
                    ? "eco-config-valid" : "eco-config-invalid");
            return true;
        }
        if (sub.equals("reload")) {
            if (!sender.hasPermission("openeco.command.eco.reload")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (plugin.reviewSettings(true, sender::sendMessage)) {
                messages.send(sender, "eco-reload");
            } else {
                messages.send(sender, "eco-reload-failed");
            }
            return true;
        }

        if (sub.equals("supply")) {
            return handleSupply(sender, command, args);
        }

        if (sub.equals("delete") && plugin != null && (sender instanceof Player
                || !isAutomationSender(sender) || plugin.getConfig().getBoolean("admin.confirm-console-delete"))) {
            return confirmDelete(sender, command, args);
        }

        if (args.length >= 2 && SUBCOMMANDS.contains(sub)
                && sender.hasPermission("openeco.command.eco." + sub)
                && CommandAccountResolver.deferColdLookup(plugin, service, messages, sender, args[1],
                    () -> onCommand(sender, command, label, args.clone()))) {
            return true;
        }

        if (sub.equals("info")) {
            return handleInfo(sender, command, args);
        }

        // delete only needs <player>
        if (sub.equals("delete")) {
            if (!sender.hasPermission("openeco.command.eco.delete")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (args.length != 2) {
                messages.sendOrDefault(sender, "eco-delete-usage",
                        "<red>Usage: /<command> delete <player>",
                        Placeholder.unparsed("command", command.getName()));
                return true;
            }
            var optTarget = service.findByName(args[1]);
            if (optTarget.isEmpty()) {
                messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[1]));
                return true;
            }
            var target = optTarget.get();
            if (target.isSystemAccount()) {
                messages.send(sender, "eco-system-account-protected");
                return true;
            }
            runMutation(sender, () -> {
                if (service.deleteAccount(target.getId())) {
                    messages.send(sender, "eco-delete",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                } else {
                    messages.send(sender, "eco-delete-failed",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                }
            });
            return true;
        }

        // freeze / unfreeze only need <player>
        if (sub.equals("freeze")) {
            if (!sender.hasPermission("openeco.command.eco.freeze")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (args.length < 2) {
                messages.sendOrDefault(sender, "eco-freeze-usage",
                        "<red>Usage: /<command> freeze <player>",
                        Placeholder.unparsed("command", command.getName()));
                return true;
            }
            var optTarget = service.findByName(args[1]);
            if (optTarget.isEmpty()) {
                messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[1]));
                return true;
            }
            var target = optTarget.get();
            if (target.isSystemAccount()) {
                messages.send(sender, "eco-system-account-protected");
                return true;
            }
            runMutation(sender, () -> {
                if (service.freezeAccount(target.getId())) {
                    messages.send(sender, "eco-freeze",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                } else {
                    messages.send(sender, "eco-freeze-failed",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                }
            });
            return true;
        }

        if (sub.equals("unfreeze")) {
            if (!sender.hasPermission("openeco.command.eco.unfreeze")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (args.length < 2) {
                messages.sendOrDefault(sender, "eco-unfreeze-usage",
                        "<red>Usage: /<command> unfreeze <player>",
                        Placeholder.unparsed("command", command.getName()));
                return true;
            }
            var optTarget = service.findByName(args[1]);
            if (optTarget.isEmpty()) {
                messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[1]));
                return true;
            }
            var target = optTarget.get();
            if (target.isSystemAccount()) {
                messages.send(sender, "eco-system-account-protected");
                return true;
            }
            runMutation(sender, () -> {
                if (service.unfreezeAccount(target.getId())) {
                    messages.send(sender, "eco-unfreeze",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                } else {
                    messages.send(sender, "eco-unfreeze-failed",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                }
            });
            return true;
        }

        // rename needs <player> <newname>
        if (sub.equals("rename")) {
            if (!sender.hasPermission("openeco.command.eco.rename")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (args.length < 3) {
                messages.sendOrDefault(sender, "eco-rename-usage",
                        "<red>Usage: /<command> rename <player> <newname>",
                        Placeholder.unparsed("command", command.getName()));
                return true;
            }
            var optTarget = service.findByName(args[1]);
            if (optTarget.isEmpty()) {
                messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[1]));
                return true;
            }
            var target = optTarget.get();
            String newName = args[2];
            runMutation(sender, () -> {
                var status = service.renameAccountDetailed(target.getId(), newName);
                switch (status) {
                    case RENAMED, UNCHANGED -> messages.send(sender, "eco-rename",
                            Placeholder.unparsed("old_name", target.getLastKnownName()),
                            Placeholder.unparsed("new_name", newName));
                    case NAME_IN_USE -> messages.send(sender, "eco-rename-name-in-use",
                            Placeholder.unparsed("new_name", newName));
                    case INVALID_NAME -> messages.send(sender, "eco-rename-invalid",
                            Placeholder.unparsed("new_name", newName));
                    case PROTECTED -> messages.send(sender, "eco-system-account-protected");
                    default -> messages.send(sender, "eco-rename-failed",
                            Placeholder.unparsed("player", target.getLastKnownName()));
                }
            });
            return true;
        }

        // reset only needs <player>
        if (sub.equals("reset")) {
            if (!sender.hasPermission("openeco.command.eco.reset")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (args.length < 2 || args.length > 3) {
                messages.sendOrDefault(sender, "eco-reset-usage",
                        "<red>Usage: /<command> reset <player> [currency]",
                        Placeholder.unparsed("command", command.getName()));
                return true;
            }
            var optTarget = service.findByName(args[1]);
            if (optTarget.isEmpty()) {
                messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[1]));
                return true;
            }
            var target = optTarget.get();
            String currencyId = args.length == 3 ? args[2] : service.getCurrencyId();
            if (!service.hasCurrency(currencyId)) {
                messages.send(sender, "unknown-currency");
                return true;
            }
            runMutation(sender, () -> {
                var res = service.reset(target.getId(), currencyId, adminSource(sender));
                if (!res.transactionSuccess()) {
                    sendGenericOperationFailure(sender, res);
                    return;
                }
                messages.send(sender, "eco-reset",
                        Placeholder.unparsed("player", target.getLastKnownName()),
                        Placeholder.unparsed("balance", service.format(res.balance(), currencyId)));
            });
            return true;
        }

        // give / take / set require <player> <amount>
        if (args.length < 3 || args.length > 4) {
            messages.sendOrDefault(sender, "eco-amount-usage",
                    "<red>Usage: /<command> <subcommand> <player> <amount> [currency]",
                    Placeholder.unparsed("command", command.getName()),
                    Placeholder.unparsed("subcommand", sub));
            return true;
        }

        String perm = switch (sub) {
            case "give" -> "openeco.command.eco.give";
            case "take" -> "openeco.command.eco.take";
            case "set"  -> "openeco.command.eco.set";
            default     -> null;
        };
        if (perm == null) {
            messages.sendOrDefault(sender, "eco-unknown-subcommand",
                    "<red>Unknown subcommand. Use: give, take, set, reset, delete, freeze, unfreeze, rename, info, supply, config, reload.");
            return true;
        }
        if (!sender.hasPermission(perm)) {
            messages.send(sender, "no-permission");
            return true;
        }

        String targetName = args[1];
        var optTarget = service.findByName(targetName);
        if (optTarget.isEmpty()) {
            messages.send(sender, "account-not-found", Placeholder.unparsed("player", targetName));
            return true;
        }
        AccountRecord target = optTarget.get();

        AmountArgument.AmountParse parsed = AmountArgument.parse(args[2], sub.equals("set"), service.getNumberSuffixes());
        if (!parsed.accepted()) {
            messages.send(sender, parsed.messageKey(), Placeholder.unparsed("reason", parsed.reason()));
            return true;
        }
        BigDecimal amount = parsed.amount();

        String currencyId = args.length == 4 ? args[3] : service.getCurrencyId();
        if (!service.hasCurrency(currencyId)) {
            messages.send(sender, "unknown-currency");
            return true;
        }

        runMutation(sender, () -> {
            switch (sub) {
                case "give" -> {
                    EconomyOperationResponse res = service.deposit(target.getId(), currencyId, amount,
                            adminSource(sender));
                    if (!res.transactionSuccess()) {
                        sendOperationFailure(sender, target.getLastKnownName(), currencyId, res, "eco-give-failed");
                        return;
                    }
                    messages.send(sender, "eco-give",
                            Placeholder.unparsed("amount", service.format(amount, currencyId)),
                            Placeholder.unparsed("player", target.getLastKnownName()),
                            Placeholder.unparsed("balance", service.format(res.balance(), currencyId)));
                }
                case "take" -> {
                    EconomyOperationResponse res = service.withdraw(target.getId(), currencyId, amount,
                            adminSource(sender));
                    if (!res.transactionSuccess()) {
                        sendOperationFailure(sender, target.getLastKnownName(), currencyId, res, "eco-take-failed");
                        return;
                    }
                    messages.send(sender, "eco-take",
                            Placeholder.unparsed("amount", service.format(amount, currencyId)),
                            Placeholder.unparsed("player", target.getLastKnownName()),
                            Placeholder.unparsed("balance", service.format(res.balance(), currencyId)));
                }
                case "set" -> {
                    EconomyOperationResponse res = service.set(target.getId(), currencyId, amount,
                            adminSource(sender));
                    if (!res.transactionSuccess()) {
                        sendOperationFailure(sender, target.getLastKnownName(), currencyId, res, "eco-set-failed");
                        return;
                    }
                    messages.send(sender, "eco-set",
                            Placeholder.unparsed("player", target.getLastKnownName()),
                            Placeholder.unparsed("balance", service.format(res.balance(), currencyId)));
                }
            }
        });
        return true;
    }

    public void clearPending(java.util.UUID id) {
        deletions.remove(id);
    }

    private static boolean isAutomationSender(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
    }

    private boolean confirmDelete(CommandSender sender, Command command, String[] args) {
        String permission = "openeco.command.eco.delete";
        if (!sender.hasPermission(permission)) {
            messages.send(sender, "no-permission");
            return true;
        }
        Player player = sender instanceof Player p ? p : null;
        Object owner = player == null ? sender : player.getUniqueId();
        long now = System.currentTimeMillis();
        deletions.values().removeIf(pending -> pending.expiresAt() <= now);
        if (args.length == 4 && (args[2].equals("confirm") || args[2].equals("cancel"))) {
            var pending = deletions.get(owner);
            if (pending == null || pending.session() != player || !pending.token().toString().equals(args[3])
                    || !pending.account().getLastKnownName().equalsIgnoreCase(args[1]) || !deletions.remove(owner, pending)) {
                sender.sendMessage("Deletion confirmation expired. Run the delete command again.");
                return true;
            }
            if (args[2].equals("cancel")) {
                sender.sendMessage("Account deletion cancelled.");
                return true;
            }
            runDeleteAsync(sender, () -> {
                if (!sender.hasPermission(permission) || player != null && !player.isOnline()) return;
                var result = service.deleteAccountIfUnchanged(pending.account());
                dispatchReply(sender, () -> sender.sendMessage(switch (result) {
                    case DELETED -> "Deleted account " + pending.account().getLastKnownName() + ".";
                    case CHANGED, NOT_FOUND -> "The account changed. Run the delete command again to review it.";
                    case PROTECTED -> "This system account is protected.";
                    case FAILED -> "Account deletion failed.";
                }), true);
            });
            return true;
        }
        if (args.length != 2) {
            messages.sendOrDefault(sender, "eco-delete-usage", "<red>Usage: /<command> delete <player>",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }
        runDeleteAsync(sender, () -> {
            var found = service.findPaymentRecipient(args[1]);
            if (found.isEmpty() || found.get().isSystemAccount()) {
                dispatchReply(sender, () -> sender.sendMessage("No deletable account matches that name."), true);
                return;
            }
            var target = found.get().snapshot();
            int count;
            try {
                count = service.countAllTransactions(target.getId());
            } catch (SQLException failure) {
                throw new dev.alexisbinh.openeco.api.OpenEcoApiException("Could not read deletion summary", failure);
            }
            dispatchReply(sender, () -> {
                if (!sender.hasPermission(permission) || player != null && !player.isOnline()) return;
                var token = java.util.UUID.randomUUID();
                String name = target.getLastKnownName();
                deletions.put(owner, new DeleteConfirmation(token, System.currentTimeMillis() + 30_000, player, target));
                sender.sendMessage("Delete " + name + " (" + target.getId() + ")? History entries: " + count);
                service.getCurrencyIds().stream().sorted().forEach(id ->
                        sender.sendMessage(id + "  " + service.format(target.getBalance(id), id)));
                String confirm = CommandRefs.runCommand(plugin, command.getName(), "delete", name, "confirm", token.toString());
                String cancel = CommandRefs.runCommand(plugin, command.getName(), "delete", name, "cancel", token.toString());
                if (player == null) {
                    sender.sendMessage("Confirm within 30 seconds: " + confirm);
                } else {
                    sender.sendMessage(net.kyori.adventure.text.Component.text("[Confirm deletion]")
                            .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand(confirm))
                            .append(net.kyori.adventure.text.Component.text("  [Cancel]")
                                    .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand(cancel))));
                }
            }, true);
        });
        return true;
    }

    private void runDeleteAsync(CommandSender sender, Runnable work) {
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                work.run();
            } catch (RuntimeException failure) {
                plugin.getLogger().warning("Account deletion request failed: " + failure.getClass().getSimpleName());
                dispatchReply(sender, () -> messages.send(sender, "storage-error"), true);
            }
        });
    }

    private void runMutation(CommandSender sender, Runnable action) {
        if (plugin == null || !service.isDbAuthoritativeCrossServerEnabled() || !plugin.getServer().isPrimaryThread()) {
            action.run();
            return;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                action.run();
            } catch (RuntimeException error) {
                plugin.getLogger().warning("Async /eco mutation failed: " + error.getMessage());
                messages.send(sender, "storage-error");
            }
        });
    }

    private void sendOperationFailure(CommandSender sender, String targetName, String currencyId,
                                      EconomyOperationResponse res, String fallbackKey) {
        switch (res.failureReason()) {
            case FROZEN -> messages.send(sender, "account-frozen");
            case ACCOUNT_NOT_FOUND -> messages.send(sender, "account-not-found",
                    Placeholder.unparsed("player", targetName));
            case UNKNOWN_CURRENCY -> messages.send(sender, "unknown-currency");
            case BALANCE_LIMIT -> {
                String limit = service.getFormattedMaxBalance(currencyId);
                if (limit != null) {
                    messages.send(sender, "eco-balance-limit",
                            Placeholder.unparsed("player", targetName),
                            Placeholder.unparsed("limit", limit));
                } else {
                    sendGenericOperationFailure(sender, res);
                }
            }
            case CANCELLED, INVALID_AMOUNT -> sendGenericOperationFailure(sender, res);
            case INSUFFICIENT_FUNDS, NONE -> messages.send(sender, fallbackKey,
                    Placeholder.unparsed("player", targetName));
        }
    }

    private void sendGenericOperationFailure(CommandSender sender, EconomyOperationResponse res) {
        String reason = res.errorMessage() != null && !res.errorMessage().isBlank()
                ? res.errorMessage()
                : "Unknown error";
        messages.sendOrDefault(sender, "eco-failed",
                "<red>Failed: <gray><reason>",
                Placeholder.unparsed("reason", reason));
    }

    public static boolean hasAnySubcommandPermission(CommandSender sender) {
        for (String sub : SUBCOMMANDS) {
            if (hasSubcommandPermission(sender, sub)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSubcommandPermission(CommandSender sender, String subcommand) {
        if (subcommand.equals("config")) {
            return sender.hasPermission("openeco.command.eco.config.check")
                    || sender.hasPermission("openeco.command.eco.config.diff");
        }
        return sender.hasPermission("openeco.command.eco." + subcommand);
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return SUBCOMMANDS.stream()
                    .filter(s -> s.startsWith(prefix) && hasSubcommandPermission(sender, s))
                    .toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("config"))
            return java.util.stream.Stream.of("check", "diff")
                    .filter(mode -> mode.startsWith(args[1].toLowerCase(Locale.ROOT)))
                    .filter(mode -> sender.hasPermission("openeco.command.eco.config." + mode)).toList();
        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("supply") && hasSubcommandPermission(sender, "supply")) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return service.getCurrencyIds().stream()
                        .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .sorted()
                        .toList();
            }
            if ((sub.equals("give") || sub.equals("take") || sub.equals("set") || sub.equals("reset")
                    || sub.equals("delete") || sub.equals("freeze") || sub.equals("unfreeze")
                    || sub.equals("rename") || sub.equals("info"))
                    && hasSubcommandPermission(sender, sub)) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return service.getAccountNames().stream()
                        .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .sorted()
                        .toList();
            }
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("reset") && hasSubcommandPermission(sender, "reset")) {
            String prefix = args[2].toLowerCase(Locale.ROOT);
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted()
                    .toList();
        }
        if (args.length == 4) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if ((sub.equals("give") || sub.equals("take") || sub.equals("set"))
                    && hasSubcommandPermission(sender, sub)) {
                String prefix = args[3].toLowerCase(Locale.ROOT);
                return service.getCurrencyIds().stream()
                        .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .sorted()
                        .toList();
            }
        }
        return Collections.emptyList();
    }

    private boolean handleSupply(CommandSender sender, Command command, String[] args) {
        if (!sender.hasPermission("openeco.command.eco.supply")) {
            messages.send(sender, "no-permission");
            return true;
        }
        if (args.length > 2) {
            messages.sendOrDefault(sender, "eco-supply-usage",
                    "<red>Usage: /<command> supply [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }
        String currencyId = args.length == 2 ? args[1] : service.getCurrencyId();
        if (!service.hasCurrency(currencyId)) {
            messages.send(sender, "unknown-currency");
            return true;
        }
        String resolvedCurrency = service.getCanonicalCurrencyId(currencyId);
        String finalCurrency = resolvedCurrency != null ? resolvedCurrency : currencyId;
        Runnable loadAndReply = () -> {
            try {
                BigDecimal totalSupply = service.getTotalSupply(finalCurrency);
                boolean treasuryEnabled = service.isTreasuryTaxRoutingEnabled(currencyId);
                BigDecimal treasuryBalance = treasuryEnabled ? service.getTreasuryBalance(finalCurrency) : null;
                dispatchReply(sender, () -> {
                    messages.sendOrDefault(sender, "eco-supply-header",
                            "<gold><bold>--- Economy Supply (<currency>) ---</bold></gold>",
                            Placeholder.unparsed("currency", finalCurrency));
                    messages.sendOrDefault(sender, "eco-supply-total",
                            "<gray>Players total: <yellow><balance> <dark_gray>(<short>)",
                            Placeholder.unparsed("balance", service.format(totalSupply, finalCurrency)),
                            Placeholder.unparsed("short", service.formatShort(totalSupply, finalCurrency)));
                    if (treasuryEnabled && treasuryBalance != null) {
                        messages.sendOrDefault(sender, "eco-supply-treasury",
                                "<gray>Treasury (<name>): <yellow><balance> <dark_gray>(<short>)",
                                Placeholder.unparsed("name", service.getTreasuryAccountName()),
                                Placeholder.unparsed("balance", service.format(treasuryBalance, finalCurrency)),
                                Placeholder.unparsed("short", service.formatShort(treasuryBalance, finalCurrency)));
                    }
                });
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Failed to load economy supply: " + e.getMessage());
                dispatchReply(sender, () -> messages.send(sender, "storage-error"));
            }
        };
        if (service.isLazyAccountModeEnabled()) {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> loadAndReply.run());
        } else {
            loadAndReply.run();
        }
        return true;
    }

    private boolean handleInfo(CommandSender sender, Command command, String[] args) {
        if (!sender.hasPermission("openeco.command.eco.info")) {
            messages.send(sender, "no-permission");
            return true;
        }
        if (args.length != 2) {
            messages.sendOrDefault(sender, "eco-info-usage",
                    "<red>Usage: /<command> info <player>",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }
        var optTarget = service.findByName(args[1]);
        if (optTarget.isEmpty()) {
            messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[1]));
            return true;
        }
        AccountRecord target = optTarget.get();
        List<String> currencyIds = new ArrayList<>(service.getCurrencyIds());
        boolean runAsync = service.isLazyAccountModeEnabled() || service.isDbAuthoritativeCrossServerEnabled();
        Runnable loadAndReply = () -> {
            try {
                AccountRecord displayTarget = target;
                if (service.isDbAuthoritativeCrossServerEnabled()) {
                    var refreshed = service.refreshAccountFromStorage(target.getId());
                    if (refreshed.isEmpty()) {
                        dispatchReply(sender, () -> messages.send(sender, "account-not-found",
                                Placeholder.unparsed("player", target.getLastKnownName())), runAsync);
                        return;
                    }
                    displayTarget = refreshed.get();
                }
                Map<String, BigDecimal> balances = new LinkedHashMap<>();
                for (String currencyId : currencyIds) {
                    balances.put(currencyId, displayTarget.getBalance(currencyId));
                }
                long lastSeen = service.loadLastSeen(displayTarget.getId());
                int txCount = service.countAllTransactions(displayTarget.getId());
                String lastSeenText = lastSeen > 0L
                        ? LAST_SEEN_FORMAT.format(Instant.ofEpochMilli(lastSeen))
                        : "Never";
                AccountRecord finalTarget = displayTarget;
                dispatchReply(sender, () -> {
                    messages.sendOrDefault(sender, "eco-info-header",
                            "<gold><bold>--- Account Info: <player> ---</bold></gold>",
                            Placeholder.unparsed("player", finalTarget.getLastKnownName()));
                    messages.sendOrDefault(sender, "eco-info-uuid",
                            "<gray>UUID: <white><uuid>",
                            Placeholder.unparsed("uuid", finalTarget.getId().toString()));
                    if (finalTarget.isSystemAccount()) {
                        messages.sendOrDefault(sender, "eco-info-system",
                                "<gray>Type: <aqua>System account");
                    }
                    messages.sendOrDefault(sender, "eco-info-frozen",
                            "<gray>Frozen: <white><status>",
                            Placeholder.unparsed("status", finalTarget.isFrozen() ? "Yes" : "No"));
                    messages.sendOrDefault(sender, "eco-info-accepting-pay",
                            "<gray>Accepting /pay: <white><status>",
                            Placeholder.unparsed("status", finalTarget.isPayBlocked() ? "No" : "Yes"));
                    messages.sendOrDefault(sender, "eco-info-last-seen",
                            "<gray>Last seen: <white><last_seen>",
                            Placeholder.unparsed("last_seen", lastSeenText));
                    messages.sendOrDefault(sender, "eco-info-transactions",
                            "<gray>Transactions: <white><count>",
                            Placeholder.unparsed("count", String.valueOf(txCount)));
                    for (Map.Entry<String, BigDecimal> entry : balances.entrySet()) {
                        messages.sendOrDefault(sender, "eco-info-balance-entry",
                                "<gray>- <white><currency><gray>: <yellow><balance> <dark_gray>(<short>)",
                                Placeholder.unparsed("currency", entry.getKey()),
                                Placeholder.unparsed("balance", service.format(entry.getValue(), entry.getKey())),
                                Placeholder.unparsed("short", service.formatShort(entry.getValue(), entry.getKey())));
                    }
                }, runAsync);
            } catch (SQLException | RuntimeException e) {
                plugin.getLogger().warning("Failed to load account info for " + target.getId() + ": " + e.getMessage());
                dispatchReply(sender, () -> messages.send(sender, "storage-error"), runAsync);
            }
        };
        if (runAsync) {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> loadAndReply.run());
        } else {
            loadAndReply.run();
        }
        return true;
    }

    private void dispatchReply(CommandSender sender, Runnable reply) {
        dispatchReply(sender, reply, service.isLazyAccountModeEnabled());
    }

    private void dispatchReply(CommandSender sender, Runnable reply, boolean runAsync) {
        if (!runAsync) {
            reply.run();
            return;
        }
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, task -> reply.run(), () -> { });
            return;
        }
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> reply.run());
    }

    private static String adminSource(CommandSender sender) {
        return sender instanceof Player ? "admin:" + sender.getName() : "console";
    }
}
