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

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Exposes a Bukkit {@link TabExecutor} as a Paper/Brigadier {@link BasicCommand}.
 *
 * <p>The executors still receive a {@link Command} so their usage messages keep printing the
 * effective (possibly renamed) label. Paper additionally registers {@code <plugin>:<label>}
 * and {@code <plugin>:<alias>} automatically, so the legacy namespaced fallback stays available.
 */
public final class CommandBridge extends Command {

    private final TabExecutor executor;
    private final @Nullable String requiredPermission;
    private final Predicate<CommandSender> canUseCheck;

    public CommandBridge(String name, TabExecutor executor) {
        this(name, executor, null, sender -> true);
    }

    public CommandBridge(String name, TabExecutor executor, @Nullable String requiredPermission) {
        this(name, executor, requiredPermission,
                requiredPermission == null ? sender -> true : sender -> sender.hasPermission(requiredPermission));
    }

    public CommandBridge(String name, TabExecutor executor, Predicate<CommandSender> canUseCheck) {
        this(name, executor, null, canUseCheck);
    }

    private CommandBridge(String name, TabExecutor executor, @Nullable String requiredPermission,
                          Predicate<CommandSender> canUseCheck) {
        super(name);
        this.executor = executor;
        this.requiredPermission = requiredPermission;
        this.canUseCheck = Objects.requireNonNull(canUseCheck, "canUseCheck");
        if (requiredPermission != null) {
            setPermission(requiredPermission);
        }
    }

    @Override
    public boolean execute(@NotNull CommandSender sender, @NotNull String commandLabel,
                           String[] args) {
        return executor.onCommand(sender, this, commandLabel, args);
    }

    @Override
    public @NotNull List<String> tabComplete(@NotNull CommandSender sender, @NotNull String alias,
                                             String[] args) {
        List<String> completions = executor.onTabComplete(sender, this, alias, args);
        return completions == null ? Collections.emptyList() : completions;
    }

    public BasicCommand asBasicCommand() {
        return new BasicCommand() {
            @Override
            public void execute(@NotNull CommandSourceStack source, @NotNull String[] args) {
                CommandBridge.this.execute(source.getSender(), CommandBridge.this.getName(), args);
            }

            @Override
            public @NotNull Collection<String> suggest(@NotNull CommandSourceStack source,
                                                       @NotNull String[] args) {
                return CommandBridge.this.tabComplete(
                        source.getSender(), CommandBridge.this.getName(), args);
            }

            @Override
            public @Nullable String permission() {
                return requiredPermission;
            }

            @Override
            public boolean canUse(@NotNull CommandSender sender) {
                return canUseCheck.test(sender);
            }
        };
    }
}
