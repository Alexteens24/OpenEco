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

import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;

/**
 * Preflight result for a transfer without mutating state.
 */
public record TransferPreviewResult(
        Status status,
        BigDecimal sent,
        BigDecimal received,
        BigDecimal tax,
        long cooldownRemainingMs,
        @Nullable BigDecimal minimumAmount
) {

    public enum Status {
        ALLOWED,
        UNKNOWN_CURRENCY,
        COOLDOWN,
        INSUFFICIENT_FUNDS,
        ACCOUNT_NOT_FOUND,
        BALANCE_LIMIT,
        PAY_DISABLED,
        TOO_HIGH,
        TOO_LOW,
        INVALID_AMOUNT,
        SELF_TRANSFER,
        FROZEN,
        RECEIVER_BLOCKED,
        ZERO_RECEIVED
    }

    public boolean isAllowed() {
        return status == Status.ALLOWED;
    }

    public boolean hasMinimumAmount() {
        return status == Status.TOO_LOW && minimumAmount != null;
    }
}