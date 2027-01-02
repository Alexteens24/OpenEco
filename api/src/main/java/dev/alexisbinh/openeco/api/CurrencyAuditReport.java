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
import java.util.List;
import java.util.UUID;

/** Read-only inventory of persisted currency ids before a maintenance migration. */
public record CurrencyAuditReport(CurrencyStats oldCurrency, CurrencyStats newCurrency, long conflictingAccounts,
                                  List<UUID> conflictSample, long legacyHistoryRows) {
    public CurrencyAuditReport {
        conflictSample = List.copyOf(conflictSample);
    }

    public record CurrencyStats(String id, long accounts, long balanceRows, BigDecimal totalBalance,
                                long historyRows, long nonCanonicalBalanceRows) {}
}
