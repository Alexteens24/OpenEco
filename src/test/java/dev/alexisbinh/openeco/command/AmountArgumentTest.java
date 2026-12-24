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

import dev.alexisbinh.openeco.service.NumberSuffixes;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmountArgumentTest {

    @Test
    void parsesDefaultAndCustomSuffixesCaseInsensitively() {
        assertEquals(0, new BigDecimal("1500").compareTo(AmountArgument.parse("1.5k", false).amount()));
        assertEquals(0, new BigDecimal("2000000").compareTo(AmountArgument.parse("2M", false).amount()));
        assertEquals(0, new BigDecimal("250000000").compareTo(AmountArgument.parse("0.25b", false).amount()));
        assertEquals(0, new BigDecimal("1000000000000").compareTo(AmountArgument.parse("1T", false).amount()));

        NumberSuffixes custom = NumberSuffixes.of(Map.of(
                "tr", BigDecimal.valueOf(1_000_000L),
                "t", BigDecimal.valueOf(1_000_000_000_000L)), 1);
        assertEquals(0, new BigDecimal("1500000").compareTo(AmountArgument.parse("1.5TR", false, custom).amount()));
    }

    @Test
    void rejectsSuffixesWhenDisabledAndRejectsMalformedOrExtremeInputs() {
        assertFalse(AmountArgument.parse("10k", false, NumberSuffixes.EMPTY).accepted());
        assertFalse(AmountArgument.parse("10k", false, null).accepted());

        for (String bad : new String[]{"1kk", "1x", "k", "1e999999k", "999999999999t", "1.5 k"}) {
            AmountArgument.AmountParse parsed = AmountArgument.parse(bad, false);
            assertFalse(parsed.accepted(), bad + " must be rejected");
            assertEquals("invalid-amount", parsed.messageKey(), bad);
        }

        assertEquals("negative-amount", AmountArgument.parse("-5k", false).messageKey());
        assertEquals("negative-amount", AmountArgument.parse("0k", false).messageKey());
        assertTrue(AmountArgument.parse("0k", true).accepted());
    }
}
