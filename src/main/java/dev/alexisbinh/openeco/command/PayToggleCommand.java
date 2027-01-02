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
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public class PayToggleCommand implements TabExecutor {

    private static final List<String> MODE_SUGGESTIONS = List.of("on", "off", "status");

    private final @Nullable JavaPlugin plugin;
    private final AccountService service;
    private final Messages messages;

    public PayToggleCommand(AccountService service, Messages messages) {
        this(null, service, messages);
    }

    public PayToggleCommand(@Nullable JavaPlugin plugin, AccountService service, Messages messages) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "console-player-only");
            return true;
        }
        if (!player.hasPermission("openeco.command.paytoggle")) {
            messages.send(player, "no-permission");
            return true;
        }
        if (args.length > 1) {
            sendUsage(player, command);
            return true;
        }

        Boolean explicitBlocked = null;
        if (args.length == 1) {
            String mode = args[0].toLowerCase(Locale.ROOT);
            if (mode.equals("status")) {
                Runnable read = () -> {
                    var account = service.isDbAuthoritativeCrossServerEnabled()
                            ? service.refreshAccountFromStorage(player.getUniqueId())
                            : service.getAccount(player.getUniqueId());
                    Runnable reply = () -> {
                        if (account.isEmpty()) {
                            messages.send(player, "account-not-found", Placeholder.unparsed("player", player.getName()));
                        } else if (account.get().isPayBlocked()) {
                            messages.sendOrDefault(player, "paytoggle-status-blocked", "<yellow>Incoming payments are blocked.");
                        } else {
                            messages.sendOrDefault(player, "paytoggle-status-accepting", "<green>Incoming payments are accepted.");
                        }
                    };
                    if (plugin == null) reply.run();
                    else player.getScheduler().run(plugin, task -> reply.run(), () -> {});
                };
                if (plugin == null) read.run();
                else plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                    try {
                        read.run();
                    } catch (RuntimeException failure) {
                        player.getScheduler().run(plugin, response -> messages.send(player, "storage-error"), () -> {});
                    }
                });
                return true;
            }
            if (mode.equals("on")) {
                explicitBlocked = false;
            } else if (mode.equals("off")) {
                explicitBlocked = true;
            } else {
                sendUsage(player, command);
                return true;
            }
        }

        Boolean targetBlocked = explicitBlocked;
        runMutation(player, () -> {
            Boolean newBlocked;
            if (targetBlocked == null) {
                Optional<Boolean> toggled = service.togglePayBlocked(player.getUniqueId());
                if (toggled.isEmpty()) {
                    messages.send(player, "account-not-found", Placeholder.unparsed("player", player.getName()));
                    return;
                }
                newBlocked = toggled.get();
            } else {
                if (!service.setPayBlocked(player.getUniqueId(), targetBlocked)) {
                    messages.send(player, "account-not-found", Placeholder.unparsed("player", player.getName()));
                    return;
                }
                newBlocked = targetBlocked;
            }

            if (newBlocked) {
                messages.sendOrDefault(player, "paytoggle-disabled",
                        "<yellow>You are now blocking incoming /pay payments.");
            } else {
                messages.sendOrDefault(player, "paytoggle-enabled",
                        "<green>You are now accepting incoming /pay payments.");
            }
        });
        return true;
    }

    private void sendUsage(CommandSender sender, Command command) {
        messages.sendOrDefault(sender, "paytoggle-usage",
                "<red>Usage: /<command> [on|off|status]",
                Placeholder.unparsed("command", command.getName()));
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
                plugin.getLogger().warning("Async /paytoggle failed: " + error.getMessage());
                messages.send(sender, "storage-error");
            }
        });
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1 && sender.hasPermission("openeco.command.paytoggle")) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return MODE_SUGGESTIONS.stream()
                    .filter(option -> option.startsWith(prefix))
                    .toList();
        }
        return Collections.emptyList();
    }
}
