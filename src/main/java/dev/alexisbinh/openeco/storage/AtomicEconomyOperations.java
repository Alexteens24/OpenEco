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

package dev.alexisbinh.openeco.storage;

import dev.alexisbinh.openeco.model.TransactionType;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Request and result contracts for DB-authoritative transactional operations in
 * {@link AccountRepository}.
 */
public final class AtomicEconomyOperations {

    private AtomicEconomyOperations() {}

    public enum BalanceMutationKind {
        DEPOSIT,
        WITHDRAW,
        SET,
        RESET
    }

    public enum Status {
        SUCCESS,
        ACCOUNT_NOT_FOUND,
        FROZEN,
        RECEIVER_BLOCKED,
        PROTECTED,
        INSUFFICIENT_FUNDS,
        BALANCE_LIMIT,
        COOLDOWN,
        NAME_IN_USE,
        UNCHANGED,
        CONFLICT
    }

    public record OptimisticBatchResult(
            Map<UUID, Long> committedVersions,
            Set<UUID> conflictedIds
    ) {}

    public record BalanceMutationRequest(
            UUID accountId,
            String currencyId,
            BalanceMutationKind kind,
            BigDecimal amount,
            @Nullable BigDecimal maxBalance,
            TransactionType transactionType,
            @Nullable String source,
            @Nullable String note,
            @Nullable String expectedName,
            long timestampMs
    ) {
        public BalanceMutationRequest(UUID accountId, String currencyId, BalanceMutationKind kind, BigDecimal amount,
                                      @Nullable BigDecimal maxBalance, TransactionType transactionType,
                                      @Nullable String source, long timestampMs) {
            this(accountId, currencyId, kind, amount, maxBalance, transactionType, source, null, null, timestampMs);
        }
    }

    public record BalanceMutationResult(
            Status status,
            BigDecimal amount,
            BigDecimal before,
            BigDecimal after,
            long newVersion,
            long updatedAt
    ) {
        public boolean isSuccess() {
            return status == Status.SUCCESS;
        }
    }

    public record CurrencyConversionRequest(
            UUID accountId,
            String fromCurrencyId,
            String toCurrencyId,
            BigDecimal debited,
            BigDecimal credited,
            @Nullable BigDecimal toMaxBalance,
            long timestampMs
    ) {}

    public record CurrencyConversionResult(
            Status status,
            BigDecimal fromBefore,
            BigDecimal fromAfter,
            BigDecimal toBefore,
            BigDecimal toAfter,
            long newVersion,
            long updatedAt
    ) {
        public boolean isSuccess() {
            return status == Status.SUCCESS;
        }
    }

    public record DirectTransferRequest(
            UUID fromId,
            UUID toId,
            String currencyId,
            BigDecimal amount,
            @Nullable BigDecimal toMaxBalance,
            long timestampMs
    ) {}

    public record DirectTransferOutcome(
            Status status,
            BigDecimal fromBefore,
            BigDecimal fromAfter,
            BigDecimal toBefore,
            BigDecimal toAfter,
            long fromNewVersion,
            long toNewVersion,
            long updatedAt
    ) {
        public boolean isSuccess() {
            return status == Status.SUCCESS;
        }
    }

    public record PayRequest(
            UUID fromId,
            UUID toId,
            @Nullable UUID treasuryId,
            String currencyId,
            BigDecimal amount,
            BigDecimal received,
            BigDecimal tax,
            @Nullable BigDecimal maxBalance,
            long timestampMs,
            boolean bypassPayToggle,
            @Nullable String expectedRecipientName
    ) {}

    public record PayOutcome(
            Status status,
            BigDecimal fromBefore,
            BigDecimal fromAfter,
            BigDecimal toBefore,
            BigDecimal toAfter,
            long fromNewVersion,
            long toNewVersion,
            boolean treasuryCredited,
            @Nullable BigDecimal treasuryBefore,
            @Nullable BigDecimal treasuryAfter,
            long treasuryNewVersion,
            long updatedAt,
            long receivedTransactionId
    ) {
        /** Outcome without a known history id for the recipient's {@code PAY_RECEIVED} row. */
        public PayOutcome(Status status, BigDecimal fromBefore, BigDecimal fromAfter, BigDecimal toBefore,
                          BigDecimal toAfter, long fromNewVersion, long toNewVersion, boolean treasuryCredited,
                          @Nullable BigDecimal treasuryBefore, @Nullable BigDecimal treasuryAfter,
                          long treasuryNewVersion, long updatedAt) {
            this(status, fromBefore, fromAfter, toBefore, toAfter, fromNewVersion, toNewVersion,
                    treasuryCredited, treasuryBefore, treasuryAfter, treasuryNewVersion, updatedAt, 0L);
        }

        public boolean isSuccess() {
            return status == Status.SUCCESS;
        }
    }

    public record AccountStateOutcome(
            Status status,
            long newVersion,
            long updatedAt
    ) {
        public boolean isSuccess() {
            return status == Status.SUCCESS;
        }
    }
}
