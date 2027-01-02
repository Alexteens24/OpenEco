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

package dev.alexisbinh.openeco;

import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.RemoteStorageDataSource;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.*;
import java.util.logging.Logger;

final class ConfigReview {
    private static final List<String> RESTART = List.of("storage", "commands", "cross-server.enabled",
            "cross-server.write-mode", "account-loading.mode", "account-loading.lazy.cache.enabled");
    final List<String> errors = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    final List<String> restart = new ArrayList<>();
    final List<String> changes = new ArrayList<>();
    final YamlConfiguration candidate = new YamlConfiguration();
    boolean migrated;

    static ConfigReview read(File file, YamlConfiguration defaults, YamlConfiguration active) {
        ConfigReview review = new ConfigReview();
        try {
            review.candidate.load(file);
        } catch (Exception e) {
            review.errors.add("Cannot read config.yml. Check file permissions and YAML syntax.");
            return review;
        }
        review.prepare(defaults, active);
        return review;
    }

    private void prepare(YamlConfiguration defaults, YamlConfiguration active) {
        if (candidate.getKeys(false).isEmpty()) {
            errors.add("Empty config.yml");
            return;
        }
        for (String path : candidate.getKeys(true)) {
            Object value = candidate.get(path);
            Object expected = defaults.get(path);
            if (path.startsWith("currencies.definitions.") && path.split("[.]").length == 4) {
                expected = defaults.get("currencies.definitions.openeco." + path.substring(path.lastIndexOf('.') + 1));
            }
            if (path.startsWith("pay.per-currency.") && path.split("[.]").length == 4) {
                expected = defaults.get("pay." + path.substring(path.lastIndexOf('.') + 1));
            }
            if (expected == null) {
                if (!path.startsWith("currencies.definitions.") && !path.startsWith("pay.per-currency.")
                        && !path.startsWith("messages.") && !path.startsWith("number-format.suffixes.")
                        && !path.startsWith("currency") && !path.equals("pay.per-currency")) {
                    warnings.add("Unknown setting: " + path);
                }
                continue;
            }
            boolean valid = switch (expected) {
                case ConfigurationSection ignored -> value instanceof ConfigurationSection;
                case Number ignored -> value instanceof Number n && Double.isFinite(n.doubleValue());
                case List<?> ignored -> value instanceof List<?>;
                default -> expected.getClass().isInstance(value);
            };
            if (!valid) errors.add(path + ": wrong value type");
            else if (value instanceof Number number && expected instanceof Integer
                    && !path.endsWith("max-balance") && !path.endsWith("max-amount")
                    && !path.endsWith("confirm-above")
                    && number.doubleValue() != number.intValue())
                errors.add(path + ": expected a whole number in range");
        }
        for (String path : candidate.getKeys(true)) {
            if (!path.startsWith("pay.") || !(candidate.get(path) instanceof Number number)) continue;
            String key = path.substring(path.lastIndexOf('.') + 1);
            double amount = number.doubleValue();
            if (amount < 0 || !Double.isFinite(amount) || key.equals("tax-percent") && amount > 100
                    || key.equals("confirm-timeout-seconds") && amount == 0)
                errors.add(path + ": outside allowed range");
        }
        if (candidate.getInt("config-version") > defaults.getInt("config-version"))
            errors.add("config-version is newer than this plugin supports");
        if (!errors.isEmpty()) return;
        var keys = ConfigMigrator.keyPaths(candidate);
        int version = candidate.getInt("config-version");
        ConfigMigrator.rewrite(candidate, defaults);
        migrated = !keys.equals(ConfigMigrator.keyPaths(candidate)) || version != candidate.getInt("config-version");
        // Never let a template currency mask a removed or renamed account currency.
        var fallback = new YamlConfiguration();
        for (String path : defaults.getKeys(true)) {
            if (!path.startsWith("currencies.definitions") && !defaults.isConfigurationSection(path))
                fallback.set(path, defaults.get(path));
        }
        candidate.setDefaults(fallback);
        validate();
        inspectWarnings(active);
        if (active != null) describeChanges(active);
        if (active == null || !errors.isEmpty()) return;
        if (migrated) errors.add("Configuration migration requires a restart.");
        for (String path : RESTART) {
            if (!Objects.equals(values(active, path), values(candidate, path))) {
                restart.add(path);
                candidate.set(path, null);
                Object old = values(active, path);
                if (old instanceof Map<?, ?> map) candidate.createSection(path, map);
                else candidate.set(path, old);
            }
        }
        if (!Objects.equals(active.getString("currencies.default"), candidate.getString("currencies.default")))
            errors.add("Changing currencies.default requires migration.");
        var currencies = active.getConfigurationSection("currencies.definitions");
        for (String id : currencies == null ? Set.<String>of() : currencies.getKeys(false)) {
            String base = "currencies.definitions." + id;
            if (!candidate.isConfigurationSection(base) ||
                    candidate.getInt(base + ".decimal-digits", 2) < active.getInt(base + ".decimal-digits", 2))
                errors.add(base + ": removal or precision reduction requires migration.");
        }
        if (!restart.isEmpty()) validate();
    }

    private void describeChanges(YamlConfiguration active) {
        Set<String> paths = new TreeSet<>(active.getKeys(true));
        paths.addAll(candidate.getKeys(true));
        for (String path : paths) {
            if (active.isConfigurationSection(path) || candidate.isConfigurationSection(path)) continue;
            Object before = active.get(path);
            Object after = candidate.get(path);
            if (Objects.equals(before, after) || before instanceof Number left && after instanceof Number right
                    && left.doubleValue() == right.doubleValue()) continue;
            boolean restartRequired = RESTART.stream().anyMatch(key -> path.equals(key) || path.startsWith(key + "."));
            changes.add((restartRequired ? "Restart required · " : "Live change · ") + path
                    + (safeValue(path, before) && safeValue(path, after)
                       ? "  " + Objects.toString(before, "(inherited)") + " → " + Objects.toString(after, "(inherited)")
                       : ""));
        }
    }

    private static boolean safeValue(String path, Object value) {
        if (path.equals("storage.type")) {
            return value instanceof String type && Set.of("sqlite", "h2", "mysql", "mariadb", "postgresql")
                    .contains(type.toLowerCase(Locale.ROOT));
        }
        return (path.startsWith("pay.") || path.startsWith("history.") || path.startsWith("ui."))
                && (value == null || value instanceof Boolean || value instanceof Number);
    }

    private void inspectWarnings(YamlConfiguration active) {
        dev.alexisbinh.openeco.command.CommandConfigurator.review(candidate, warnings::add);
        int retention = candidate.getInt("history.retention-days", -1);
        int runningRetention = active == null ? retention : active.getInt("history.retention-days", -1);
        if (retention > 0 && (runningRetention <= 0 || retention < runningRetention)) {
            warnings.add("history.retention-days will prune transactions older than " + retention
                    + " days after reload.");
        }
        if (candidate.getBoolean("notifications.pay-received.cross-server")
                && candidate.getInt("cross-server.refresh-interval-seconds") == 0) {
            warnings.add("Cross-server payment notifications require a positive polling interval.");
        }
        for (String path : List.of("ui.dialogs.button-width", "ui.dialogs.button-columns")) {
            int width = candidate.getInt(path);
            if (width < 1 || width > (path.endsWith("width") ? 1024 : 9)) {
                warnings.add(path + " will be clamped to the supported range.");
            }
        }
        var currencies = candidate.getConfigurationSection("currencies.definitions");
        if (currencies == null || !errors.isEmpty()) return;
        for (String id : currencies.getKeys(false)) {
            double rate = candidate.getDouble("pay.per-currency." + id + ".tax-percent",
                    candidate.getDouble("pay.tax-percent"));
            if (rate >= 50) {
                warnings.add("Tax for " + id + (rate == 100 ? " rejects every payment."
                        : " can consume the entire smallest payment after rounding."));
            }
        }
    }

    private static Object values(YamlConfiguration config, String path) {
        var section = config.getConfigurationSection(path);
        if (section == null) return config.get(path);
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : section.getKeys(true))
            if (!section.isConfigurationSection(key)) result.put(key, section.get(key));
        return result;
    }

    private void validate() {
        long interval = candidate.getLong("persistence.autosave-interval-seconds", 30);
        if (interval <= 0 || interval > Long.MAX_VALUE / 1000)
            errors.add("persistence.autosave-interval-seconds out of range");
        try {
            var dialect = DatabaseDialect.fromConfig(candidate.getString("storage.type", "sqlite"));
            if (!dialect.isLocal()) {
                RemoteStorageDataSource.validate(dialect, candidate);
            } else {
                String path = "storage." + dialect.name().toLowerCase(Locale.ROOT) + ".file";
                if (candidate.getString(path, "").isBlank()) errors.add(path + " must not be blank");
            }
            if (dialect.isLocal() && candidate.getBoolean("cross-server.enabled"))
                errors.add("cross-server.enabled requires remote storage");
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage().startsWith("storage.") ? e.getMessage().split(" ")[0] + " invalid" : "Invalid storage.type");
        }
        try {
            AccountService.validateSettings(candidate, Logger.getAnonymousLogger());
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
        }
    }
}
