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

package dev.alexisbinh.openeco.service;

import dev.alexisbinh.openeco.model.AccountRecord;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

record EconomyConfigSnapshot(
        CurrencyRegistry currencies,
        String currencyId,
        String currencySingular,
        String currencyPlural,
        int fractionalDigits,
        BigDecimal startingBalance,
        long payCooldownMs,
        BigDecimal payTaxRate,
        @Nullable BigDecimal payMinAmount,
        BigDecimal maxBalance,
        long balTopCacheTtlMs,
        int balTopPageSize,
        boolean balTopShortFormat,
        int historyPageSize,
        int historyRetentionDays,
        TaxDestination taxDestination,
        String treasuryAccountName,
        @Nullable BigDecimal payConfirmAbove,
        long payConfirmTimeoutMs,
        boolean offlinePaymentNotificationsEnabled,
        int offlinePaymentNotificationMaxLines,
        int offlinePaymentNotificationMaxAgeDays,
        NotificationSound payReceivedSound,
        NotificationSound paySentSound,
        boolean crossServerPayReceivedNotifications,
        NumberSuffixes numberSuffixes,
        Map<String, PaymentRules> paymentRules
) {

    PaymentRules rules(String id) {
        return paymentRules.get(id.trim().toLowerCase(Locale.ROOT));
    }

    boolean needsTreasury() {
        return paymentRules.values().stream().anyMatch(rule -> rule.destination() == TaxDestination.TREASURY);
    }

    static EconomyConfigSnapshot from(FileConfiguration config) {
        Objects.requireNonNull(config, "config");

        CurrencyRegistry currencies = parseCurrencies(config);
        CurrencyDefinition defaultCurrency = currencies.defaultCurrency();

        double taxPercent = config.getDouble("pay.tax-percent", 0.0);
        requireFiniteRange(taxPercent, "pay.tax-percent", 0.0, 100.0);
        BigDecimal payTaxRate = BigDecimal.valueOf(taxPercent);

        double minPay = config.getDouble("pay.min-amount", 0.01);
        requireFiniteRange(minPay, "pay.min-amount", 0.0, Double.MAX_VALUE);
        BigDecimal payMinAmount = minPay > 0
                ? BigDecimal.valueOf(minPay).setScale(defaultCurrency.fractionalDigits(), RoundingMode.HALF_UP)
                : null;

        long leaderboardRefreshMs = positiveLong(config, "baltop.refresh-interval-seconds", 30) * 1000L;
        int balTopPageSize = positiveInt(config, "baltop.page-size", 10);
        int historyPageSize = positiveInt(config, "history.page-size", 10);
        int configuredHistoryRetentionDays = config.getInt("history.retention-days", -1);
        int historyRetentionDays = configuredHistoryRetentionDays > 0 ? configuredHistoryRetentionDays : -1;

        TaxDestination taxDestination = parseTaxDestination(config.getString("pay.tax-destination", "burn"));
        String treasuryAccountName = defaultText(config.getString("pay.treasury-account-name"), "Server-Treasury");
        if (treasuryAccountName.length() > AccountRecord.MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("pay.treasury-account-name must be at most "
                    + AccountRecord.MAX_NAME_LENGTH + " characters");
        }

        double confirmAbove = config.getDouble("pay.confirm-above", 0.0);
        requireFiniteRange(confirmAbove, "pay.confirm-above", 0.0, Double.MAX_VALUE);
        BigDecimal payConfirmAbove = confirmAbove > 0 ? BigDecimal.valueOf(confirmAbove) : null;

        long confirmTimeoutSeconds = positiveLong(config, "pay.confirm-timeout-seconds", 30);
        if (confirmTimeoutSeconds > Long.MAX_VALUE / 1000L) {
            throw new IllegalArgumentException("pay.confirm-timeout-seconds is too large");
        }
        long payConfirmTimeoutMs = confirmTimeoutSeconds * 1000L;

        Map<String, PaymentRules> paymentRules = parseRules(config, currencies, payConfirmTimeoutMs);

        return new EconomyConfigSnapshot(
                                currencies,
                                defaultCurrency.id(),
                                defaultCurrency.singularName(),
                                defaultCurrency.pluralName(),
                                defaultCurrency.fractionalDigits(),
                                defaultCurrency.startingBalance(),
                nonNegativeLong(config, "pay.cooldown-seconds", 0) * 1000L,
                payTaxRate,
                payMinAmount,
                defaultCurrency.maxBalance(),
                leaderboardRefreshMs,
                balTopPageSize,
                config.getBoolean("baltop.short-format", false),
                historyPageSize,
                historyRetentionDays,
                taxDestination,
                treasuryAccountName,
                payConfirmAbove,
                payConfirmTimeoutMs,
                config.getBoolean("notifications.offline-payments.enabled", true),
                positiveInt(config, "notifications.offline-payments.max-lines", 5),
                positiveInt(config, "notifications.offline-payments.max-age-days", 30),
                NotificationSound.from(config, "notifications.pay-received.sound",
                        NotificationSound.PAY_RECEIVED_DEFAULT),
                NotificationSound.from(config, "notifications.pay-sent.sound",
                        NotificationSound.PAY_SENT_DEFAULT),
                config.getBoolean("notifications.pay-received.cross-server", false),
                NumberSuffixes.from(config),
                paymentRules);
    }

    @Nullable BigDecimal payMinAmount(@Nullable String id) {
        return id == null || rules(id) == null ? payMinAmount : rules(id).minAmount();
    }

    @Nullable BigDecimal payConfirmAbove(@Nullable String id) {
        return id == null || rules(id) == null ? payConfirmAbove : rules(id).confirmAbove();
    }

    private static final Set<String> OVERRIDES = Set.of("enabled", "min-amount", "max-amount",
            "tax-percent", "tax-destination", "cooldown-seconds", "confirm-above");

    private static Map<String, PaymentRules> parseRules(FileConfiguration config, CurrencyRegistry currencies, long timeoutMs) {
        Map<String, ConfigurationSection> overrides = new LinkedHashMap<>();
        ConfigurationSection section = config.getConfigurationSection("pay.per-currency");
        if (section == null && config.contains("pay.per-currency"))
            throw new IllegalArgumentException("pay.per-currency must be a mapping of currency ids to settings");
        for (String rawId : section == null ? Set.<String>of() : section.getKeys(false)) {
            CurrencyDefinition currency = currencies.find(rawId).orElseThrow(() ->
                    new IllegalArgumentException("Unknown currency '" + rawId + "' in pay.per-currency." + rawId));
            ConfigurationSection entry = section.getConfigurationSection(rawId);
            if (entry == null) throw new IllegalArgumentException("pay.per-currency." + rawId + " must be a mapping");
            if (overrides.put(currency.id(), entry) != null)
                throw new IllegalArgumentException("Duplicate currency '" + rawId + "' in pay.per-currency");
            for (String key : entry.getKeys(false)) {
                if (!OVERRIDES.contains(key))
                    throw new IllegalArgumentException("Unknown option '" + key + "' in pay.per-currency." + rawId + "." + key);
            }
        }
        boolean separate = switch (config.getString("pay.cooldown-scope", "global")) {
            case "global" -> false;
            case "per-currency" -> true;
            default -> throw new IllegalArgumentException("Invalid pay.cooldown-scope");
        };
        Map<String, PaymentRules> result = new LinkedHashMap<>();
        ConfigurationSection global = config.getConfigurationSection("pay");
        if (global == null) global = new org.bukkit.configuration.file.YamlConfiguration();
        validateTypes(global, "pay.");
        for (CurrencyDefinition currency : currencies.all()) {
            ConfigurationSection override = overrides.get(currency.id());
            String path = "pay.per-currency." + currency.id() + ".";
            if (override != null) validateTypes(override, path);
            ConfigurationSection local = override == null ? global : override;
            int digits = currency.fractionalDigits();
            BigDecimal min = threshold(local.getDouble("min-amount", global.getDouble("min-amount", 0.01)), digits);
            double limit = local.getDouble("max-amount", global.getDouble("max-amount", 0));
            BigDecimal max = threshold(limit, digits);
            if (max != null && (max.signum() == 0 || min != null && min.compareTo(max) > 0))
                throw new IllegalArgumentException(path + "max-amount must be representable and at least min-amount");
            double confirm = local.getDouble("confirm-above", global.getDouble("confirm-above", 0));
            result.put(currency.id().toLowerCase(Locale.ROOT), new PaymentRules(
                    global.getBoolean("enabled", true) && local.getBoolean("enabled", true), min, max,
                    BigDecimal.valueOf(local.getDouble("tax-percent", global.getDouble("tax-percent", 0))),
                    parseTaxDestination(local.getString("tax-destination", global.getString("tax-destination", "burn"))),
                    local.getLong("cooldown-seconds", global.getLong("cooldown-seconds", 0)) * 1000L,
                    separate, confirm > 0 ? BigDecimal.valueOf(confirm) : null, digits, timeoutMs));
        }
        return Map.copyOf(result);
    }

    private static BigDecimal threshold(double value, int digits) {
        return value == 0 ? null : BigDecimal.valueOf(value).setScale(digits, RoundingMode.HALF_UP);
    }

    private static void validateTypes(ConfigurationSection section, String root) {
        if (section.contains("enabled") && !section.isBoolean("enabled"))
            throw new IllegalArgumentException(root + "enabled must be boolean");
        for (String key : List.of("min-amount", "max-amount", "confirm-above", "tax-percent", "cooldown-seconds")) {
            if (!section.contains(key)) continue;
            double value = readNonNegativeFiniteDouble(section, key, root + key);
            if (key.equals("tax-percent") && value > 100)
                throw new IllegalArgumentException(root + key + " must be at most 100");
            if (key.equals("cooldown-seconds") && (value != Math.floor(value) || value > Integer.MAX_VALUE))
                throw new IllegalArgumentException(root + key + " must be whole seconds in range");
        }
    }

    private static double readNonNegativeFiniteDouble(ConfigurationSection section, String key, String path) {
        Object raw = section.get(key);
        if (!(raw instanceof Number number)) {
            throw new IllegalArgumentException(path + " must be a finite non-negative number");
        }
        double value = number.doubleValue();
        requireFiniteRange(value, path, 0.0, Double.MAX_VALUE);
        return value;
    }

    private static TaxDestination parseTaxDestination(String raw) {
        if (raw == null) {
            return TaxDestination.BURN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "", "burn" -> TaxDestination.BURN;
            case "treasury" -> TaxDestination.TREASURY;
            default -> throw new IllegalArgumentException(
                    "pay.tax-destination must be burn or treasury (was '" + raw + "')");
        };
    }

        CurrencyDefinition defaultCurrency() {
                return currencies.defaultCurrency();
        }

        private static CurrencyRegistry parseCurrencies(FileConfiguration config) {
                ConfigurationSection definitionsSection = config.getConfigurationSection("currencies.definitions");
                if (definitionsSection != null && !definitionsSection.getKeys(false).isEmpty()) {
                        String configuredDefault = requireText(config.getString("currencies.default"), "currencies.default");
                        List<CurrencyDefinition> definitions = new ArrayList<>();
                        for (String currencyId : definitionsSection.getKeys(false)) {
                                ConfigurationSection currencySection = definitionsSection.getConfigurationSection(currencyId);
                                if (currencySection == null) {
                                        throw new IllegalArgumentException(
                                                        "Currency definition section is missing: currencies.definitions." + currencyId);
                                }
                                definitions.add(readCurrencyDefinition(currencySection, currencyId, currencyId, currencyId + "s"));
                        }
                        return CurrencyRegistry.of(configuredDefault, definitions);
                }

                String legacyCurrencyId = defaultText(config.getString("currency.id"), "openeco");
                CurrencyDefinition legacyCurrency = readLegacyCurrencyDefinition(config, legacyCurrencyId);
                return CurrencyRegistry.of(legacyCurrencyId, List.of(legacyCurrency));
        }

        private static CurrencyDefinition readLegacyCurrencyDefinition(FileConfiguration config, String currencyId) {
                int fractionalDigits = fractionalDigits(
                                config.getInt("currency.decimal-digits", 2), "currency.decimal-digits");
                BigDecimal startingBalance = scaledNonNegative(
                                config.getDouble("currency.starting-balance", 0.0),
                                fractionalDigits,
                                "currency.starting-balance");
                BigDecimal maxBalance = scaledPositiveOrNull(
                                config.getDouble("currency.max-balance", -1.0),
                                fractionalDigits,
                                "currency.max-balance");

                return new CurrencyDefinition(
                                currencyId,
                                defaultText(config.getString("currency.name-singular"), "Dollar"),
                                defaultText(config.getString("currency.name-plural"), "Dollars"),
                                fractionalDigits,
                                startingBalance,
                                maxBalance,
                                "<amount> <name>",
                                false,
                                '.',
                                ',');
        }

        private static CurrencyDefinition readCurrencyDefinition(ConfigurationSection section,
                                                                                                                         String currencyId,
                                                                                                                         String defaultSingular,
                                                                                                                         String defaultPlural) {
                String root = "currencies.definitions." + currencyId + ".";
                int fractionalDigits = fractionalDigits(section.getInt("decimal-digits", 2), root + "decimal-digits");
                BigDecimal startingBalance = scaledNonNegative(
                                section.getDouble("starting-balance", 0.0), fractionalDigits, root + "starting-balance");
                BigDecimal maxBalance = scaledPositiveOrNull(
                                section.getDouble("max-balance", -1.0), fractionalDigits, root + "max-balance");
                char decimalSeparator = singleCharacter(
                                section.getString("decimal-separator", "."), root + "decimal-separator");
                char groupingSeparator = singleCharacter(
                                section.getString("grouping-separator", ","), root + "grouping-separator");
                if (decimalSeparator == groupingSeparator) {
                        throw new IllegalArgumentException(
                                        root + "decimal-separator and grouping-separator must be different");
                }

                return new CurrencyDefinition(
                                currencyId,
                                defaultText(section.getString("name-singular"), defaultSingular),
                                defaultText(section.getString("name-plural"), defaultPlural),
                                fractionalDigits,
                                startingBalance,
                                maxBalance,
                                requireFormat(section.getString("format", "<amount> <name>"), currencyId),
                                section.getBoolean("grouping", false),
                                decimalSeparator,
                                groupingSeparator);
        }

        private static String requireFormat(String value, String currencyId) {
                String format = requireText(value, "currencies.definitions." + currencyId + ".format");
                if (!format.contains("<amount>")) {
                        throw new IllegalArgumentException(
                                        "currencies.definitions." + currencyId + ".format must contain <amount>");
                }
                return format;
        }

        private static char singleCharacter(String value, String fieldName) {
                if (value == null || value.length() != 1) {
                        throw new IllegalArgumentException(fieldName + " must be exactly one character");
                }
                return value.charAt(0);
        }

        private static long positiveLong(FileConfiguration config, String path, long fallback) {
                long value = config.getLong(path, fallback);
                if (value <= 0) {
                        throw new IllegalArgumentException(path + " must be greater than 0");
                }
                return value;
        }

        private static long nonNegativeLong(FileConfiguration config, String path, long fallback) {
                long value = config.getLong(path, fallback);
                if (value < 0) {
                        throw new IllegalArgumentException(path + " must not be negative");
                }
                return value;
        }

        private static int positiveInt(FileConfiguration config, String path, int fallback) {
                int value = config.getInt(path, fallback);
                if (value <= 0) {
                        throw new IllegalArgumentException(path + " must be greater than 0");
                }
                return value;
        }

        private static int fractionalDigits(int value, String path) {
                if (value < 0 || value > 8) {
                        throw new IllegalArgumentException(path + " must be between 0 and 8");
                }
                return value;
        }

        private static BigDecimal scaledNonNegative(double value, int fractionalDigits, String path) {
                requireFiniteRange(value, path, 0.0, Double.MAX_VALUE);
                return BigDecimal.valueOf(value).setScale(fractionalDigits, RoundingMode.HALF_UP);
        }

        private static BigDecimal scaledPositiveOrNull(double value, int fractionalDigits, String path) {
                if (!Double.isFinite(value) || (value <= 0 && value != -1.0)) {
                        throw new IllegalArgumentException(path + " must be -1 or greater than 0");
                }
                return value == -1.0
                                ? null
                                : BigDecimal.valueOf(value).setScale(fractionalDigits, RoundingMode.HALF_UP);
        }

        private static void requireFiniteRange(double value, String path, double min, double max) {
                if (!Double.isFinite(value) || value < min || value > max) {
                        throw new IllegalArgumentException(path + " must be between " + min + " and " + max);
                }
        }

        private static String requireText(String value, String fieldName) {
                if (value == null) {
                        throw new IllegalArgumentException(fieldName + " must not be blank");
                }
                String trimmed = value.trim();
                if (trimmed.isEmpty()) {
                        throw new IllegalArgumentException(fieldName + " must not be blank");
                }
                return trimmed;
        }

        private static String defaultText(String value, String fallback) {
                if (value == null) {
                        return fallback;
                }
                String trimmed = value.trim();
                return trimmed.isEmpty() ? fallback : trimmed;
        }
}
