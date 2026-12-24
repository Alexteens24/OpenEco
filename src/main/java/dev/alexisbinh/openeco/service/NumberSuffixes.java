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

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Configurable number suffixes shared between command input parsing (e.g. {@code 1.5k}) and
 * compact display formatting (e.g. {@code %openeco_balance_short%}).
 */
public final class NumberSuffixes {

    public static final int DEFAULT_SHORT_DECIMAL_DIGITS = 1;
    public static final int MAX_SHORT_DECIMAL_DIGITS = 4;
    private static final int MAX_SYMBOL_LENGTH = 16;

    public static final NumberSuffixes EMPTY = new NumberSuffixes(List.of(), DEFAULT_SHORT_DECIMAL_DIGITS);
    public static final NumberSuffixes DEFAULT = of(defaultMap(), DEFAULT_SHORT_DECIMAL_DIGITS);

    public record Entry(String symbol, BigDecimal multiplier) {
    }

    public record Match(String numberPart, String symbol, BigDecimal multiplier) {
    }

    private final List<Entry> byMultiplierDesc;
    private final List<Entry> byLengthDesc;
    private final int shortDecimalDigits;

    private NumberSuffixes(List<Entry> entries, int shortDecimalDigits) {
        if (shortDecimalDigits < 0 || shortDecimalDigits > MAX_SHORT_DECIMAL_DIGITS) {
            throw new IllegalArgumentException(
                    "number-format.short-decimal-digits must be between 0 and " + MAX_SHORT_DECIMAL_DIGITS);
        }
        this.shortDecimalDigits = shortDecimalDigits;

        List<Entry> descMultiplier = new ArrayList<>(entries);
        descMultiplier.sort(Comparator.comparing(Entry::multiplier).reversed());
        this.byMultiplierDesc = List.copyOf(descMultiplier);

        List<Entry> descLength = new ArrayList<>(entries);
        descLength.sort(Comparator.comparingInt((Entry e) -> e.symbol().length()).reversed()
                .thenComparing(Entry::symbol));
        this.byLengthDesc = List.copyOf(descLength);
    }

    public static NumberSuffixes from(FileConfiguration config) {
        Objects.requireNonNull(config, "config");
        int shortDigits = config.getInt("number-format.short-decimal-digits", DEFAULT_SHORT_DECIMAL_DIGITS);
        if (shortDigits < 0 || shortDigits > MAX_SHORT_DECIMAL_DIGITS) {
            throw new IllegalArgumentException(
                    "number-format.short-decimal-digits must be between 0 and " + MAX_SHORT_DECIMAL_DIGITS);
        }
        if (!config.contains("number-format.suffixes")) {
            return of(defaultMap(), shortDigits);
        }
        Object raw = config.get("number-format.suffixes");
        if (!(raw instanceof ConfigurationSection section)) {
            throw new IllegalArgumentException("number-format.suffixes must be a mapping of suffix: multiplier");
        }
        Map<String, BigDecimal> parsed = new LinkedHashMap<>();
        for (String key : section.getKeys(false)) {
            String path = "number-format.suffixes." + key;
            Object value = section.get(key);
            parsed.put(key, parseMultiplier(value, path));
        }
        return of(parsed, shortDigits);
    }

    public static NumberSuffixes of(Map<String, BigDecimal> rawSuffixes, int shortDecimalDigits) {
        Objects.requireNonNull(rawSuffixes, "rawSuffixes");
        List<Entry> entries = new ArrayList<>(rawSuffixes.size());
        Set<String> seenSymbols = new HashSet<>();
        for (Map.Entry<String, BigDecimal> entry : rawSuffixes.entrySet()) {
            String symbol = validateSymbol(entry.getKey());
            String normalized = symbol.toLowerCase(Locale.ROOT);
            if (!seenSymbols.add(normalized)) {
                throw new IllegalArgumentException(
                        "Duplicate number-format suffix (case-insensitive): '" + symbol + "'");
            }
            BigDecimal multiplier = validateMultiplier(entry.getValue(), "number-format.suffixes." + symbol);
            entries.add(new Entry(symbol, multiplier));
        }
        return new NumberSuffixes(entries, shortDecimalDigits);
    }

    public int shortDecimalDigits() {
        return shortDecimalDigits;
    }

    public boolean isEmpty() {
        return byMultiplierDesc.isEmpty();
    }

    public List<Entry> entries() {
        return byMultiplierDesc;
    }

    /**
     * Matches the longest configured suffix at the end of {@code raw} (case-insensitive).
     * Returns {@code null} when no suffix matches or the remaining prefix would be empty.
     */
    public @Nullable Match matchTrailing(String raw) {
        if (raw == null || byLengthDesc.isEmpty()) {
            return null;
        }
        String trimmed = raw.trim();
        for (Entry entry : byLengthDesc) {
            String symbol = entry.symbol();
            if (trimmed.length() > symbol.length()
                    && trimmed.regionMatches(true, trimmed.length() - symbol.length(), symbol, 0, symbol.length())) {
                String numberPart = trimmed.substring(0, trimmed.length() - symbol.length());
                return new Match(numberPart, symbol, entry.multiplier());
            }
        }
        return null;
    }

    /**
     * Formats {@code amount} using the largest applicable configured suffix, or returns {@code null}
     * if no configured suffix is small enough for {@code abs(amount)}.
     */
    public @Nullable String formatCompact(BigDecimal amount, char decimalSeparator) {
        if (amount == null || byMultiplierDesc.isEmpty()) {
            return null;
        }
        BigDecimal abs = amount.abs();
        int chosen = -1;
        for (int i = 0; i < byMultiplierDesc.size(); i++) {
            if (abs.compareTo(byMultiplierDesc.get(i).multiplier()) >= 0) {
                chosen = i;
                break;
            }
        }
        if (chosen < 0) {
            return null;
        }

        BigDecimal scaled;
        while (true) {
            Entry current = byMultiplierDesc.get(chosen);
            scaled = abs.divide(current.multiplier(), shortDecimalDigits, RoundingMode.HALF_UP);
            if (chosen > 0) {
                Entry nextHigher = byMultiplierDesc.get(chosen - 1);
                if (scaled.multiply(current.multiplier()).compareTo(nextHigher.multiplier()) >= 0) {
                    chosen--;
                    continue;
                }
            }
            break;
        }

        String number = scaled.stripTrailingZeros().toPlainString();
        if (decimalSeparator != '.') {
            number = number.replace('.', decimalSeparator);
        }
        String sign = amount.signum() < 0 ? "-" : "";
        return sign + number + byMultiplierDesc.get(chosen).symbol();
    }

    private static Map<String, BigDecimal> defaultMap() {
        Map<String, BigDecimal> defaults = new LinkedHashMap<>();
        defaults.put("k", BigDecimal.valueOf(1_000L));
        defaults.put("m", BigDecimal.valueOf(1_000_000L));
        defaults.put("b", BigDecimal.valueOf(1_000_000_000L));
        defaults.put("t", BigDecimal.valueOf(1_000_000_000_000L));
        return defaults;
    }

    private static String validateSymbol(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("number-format.suffixes key must not be null");
        }
        String symbol = raw.trim();
        if (symbol.isEmpty()) {
            throw new IllegalArgumentException("number-format.suffixes key must not be blank");
        }
        if (symbol.length() > MAX_SYMBOL_LENGTH) {
            throw new IllegalArgumentException(
                    "number-format.suffixes key '" + symbol + "' exceeds " + MAX_SYMBOL_LENGTH + " characters");
        }
        for (int i = 0; i < symbol.length(); i++) {
            char ch = symbol.charAt(i);
            if (Character.isWhitespace(ch) || Character.isDigit(ch) || ch == '.' || ch == '-' || ch == '+') {
                throw new IllegalArgumentException(
                        "number-format.suffixes key '" + symbol + "' contains an invalid character '" + ch + "'");
            }
        }
        return symbol;
    }

    private static BigDecimal parseMultiplier(Object raw, String path) {
        if (raw instanceof BigDecimal bd) {
            return validateMultiplier(bd, path);
        }
        if (raw instanceof BigInteger bi) {
            return validateMultiplier(new BigDecimal(bi), path);
        }
        if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
            return validateMultiplier(BigDecimal.valueOf(((Number) raw).longValue()), path);
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException(path + " must be a finite number");
            }
            return validateMultiplier(BigDecimal.valueOf(value), path);
        }
        if (raw instanceof String text) {
            try {
                return validateMultiplier(new BigDecimal(text.trim()), path);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(path + " must be a valid number (was '" + text + "')", e);
            }
        }
        throw new IllegalArgumentException(path + " must be a number");
    }

    private static BigDecimal validateMultiplier(BigDecimal multiplier, String path) {
        if (multiplier == null) {
            throw new IllegalArgumentException(path + " must not be null");
        }
        if (multiplier.compareTo(BigDecimal.ONE) <= 0) {
            throw new IllegalArgumentException(path + " must be greater than 1");
        }
        if (multiplier.precision() > AmountBounds.COLUMN_PRECISION
                || multiplier.scale() > 18
                || multiplier.scale() < -18
                || !AmountBounds.fitsColumn(multiplier)) {
            throw new IllegalArgumentException(path + " is out of supported range");
        }
        return multiplier;
    }
}
