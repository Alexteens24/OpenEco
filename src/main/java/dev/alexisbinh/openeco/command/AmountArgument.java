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

import dev.alexisbinh.openeco.service.AmountBounds;
import dev.alexisbinh.openeco.service.NumberSuffixes;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;

/**
 * Amount parsing shared by {@code /pay} and {@code /eco} so both commands reject exactly the
 * same inputs for exactly the same reasons. Anything that survives this check can still be
 * persisted; anything that does not is reported before it reaches the in-memory balance.
 */
public final class AmountArgument {

    private AmountArgument() {
    }

    /**
     * @param raw       the raw command argument
     * @param allowZero whether zero is acceptable ({@code /eco set} allows it, {@code /pay} does not)
     */
    static AmountParse parse(String raw, boolean allowZero) {
        return parse(raw, allowZero, NumberSuffixes.DEFAULT);
    }

    /**
     * @param raw       the raw command argument
     * @param allowZero whether zero is acceptable ({@code /eco set} allows it, {@code /pay} does not)
     * @param suffixes  configured trailing multipliers (for example {@code k -> 1000}); {@code null} disables suffixes
     */
    public static AmountParse parse(String raw, boolean allowZero, @Nullable NumberSuffixes suffixes) {
        String trimmed = raw.trim();
        NumberSuffixes.Match match = suffixes != null ? suffixes.matchTrailing(trimmed) : null;
        BigDecimal amount;
        if (match != null) {
            String numberPart = match.numberPart();
            if (numberPart.indexOf('e') >= 0 || numberPart.indexOf('E') >= 0) {
                return AmountParse.rejected("invalid-amount", "not a number");
            }
            BigDecimal base;
            try {
                base = new BigDecimal(numberPart);
            } catch (NumberFormatException error) {
                return AmountParse.rejected("invalid-amount", "not a number");
            }
            if (base.precision() > AmountBounds.COLUMN_PRECISION || base.scale() > 18 || base.scale() < -18) {
                return AmountParse.rejected("invalid-amount", "scale or precision out of range");
            }
            amount = base.multiply(match.multiplier());
        } else {
            try {
                amount = new BigDecimal(trimmed);
            } catch (NumberFormatException error) {
                return AmountParse.rejected("invalid-amount", "not a number");
            }
        }

        if (amount.precision() > AmountBounds.COLUMN_PRECISION || amount.scale() > 18 || amount.scale() < -18) {
            return AmountParse.rejected("invalid-amount", "scale or precision out of range");
        }

        try {
            AmountBounds.requirePersistable(amount);
        } catch (IllegalArgumentException error) {
            return AmountParse.rejected("invalid-amount", error.getMessage());
        }

        if (amount.signum() < 0 || (!allowZero && amount.signum() == 0)) {
            return AmountParse.rejected("negative-amount",
                    allowZero ? "must not be negative" : "must be greater than zero");
        }

        return AmountParse.accepted(amount);
    }

    /**
     * Outcome of parsing an amount argument.
     *
     * @param amount     the parsed value, only meaningful when {@link #accepted()}
     * @param messageKey message key to send back when the argument was rejected
     * @param reason     human readable detail shown as {@code <reason>}
     */
    public record AmountParse(BigDecimal amount, String messageKey, String reason) {

        static AmountParse accepted(BigDecimal amount) {
            return new AmountParse(amount, null, null);
        }

        static AmountParse rejected(String messageKey, String reason) {
            return new AmountParse(null, messageKey, reason);
        }

        public boolean accepted() {
            return messageKey == null;
        }
    }
}