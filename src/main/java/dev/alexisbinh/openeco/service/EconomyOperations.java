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

import dev.alexisbinh.openeco.api.BalanceCheckResult;
import dev.alexisbinh.openeco.api.ExchangeResult;
import dev.alexisbinh.openeco.api.TransferCheckResult;
import dev.alexisbinh.openeco.api.TransferPreviewResult;
import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.event.BalanceChangedEvent;
import dev.alexisbinh.openeco.event.PayCompletedEvent;
import dev.alexisbinh.openeco.event.PayEvent;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.DirectTransferResult;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.EconomyOperationResponse.FailureReason;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class EconomyOperations {

    private final AccountRegistry accountRegistry;
    private final Supplier<EconomyConfigSnapshot> configSupplier;
    private final Map<UUID, Long> lastPayTime;
    private final Consumer<TransactionEntry> transactionLogger;
    private final EventDispatcher eventDispatcher;
    private final Consumer<String> leaderboardDirtyMarker;
    private final Function<UUID, AccountLease> accountLoader;

    EconomyOperations(AccountRegistry accountRegistry,
                      Supplier<EconomyConfigSnapshot> configSupplier,
                      Map<UUID, Long> lastPayTime,
                      Consumer<TransactionEntry> transactionLogger,
                      EventDispatcher eventDispatcher,
                      Consumer<String> leaderboardDirtyMarker,
                      Function<UUID, AccountLease> accountLoader) {
        this.accountRegistry = accountRegistry;
        this.configSupplier = configSupplier;
        this.lastPayTime = lastPayTime;
        this.transactionLogger = transactionLogger;
        this.eventDispatcher = eventDispatcher;
        this.leaderboardDirtyMarker = leaderboardDirtyMarker;
        this.accountLoader = accountLoader;
    }

    BalanceCheckResult canDeposit(UUID id, BigDecimal amount) {
        return canDeposit(id, defaultCurrencyId(), amount);
    }

    BalanceCheckResult canDeposit(UUID id, String currencyId, BigDecimal amount) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return new BalanceCheckResult(BalanceCheckResult.Status.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }

        BigDecimal scaled = scaleIfPersistable(amount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return new BalanceCheckResult(BalanceCheckResult.Status.INVALID_AMOUNT,
                    scaledOrZero(scaled), BigDecimal.ZERO, BigDecimal.ZERO);
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return new BalanceCheckResult(BalanceCheckResult.Status.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, BigDecimal.ZERO);
            }
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) {
                    return new BalanceCheckResult(BalanceCheckResult.Status.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, BigDecimal.ZERO);
                }
                BigDecimal before = record.getBalance(currency.id());
                if (record.isFrozen()) {
                    return new BalanceCheckResult(BalanceCheckResult.Status.FROZEN, scaled, before, before);
                }

                BigDecimal newBalance = before.add(scaled);
                if (exceedsBalanceLimit(newBalance, currency)) {
                    return new BalanceCheckResult(BalanceCheckResult.Status.BALANCE_LIMIT, scaled, before, before);
                }
                return new BalanceCheckResult(BalanceCheckResult.Status.ALLOWED, scaled, before, newBalance);
            }
        }
    }

    BalanceCheckResult canWithdraw(UUID id, BigDecimal amount) {
        return canWithdraw(id, defaultCurrencyId(), amount);
    }

    BalanceCheckResult canWithdraw(UUID id, String currencyId, BigDecimal amount) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return new BalanceCheckResult(BalanceCheckResult.Status.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }

        BigDecimal scaled = scaleIfPersistable(amount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return new BalanceCheckResult(BalanceCheckResult.Status.INVALID_AMOUNT,
                    scaledOrZero(scaled), BigDecimal.ZERO, BigDecimal.ZERO);
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return new BalanceCheckResult(BalanceCheckResult.Status.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, BigDecimal.ZERO);
            }
            AccountRecord record = lease.record();
            synchronized (record) {
                if (!accountRegistry.isLive(id, record)) {
                    return new BalanceCheckResult(BalanceCheckResult.Status.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, BigDecimal.ZERO);
                }
                BigDecimal before = record.getBalance(currency.id());
                if (record.isFrozen()) {
                    return new BalanceCheckResult(BalanceCheckResult.Status.FROZEN, scaled, before, before);
                }
                if (before.compareTo(scaled) < 0) {
                    return new BalanceCheckResult(BalanceCheckResult.Status.INSUFFICIENT_FUNDS, scaled, before, before);
                }
                return new BalanceCheckResult(BalanceCheckResult.Status.ALLOWED, scaled, before, before.subtract(scaled));
            }
        }
    }

    EconomyOperationResponse deposit(UUID id, BigDecimal amount) {
        return deposit(id, defaultCurrencyId(), amount);
    }

    EconomyOperationResponse deposit(UUID id, String currencyId, BigDecimal amount) {
        return deposit(id, currencyId, amount, null);
    }

    EconomyOperationResponse deposit(UUID id, String currencyId, BigDecimal amount, String source) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return failure(FailureReason.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, "Unknown currency");
        }

        BigDecimal scaled = scaleIfPersistable(amount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return failure(FailureReason.INVALID_AMOUNT, scaledOrZero(scaled), BigDecimal.ZERO,
                    scaled == null ? "Amount exceeds storage limit" : "Amount must be positive");
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord record = lease.record();
                BalanceChangeEvent event;
                BigDecimal previewBalance;

                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
                    }
                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, scaled, before, "Account is frozen");
                    }

                    previewBalance = before;
                    BigDecimal newBalance = before.add(scaled);
                    if (exceedsBalanceLimit(newBalance, currency)) {
                        return failure(FailureReason.BALANCE_LIMIT, scaled, before, "Balance limit reached");
                    }

                    event = new BalanceChangeEvent(id, before, newBalance, BalanceChangeEvent.Reason.GIVE, currency.id());
                }

                eventDispatcher.dispatch(event);
                if (event.isCancelled()) {
                    return failure(FailureReason.CANCELLED, scaled, previewBalance, "Cancelled by plugin");
                }

                BalanceChangedEvent completedEvent;
                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
                    }

                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, scaled, before, "Account is frozen");
                    }
                    BigDecimal newBalance = before.add(scaled);
                    if (exceedsBalanceLimit(newBalance, currency)) {
                        return failure(FailureReason.BALANCE_LIMIT, scaled, before, "Balance limit reached");
                    }

                    record.setBalance(currency.id(), newBalance);
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.GIVE, null, id, scaled, before, newBalance, System.currentTimeMillis(),
                            source, null, currency.id()));
                    completedEvent = new BalanceChangedEvent(id, before, newBalance, BalanceChangeEvent.Reason.GIVE, currency.id());
                }
                eventDispatcher.dispatchNotification(completedEvent);
                leaderboardDirtyMarker.accept(currency.id());
                return success(scaled, completedEvent.getNewBalance());
            });
        }
    }

    EconomyOperationResponse withdraw(UUID id, BigDecimal amount) {
        return withdraw(id, defaultCurrencyId(), amount);
    }

    EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount) {
        return withdraw(id, currencyId, amount, null);
    }

    EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount, String source) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return failure(FailureReason.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, "Unknown currency");
        }

        BigDecimal scaled = scaleIfPersistable(amount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return failure(FailureReason.INVALID_AMOUNT, scaledOrZero(scaled), BigDecimal.ZERO,
                    scaled == null ? "Amount exceeds storage limit" : "Amount must be positive");
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord record = lease.record();
                BalanceChangeEvent event;
                BigDecimal previewBalance;

                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
                    }
                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, scaled, before, "Account is frozen");
                    }
                    previewBalance = before;
                    if (before.compareTo(scaled) < 0) {
                        return failure(FailureReason.INSUFFICIENT_FUNDS, scaled, before, "Insufficient funds");
                    }

                    BigDecimal newBalance = before.subtract(scaled);
                    event = new BalanceChangeEvent(id, before, newBalance, BalanceChangeEvent.Reason.TAKE, currency.id());
                }

                eventDispatcher.dispatch(event);
                if (event.isCancelled()) {
                    return failure(FailureReason.CANCELLED, scaled, previewBalance, "Cancelled by plugin");
                }

                BalanceChangedEvent completedEvent;
                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
                    }
                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, scaled, before, "Account is frozen");
                    }
                    if (before.compareTo(scaled) < 0) {
                        return failure(FailureReason.INSUFFICIENT_FUNDS, scaled, before, "Insufficient funds");
                    }

                    BigDecimal newBalance = before.subtract(scaled);

                    record.setBalance(currency.id(), newBalance);
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.TAKE, null, id, scaled, before, newBalance, System.currentTimeMillis(), source, null, currency.id()));
                    completedEvent = new BalanceChangedEvent(id, before, newBalance, BalanceChangeEvent.Reason.TAKE, currency.id());
                }
                eventDispatcher.dispatchNotification(completedEvent);
                leaderboardDirtyMarker.accept(currency.id());
                return success(scaled, completedEvent.getNewBalance());
            });
        }
    }

    EconomyOperationResponse set(UUID id, BigDecimal amount) {
        return set(id, defaultCurrencyId(), amount);
    }

    EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount) {
        return set(id, currencyId, amount, null);
    }

    EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount, String source) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) < 0) {
            return failure(FailureReason.INVALID_AMOUNT, amount != null ? amount : BigDecimal.ZERO,
                    BigDecimal.ZERO, "Amount cannot be negative");
        }

        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return failure(FailureReason.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, "Unknown currency");
        }

        BigDecimal scaled = scaleIfPersistable(amount, currency);
        if (scaled == null) {
            return failure(FailureReason.BALANCE_LIMIT, BigDecimal.ZERO, BigDecimal.ZERO, "Balance limit reached");
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord record = lease.record();
                BalanceChangeEvent event;
                BigDecimal previewBalance;

                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
                    }

                    BigDecimal before = record.getBalance(currency.id());
                    previewBalance = before;
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, scaled, before, "Account is frozen");
                    }
                    if (exceedsBalanceLimit(scaled, currency)) {
                        return failure(FailureReason.BALANCE_LIMIT, scaled, before, "Balance limit reached");
                    }

                    event = new BalanceChangeEvent(id, before, scaled, BalanceChangeEvent.Reason.SET, currency.id());
                }

                eventDispatcher.dispatch(event);
                if (event.isCancelled()) {
                    return failure(FailureReason.CANCELLED, scaled, previewBalance, "Cancelled by plugin");
                }

                BalanceChangedEvent completedEvent;
                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, scaled, BigDecimal.ZERO, "Account not found");
                    }

                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, scaled, before, "Account is frozen");
                    }
                    if (exceedsBalanceLimit(scaled, currency)) {
                        return failure(FailureReason.BALANCE_LIMIT, scaled, before, "Balance limit reached");
                    }

                    record.setBalance(currency.id(), scaled);
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.SET, null, id, scaled, before, scaled, System.currentTimeMillis(), source, null, currency.id()));
                    completedEvent = new BalanceChangedEvent(id, before, scaled, BalanceChangeEvent.Reason.SET, currency.id());
                }
                eventDispatcher.dispatchNotification(completedEvent);
                leaderboardDirtyMarker.accept(currency.id());
                return success(scaled, completedEvent.getNewBalance());
            });
        }
    }

    EconomyOperationResponse reset(UUID id) {
        return reset(id, defaultCurrencyId());
    }

    EconomyOperationResponse reset(UUID id, String currencyId) {
        return reset(id, currencyId, null);
    }

    EconomyOperationResponse reset(UUID id, String currencyId, String source) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return failure(FailureReason.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, "Unknown currency");
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return failure(FailureReason.ACCOUNT_NOT_FOUND, BigDecimal.ZERO, BigDecimal.ZERO, "Account not found");
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord record = lease.record();
                BigDecimal startingBalance = currency.startingBalance();
                BalanceChangeEvent event;
                BigDecimal previewBalance;

                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, BigDecimal.ZERO, BigDecimal.ZERO, "Account not found");
                    }

                    BigDecimal before = record.getBalance(currency.id());
                    previewBalance = before;
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, BigDecimal.ZERO, before, "Account is frozen");
                    }
                    event = new BalanceChangeEvent(id, before, startingBalance, BalanceChangeEvent.Reason.RESET, currency.id());
                }

                eventDispatcher.dispatch(event);
                if (event.isCancelled()) {
                    return failure(FailureReason.CANCELLED, BigDecimal.ZERO, previewBalance, "Cancelled by plugin");
                }

                BalanceChangedEvent completedEvent;
                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, BigDecimal.ZERO, BigDecimal.ZERO, "Account not found");
                    }

                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, BigDecimal.ZERO, before, "Account is frozen");
                    }
                    record.setBalance(currency.id(), startingBalance);
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.RESET, null, id, startingBalance, before, startingBalance,
                            System.currentTimeMillis(), source, null, currency.id()));
                    completedEvent = new BalanceChangedEvent(id, before, startingBalance, BalanceChangeEvent.Reason.RESET, currency.id());
                }
                eventDispatcher.dispatchNotification(completedEvent);
                leaderboardDirtyMarker.accept(currency.id());
                return success(startingBalance, completedEvent.getNewBalance());
            });
        }
    }

    TransferCheckResult canTransfer(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return canTransfer(fromId, toId, defaultCurrencyId(), rawAmount);
    }

    TransferCheckResult canTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return new TransferCheckResult(TransferCheckResult.Status.UNKNOWN_CURRENCY, BigDecimal.ZERO);
        }

        BigDecimal scaled = scaleIfPersistable(rawAmount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return new TransferCheckResult(TransferCheckResult.Status.INVALID_AMOUNT, scaledOrZero(scaled));
        }
        if (fromId.equals(toId)) {
            return new TransferCheckResult(TransferCheckResult.Status.SELF_TRANSFER, scaled);
        }

        try (LeasedAccounts accounts = requireAccounts(fromId, toId)) {
            if (accounts == null) {
                return new TransferCheckResult(TransferCheckResult.Status.ACCOUNT_NOT_FOUND, scaled);
            }
            AccountRecord fromRecord = accounts.from();
            AccountRecord toRecord = accounts.to();

            BigDecimal tax = computeTax(scaled, currentConfig, currency);
            BigDecimal received = scaled.subtract(tax);

        boolean fromFirst = fromId.compareTo(toId) < 0;
        AccountRecord first = fromFirst ? fromRecord : toRecord;
        AccountRecord second = fromFirst ? toRecord : fromRecord;

            synchronized (first) {
                synchronized (second) {
                if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)) {
                    return new TransferCheckResult(TransferCheckResult.Status.ACCOUNT_NOT_FOUND, scaled);
                }
                if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                    return new TransferCheckResult(TransferCheckResult.Status.FROZEN, scaled);
                }
                if (fromRecord.getBalance(currency.id()).compareTo(scaled) < 0) {
                    return new TransferCheckResult(TransferCheckResult.Status.INSUFFICIENT_FUNDS, scaled);
                }
                BigDecimal toAfter = toRecord.getBalance(currency.id()).add(received);
                if (exceedsBalanceLimit(toAfter, currency)) {
                    return new TransferCheckResult(TransferCheckResult.Status.BALANCE_LIMIT, scaled);
                }
                return new TransferCheckResult(TransferCheckResult.Status.ALLOWED, scaled);
                }
            }
        }
    }

    TransferPreviewResult previewTransfer(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return previewTransfer(fromId, toId, defaultCurrencyId(), rawAmount);
    }

    TransferPreviewResult previewTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return new TransferPreviewResult(
                    TransferPreviewResult.Status.UNKNOWN_CURRENCY,
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    0,
                    null);
        }

        BigDecimal scaled = scaleIfPersistable(rawAmount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return new TransferPreviewResult(
                    TransferPreviewResult.Status.INVALID_AMOUNT,
                    scaledOrZero(scaled),
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    0,
                    null);
        }

        if (fromId.equals(toId)) {
            return new TransferPreviewResult(
                    TransferPreviewResult.Status.SELF_TRANSFER,
                    scaled,
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    0,
                    null);
        }

        BigDecimal tax = computeTax(scaled, currentConfig, currency);
        BigDecimal received = scaled.subtract(tax);

        if (currentConfig.payCooldownMs() > 0) {
            long last = lastPayTime.getOrDefault(fromId, 0L);
            long remaining = currentConfig.payCooldownMs() - (System.currentTimeMillis() - last);
            if (remaining > 0) {
                return new TransferPreviewResult(
                        TransferPreviewResult.Status.COOLDOWN,
                        scaled,
                        received,
                        tax,
                        remaining,
                        null);
            }
        }

        BigDecimal minimumAmount = scaledMinimumAmount(currentConfig, currency);
        if (minimumAmount != null && scaled.compareTo(minimumAmount) < 0) {
            return new TransferPreviewResult(
                    TransferPreviewResult.Status.TOO_LOW,
                    scaled,
                    received,
                    tax,
                    0,
                    minimumAmount);
        }

        try (LeasedAccounts accounts = requireAccounts(fromId, toId)) {
            if (accounts == null) {
                return new TransferPreviewResult(
                        TransferPreviewResult.Status.ACCOUNT_NOT_FOUND,
                        scaled,
                        received,
                        tax,
                        0,
                        null);
            }
            AccountRecord fromRecord = accounts.from();
            AccountRecord toRecord = accounts.to();

        boolean fromFirst = fromId.compareTo(toId) < 0;
        AccountRecord first = fromFirst ? fromRecord : toRecord;
        AccountRecord second = fromFirst ? toRecord : fromRecord;

            synchronized (first) {
                synchronized (second) {
                if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)) {
                    return new TransferPreviewResult(
                            TransferPreviewResult.Status.ACCOUNT_NOT_FOUND,
                            scaled,
                            received,
                            tax,
                            0,
                            null);
                }

                if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                    return new TransferPreviewResult(
                            TransferPreviewResult.Status.FROZEN,
                            scaled,
                            received,
                            tax,
                            0,
                            null);
                }

                if (fromRecord.getBalance(currency.id()).compareTo(scaled) < 0) {
                    return new TransferPreviewResult(
                            TransferPreviewResult.Status.INSUFFICIENT_FUNDS,
                            scaled,
                            received,
                            tax,
                            0,
                            null);
                }

                BigDecimal toAfter = toRecord.getBalance(currency.id()).add(received);
                if (exceedsBalanceLimit(toAfter, currency)) {
                    return new TransferPreviewResult(
                            TransferPreviewResult.Status.BALANCE_LIMIT,
                            scaled,
                            received,
                            tax,
                            0,
                            null);
                }

                return new TransferPreviewResult(
                        TransferPreviewResult.Status.ALLOWED,
                        scaled,
                        received,
                        tax,
                        0,
                        null);
                }
            }
        }
    }

    DirectTransferResult directTransfer(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return directTransfer(fromId, toId, defaultCurrencyId(), rawAmount);
    }

    DirectTransferResult directTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return DirectTransferResult.failure(DirectTransferResult.Status.UNKNOWN_CURRENCY, BigDecimal.ZERO, "Unknown currency");
        }

        BigDecimal scaled = scaleIfPersistable(rawAmount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return DirectTransferResult.failure(DirectTransferResult.Status.INVALID_AMOUNT,
                    scaledOrZero(scaled),
                    scaled == null ? "Amount exceeds storage limit" : "Amount must be positive");
        }
        if (fromId.equals(toId)) {
            return DirectTransferResult.failure(DirectTransferResult.Status.SELF_TRANSFER, scaled, "Cannot transfer to self");
        }

        try (LeasedAccounts accounts = requireAccounts(fromId, toId)) {
            if (accounts == null) {
                return DirectTransferResult.failure(DirectTransferResult.Status.ACCOUNT_NOT_FOUND, scaled, "Account not found");
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord fromRecord = accounts.from();
                AccountRecord toRecord = accounts.to();
                boolean fromFirst = fromId.compareTo(toId) < 0;
                AccountRecord first = fromFirst ? fromRecord : toRecord;
                AccountRecord second = fromFirst ? toRecord : fromRecord;
                BalanceChangedEvent fromChangedEvent;
                BalanceChangedEvent toChangedEvent;

                synchronized (first) {
                    synchronized (second) {
                        if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.ACCOUNT_NOT_FOUND, scaled, "Account not found");
                        }
                        if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.FROZEN, scaled, "Account is frozen");
                        }

                        BigDecimal fromBefore = fromRecord.getBalance(currency.id());
                        if (fromBefore.compareTo(scaled) < 0) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.INSUFFICIENT_FUNDS, scaled, "Insufficient funds");
                        }

                        BigDecimal toBefore = toRecord.getBalance(currency.id());
                        BigDecimal toAfter = toBefore.add(scaled);
                        if (exceedsBalanceLimit(toAfter, currency)) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.BALANCE_LIMIT, scaled, "Balance limit reached");
                        }

                        // Vault/API transfers must respect the same cancellable veto as the commands.
                        // Without these pre-events, any plugin moving money through the API bypassed
                        // listeners such as the perm-cap enhancement.
                        BalanceChangeEvent fromEvent = new BalanceChangeEvent(fromId, fromBefore, fromBefore.subtract(scaled),
                                BalanceChangeEvent.Reason.PAY_SENT, currency.id());
                        BalanceChangeEvent toEvent = new BalanceChangeEvent(toId, toBefore, toAfter,
                                BalanceChangeEvent.Reason.PAY_RECEIVED, currency.id());
                        eventDispatcher.dispatch(fromEvent);
                        eventDispatcher.dispatch(toEvent);
                        if (fromEvent.isCancelled() || toEvent.isCancelled()) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.CANCELLED, scaled, "Cancelled by plugin");
                        }

                        // Re-checked after the events: a listener may delete or freeze an account
                        // or change balances while it runs, and all must still be honoured.
                        if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.ACCOUNT_NOT_FOUND, scaled, "Account not found");
                        }
                        if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.FROZEN, scaled, "Account is frozen");
                        }
                        fromBefore = fromRecord.getBalance(currency.id());
                        if (fromBefore.compareTo(scaled) < 0) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.INSUFFICIENT_FUNDS, scaled, "Insufficient funds");
                        }
                        BigDecimal fromAfter = fromBefore.subtract(scaled);
                        toBefore = toRecord.getBalance(currency.id());
                        toAfter = toBefore.add(scaled);
                        if (exceedsBalanceLimit(toAfter, currency)) {
                            return DirectTransferResult.failure(DirectTransferResult.Status.BALANCE_LIMIT, scaled, "Balance limit reached");
                        }

                        fromRecord.setBalance(currency.id(), fromAfter);
                        toRecord.setBalance(currency.id(), toAfter);

                        long now = System.currentTimeMillis();
                        transactionLogger.accept(new TransactionEntry(
                                TransactionType.PAY_SENT, toId, fromId, scaled, fromBefore, fromAfter, now, null, null, currency.id()));
                        transactionLogger.accept(new TransactionEntry(
                                TransactionType.PAY_RECEIVED, fromId, toId, scaled, toBefore, toAfter, now, null, null, currency.id()));
                        fromChangedEvent = new BalanceChangedEvent(
                                fromId, fromBefore, fromAfter, BalanceChangeEvent.Reason.PAY_SENT, currency.id());
                        toChangedEvent = new BalanceChangedEvent(
                                toId, toBefore, toAfter, BalanceChangeEvent.Reason.PAY_RECEIVED, currency.id());
                    }
                }
                eventDispatcher.dispatchNotification(fromChangedEvent);
                eventDispatcher.dispatchNotification(toChangedEvent);
                leaderboardDirtyMarker.accept(currency.id());
                return DirectTransferResult.success(scaled, fromChangedEvent.getNewBalance(), toChangedEvent.getNewBalance());
            });
        }
    }

    PayResult pay(UUID fromId, UUID toId, BigDecimal rawAmount) {
        return pay(fromId, toId, defaultCurrencyId(), rawAmount);
    }

    PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return PayResult.unknownCurrency();
        }

        BigDecimal scaled = scaleIfPersistable(rawAmount, currency);
        if (scaled == null || scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return PayResult.invalidAmount();
        }

        if (fromId.equals(toId)) {
            return PayResult.selfTransfer();
        }

        if (currentConfig.payCooldownMs() > 0) {
            long last = lastPayTime.getOrDefault(fromId, 0L);
            long remaining = currentConfig.payCooldownMs() - (System.currentTimeMillis() - last);
            if (remaining > 0) {
                return PayResult.onCooldown(remaining);
            }
            if (last != 0L) {
                lastPayTime.remove(fromId, last);
            }
        }

        BigDecimal minimumAmount = scaledMinimumAmount(currentConfig, currency);
        if (minimumAmount != null && scaled.compareTo(minimumAmount) < 0) {
            return PayResult.tooLow(minimumAmount);
        }

        BigDecimal tax = computeTax(scaled, currentConfig, currency);
        BigDecimal received = scaled.subtract(tax);
        boolean routeTax = tax.signum() > 0
                && currentConfig.taxDestination() == TaxDestination.TREASURY
                && !fromId.equals(AccountService.TREASURY_ACCOUNT_ID)
                && !toId.equals(AccountService.TREASURY_ACCOUNT_ID);

        try (AccountLease treasuryLease = routeTax ? requireLease(AccountService.TREASURY_ACCOUNT_ID) : null;
             LeasedAccounts accounts = requireAccounts(fromId, toId)) {
            if (accounts == null) {
                return PayResult.accountNotFound();
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord fromRecord = accounts.from();
                AccountRecord toRecord = accounts.to();
                AccountRecord treasuryRecord = treasuryLease != null ? treasuryLease.record() : null;

                List<AccountRecord> locks = new ArrayList<>(3);
                locks.add(fromRecord);
                locks.add(toRecord);
                if (treasuryRecord != null && treasuryRecord != fromRecord && treasuryRecord != toRecord) {
                    locks.add(treasuryRecord);
                }

                BigDecimal[] treasuryChange = new BigDecimal[2];
                PayCompletedEvent[] completedEvent = new PayCompletedEvent[1];

                PayResult result = withLocks(locks, () -> {
                    if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)) {
                        return PayResult.accountNotFound();
                    }
                    if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                        return PayResult.frozen();
                    }

                    // Dispatched while all account locks are held. Two concurrent payments to the
                    // same recipient therefore cannot both observe a balance that satisfies a veto
                    // check, which is what happened when this ran before the lock.
                    PayEvent event = new PayEvent(fromId, toId, scaled, tax, received, currency.id());
                    eventDispatcher.dispatch(event);
                    if (event.isCancelled()) {
                        return PayResult.cancelled();
                    }

                    // Re-checked after the event: a listener may delete or freeze an account or
                    // change the balance while it runs, and all must still be honoured.
                    if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)) {
                        return PayResult.accountNotFound();
                    }
                    if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                        return PayResult.frozen();
                    }

                    if (currentConfig.payCooldownMs() > 0) {
                        long last = lastPayTime.getOrDefault(fromId, 0L);
                        long remaining = currentConfig.payCooldownMs() - (System.currentTimeMillis() - last);
                        if (remaining > 0) {
                            return PayResult.onCooldown(remaining);
                        }
                        if (last != 0L) {
                            lastPayTime.remove(fromId, last);
                        }
                    }

                    BigDecimal fromBefore = fromRecord.getBalance(currency.id());
                    if (fromBefore.compareTo(scaled) < 0) {
                        return PayResult.insufficientFunds();
                    }

                    BigDecimal fromAfter = fromBefore.subtract(scaled);
                    BigDecimal toBefore = toRecord.getBalance(currency.id());
                    BigDecimal toAfter = toBefore.add(received);

                    if (exceedsBalanceLimit(toAfter, currency)) {
                        return PayResult.balanceLimit();
                    }

                    fromRecord.setBalance(currency.id(), fromAfter);
                    toRecord.setBalance(currency.id(), toAfter);
                    lastPayTime.put(fromId, System.currentTimeMillis());

                    long now = System.currentTimeMillis();
                    transactionLogger.accept(new TransactionEntry(TransactionType.PAY_SENT, toId, fromId, scaled, fromBefore, fromAfter, now, null, null, currency.id()));
                    transactionLogger.accept(new TransactionEntry(TransactionType.PAY_RECEIVED, fromId, toId, received, toBefore, toAfter, now, null, null, currency.id()));

                    // Fail-open: if the treasury is missing, frozen or above its cap, the tax is
                    // burned exactly like the legacy behaviour instead of failing the payment.
                    boolean treasuryLive = treasuryRecord != null
                            && accountRegistry.isLive(AccountService.TREASURY_ACCOUNT_ID, treasuryRecord);
                    if (tax.signum() > 0 && treasuryLive && !treasuryRecord.isFrozen()) {
                        BigDecimal treasuryBefore = treasuryRecord.getBalance(currency.id());
                        BigDecimal treasuryAfter = treasuryBefore.add(tax);
                        if (!exceedsBalanceLimit(treasuryAfter, currency)) {
                            treasuryRecord.setBalance(currency.id(), treasuryAfter);
                            transactionLogger.accept(new TransactionEntry(
                                    TransactionType.TAX,
                                    fromId,
                                    AccountService.TREASURY_ACCOUNT_ID,
                                    tax,
                                    treasuryBefore,
                                    treasuryAfter,
                                    now,
                                    null,
                                    null,
                                    currency.id()));
                            treasuryChange[0] = treasuryBefore;
                            treasuryChange[1] = treasuryAfter;
                        }
                    }

                    completedEvent[0] = new PayCompletedEvent(
                            fromId,
                            toId,
                            scaled,
                            received,
                            tax,
                            fromBefore,
                            fromAfter,
                            toBefore,
                            toAfter,
                            currency.id());
                    return PayResult.success(scaled, received, tax);
                });

                if (!result.isSuccess()) {
                    return result;
                }
                PayCompletedEvent event = completedEvent[0];
                eventDispatcher.dispatchNotification(event);
                eventDispatcher.dispatchNotification(new BalanceChangedEvent(fromId, event.getFromBalanceBefore(),
                        event.getFromBalanceAfter(), BalanceChangeEvent.Reason.PAY_SENT, currency.id()));
                eventDispatcher.dispatchNotification(new BalanceChangedEvent(toId, event.getToBalanceBefore(),
                        event.getToBalanceAfter(), BalanceChangeEvent.Reason.PAY_RECEIVED, currency.id()));
                if (treasuryChange[0] != null) {
                    eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                            AccountService.TREASURY_ACCOUNT_ID, treasuryChange[0], treasuryChange[1],
                            BalanceChangeEvent.Reason.GIVE, currency.id()));
                }
                leaderboardDirtyMarker.accept(currency.id());
                return result;
            });
        }
    }

    private static PayResult withLocks(List<AccountRecord> records, Supplier<PayResult> action) {
        records.sort(Comparator.comparing(AccountRecord::getId));
        return withLocks(records, 0, action);
    }

    private static PayResult withLocks(List<AccountRecord> records, int index, Supplier<PayResult> action) {
        if (index >= records.size()) {
            return action.get();
        }
        synchronized (records.get(index)) {
            return withLocks(records, index + 1, action);
        }
    }

    private static CurrencyDefinition resolveCurrency(EconomyConfigSnapshot config, String currencyId) {
        return config.currencies().find(currencyId).orElse(null);
    }

    private AccountLease requireLease(UUID id) {
        return accountLoader.apply(id);
    }

    private LeasedAccounts requireAccounts(UUID fromId, UUID toId) {
        boolean fromFirst = fromId.compareTo(toId) < 0;
        AccountLease first = requireLease(fromFirst ? fromId : toId);
        if (first == null) return null;
        AccountLease second = requireLease(fromFirst ? toId : fromId);
        if (second == null) {
            first.close();
            return null;
        }
        return fromFirst ? new LeasedAccounts(first, second) : new LeasedAccounts(second, first);
    }

    private record LeasedAccounts(AccountLease fromLease, AccountLease toLease) implements AutoCloseable {
        AccountRecord from() {
            return fromLease.record();
        }

        AccountRecord to() {
            return toLease.record();
        }

        @Override
        public void close() {
            toLease.close();
            fromLease.close();
        }
    }

    private String defaultCurrencyId() {
        return configSupplier.get().currencyId();
    }

    private static BigDecimal scaledMinimumAmount(EconomyConfigSnapshot config, CurrencyDefinition currency) {
        if (config.payMinAmount() == null) {
            return null;
        }
        return config.payMinAmount().setScale(currency.fractionalDigits(), RoundingMode.HALF_UP);
    }

    private static BigDecimal computeTax(BigDecimal scaledAmount, EconomyConfigSnapshot config, CurrencyDefinition currency) {
        return scaledAmount
                .multiply(config.payTaxRate())
                .divide(BigDecimal.valueOf(100), currency.fractionalDigits(), RoundingMode.HALF_UP);
    }

    private static BigDecimal scale(BigDecimal amount, CurrencyDefinition currency) {
        return amount.setScale(currency.fractionalDigits(), RoundingMode.HALF_UP);
    }

    private static BigDecimal scaleIfPersistable(BigDecimal amount, CurrencyDefinition currency) {
        if (!AmountBounds.fitsIntegerBudgetQuick(amount)) {
            return null;
        }
        BigDecimal scaled = scale(amount, currency);
        return AmountBounds.fitsColumn(scaled) ? scaled : null;
    }

    private static BigDecimal scaledOrZero(BigDecimal scaled) {
        return scaled != null ? scaled : BigDecimal.ZERO;
    }

    private static boolean exceedsBalanceLimit(BigDecimal newBalance, CurrencyDefinition currency) {
        return !AmountBounds.fitsColumn(newBalance)
                || (currency.maxBalance() != null && newBalance.compareTo(currency.maxBalance()) > 0);
    }

    private static EconomyOperationResponse success(BigDecimal amount, BigDecimal balance) {
        return new EconomyOperationResponse(amount, balance, EconomyOperationResponse.ResponseType.SUCCESS,
                FailureReason.NONE, "");
    }

    private static EconomyOperationResponse failure(FailureReason reason, BigDecimal amount, BigDecimal balance,
                                                    String message) {
        return new EconomyOperationResponse(amount, balance, EconomyOperationResponse.ResponseType.FAILURE,
                reason, message);
    }

    /**
     * Converts {@code debited} of one currency into {@code credited} of another on a single
     * account, applying both legs together or not at all.
     *
     * <p>This exists because composing {@code withdraw} and {@code deposit} is not equivalent:
     * between the two calls a plugin can veto the deposit, and compensating with a second
     * deposit is itself a deposit that the same listener may reject — at which point the
     * withdrawn amount is gone for good. Holding the account lock across both mutations removes
     * the intermediate state entirely.
     *
     * <p>The caller decides the rate; this method only guarantees that whatever numbers it is
     * given are applied atomically or not at all.
     *
     * @param credited amount that will land in the target currency, already computed by the
     *                 caller from its own rate and fee configuration
     */
    ExchangeResult convertCurrency(UUID id, String fromCurrencyId, String toCurrencyId,
                                   BigDecimal rawDebited, BigDecimal rawCredited) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition from = resolveCurrency(currentConfig, fromCurrencyId);
        CurrencyDefinition to = resolveCurrency(currentConfig, toCurrencyId);
        if (from == null || to == null) {
            return ExchangeResult.failed(ExchangeResult.Status.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        if (from.id().equalsIgnoreCase(to.id())) {
            return ExchangeResult.failed(ExchangeResult.Status.SAME_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO);
        }

        BigDecimal debited = scaleIfPersistable(rawDebited, from);
        BigDecimal credited = scaleIfPersistable(rawCredited, to);
        if (debited == null || credited == null
                || debited.compareTo(BigDecimal.ZERO) <= 0 || credited.compareTo(BigDecimal.ZERO) <= 0) {
            return ExchangeResult.failed(ExchangeResult.Status.INVALID_AMOUNT,
                    scaledOrZero(debited), scaledOrZero(credited));
        }

        try (AccountLease lease = requireLease(id)) {
            if (lease == null) {
                return ExchangeResult.failed(ExchangeResult.Status.ACCOUNT_NOT_FOUND, debited, credited);
            }
            return eventDispatcher.runOnDispatchThread(() -> {
                AccountRecord record = lease.record();

                // Both pre-events are dispatched before anything is written, so a listener that
                // vetoes either leg leaves the account untouched.
                BigDecimal fromBefore;
                BigDecimal toBefore;
                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return ExchangeResult.failed(ExchangeResult.Status.ACCOUNT_NOT_FOUND, debited, credited);
                    }
                    if (record.isFrozen()) {
                        return ExchangeResult.failed(ExchangeResult.Status.FROZEN, debited, credited);
                    }
                    fromBefore = record.getBalance(from.id());
                    toBefore = record.getBalance(to.id());
                    if (fromBefore.compareTo(debited) < 0) {
                        return ExchangeResult.failed(ExchangeResult.Status.INSUFFICIENT_FUNDS, debited, credited);
                    }
                    if (exceedsBalanceLimit(toBefore.add(credited), to)) {
                        return ExchangeResult.failed(ExchangeResult.Status.BALANCE_LIMIT, debited, credited);
                    }
                }

                BalanceChangeEvent debitEvent = new BalanceChangeEvent(
                        id, fromBefore, fromBefore.subtract(debited), BalanceChangeEvent.Reason.EXCHANGE_OUT, from.id());
                eventDispatcher.dispatch(debitEvent);
                if (debitEvent.isCancelled()) {
                    return ExchangeResult.failed(ExchangeResult.Status.CANCELLED, debited, credited);
                }

                BalanceChangeEvent creditEvent = new BalanceChangeEvent(
                        id, toBefore, toBefore.add(credited), BalanceChangeEvent.Reason.EXCHANGE_IN, to.id());
                eventDispatcher.dispatch(creditEvent);
                if (creditEvent.isCancelled()) {
                    return ExchangeResult.failed(ExchangeResult.Status.CANCELLED, debited, credited);
                }

                BigDecimal fromFinal;
                BigDecimal toFinal;
                BalanceChangedEvent fromChanged;
                BalanceChangedEvent toChanged;
                synchronized (record) {
                    if (!accountRegistry.isLive(id, record)) {
                        return ExchangeResult.failed(ExchangeResult.Status.ACCOUNT_NOT_FOUND, debited, credited);
                    }
                    if (record.isFrozen()) {
                        return ExchangeResult.failed(ExchangeResult.Status.FROZEN, debited, credited);
                    }

                    // Re-read under the lock: a listener may have changed the balance while we were
                    // dispatching the pre-events.
                    fromBefore = record.getBalance(from.id());
                    toBefore = record.getBalance(to.id());
                    if (fromBefore.compareTo(debited) < 0) {
                        return ExchangeResult.failed(ExchangeResult.Status.INSUFFICIENT_FUNDS, debited, credited);
                    }
                    BigDecimal toAfter = toBefore.add(credited);
                    if (exceedsBalanceLimit(toAfter, to)) {
                        return ExchangeResult.failed(ExchangeResult.Status.BALANCE_LIMIT, debited, credited);
                    }

                    BigDecimal fromAfter = fromBefore.subtract(debited);
                    record.setBalance(from.id(), fromAfter);
                    record.setBalance(to.id(), toAfter);

                    long now = System.currentTimeMillis();
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.EXCHANGE_OUT, null, id, debited, fromBefore, fromAfter, now,
                            null, "to " + to.id(), from.id()));
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.EXCHANGE_IN, null, id, credited, toBefore, toAfter, now,
                            null, "from " + from.id(), to.id()));

                    fromFinal = fromAfter;
                    toFinal = toAfter;
                    fromChanged = new BalanceChangedEvent(
                            id, fromBefore, fromFinal, BalanceChangeEvent.Reason.EXCHANGE_OUT, from.id());
                    toChanged = new BalanceChangedEvent(
                            id, toBefore, toFinal, BalanceChangeEvent.Reason.EXCHANGE_IN, to.id());
                }

                leaderboardDirtyMarker.accept(from.id());
                leaderboardDirtyMarker.accept(to.id());
                // Dispatched outside the record monitor: an off-main dispatch blocks for the
                // primary thread, which may itself be waiting for this monitor.
                eventDispatcher.dispatchNotification(fromChanged);
                eventDispatcher.dispatchNotification(toChanged);
                return ExchangeResult.success(debited, credited, fromFinal, toFinal);
            });
        }
    }
}
