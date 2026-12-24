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
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import dev.alexisbinh.openeco.service.LeaderboardView;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class BalTopCommand implements TabExecutor {

    private final AccountService service;
    private final Messages messages;
    private final JavaPlugin plugin;
    private final @Nullable UiRouter uiRouter;

    public BalTopCommand(AccountService service, Messages messages) {
        this(null, service, messages, null);
    }

    public BalTopCommand(JavaPlugin plugin, AccountService service, Messages messages) {
        this(plugin, service, messages, null);
    }

    public BalTopCommand(JavaPlugin plugin, AccountService service, Messages messages,
                         @Nullable UiRouter uiRouter) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.uiRouter = uiRouter;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("openeco.command.baltop")) {
            messages.send(sender, "no-permission");
            return true;
        }

        if (args.length > 2) {
            messages.sendOrDefault(sender, "baltop-usage",
                    "<red>Usage: /<command> [page] [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        int pageSize = service.getBalTopPageSize();
        if (pageSize <= 0) pageSize = 10;

        int page = 1;
        String currencyId = service.getCurrencyId();

        if (args.length > 0) {
            if (isPageNumber(args[0])) {
                page = parsePage(args[0]);
                if (args.length == 2) {
                    currencyId = args[1];
                }
            } else {
                currencyId = args[0];
            }
        }

        if (args.length == 2 && !isPageNumber(args[0])) {
            messages.sendOrDefault(sender, "baltop-usage",
                    "<red>Usage: /<command> [page] [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        if (!service.hasCurrency(currencyId)) {
            messages.send(sender, "unknown-currency");
            return true;
        }

        final int requestedPage = page;
        final int resolvedPageSize = pageSize;
        final String resolvedCurrencyId = currencyId;
        final String liveName = command.getName();
        if (plugin != null && service.isLazyAccountModeEnabled()) {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                try {
                    LeaderboardResult result = loadLeaderboard(resolvedCurrencyId, resolvedPageSize, requestedPage);
                    dispatchReply(sender, () -> sendLeaderboard(sender, liveName, resolvedCurrencyId, result));
                } catch (RuntimeException e) {
                    plugin.getLogger().warning("Failed to load leaderboard: " + e.getMessage());
                    dispatchReply(sender, () -> messages.send(sender, "storage-error"));
                }
            });
            return true;
        }

        sendLeaderboard(sender, liveName, resolvedCurrencyId,
                loadLeaderboard(resolvedCurrencyId, resolvedPageSize, requestedPage));
        return true;
    }

    private LeaderboardResult loadLeaderboard(String currencyId, int pageSize, int requestedPage) {
        int requestedStart = pageOffset(requestedPage, pageSize);
        LeaderboardView view = service.getLeaderboardPage(currencyId, requestedStart, pageSize);
        int totalPages = (int) Math.ceil((double) view.totalEntries() / pageSize);
        if (totalPages == 0) totalPages = 1;
        int page = Math.min(requestedPage, totalPages);
        if (page == requestedPage) {
            return new LeaderboardResult(page, totalPages, requestedStart, view);
        }

        int clampedStart = pageOffset(page, pageSize);
        LeaderboardView clampedView = service.getLeaderboardPage(currencyId, clampedStart, pageSize);
        return new LeaderboardResult(page, totalPages, clampedStart, clampedView);
    }

    private void sendLeaderboard(CommandSender sender, String liveName, String currencyId,
                                 LeaderboardResult result) {
        String prevCommand = result.page() > 1
                ? CommandRefs.runCommand(plugin, liveName, String.valueOf(result.page() - 1), currencyId)
                : null;
        String nextCommand = result.page() < result.totalPages()
                ? CommandRefs.runCommand(plugin, liveName, String.valueOf(result.page() + 1), currencyId)
                : null;

        if (sender instanceof Player player && uiRouter != null
                && uiRouter.showBalTop(player, pagedPanel(currencyId, result, prevCommand, nextCommand))) {
            return;
        }
        messages.send(sender, "baltop-header",
                Placeholder.unparsed("page", String.valueOf(result.page())),
                Placeholder.unparsed("total", String.valueOf(result.totalPages())));
        if (result.view().entries().isEmpty()) {
            messages.send(sender, "baltop-empty");
        }
        for (int i = 0; i < result.view().entries().size(); i++) {
            sender.sendMessage(formatEntry(result.view().entries().get(i), result.start() + i + 1, currencyId));
        }
        if (sender instanceof Player && uiRouter != null
                && uiRouter.settings().clickablePagination() && result.totalPages() > 1) {
            sender.sendMessage(ChatPagination.line(messages, "baltop-nav",
                    "<prev> <dark_gray>| <next>", prevCommand, nextCommand));
        }
    }

    private PagedPanel pagedPanel(String currencyId, LeaderboardResult result,
                                  @Nullable String prevCommand, @Nullable String nextCommand) {
        List<Component> lines = new ArrayList<>(result.view().entries().size() + 1);
        if (result.view().entries().isEmpty()) {
            lines.add(messages.getOrDefault("baltop-empty", "<gray>No balances to show yet."));
        } else {
            lines.add(messages.get("baltop-header",
                    Placeholder.unparsed("page", String.valueOf(result.page())),
                    Placeholder.unparsed("total", String.valueOf(result.totalPages()))));
            for (int i = 0; i < result.view().entries().size(); i++) {
                lines.add(formatEntry(result.view().entries().get(i), result.start() + i + 1, currencyId));
            }
        }
        return new PagedPanel(
                messages.getOrDefault("dialog-baltop-title", "<gold><bold>Balance Top</bold></gold>"),
                lines,
                result.page(),
                result.totalPages(),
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

    private Component formatEntry(LeaderboardEntry entry, int rank, String currencyId) {
        String formatted = service.isBalTopShortFormatEnabled()
                ? service.formatShort(entry.balance(), currencyId)
                : service.format(entry.balance(), currencyId);
        return messages.get("baltop-entry",
                Placeholder.unparsed("rank", String.valueOf(rank)),
                Placeholder.unparsed("player", entry.name()),
                Placeholder.unparsed("balance", formatted));
    }

    private void dispatchReply(CommandSender sender, Runnable reply) {
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, task -> reply.run(), () -> { });
            return;
        }
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> reply.run());
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase().startsWith(prefix))
                    .sorted()
                    .toList();
        }
        if (args.length == 2 && isPageNumber(args[0])) {
            String prefix = args[1].toLowerCase();
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase().startsWith(prefix))
                    .sorted()
                    .toList();
        }
        return Collections.emptyList();
    }

    private static boolean isPageNumber(String value) {
        try {
            Integer.parseInt(value);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static int parsePage(String value) {
        try {
            int page = Integer.parseInt(value);
            return Math.max(page, 1);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static int pageOffset(int page, int pageSize) {
        return (int) Math.min(Integer.MAX_VALUE, (long) (page - 1) * pageSize);
    }

    private record LeaderboardResult(int page, int totalPages, int start, LeaderboardView view) {
    }
}
