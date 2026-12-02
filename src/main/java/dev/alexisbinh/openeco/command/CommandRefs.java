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

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Builds the namespaced commands used by clickable chat links and dialog buttons.
 *
 * <p>Commands are renamable through {@code commands.<id>.name}, so cross-command
 * references read the configured name instead of hardcoding the default label;
 * the namespace comes from {@code commands.fallback-prefix} and mirrors the
 * sanitising rules of {@link CommandConfigurator}.
 */
public final class CommandRefs {

    private static final String DEFAULT_NAMESPACE = "openeco";

    private CommandRefs() {
    }

    public static String namespace(@Nullable JavaPlugin plugin) {
        FileConfiguration config = configOf(plugin);
        String configured = config == null ? null : config.getString("commands.fallback-prefix");
        String prefix = configured == null ? "" : configured.trim().toLowerCase(Locale.ROOT);
        if (prefix.startsWith("/")) {
            prefix = prefix.substring(1);
        }
        return prefix.matches("[a-z0-9_-]+") ? prefix : DEFAULT_NAMESPACE;
    }

    public static String runCommand(@Nullable JavaPlugin plugin, String liveName, String... args) {
        StringBuilder command = new StringBuilder(32)
                .append('/').append(namespace(plugin)).append(':').append(liveName);
        for (String arg : args) {
            command.append(' ').append(arg);
        }
        return command.toString();
    }

    /** Whether {@code commands.<id>.enabled} allows referring to that command. */
    public static boolean commandEnabled(@Nullable JavaPlugin plugin, String id) {
        FileConfiguration config = configOf(plugin);
        return config == null || config.getBoolean("commands." + id + ".enabled", true);
    }

    /** The effective name of a command that is not currently executing, e.g. for shortcuts. */
    public static String commandName(@Nullable JavaPlugin plugin, String id) {
        FileConfiguration config = configOf(plugin);
        String configured = config == null ? null : config.getString("commands." + id + ".name");
        String name = configured == null ? "" : configured.trim().toLowerCase(Locale.ROOT);
        if (name.startsWith("/")) {
            name = name.substring(1);
        }
        return name.matches("[a-z0-9_-]+") ? name : id;
    }

    private static @Nullable FileConfiguration configOf(@Nullable JavaPlugin plugin) {
        return plugin == null ? null : plugin.getConfig();
    }
}
