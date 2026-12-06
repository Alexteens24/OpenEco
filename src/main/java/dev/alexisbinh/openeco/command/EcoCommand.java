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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class EcoCommand implements TabExecutor {

    private static final List<String> SUBCOMMANDS = Arrays.asList("give", "take", "set", "reset", "delete", "freeze", "unfreeze", "rename", "reload");

    private final AccountService service;
    private final OpenEcoPlugin plugin;
    private final Messages messages;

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
                    "<red>Usage: /<command> <give|take|set|reset|delete|freeze|unfreeze|rename|reload> <player> [amount] [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        String sub = args[0].toLowerCase();

        if (sub.equals("reload")) {
            if (!sender.hasPermission("openeco.command.eco.reload")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (plugin.reloadSettings()) {
                messages.send(sender, "eco-reload");
            } else {
                messages.send(sender, "eco-reload-failed");
            }
            return true;
        }

        if (args.length >= 2 && SUBCOMMANDS.contains(sub)
                && sender.hasPermission("openeco.command.eco." + sub)
                && CommandAccountResolver.deferColdLookup(plugin, service, messages, sender, args[1],
                    () -> onCommand(sender, command, label, args.clone()))) {
            return true;
        }

        // delete only needs <player>
        if (sub.equals("delete")) {
            if (!sender.hasPermission("openeco.command.eco.delete")) {
                messages.send(sender, "no-permission");
                return true;
            }
            if (args.length < 2) {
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
            if (service.deleteAccount(target.getId())) {
                messages.send(sender, "eco-delete",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            } else {
                messages.send(sender, "eco-delete-failed",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            }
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
            if (service.freezeAccount(target.getId())) {
                messages.send(sender, "eco-freeze",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            } else {
                messages.send(sender, "eco-freeze-failed",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            }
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
            if (service.unfreezeAccount(target.getId())) {
                messages.send(sender, "eco-unfreeze",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            } else {
                messages.send(sender, "eco-unfreeze-failed",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            }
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
            var status = service.renameAccountDetailed(target.getId(), args[2]);
            switch (status) {
                case RENAMED, UNCHANGED -> messages.send(sender, "eco-rename",
                        Placeholder.unparsed("old_name", target.getLastKnownName()),
                        Placeholder.unparsed("new_name", args[2]));
                case NAME_IN_USE -> messages.send(sender, "eco-rename-name-in-use",
                        Placeholder.unparsed("new_name", args[2]));
                case INVALID_NAME -> messages.send(sender, "eco-rename-invalid",
                        Placeholder.unparsed("new_name", args[2]));
                case PROTECTED -> messages.send(sender, "eco-system-account-protected");
                default -> messages.send(sender, "eco-rename-failed",
                        Placeholder.unparsed("player", target.getLastKnownName()));
            }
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
            var res = service.reset(target.getId(), currencyId, adminSource(sender));
            if (!res.transactionSuccess()) {
                sendGenericOperationFailure(sender, res);
                return true;
            }
            messages.send(sender, "eco-reset",
                    Placeholder.unparsed("player", target.getLastKnownName()),
                    Placeholder.unparsed("balance", service.format(res.balance(), currencyId)));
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
                    "<red>Unknown subcommand. Use: give, take, set, reset, delete, freeze, unfreeze, rename, reload.");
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

        AmountArgument.AmountParse parsed = AmountArgument.parse(args[2], sub.equals("set"));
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

        switch (sub) {
            case "give" -> {
                EconomyOperationResponse res = service.deposit(target.getId(), currencyId, amount,
                        adminSource(sender));
                if (!res.transactionSuccess()) {
                    sendOperationFailure(sender, target.getLastKnownName(), currencyId, res, "eco-give-failed");
                    return true;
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
                    return true;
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
                    return true;
                }
                messages.send(sender, "eco-set",
                        Placeholder.unparsed("player", target.getLastKnownName()),
                    Placeholder.unparsed("balance", service.format(res.balance(), currencyId)));
            }
        }
        return true;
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
        return sender.hasPermission("openeco.command.eco." + subcommand);
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            return SUBCOMMANDS.stream()
                    .filter(s -> s.startsWith(prefix) && hasSubcommandPermission(sender, s))
                    .toList();
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase();
            if ((sub.equals("give") || sub.equals("take") || sub.equals("set") || sub.equals("reset")
                    || sub.equals("delete") || sub.equals("freeze") || sub.equals("unfreeze") || sub.equals("rename"))
                    && hasSubcommandPermission(sender, sub)) {
                String prefix = args[1].toLowerCase();
                return service.getAccountNames().stream()
                        .filter(n -> n.toLowerCase().startsWith(prefix))
                        .sorted()
                        .toList();
            }
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("reset") && hasSubcommandPermission(sender, "reset")) {
            String prefix = args[2].toLowerCase();
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase().startsWith(prefix))
                    .sorted()
                    .toList();
        }
        if (args.length == 4) {
            String sub = args[0].toLowerCase();
            if ((sub.equals("give") || sub.equals("take") || sub.equals("set"))
                    && hasSubcommandPermission(sender, sub)) {
                String prefix = args[3].toLowerCase();
                return service.getCurrencyIds().stream()
                        .filter(id -> id.toLowerCase().startsWith(prefix))
                        .sorted()
                        .toList();
            }
        }
        return Collections.emptyList();
    }

    private static String adminSource(CommandSender sender) {
        return sender instanceof Player ? "admin:" + sender.getName() : "console";
    }
}
