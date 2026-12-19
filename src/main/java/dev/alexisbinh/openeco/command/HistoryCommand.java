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
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.ui.ChatPagination;
import dev.alexisbinh.openeco.ui.NavButton;
import dev.alexisbinh.openeco.ui.PagedPanel;
import dev.alexisbinh.openeco.ui.UiRouter;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class HistoryCommand implements TabExecutor {

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    private final AccountService service;
    private final JavaPlugin plugin;
    private final Messages messages;
    private final @Nullable UiRouter uiRouter;

    public HistoryCommand(AccountService service, JavaPlugin plugin, Messages messages) {
        this(service, plugin, messages, null);
    }

    public HistoryCommand(AccountService service, JavaPlugin plugin, Messages messages,
                          @Nullable UiRouter uiRouter) {
        this.service = service;
        this.plugin = plugin;
        this.messages = messages;
        this.uiRouter = uiRouter;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length > 3) {
            messages.sendOrDefault(sender, "history-usage",
                    "<red>Usage: /<command> [self|player] [page] [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        boolean playerSelfArgument = sender instanceof Player && args.length > 0
                && (args[0].equalsIgnoreCase("self")
                || isPageNumber(args[0])
                || (service.hasCurrency(args[0])
                    && (!sender.hasPermission("openeco.command.history.others")
                        || service.isAccountNameKnownMissing(args[0])
                        || (!service.isLazyAccountModeEnabled() && service.findByName(args[0]).isEmpty()))));
        if (args.length > 0 && !playerSelfArgument
                && sender.hasPermission("openeco.command.history.others")
                && service.isLazyAccountModeEnabled() && !service.isAccountNameCached(args[0])) {
            Runnable missing = service.hasCurrency(args[0]) && sender instanceof Player
                    ? () -> onCommand(sender, command, label, withSelfPrefix(args))
                    : () -> messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[0]));
            if (CommandAccountResolver.deferColdLookup(plugin, service, messages, sender, args[0], missing,
                    () -> onCommand(sender, command, label, args.clone()))) return true;
        }

        HistoryRequest request;
        if (sender instanceof Player player) {
            request = resolvePlayerRequest(player, args);
        } else {
            request = resolveConsoleRequest(sender, args);
        }
        if (request == null) {
            return true;
        }

        if (!service.hasCurrency(request.currencyId())) {
            messages.send(sender, "unknown-currency");
            return true;
        }

        final UUID targetId = request.targetId();
        final String targetName = request.targetName();
        final int requestedPage = request.page();
        final String currencyId = request.currencyId();
        final int configuredPageSize = service.getHistoryPageSize();
        final int pageSize = configuredPageSize > 0 ? configuredPageSize : 10;
        final String liveName = command.getName();
        final boolean selfHistory = sender instanceof Player player
                && targetId.equals(player.getUniqueId());

        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                int totalEntries = service.countTransactions(targetId, currencyId);
                int totalPages = Math.max(1, (int) Math.ceil((double) totalEntries / pageSize));
                int page = Math.min(requestedPage, totalPages);
                List<TransactionEntry> entries = service.getTransactions(targetId, currencyId, page, pageSize);
                Map<UUID, String> nameMap = loadCounterpartNames(entries);

                dispatchReply(sender, () -> sendHistory(sender, liveName, selfHistory,
                        targetName, currencyId, page, totalPages, entries, nameMap));
            } catch (SQLException | RuntimeException ex) {
                plugin.getLogger().warning("Failed to load transaction history for " + targetId + ": " + ex.getMessage());
                dispatchReply(sender, () -> messages.send(sender, "history-error"));
            }
        });
        return true;
    }

    private void sendHistory(CommandSender sender, String liveName, boolean selfHistory,
                             String targetName, String currencyId, int page, int totalPages,
                             List<TransactionEntry> entries, Map<UUID, String> nameMap) {
        String reference = selfHistory ? "self" : targetName;
        String prevCommand = page > 1
                ? CommandRefs.runCommand(plugin, liveName, reference,
                        String.valueOf(page - 1), currencyId)
                : null;
        String nextCommand = page < totalPages
                ? CommandRefs.runCommand(plugin, liveName, reference,
                        String.valueOf(page + 1), currencyId)
                : null;

        if (sender instanceof Player player && uiRouter != null
                && uiRouter.showHistory(player, pagedPanel(targetName, currencyId, page, totalPages,
                        entries, nameMap, prevCommand, nextCommand))) {
            return;
        }

        messages.send(sender, "history-header",
                Placeholder.unparsed("player", targetName),
                Placeholder.unparsed("page", String.valueOf(page)),
                Placeholder.unparsed("total", String.valueOf(totalPages)));
        if (entries.isEmpty()) {
            messages.send(sender, "history-empty");
            return;
        }
        for (TransactionEntry entry : entries) {
            sender.sendMessage(formatEntry(entry, nameMap, currencyId));
        }
        if (sender instanceof Player && uiRouter != null
                && uiRouter.settings().clickablePagination() && totalPages > 1) {
            sender.sendMessage(ChatPagination.line(messages, "history-nav",
                    "<prev> <dark_gray>| <next>", prevCommand, nextCommand));
        }
    }

    private PagedPanel pagedPanel(String targetName, String currencyId, int page, int totalPages,
                                  List<TransactionEntry> entries, Map<UUID, String> nameMap,
                                  @Nullable String prevCommand, @Nullable String nextCommand) {
        List<Component> lines = new ArrayList<>(entries.size() + 1);
        lines.add(messages.get("history-header",
                Placeholder.unparsed("player", targetName),
                Placeholder.unparsed("page", String.valueOf(page)),
                Placeholder.unparsed("total", String.valueOf(totalPages))));
        if (entries.isEmpty()) {
            lines.add(messages.get("history-empty"));
        } else {
            for (TransactionEntry entry : entries) {
                lines.add(formatEntry(entry, nameMap, currencyId));
            }
        }
        return new PagedPanel(
                messages.getOrDefault("dialog-history-title", "<gold><bold>Transaction History</bold></gold>"),
                lines,
                page,
                totalPages,
                prevCommand == null ? null
                        : new NavButton(messages.getOrDefault("dialog-prev", "<aqua>« Prev"),
                                messages.getOrNull("dialog-prev-tooltip"), prevCommand),
                nextCommand == null ? null
                        : new NavButton(messages.getOrDefault("dialog-next", "<aqua>Next »"),
                                messages.getOrNull("dialog-next-tooltip"), nextCommand),
                uiRouter.settings().closeButton()
                        ? new NavButton(messages.getOrDefault("dialog-close", "<gray>Close"),
                                messages.getOrNull("dialog-close-tooltip"), null)
                        : null);
    }

    private HistoryRequest resolvePlayerRequest(Player player, String[] args) {
        if (args.length == 0) {
            if (!player.hasPermission("openeco.command.history")) {
                messages.send(player, "no-permission");
                return null;
            }
            return createSelfRequest(player, args, 0);
        }

        if (args[0].equalsIgnoreCase("self")) {
            if (!player.hasPermission("openeco.command.history")) {
                messages.send(player, "no-permission");
                return null;
            }
            return createSelfRequest(player, args, 1);
        }

        if (player.hasPermission("openeco.command.history.others")
                && (!service.isLazyAccountModeEnabled() || service.isAccountNameCached(args[0]))) {
            var target = service.findByName(args[0]);
            if (target.isPresent()) {
                return createOtherRequest(target.get(), args, 1);
            }
        }

        if (isPageNumber(args[0]) || service.hasCurrency(args[0])) {
            if (!player.hasPermission("openeco.command.history")) {
                messages.send(player, "no-permission");
                return null;
            }
            return createSelfRequest(player, args, 0);
        }

        if (!player.hasPermission("openeco.command.history.others")) {
            messages.send(player, "no-permission");
            return null;
        }

        messages.send(player, "account-not-found", Placeholder.unparsed("player", args[0]));
        return null;
    }

    private HistoryRequest resolveConsoleRequest(CommandSender sender, String[] args) {
        if (args.length == 0) {
            messages.send(sender, "console-player-only");
            return null;
        }
        if (!sender.hasPermission("openeco.command.history.others")) {
            messages.send(sender, "no-permission");
            return null;
        }

        var target = service.findByName(args[0]);
        if (target.isEmpty()) {
            messages.send(sender, "account-not-found", Placeholder.unparsed("player", args[0]));
            return null;
        }
        return createOtherRequest(target.get(), args, 1);
    }

    private HistoryRequest createSelfRequest(Player player, String[] args, int startIndex) {
        ParsedArguments parsed = parseArguments(args, startIndex);
        return new HistoryRequest(player.getUniqueId(), player.getName(), parsed.page(), parsed.currencyId());
    }

    private HistoryRequest createOtherRequest(AccountRecord target, String[] args, int startIndex) {
        ParsedArguments parsed = parseArguments(args, startIndex);
        return new HistoryRequest(target.getId(), target.getLastKnownName(), parsed.page(), parsed.currencyId());
    }

    private Map<UUID, String> loadCounterpartNames(List<TransactionEntry> entries) throws SQLException {
        LinkedHashSet<UUID> counterpartIds = new LinkedHashSet<>();
        for (TransactionEntry entry : entries) {
            UUID counterpartId = entry.getCounterpartId();
            if (counterpartId != null) counterpartIds.add(counterpartId);
        }
        return service.loadAccountNames(counterpartIds);
    }

    private ParsedArguments parseArguments(String[] args, int startIndex) {
        int page = 1;
        String currencyId = service.getCurrencyId();

        if (args.length > startIndex) {
            if (isPageNumber(args[startIndex])) {
                page = parsePageSafe(args[startIndex]);
                if (args.length > startIndex + 1) {
                    currencyId = args[startIndex + 1];
                }
            } else {
                currencyId = args[startIndex];
                if (args.length > startIndex + 1) {
                    page = parsePageSafe(args[startIndex + 1]);
                }
            }
        }

        return new ParsedArguments(page, currencyId);
    }

    private static String[] withSelfPrefix(String[] args) {
        String[] prefixed = new String[args.length + 1];
        prefixed[0] = "self";
        System.arraycopy(args, 0, prefixed, 1, args.length);
        return prefixed;
    }

    private void dispatchReply(CommandSender sender, Runnable reply) {
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, task -> reply.run(), () -> { });
            return;
        }
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> reply.run());
    }

    private Component formatEntry(TransactionEntry entry, Map<UUID, String> nameMap, String fallbackCurrencyId) {
        String date = DATE_FORMAT.format(Instant.ofEpochMilli(entry.getTimestamp()));
        String currencyId = entry.hasCurrencyId() ? entry.getCurrencyId() : fallbackCurrencyId;
        String amount = service.format(entry.getAmount(), currencyId);
        String balance = service.format(entry.getBalanceAfter(), currencyId);

        // /eco give|take|set|reset store their actor as "admin:<name>" or "console", and built-in
        // exchanges store "to <id>" / "from <id>" in note with no source. Those entries keep the
        // dedicated lines; other sources or notes (addon metadata) stay custom.
        boolean builtInExchange = (entry.getType() == TransactionType.EXCHANGE_OUT
                || entry.getType() == TransactionType.EXCHANGE_IN) && entry.getSource() == null;
        boolean customRendering = entry.hasMetadata()
                && !builtInExchange
                && (entry.getNote() != null || !isAdminType(entry.getType())
                    || !isAdminSource(entry.getSource()));
        if (customRendering) {
            return messages.getOrDefault("history-custom",
                    "<dark_gray>[<date>] <aqua><kind> <yellow><amount> <gray>(<details>)",
                    Placeholder.unparsed("date", date),
                    Placeholder.unparsed("kind", humanizeType(entry)),
                    Placeholder.unparsed("amount", signedAmount(entry, amount)),
                    Placeholder.unparsed("balance", balance),
                    Placeholder.unparsed("source", entry.getSource() != null ? entry.getSource() : ""),
                    Placeholder.unparsed("note", entry.getNote() != null ? entry.getNote() : ""),
                    Placeholder.unparsed("details", customDetails(entry)));
        }

        String counterpart = entry.getCounterpartId() != null
                ? nameMap.getOrDefault(entry.getCounterpartId(), entry.getCounterpartId().toString())
                : "Admin";

        String key = switch (entry.getType()) {
            case GIVE -> "history-give";
            case TAKE -> "history-take";
            case SET -> "history-set";
            case RESET -> "history-reset";
            case PAY_SENT -> "history-pay-sent";
            case PAY_RECEIVED -> "history-pay-received";
            case EXCHANGE_OUT -> "history-exchange-out";
            case EXCHANGE_IN -> "history-exchange-in";
            case TAX -> "history-tax";
        };
        return messages.get(key,
                Placeholder.unparsed("date", date),
                Placeholder.unparsed("amount", amount),
                Placeholder.unparsed("balance", balance),
                Placeholder.unparsed("counterpart", counterpart),
                Placeholder.unparsed("source", entry.getSource() != null ? entry.getSource() : ""),
                Placeholder.unparsed("note", entry.getNote() != null ? entry.getNote() : ""));
    }

    private static boolean isAdminType(TransactionType type) {
        return switch (type) {
            case GIVE, TAKE, SET, RESET -> true;
            default -> false;
        };
    }

    private static boolean isAdminSource(@Nullable String source) {
        return source != null && (source.equals("console") || source.startsWith("admin:"));
    }

    private static String signedAmount(TransactionEntry entry, String formattedAmount) {
        return switch (entry.getType()) {
            case GIVE, PAY_RECEIVED, EXCHANGE_IN, TAX -> "+" + formattedAmount;
            case TAKE, PAY_SENT, EXCHANGE_OUT -> "-" + formattedAmount;
            case SET, RESET -> formattedAmount;
        };
    }

    private static String customDetails(TransactionEntry entry) {
        if (entry.getSource() != null && entry.getNote() != null) {
            return entry.getSource() + ": " + entry.getNote();
        }
        if (entry.getSource() != null) {
            return entry.getSource();
        }
        if (entry.getNote() != null) {
            return entry.getNote();
        }
        return humanizeType(entry);
    }

    private static String humanizeType(TransactionEntry entry) {
        String raw = entry.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(raw.charAt(0)) + raw.substring(1);
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1 && sender.hasPermission("openeco.command.history.others")) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = new ArrayList<>(service.getAccountNames().stream()
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted()
                    .toList());
            if (sender instanceof Player && "self".startsWith(prefix) && !suggestions.contains("self")) {
                suggestions.add("self");
            }
            suggestions.addAll(service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted()
                    .filter(id -> !suggestions.contains(id))
                    .toList());
            return suggestions;
        }

        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = new ArrayList<>();
            if (sender instanceof Player && "self".startsWith(prefix)) {
                suggestions.add("self");
            }
            suggestions.addAll(service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted()
                    .filter(id -> !suggestions.contains(id))
                    .toList());
            return suggestions;
        }

        if (args.length == 2 && (args[0].equalsIgnoreCase("self")
                || !sender.hasPermission("openeco.command.history.others")
                || isPageNumber(args[0])
                || accountRefersToKnownPlayer(args[0]))) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted()
                    .toList();
        }

        if (args.length == 3 && isPageNumber(args[1])) {
            String prefix = args[2].toLowerCase(Locale.ROOT);
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted()
                    .toList();
        }

        return Collections.emptyList();
    }

    /** Tab completion runs on the primary thread; a cold name lookup would block it on JDBC. */
    private boolean accountRefersToKnownPlayer(String name) {
        if (!service.isLazyAccountModeEnabled()) {
            return service.findByName(name).isPresent();
        }
        return service.isAccountNameCached(name) || !service.isAccountNameKnownMissing(name);
    }

    private static boolean isPageNumber(String value) {
        try {
            Integer.parseInt(value);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static int parsePageSafe(String value) {
        try {
            int page = Integer.parseInt(value);
            return Math.max(page, 1);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private record ParsedArguments(int page, String currencyId) {}

    private record HistoryRequest(UUID targetId, String targetName, int page, String currencyId) {}
}
