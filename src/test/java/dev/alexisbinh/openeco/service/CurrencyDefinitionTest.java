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

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CurrencyDefinitionTest {

    @Test
    void formatShortUsesConfiguredSuffixesDecimalSeparatorAndPattern() {
        CurrencyDefinition usd = new CurrencyDefinition(
                "openeco", "Dollar", "Dollars", 2, BigDecimal.ZERO, null, "<amount> <name>", false, '.', ',');
        assertEquals("1.00 Dollar", usd.formatShort(BigDecimal.ONE, NumberSuffixes.DEFAULT));
        assertEquals("999.99 Dollars", usd.formatShort(new BigDecimal("999.99"), NumberSuffixes.DEFAULT));
        assertEquals("1.5k Dollars", usd.formatShort(new BigDecimal("1500"), NumberSuffixes.DEFAULT));
        assertEquals("-1m Dollars", usd.formatShort(new BigDecimal("-999999"), NumberSuffixes.DEFAULT));

        CurrencyDefinition vnd = new CurrencyDefinition(
                "vnd", "Dong", "Dong", 0, BigDecimal.ZERO, null, "<amount> <name>", true, ',', '.');
        NumberSuffixes vnSuffixes = NumberSuffixes.of(Map.of("tr", BigDecimal.valueOf(1_000_000L)), 2);
        assertEquals("1,25tr Dong", vnd.formatShort(new BigDecimal("1250000"), vnSuffixes));
    }
}
