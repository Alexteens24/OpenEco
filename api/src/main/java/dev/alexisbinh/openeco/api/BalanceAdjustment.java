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

package dev.alexisbinh.openeco.api;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/** A balance change whose metadata belongs to the resulting history entry. */
public record BalanceAdjustment(Operation operation, UUID accountId, String currencyId, BigDecimal amount,
                                TransactionMetadata metadata) {
    public enum Operation { GIVE, TAKE, SET, RESET }

    public BalanceAdjustment {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(currencyId);
        Objects.requireNonNull(metadata);
        if (operation == Operation.RESET ? amount != null
                : amount == null || amount.signum() < 0 || amount.signum() == 0 && operation != Operation.SET) {
            throw new IllegalArgumentException("Invalid amount for " + operation);
        }
    }
}
