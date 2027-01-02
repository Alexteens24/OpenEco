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

import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Registers the plugin commands with Paper's Brigadier command API, applying the
 * {@code commands} section of {@code config.yml}.
 *
 * <p>The defaults live here (Paper plugins have no {@code commands} block in
 * {@code paper-plugin.yml}). Renaming, disabling and extra aliases work as before; the
 * namespaced form {@code /<plugin>:<label>} is always registered by Paper, and a custom
 * {@code commands.fallback-prefix} adds that long form as an extra alias.
 *
 * <p>Applied once at startup. Re-registering commands while players are online would also need a
 * command-tree resend, so changes here require a restart (like {@code cross-server.enabled}).
 */
public final class CommandConfigurator {

    /** Command ids, i.e. the keys under {@code commands:} in config.yml. */
    private static final Map<String, List<String>> DEFAULT_ALIASES = Map.of(
            "balance", List.of("bal", "money"),
            "baltop", List.of("balancetop", "moneytop"),
            "pay", List.of(),
            "paytoggle", List.of(),
            "eco", List.of("economy"),
            "history", List.of("txhistory", "ecohistory"),
            "openecomigrate", List.of());

    private static final Pattern VALID_LABEL = Pattern.compile("[a-z0-9_-]+");

    private CommandConfigurator() {
    }

    /** Resolved settings of one command. */
    record Spec(boolean enabled, String name, List<String> aliases) {
    }

    /** Call from the {@code LifecycleEvents.COMMANDS} handler, after the executors exist. */
    public static void registerCommands(Commands commands, ConfigurationSection config, String pluginName,
                                        Map<String, CommandBridge> bridges, Logger log) {
        ConfigurationSection section = config.getConfigurationSection("commands");
        String namespace = pluginName.toLowerCase(Locale.ROOT);
        String prefix = section == null ? namespace : resolvePrefix(section, namespace, log);

        for (Map.Entry<String, CommandBridge> entry : bridges.entrySet()) {
            String id = entry.getKey();
            CommandBridge bridge = entry.getValue();
            Spec spec = resolve(section == null ? null : section.getConfigurationSection(id), id,
                    DEFAULT_ALIASES.getOrDefault(id, List.of()), log);
            if (!spec.enabled()) {
                log.info("Command '" + id + "' is disabled (commands." + id + ".enabled).");
                continue;
            }
            bridge.setName(spec.name());

            List<String> aliases = new ArrayList<>(spec.aliases());
            if (!prefix.equals(namespace)) {
                // Paper always registers /<plugin>:<name> and /<plugin>:<alias>; honour a custom
                // fallback-prefix by registering those long forms as extra aliases.
                aliases.add(prefix + ":" + spec.name());
                for (String alias : spec.aliases()) {
                    aliases.add(prefix + ":" + alias);
                }
            }

            Set<String> registered = commands.register(spec.name(), aliases, bridge.asBasicCommand());
            if (!registered.contains(spec.name())) {
                log.warning("Command /" + spec.name() + " (commands." + id + ".name) is already taken by"
                        + " another plugin or command. Use /" + namespace + ":" + spec.name()
                        + " or pick another name.");
            }
        }
    }

    public static void review(ConfigurationSection config, java.util.function.Consumer<String> warning) {
        var section = config.getConfigurationSection("commands");
        if (section == null) return;
        var labels = new java.util.HashMap<String, String>();
        var log = new Logger(null, null) {
            @Override public void warning(String message) {
                int index = message.indexOf(" in commands.");
                if (index >= 0) warning.accept("Invalid command label" + message.substring(index));
            }
        };
        resolvePrefix(section, "openeco", log);
        for (String id : new java.util.TreeSet<>(DEFAULT_ALIASES.keySet())) {
            Spec spec = resolve(section.getConfigurationSection(id), id, DEFAULT_ALIASES.get(id), log);
            if (!spec.enabled()) continue;
            List<String> names = new ArrayList<>(spec.aliases());
            names.add(spec.name());
            for (String name : names) {
                String other = labels.putIfAbsent(name, id);
                if (other != null) warning.accept("Command label /" + name + " is shared by " + other + " and " + id);
            }
        }
    }

    static Spec resolve(ConfigurationSection section, String id, List<String> defaultAliases, Logger log) {
        if (section == null) {
            return new Spec(true, id, defaultAliases);
        }

        String path = "commands." + id;
        String name = normalise(section.getString("name", id), path + ".name", log);
        if (name == null) {
            name = id;
        }

        List<String> requested = section.contains("aliases") ? section.getStringList("aliases") : defaultAliases;
        List<String> aliases = new ArrayList<>();
        for (String raw : requested) {
            String alias = normalise(raw, path + ".aliases", log);
            if (alias != null && !alias.equals(name) && !aliases.contains(alias)) {
                aliases.add(alias);
            }
        }
        return new Spec(section.getBoolean("enabled", true), name, List.copyOf(aliases));
    }

    private static String resolvePrefix(ConfigurationSection section, String defaultPrefix, Logger log) {
        String prefix = normalise(section.getString("fallback-prefix", defaultPrefix), "commands.fallback-prefix", log);
        return prefix != null ? prefix : defaultPrefix;
    }

    /** Lower-cases, trims and drops a leading slash; returns null (with a warning) if it is unusable. */
    private static String normalise(String raw, String path, Logger log) {
        String label = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (label.startsWith("/")) {
            label = label.substring(1);
        }
        if (!VALID_LABEL.matcher(label).matches()) {
            log.warning("Ignoring invalid command label in " + path
                    + ": use only letters, digits, '_' and '-'.");
            return null;
        }
        return label;
    }
}
