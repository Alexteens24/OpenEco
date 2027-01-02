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

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;

final class AddonCommandRunner implements BasicCommand {
    record Request(UUID playerId, String senderName, boolean bypassPayToggle, boolean history,
                   boolean historyOthers, Predicate<String> mayAdjust, String[] args) {}
    enum HistoryAccess { NONE, OWN, OTHERS }
    record Reply(String heading, List<String> lines, List<AddonViews.Link> links, HistoryAccess historyAccess) {
        Reply(String heading, List<String> lines) {
            this(heading, lines, List.of());
        }

        Reply(String heading, List<String> lines, List<AddonViews.Link> links) {
            this(heading, lines, links, HistoryAccess.NONE);
        }

        boolean mayShowTo(CommandSender sender) {
            return switch (historyAccess) {
                case NONE -> true;
                case OWN -> sender.hasPermission("openeco.command.history");
                case OTHERS -> mayViewOthers(sender);
            };
        }
    }
    interface Handler {
        Reply run(Request request);
    }

    private final OpenEcoEnhancementsPlugin plugin;
    private final Predicate<CommandSender> allowed;
    private final Handler handler;
    private final AddonViews views;
    private final List<String> options;
    private final String title;

    AddonCommandRunner(OpenEcoEnhancementsPlugin plugin, Predicate<CommandSender> allowed,
                       Handler handler, List<String> options, String title) {
        this.plugin = plugin;
        this.allowed = allowed;
        this.handler = handler;
        this.options = List.copyOf(options);
        this.title = title;
        this.views = new AddonViews(plugin.getConfig().getBoolean("dialogs.enabled", true));
    }

    @Override public boolean canUse(CommandSender sender) {
        return allowed.test(sender);
    }

    @Override public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (!canUse(source.getSender()) || args.length != 1) return List.of();
        String prefix = args[0].toLowerCase(Locale.ROOT);
        return options.stream().filter(value -> value.startsWith(prefix)).toList();
    }

    static boolean mayViewOthers(CommandSender sender) {
        return sender.hasPermission("openeco.command.history.others")
                && sender.hasPermission("openeco.enhancements.transactions.others");
    }

    private boolean mayAdjust(CommandSender sender, Player player, String operation) {
        var permission = new java.util.concurrent.CompletableFuture<Boolean>();
        Runnable check = () -> permission.complete(plugin.isEnabled() && canUse(sender)
                && sender.hasPermission("openeco.command.eco." + operation)
                && (player == null || player.isOnline()));
        if (player == null) plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> check.run());
        else player.getScheduler().run(plugin, task -> check.run(), () -> permission.complete(false));
        try {
            return permission.get(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException unavailable) {
            return false;
        }
    }

    @Override public void execute(CommandSourceStack source, String[] args) {
        var sender = source.getSender();
        if (!canUse(sender)) return;
        var player = sender instanceof Player online ? online : null;
        var request = new Request(player == null ? null : player.getUniqueId(), sender.getName(),
                sender.hasPermission("openeco.command.pay.bypass-toggle"),
                sender.hasPermission("openeco.command.history"),
                mayViewOthers(sender),
                operation -> mayAdjust(sender, player, operation), args.clone());
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            Reply result;
            try {
                result = handler.run(request);
            } catch (UnsupportedOperationException | LinkageError unavailable) {
                result = new Reply("Update OpenEco core to use this command.", List.of());
            } catch (IllegalArgumentException invalid) {
                result = new Reply(invalid.getMessage(), List.of());
            } catch (RuntimeException failure) {
                plugin.getLogger().warning("OpenEco command failed: " + failure.getClass().getSimpleName());
                result = new Reply("Economy data temporarily unavailable.", List.of());
            }
            var reply = result;
            Runnable send = () -> {
                if (plugin.isEnabled() && canUse(sender) && reply.mayShowTo(sender)
                        && (player == null || player.isOnline())) {
                    String heading = title == null ? reply.heading() : title.replace("<title>", reply.heading());
                    views.show(sender, heading, reply.lines(), reply.links());
                }
            };
            if (player != null) player.getScheduler().run(plugin, ignored -> send.run(), () -> {});
            else plugin.getServer().getGlobalRegionScheduler().run(plugin, ignored -> send.run());
        });
    }
}
