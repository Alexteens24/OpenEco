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

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NumberSuffixesTest {

    @Test
    void defaultsMatchStandardSuffixesWhenSectionIsMissing() {
        NumberSuffixes suffixes = NumberSuffixes.from(new YamlConfiguration());

        assertEquals(1, suffixes.shortDecimalDigits());
        assertEquals("1.5k", suffixes.formatCompact(new BigDecimal("1500"), '.'));
        assertEquals("12k", suffixes.formatCompact(new BigDecimal("12000"), '.'));
        assertEquals("2.4m", suffixes.formatCompact(new BigDecimal("2350000"), '.'));
        assertEquals("1b", suffixes.formatCompact(new BigDecimal("1000000000"), '.'));
        assertEquals("1t", suffixes.formatCompact(new BigDecimal("1000000000000"), '.'));
        assertNull(suffixes.formatCompact(new BigDecimal("999.99"), '.'));
    }

    @Test
    void customSuffixesPreserveCasingAndMatchLongestFirst() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("number-format.short-decimal-digits", 2);
        cfg.set("number-format.suffixes.k", 1000);
        cfg.set("number-format.suffixes.t", 1000000000000L);
        cfg.set("number-format.suffixes.tr", 1000000);

        NumberSuffixes suffixes = NumberSuffixes.from(cfg);

        NumberSuffixes.Match match = suffixes.matchTrailing("1.5TR");
        assertNotNull(match);
        assertEquals("1.5", match.numberPart());
        assertEquals("tr", match.symbol());
        assertEquals(0, BigDecimal.valueOf(1_000_000L).compareTo(match.multiplier()));
        assertEquals("1,25tr", suffixes.formatCompact(new BigDecimal("1250000"), ','));
    }

    @Test
    void emptySuffixSectionDisablesSuffixes() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.createSection("number-format.suffixes");

        NumberSuffixes suffixes = NumberSuffixes.from(cfg);

        assertTrue(suffixes.isEmpty());
        assertNull(suffixes.matchTrailing("10k"));
        assertNull(suffixes.formatCompact(new BigDecimal("10000"), '.'));
    }

    @Test
    void roundingBoundaryPromotesToNextHigherSuffix() {
        assertEquals("1m", NumberSuffixes.DEFAULT.formatCompact(new BigDecimal("999999"), '.'));
        assertEquals("-1m", NumberSuffixes.DEFAULT.formatCompact(new BigDecimal("-999999"), '.'));
        assertEquals("999.9k", NumberSuffixes.DEFAULT.formatCompact(new BigDecimal("999940"), '.'));
    }

    @Test
    void rejectsInvalidKeysDuplicateCaseAndBadMultipliers() {
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(Map.of("k1", BigDecimal.TEN), 1));
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(Map.of("k.x", BigDecimal.TEN), 1));
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(Map.of(" ", BigDecimal.TEN), 1));
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(Map.of("k", BigDecimal.ONE), 1));
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(Map.of("k", new BigDecimal("1E+30")), 1));
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(Map.of(), 5));

        Map<String, BigDecimal> dup = new LinkedHashMap<>();
        dup.put("k", BigDecimal.valueOf(1000));
        dup.put("K", BigDecimal.valueOf(1000000));
        assertThrows(IllegalArgumentException.class, () -> NumberSuffixes.of(dup, 1));
    }
}
