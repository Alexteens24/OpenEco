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

import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.ReceivedPayment;
import dev.alexisbinh.openeco.service.LeaderboardExclusions;
import dev.alexisbinh.openeco.service.LeaderboardView;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.AccountStateOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.CurrencyConversionRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.CurrencyConversionResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.DirectTransferOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.DirectTransferRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.OptimisticBatchResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.PayOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.PayRequest;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface AccountRepository extends TransactionRepository {

    @FunctionalInterface
    interface AccountBatchConsumer {
        void accept(List<AccountRecord> records) throws SQLException;
    }

    void loadBatches(int batchSize, AccountBatchConsumer consumer) throws SQLException;

    default List<AccountRecord> loadAll() throws SQLException {
        java.util.ArrayList<AccountRecord> records = new java.util.ArrayList<>();
        loadBatches(500, records::addAll);
        return records;
    }

    Optional<AccountRecord> loadAccount(UUID id) throws SQLException;

    default Optional<AccountRecord> loadAccountByName(String normalizedName) throws SQLException {
        String lookup = normalizedName.trim().toLowerCase(java.util.Locale.ROOT);
        return loadAll().stream()
                .filter(record -> record.getLastKnownName().toLowerCase(java.util.Locale.ROOT).equals(lookup))
                .findFirst();
    }

    default Map<UUID, String> loadNameMap() throws SQLException {
        java.util.LinkedHashMap<UUID, String> result = new java.util.LinkedHashMap<>();
        for (AccountRecord record : loadAll()) {
            if (!record.isSystemAccount()) result.put(record.getId(), record.getLastKnownName());
        }
        return Map.copyOf(result);
    }

    default Map<UUID, String> loadNames(Collection<UUID> accountIds) throws SQLException {
        java.util.LinkedHashMap<UUID, String> result = new java.util.LinkedHashMap<>();
        for (UUID accountId : accountIds) {
            loadAccount(accountId).ifPresent(record -> result.put(accountId, record.getLastKnownName()));
        }
        return Map.copyOf(result);
    }

    /** Highest {@code transactions.id} currently stored, or {@code 0} when the table is empty. */
    default long loadMaxTransactionId() throws SQLException {
        return 0L;
    }

    /**
     * Loads {@code PAY_RECEIVED} rows for the given recipients with {@code id > afterId}, ordered by
     * id. The id alone decides whether a row is new: timestamps come from each backend's own clock
     * and are not comparable between backends.
     */
    default List<ReceivedPayment> loadReceivedPaymentsAfter(Collection<UUID> targetIds, long afterId)
            throws SQLException {
        return List.of();
    }

    default Map<UUID, Long> loadVersions(Collection<UUID> accountIds) throws SQLException {
        java.util.LinkedHashMap<UUID, Long> versions = new java.util.LinkedHashMap<>();
        for (UUID accountId : accountIds) {
            loadAccount(accountId).ifPresent(record -> versions.put(accountId, record.getVersion()));
        }
        return Map.copyOf(versions);
    }

    default List<AccountRecord> loadAccounts(Collection<UUID> accountIds) throws SQLException {
        java.util.ArrayList<AccountRecord> records = new java.util.ArrayList<>();
        for (UUID accountId : accountIds) {
            loadAccount(accountId).ifPresent(records::add);
        }
        return List.copyOf(records);
    }

    default int countAccounts() throws SQLException {
        int count = 0;
        for (AccountRecord record : loadAll()) {
            if (!record.isSystemAccount()) count++;
        }
        return count;
    }

    default BigDecimal sumBalances(String currencyId, boolean includeSystemAccounts) throws SQLException {
        BigDecimal total = BigDecimal.ZERO;
        for (AccountRecord record : loadAll()) {
            if (includeSystemAccounts || !record.isSystemAccount()) {
                total = total.add(record.getBalance(currencyId));
            }
        }
        return total;
    }

    /** @return the stored {@code last_seen} timestamp in millis, or {@code 0} when unknown */
    default long loadLastSeen(UUID accountId) throws SQLException {
        return 0L;
    }

    /** Records the timestamp only when it moves forward. */
    default boolean updateLastSeen(UUID accountId, long timestampMs) throws SQLException {
        return false;
    }

    default boolean isNameClaimedByAnother(UUID accountId, String normalizedName) throws SQLException {
        return loadAccountByName(normalizedName).filter(record -> !record.getId().equals(accountId)).isPresent();
    }

    default boolean insertAccount(AccountRecord record) throws SQLException {
        if (loadAccount(record.getId()).isPresent()
                || isNameClaimedByAnother(record.getId(), record.getLastKnownName())) return false;
        upsertBatch(List.of(record));
        return true;
    }

    default boolean renameAccount(UUID accountId, String newName, long updatedAt) throws SQLException {
        Optional<AccountRecord> existing = loadAccount(accountId);
        if (existing.isEmpty() || isNameClaimedByAnother(accountId, newName)) return false;
        AccountRecord record = existing.get();
        record.setLastKnownName(newName);
        upsertBatch(List.of(record.snapshot()));
        return true;
    }

    default LeaderboardView loadLeaderboardPage(String currencyId, int offset, int limit) throws SQLException {
        return loadLeaderboardPage(currencyId, offset, limit, LeaderboardExclusions.EMPTY);
    }

    default LeaderboardView loadLeaderboardPage(String currencyId, int offset, int limit,
                                                LeaderboardExclusions exclusions) throws SQLException {
        List<AccountRecord> records = new java.util.ArrayList<>();
        for (AccountRecord record : loadAll()) {
            if (!record.isSystemAccount()
                    && !exclusions.excludes(record.getId(), record.getLastKnownName())) {
                records.add(record);
            }
        }
        records.sort(java.util.Comparator
                .comparing((AccountRecord record) -> record.getBalance(currencyId)).reversed()
                .thenComparing(AccountRecord::getLastKnownName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(AccountRecord::getId));
        int from = Math.min(Math.max(0, offset), records.size());
        int to = Math.min(records.size(), from + Math.max(0, limit));
        List<dev.alexisbinh.openeco.service.LeaderboardEntry> entries = records.subList(from, to).stream()
                .map(record -> new dev.alexisbinh.openeco.service.LeaderboardEntry(
                        record.getId(), record.getLastKnownName(), record.getBalance(currencyId)))
                .toList();
        return new LeaderboardView(records.size(), entries);
    }

    default int loadLeaderboardRank(String currencyId, UUID accountId) throws SQLException {
        return loadLeaderboardRank(currencyId, accountId, LeaderboardExclusions.EMPTY);
    }

    default int loadLeaderboardRank(String currencyId, UUID accountId,
                                    LeaderboardExclusions exclusions) throws SQLException {
        List<AccountRecord> records = new java.util.ArrayList<>();
        for (AccountRecord record : loadAll()) {
            if (!record.isSystemAccount()
                    && !exclusions.excludes(record.getId(), record.getLastKnownName())) {
                records.add(record);
            }
        }
        records.sort(java.util.Comparator
                .comparing((AccountRecord record) -> record.getBalance(currencyId)).reversed()
                .thenComparing(AccountRecord::getLastKnownName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(AccountRecord::getId));
        for (int i = 0; i < records.size(); i++) {
            if (records.get(i).getId().equals(accountId)) return i + 1;
        }
        return -1;
    }

    void upsertBatch(Collection<AccountRecord> records) throws SQLException;

    default OptimisticBatchResult upsertBatchOptimistic(Collection<AccountRecord> records) throws SQLException {
        throw new UnsupportedOperationException("Optimistic batch upserts are not supported by this repository");
    }

    default BalanceMutationResult executeBalanceMutation(BalanceMutationRequest request) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default CurrencyConversionResult executeCurrencyConversion(CurrencyConversionRequest request) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default DirectTransferOutcome executeDirectTransfer(DirectTransferRequest request) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default PayOutcome executePay(PayRequest request) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default AccountStateOutcome executeSetFrozen(UUID accountId, boolean frozen, long timestampMs) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default AccountStateOutcome executeSetPayBlocked(UUID accountId, boolean payBlocked, long timestampMs) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default AccountStateOutcome executeRename(UUID accountId, String newName, boolean allowSystemAccount,
                                              long timestampMs) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    default dev.alexisbinh.openeco.api.CurrencyAuditReport auditCurrencyIds(String oldId, String newId)
            throws SQLException {
        throw new UnsupportedOperationException("Currency audit is unavailable");
    }

    default AccountStateOutcome executeDelete(UUID accountId, boolean allowSystemAccount,
                                              AccountRecord expected) throws SQLException {
        if (expected != null) throw new UnsupportedOperationException("Guarded delete unavailable");
        return executeDelete(accountId, allowSystemAccount);
    }

    default AccountStateOutcome executeDelete(UUID accountId, boolean allowSystemAccount) throws SQLException {
        throw new UnsupportedOperationException("DB-authoritative mutations are not supported by this repository");
    }

    void delete(UUID accountId) throws SQLException;

    void close() throws SQLException;
}
