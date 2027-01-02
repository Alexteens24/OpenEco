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
import dev.alexisbinh.openeco.api.OpenEcoApiException;
import dev.alexisbinh.openeco.api.TransferCheckResult;
import dev.alexisbinh.openeco.api.TransferPreviewResult;
import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.event.BalanceChangedEvent;
import dev.alexisbinh.openeco.event.PayCompletedEvent;
import dev.alexisbinh.openeco.event.TreasuryFallbackEvent;
import dev.alexisbinh.openeco.event.PayEvent;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.DirectTransferResult;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.EconomyOperationResponse.FailureReason;
import dev.alexisbinh.openeco.storage.AccountRepository;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationKind;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.BalanceMutationResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.CurrencyConversionRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.CurrencyConversionResult;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.DirectTransferOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.DirectTransferRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.PayOutcome;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.PayRequest;
import dev.alexisbinh.openeco.storage.AtomicEconomyOperations.Status;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

final class EconomyOperations {

    private final AccountRegistry accountRegistry;
    private final Supplier<EconomyConfigSnapshot> configSupplier;
    private final PaymentCooldowns cooldowns;
    private final Consumer<TransactionEntry> transactionLogger;
    private final EventDispatcher eventDispatcher;
    private final Consumer<String> leaderboardDirtyMarker;
    private final Function<UUID, AccountLease> accountLoader;
    private final @Nullable AccountRepository repository;
    private final BooleanSupplier dbAuthoritativeSupplier;
    private final UnaryOperator<AccountRecord> freshRecordApplier;

    EconomyOperations(AccountRegistry accountRegistry,
                      Supplier<EconomyConfigSnapshot> configSupplier,
                      PaymentCooldowns cooldowns,
                      Consumer<TransactionEntry> transactionLogger,
                      EventDispatcher eventDispatcher,
                      Consumer<String> leaderboardDirtyMarker,
                      Function<UUID, AccountLease> accountLoader) {
        this(accountRegistry, configSupplier, cooldowns, transactionLogger, eventDispatcher,
                leaderboardDirtyMarker, accountLoader, null, () -> false, null);
    }

    EconomyOperations(AccountRegistry accountRegistry,
                      Supplier<EconomyConfigSnapshot> configSupplier,
                      PaymentCooldowns cooldowns,
                      Consumer<TransactionEntry> transactionLogger,
                      EventDispatcher eventDispatcher,
                      Consumer<String> leaderboardDirtyMarker,
                      Function<UUID, AccountLease> accountLoader,
                      @Nullable AccountRepository repository,
                      BooleanSupplier dbAuthoritativeSupplier) {
        this(accountRegistry, configSupplier, cooldowns, transactionLogger, eventDispatcher,
                leaderboardDirtyMarker, accountLoader, repository, dbAuthoritativeSupplier, null);
    }

    EconomyOperations(AccountRegistry accountRegistry,
                      Supplier<EconomyConfigSnapshot> configSupplier,
                      PaymentCooldowns cooldowns,
                      Consumer<TransactionEntry> transactionLogger,
                      EventDispatcher eventDispatcher,
                      Consumer<String> leaderboardDirtyMarker,
                      Function<UUID, AccountLease> accountLoader,
                      @Nullable AccountRepository repository,
                      BooleanSupplier dbAuthoritativeSupplier,
                      @Nullable UnaryOperator<AccountRecord> freshRecordApplier) {
        this.accountRegistry = accountRegistry;
        this.configSupplier = configSupplier;
        this.cooldowns = cooldowns;
        this.transactionLogger = transactionLogger;
        this.eventDispatcher = eventDispatcher;
        this.leaderboardDirtyMarker = leaderboardDirtyMarker;
        this.accountLoader = accountLoader;
        this.repository = repository;
        this.dbAuthoritativeSupplier = dbAuthoritativeSupplier;
        this.freshRecordApplier = freshRecordApplier != null ? freshRecordApplier : fresh -> {
            AccountRecord live = accountRegistry.getLiveRecord(fresh.getId());
            if (live != null) {
                live.overwriteIfNotStale(fresh);
                return live.snapshot();
            }
            return fresh;
        };
    }

    private boolean isDbAuthoritative() {
        return repository != null && dbAuthoritativeSupplier.getAsBoolean();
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
        return deposit(id, currencyId, amount, source, null, null);
    }

    EconomyOperationResponse deposit(UUID id, String currencyId, BigDecimal amount, String source, String note, @Nullable String expectedName) {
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

        if (isDbAuthoritative()) {
            return executeDbBalanceMutation(id, currency, BalanceMutationKind.DEPOSIT,
                    TransactionType.GIVE, BalanceChangeEvent.Reason.GIVE, scaled, source, note, expectedName);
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                            source, note, currency.id()));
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
        return withdraw(id, currencyId, amount, source, null, null);
    }

    EconomyOperationResponse withdraw(UUID id, String currencyId, BigDecimal amount, String source, String note, @Nullable String expectedName) {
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

        if (isDbAuthoritative()) {
            return executeDbBalanceMutation(id, currency, BalanceMutationKind.WITHDRAW,
                    TransactionType.TAKE, BalanceChangeEvent.Reason.TAKE, scaled, source, note, expectedName);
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                            TransactionType.TAKE, null, id, scaled, before, newBalance, System.currentTimeMillis(), source, note, currency.id()));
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
        return set(id, currencyId, amount, source, null, null);
    }

    EconomyOperationResponse set(UUID id, String currencyId, BigDecimal amount, String source, String note, @Nullable String expectedName) {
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

        if (isDbAuthoritative()) {
            return executeDbBalanceMutation(id, currency, BalanceMutationKind.SET,
                    TransactionType.SET, BalanceChangeEvent.Reason.SET, scaled, source, note, expectedName);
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                            TransactionType.SET, null, id, scaled, before, scaled, System.currentTimeMillis(), source, note, currency.id()));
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
        return reset(id, currencyId, source, null, null);
    }

    EconomyOperationResponse reset(UUID id, String currencyId, String source, String note, @Nullable String expectedName) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        CurrencyDefinition currency = resolveCurrency(currentConfig, currencyId);
        if (currency == null) {
            return failure(FailureReason.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, "Unknown currency");
        }

        if (isDbAuthoritative()) {
            return executeDbBalanceMutation(id, currency, BalanceMutationKind.RESET,
                    TransactionType.RESET, BalanceChangeEvent.Reason.RESET, currency.startingBalance(), source, note, expectedName);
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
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
                    if (!accountRegistry.isLive(id, record) || expectedName != null
                            && !expectedName.equalsIgnoreCase(record.getLastKnownName())) {
                        return failure(FailureReason.ACCOUNT_NOT_FOUND, BigDecimal.ZERO, BigDecimal.ZERO, "Account not found");
                    }

                    BigDecimal before = record.getBalance(currency.id());
                    if (record.isFrozen()) {
                        return failure(FailureReason.FROZEN, BigDecimal.ZERO, before, "Account is frozen");
                    }
                    record.setBalance(currency.id(), startingBalance);
                    transactionLogger.accept(new TransactionEntry(
                            TransactionType.RESET, null, id, startingBalance, before, startingBalance,
                            System.currentTimeMillis(), source, note, currency.id()));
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
        return previewTransfer(fromId, toId, currencyId, rawAmount, false);
    }

    TransferPreviewResult previewTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount,
                                          boolean bypassPayToggle) {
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

        var rules = currentConfig.rules(currency.id());
        if (!rules.enabled() || rules.maxAmount() != null && scaled.compareTo(rules.maxAmount()) > 0) {
            return new TransferPreviewResult(rules.enabled() ? TransferPreviewResult.Status.TOO_HIGH
                    : TransferPreviewResult.Status.PAY_DISABLED, scaled, received, tax, 0, null);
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

        if (received.signum() == 0) {
            return new TransferPreviewResult(TransferPreviewResult.Status.ZERO_RECEIVED,
                    scaled, received, tax, 0, null);
        }

        long remaining = cooldowns.remaining(fromId, rules.separateCooldown() ? currency.id() : "");
        if (remaining > 0) {
            return new TransferPreviewResult(TransferPreviewResult.Status.COOLDOWN, scaled,
                    received, tax, remaining, null);
        }

        if (isDbAuthoritative()) {
            AccountRecord fromPreview = loadFreshPreview(fromId);
            AccountRecord toPreview = loadFreshPreview(toId);
            if (fromPreview == null || toPreview == null) {
                return new TransferPreviewResult(
                        TransferPreviewResult.Status.ACCOUNT_NOT_FOUND,
                        scaled,
                        received,
                        tax,
                        0,
                        null);
            }
            if (fromPreview.isFrozen() || toPreview.isFrozen()) {
                return new TransferPreviewResult(
                        TransferPreviewResult.Status.FROZEN,
                        scaled,
                        received,
                        tax,
                        0,
                        null);
            }
            if (toPreview.isPayBlocked() && !bypassPayToggle) {
                return new TransferPreviewResult(
                        TransferPreviewResult.Status.RECEIVER_BLOCKED,
                        scaled,
                        received,
                        tax,
                        0,
                        null);
            }
            if (fromPreview.getBalance(currency.id()).compareTo(scaled) < 0) {
                return new TransferPreviewResult(
                        TransferPreviewResult.Status.INSUFFICIENT_FUNDS,
                        scaled,
                        received,
                        tax,
                        0,
                        null);
            }
            BigDecimal toAfter = toPreview.getBalance(currency.id()).add(received);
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

                if (toRecord.isPayBlocked() && !bypassPayToggle) {
                    return new TransferPreviewResult(
                            TransferPreviewResult.Status.RECEIVER_BLOCKED,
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

        if (isDbAuthoritative()) {
            return executeDbDirectTransfer(fromId, toId, currency, scaled);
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
        return pay(fromId, toId, currencyId, rawAmount, false);
    }

    PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount, boolean bypassPayToggle) {
        return pay(fromId, toId, currencyId, rawAmount, bypassPayToggle, null);
    }

    PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount, boolean bypassPayToggle,
                  @Nullable String expectedRecipientName) {
        return pay(fromId, toId, currencyId, rawAmount, bypassPayToggle, expectedRecipientName, null);
    }

    PayResult pay(UUID fromId, UUID toId, String currencyId, BigDecimal rawAmount, boolean bypassPayToggle,
                  @Nullable String expectedRecipientName, @Nullable PaymentRules expected) {
        EconomyConfigSnapshot currentConfig = configSupplier.get();
        if (expected != null && !expected.equals(currentConfig.rules(currencyId))) return PayResult.cancelled();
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

        var rules = currentConfig.rules(currency.id());
        if (!rules.enabled()) return PayResult.disabled();
        if (rules.maxAmount() != null && scaled.compareTo(rules.maxAmount()) > 0) return PayResult.tooHigh();

        BigDecimal minimumAmount = scaledMinimumAmount(currentConfig, currency);
        if (minimumAmount != null && scaled.compareTo(minimumAmount) < 0) {
            return PayResult.tooLow(minimumAmount);
        }

        BigDecimal tax = computeTax(scaled, currentConfig, currency);
        BigDecimal received = scaled.subtract(tax);
        if (received.signum() == 0) return PayResult.zeroReceived(scaled, tax);
        String key = rules.separateCooldown() ? currency.id() : "";
        var reservation = cooldowns.reserve(fromId, key, rules.cooldownMs());
        if (reservation.waitMillis() > 0) return PayResult.onCooldown(reservation.waitMillis());
        boolean success = false;
        try {
            PayResult result = commitPayment(fromId, toId, currency, scaled, received, tax,
                    currentConfig, bypassPayToggle, expectedRecipientName);
            success = result.isSuccess();
            return result;
        } finally {
            cooldowns.finish(fromId, key, reservation, rules.cooldownMs(), success);
        }
    }

    private PayResult commitPayment(UUID fromId, UUID toId, CurrencyDefinition currency, BigDecimal scaled,
                                    BigDecimal received, BigDecimal tax, EconomyConfigSnapshot currentConfig,
                                    boolean bypassPayToggle, @Nullable String expectedRecipientName) {
        boolean routeTax = tax.signum() > 0
                && currentConfig.rules(currency.id()).destination() == TaxDestination.TREASURY
                && !fromId.equals(AccountService.TREASURY_ACCOUNT_ID)
                && !toId.equals(AccountService.TREASURY_ACCOUNT_ID);

        if (isDbAuthoritative()) {
            return executeDbPay(fromId, toId, currency, scaled, received, tax, routeTax, currentConfig,
                    bypassPayToggle, expectedRecipientName);
        }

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
                var treasuryFailure = new TreasuryFallbackEvent.Reason[]{TreasuryFallbackEvent.Reason.UNAVAILABLE};
                String recipientKey = expectedRecipientName == null ? null
                        : AccountRegistry.normalizeName(expectedRecipientName);

                PayResult result = withLocks(locks, () -> {
                    if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)
                            || recipientKey != null
                            && !recipientKey.equals(AccountRegistry.normalizeName(toRecord.getLastKnownName()))) {
                        return PayResult.accountNotFound();
                    }
                    if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                        return PayResult.frozen();
                    }
                    if (toRecord.isPayBlocked() && !bypassPayToggle) {
                        return PayResult.receiverBlocked();
                    }

                    // Dispatched while all account locks are held. Two concurrent payments to the
                    // same recipient therefore cannot both observe a balance that satisfies a veto
                    // check, which is what happened when this ran before the lock.
                    PayEvent event = new PayEvent(fromId, toId, scaled, tax, received, currency.id());
                    eventDispatcher.dispatch(event);
                    if (event.isCancelled()) {
                        return PayResult.cancelled();
                    }

                    // Re-checked after the event: a listener may delete, rename, or freeze an account or
                    // change the balance while it runs, and all must still be honoured.
                    if (!accountRegistry.isLive(fromId, fromRecord) || !accountRegistry.isLive(toId, toRecord)
                            || recipientKey != null
                            && !recipientKey.equals(AccountRegistry.normalizeName(toRecord.getLastKnownName()))) {
                        return PayResult.accountNotFound();
                    }
                    if (fromRecord.isFrozen() || toRecord.isFrozen()) {
                        return PayResult.frozen();
                    }
                    if (toRecord.isPayBlocked() && !bypassPayToggle) {
                        return PayResult.receiverBlocked();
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

                    long now = System.currentTimeMillis();
                    transactionLogger.accept(new TransactionEntry(TransactionType.PAY_SENT, toId, fromId, scaled, fromBefore, fromAfter, now, null, null, currency.id()));
                    transactionLogger.accept(new TransactionEntry(TransactionType.PAY_RECEIVED, fromId, toId, received, toBefore, toAfter, now, null, null, currency.id()));

                    // Fail-open: if the treasury is missing, frozen or above its cap, the tax is
                    // burned exactly like the legacy behaviour instead of failing the payment.
                    boolean treasuryLive = treasuryRecord != null
                            && accountRegistry.isLive(AccountService.TREASURY_ACCOUNT_ID, treasuryRecord);
                    if (treasuryLive) {
                        treasuryFailure[0] = treasuryRecord.isFrozen() ? TreasuryFallbackEvent.Reason.FROZEN
                                : TreasuryFallbackEvent.Reason.BALANCE_LIMIT;
                    }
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
                } else if (routeTax) {
                    eventDispatcher.dispatchNotification(new TreasuryFallbackEvent(
                            fromId, toId, currency.id(), tax, treasuryFailure[0]));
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
        BigDecimal minAmount = config.payMinAmount(currency.id());
        if (minAmount == null) {
            return null;
        }
        return minAmount.setScale(currency.fractionalDigits(), RoundingMode.HALF_UP);
    }

    private static BigDecimal computeTax(BigDecimal scaledAmount, EconomyConfigSnapshot config, CurrencyDefinition currency) {
        return scaledAmount
                .multiply(config.rules(currency.id()).taxPercent())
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

        if (isDbAuthoritative()) {
            return executeDbConvertCurrency(id, from, to, debited, credited);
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

    // ── DB-authoritative cross-server execution ──────────────────────────────

    private EconomyOperationResponse executeDbBalanceMutation(UUID id,
                                                              CurrencyDefinition currency,
                                                              BalanceMutationKind kind,
                                                              TransactionType transactionType,
                                                              BalanceChangeEvent.Reason reason,
                                                              BigDecimal amount,
                                                              @Nullable String source, @Nullable String note, @Nullable String expectedName) {
        AccountRecord preview = loadFreshPreview(id);
        if (preview == null) {
            return failure(FailureReason.ACCOUNT_NOT_FOUND, amount, BigDecimal.ZERO, "Account not found");
        }
        BigDecimal previewBefore = preview.getBalance(currency.id());
        if (preview.isFrozen()) {
            return failure(FailureReason.FROZEN, amount, previewBefore, "Account is frozen");
        }
        BigDecimal previewAfter = switch (kind) {
            case DEPOSIT -> previewBefore.add(amount);
            case WITHDRAW -> previewBefore.subtract(amount);
            case SET, RESET -> amount;
        };
        if (kind == BalanceMutationKind.WITHDRAW && previewBefore.compareTo(amount) < 0) {
            return failure(FailureReason.INSUFFICIENT_FUNDS, amount, previewBefore, "Insufficient funds");
        }
        if ((kind == BalanceMutationKind.DEPOSIT || kind == BalanceMutationKind.SET)
                && exceedsBalanceLimit(previewAfter, currency)) {
            return failure(FailureReason.BALANCE_LIMIT, amount, previewBefore, "Balance limit reached");
        }

        BalanceChangeEvent preEvent = new BalanceChangeEvent(id, previewBefore, previewAfter, reason, currency.id());
        boolean cancelled = eventDispatcher.runOnDispatchThread(() -> {
            eventDispatcher.dispatch(preEvent);
            return preEvent.isCancelled();
        });
        if (cancelled) {
            return failure(FailureReason.CANCELLED, amount, previewBefore, "Cancelled by plugin");
        }

        BalanceMutationResult outcome;
        try {
            outcome = repository.executeBalanceMutation(new BalanceMutationRequest(
                    id, currency.id(), kind, amount,
                    kind == BalanceMutationKind.RESET ? null : currency.maxBalance(),
                    transactionType, source, note, expectedName, System.currentTimeMillis()));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to execute atomic balance mutation for " + id, e);
        }
        if (!outcome.isSuccess()) {
            return failure(mapFailureReason(outcome.status()), amount, outcome.before(), messageFor(outcome.status()));
        }
        applyCommittedBalance(id, currency.id(), outcome.after(), outcome.newVersion(), outcome.updatedAt());
        leaderboardDirtyMarker.accept(currency.id());
        eventDispatcher.dispatchNotification(
                new BalanceChangedEvent(id, outcome.before(), outcome.after(), reason, currency.id()));
        return success(amount, outcome.after());
    }

    private DirectTransferResult executeDbDirectTransfer(UUID fromId, UUID toId,
                                                         CurrencyDefinition currency,
                                                         BigDecimal scaled) {
        AccountRecord fromPreview = loadFreshPreview(fromId);
        AccountRecord toPreview = loadFreshPreview(toId);
        if (fromPreview == null || toPreview == null) {
            return DirectTransferResult.failure(DirectTransferResult.Status.ACCOUNT_NOT_FOUND, scaled, "Account not found");
        }
        if (fromPreview.isFrozen() || toPreview.isFrozen()) {
            return DirectTransferResult.failure(DirectTransferResult.Status.FROZEN, scaled, "Account is frozen");
        }
        BigDecimal fromPreviewBefore = fromPreview.getBalance(currency.id());
        if (fromPreviewBefore.compareTo(scaled) < 0) {
            return DirectTransferResult.failure(DirectTransferResult.Status.INSUFFICIENT_FUNDS, scaled, "Insufficient funds");
        }
        BigDecimal toPreviewBefore = toPreview.getBalance(currency.id());
        BigDecimal toPreviewAfter = toPreviewBefore.add(scaled);
        if (exceedsBalanceLimit(toPreviewAfter, currency)) {
            return DirectTransferResult.failure(DirectTransferResult.Status.BALANCE_LIMIT, scaled, "Balance limit reached");
        }

        BalanceChangeEvent fromEvent = new BalanceChangeEvent(fromId, fromPreviewBefore,
                fromPreviewBefore.subtract(scaled), BalanceChangeEvent.Reason.PAY_SENT, currency.id());
        BalanceChangeEvent toEvent = new BalanceChangeEvent(toId, toPreviewBefore,
                toPreviewAfter, BalanceChangeEvent.Reason.PAY_RECEIVED, currency.id());
        boolean cancelled = eventDispatcher.runOnDispatchThread(() -> {
            eventDispatcher.dispatch(fromEvent);
            eventDispatcher.dispatch(toEvent);
            return fromEvent.isCancelled() || toEvent.isCancelled();
        });
        if (cancelled) {
            return DirectTransferResult.failure(DirectTransferResult.Status.CANCELLED, scaled, "Cancelled by plugin");
        }

        DirectTransferOutcome outcome;
        try {
            outcome = repository.executeDirectTransfer(new DirectTransferRequest(
                    fromId, toId, currency.id(), scaled, currency.maxBalance(), System.currentTimeMillis()));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to execute atomic transfer " + fromId + " -> " + toId, e);
        }
        if (!outcome.isSuccess()) {
            return DirectTransferResult.failure(mapDirectTransferStatus(outcome.status()), scaled, messageFor(outcome.status()));
        }
        applyCommittedBalance(fromId, currency.id(), outcome.fromAfter(), outcome.fromNewVersion(), outcome.updatedAt());
        applyCommittedBalance(toId, currency.id(), outcome.toAfter(), outcome.toNewVersion(), outcome.updatedAt());
        leaderboardDirtyMarker.accept(currency.id());
        eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                fromId, outcome.fromBefore(), outcome.fromAfter(), BalanceChangeEvent.Reason.PAY_SENT, currency.id()));
        eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                toId, outcome.toBefore(), outcome.toAfter(), BalanceChangeEvent.Reason.PAY_RECEIVED, currency.id()));
        return DirectTransferResult.success(scaled, outcome.fromAfter(), outcome.toAfter());
    }

    private PayResult executeDbPay(UUID fromId, UUID toId, CurrencyDefinition currency,
                                   BigDecimal scaled, BigDecimal received, BigDecimal tax,
                                   boolean routeTax, EconomyConfigSnapshot currentConfig,
                                   boolean bypassPayToggle, @Nullable String expectedRecipientName) {
        AccountRecord fromPreview = loadFreshPreview(fromId);
        AccountRecord toPreview = loadFreshPreview(toId);
        if (fromPreview == null || toPreview == null) {
            return PayResult.accountNotFound();
        }
        if (fromPreview.isFrozen() || toPreview.isFrozen()) {
            return PayResult.frozen();
        }
        if (toPreview.isPayBlocked() && !bypassPayToggle) {
            return PayResult.receiverBlocked();
        }

        PayEvent event = new PayEvent(fromId, toId, scaled, tax, received, currency.id());
        boolean cancelled = eventDispatcher.runOnDispatchThread(() -> {
            eventDispatcher.dispatch(event);
            return event.isCancelled();
        });
        if (cancelled) {
            return PayResult.cancelled();
        }

        PayOutcome outcome;
        try {
            outcome = repository.executePay(new PayRequest(
                    fromId,
                    toId,
                    routeTax ? AccountService.TREASURY_ACCOUNT_ID : null,
                    currency.id(),
                    scaled,
                    received,
                    tax,
                    currency.maxBalance(),
                    System.currentTimeMillis(),
                    bypassPayToggle, expectedRecipientName));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to execute atomic pay " + fromId + " -> " + toId, e);
        }
        if (!outcome.isSuccess()) {
            return switch (outcome.status()) {
                case ACCOUNT_NOT_FOUND -> PayResult.accountNotFound();
                case FROZEN -> PayResult.frozen();
                case RECEIVER_BLOCKED -> PayResult.receiverBlocked();
                case INSUFFICIENT_FUNDS -> PayResult.insufficientFunds();
                case BALANCE_LIMIT -> PayResult.balanceLimit();
                default -> PayResult.cancelled();
            };
        }
        applyCommittedBalance(fromId, currency.id(), outcome.fromAfter(), outcome.fromNewVersion(), outcome.updatedAt());
        applyCommittedBalance(toId, currency.id(), outcome.toAfter(), outcome.toNewVersion(), outcome.updatedAt());
        if (outcome.treasuryCredited() && outcome.treasuryAfter() != null) {
            applyCommittedBalance(AccountService.TREASURY_ACCOUNT_ID, currency.id(),
                    outcome.treasuryAfter(), outcome.treasuryNewVersion(), outcome.updatedAt());
        }
        leaderboardDirtyMarker.accept(currency.id());
        eventDispatcher.dispatchNotification(new PayCompletedEvent(
                fromId, toId, scaled, received, tax,
                outcome.fromBefore(), outcome.fromAfter(),
                outcome.toBefore(), outcome.toAfter(), currency.id()));
        eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                fromId, outcome.fromBefore(), outcome.fromAfter(), BalanceChangeEvent.Reason.PAY_SENT, currency.id()));
        eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                toId, outcome.toBefore(), outcome.toAfter(), BalanceChangeEvent.Reason.PAY_RECEIVED, currency.id()));
        if (outcome.treasuryCredited() && outcome.treasuryBefore() != null && outcome.treasuryAfter() != null) {
            eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                    AccountService.TREASURY_ACCOUNT_ID, outcome.treasuryBefore(), outcome.treasuryAfter(),
                    BalanceChangeEvent.Reason.GIVE, currency.id()));
        } else if (routeTax) {
            eventDispatcher.dispatchNotification(new TreasuryFallbackEvent(fromId, toId, currency.id(), tax));
        }
        return PayResult.success(scaled, received, tax, outcome.receivedTransactionId());
    }

    private ExchangeResult executeDbConvertCurrency(UUID id, CurrencyDefinition from, CurrencyDefinition to,
                                                    BigDecimal debited, BigDecimal credited) {
        AccountRecord preview = loadFreshPreview(id);
        if (preview == null) {
            return ExchangeResult.failed(ExchangeResult.Status.ACCOUNT_NOT_FOUND, debited, credited);
        }
        if (preview.isFrozen()) {
            return ExchangeResult.failed(ExchangeResult.Status.FROZEN, debited, credited);
        }
        BigDecimal fromBefore = preview.getBalance(from.id());
        BigDecimal toBefore = preview.getBalance(to.id());
        if (fromBefore.compareTo(debited) < 0) {
            return ExchangeResult.failed(ExchangeResult.Status.INSUFFICIENT_FUNDS, debited, credited);
        }
        if (exceedsBalanceLimit(toBefore.add(credited), to)) {
            return ExchangeResult.failed(ExchangeResult.Status.BALANCE_LIMIT, debited, credited);
        }

        BalanceChangeEvent debitEvent = new BalanceChangeEvent(
                id, fromBefore, fromBefore.subtract(debited), BalanceChangeEvent.Reason.EXCHANGE_OUT, from.id());
        BalanceChangeEvent creditEvent = new BalanceChangeEvent(
                id, toBefore, toBefore.add(credited), BalanceChangeEvent.Reason.EXCHANGE_IN, to.id());
        boolean cancelled = eventDispatcher.runOnDispatchThread(() -> {
            eventDispatcher.dispatch(debitEvent);
            if (debitEvent.isCancelled()) {
                return true;
            }
            eventDispatcher.dispatch(creditEvent);
            return creditEvent.isCancelled();
        });
        if (cancelled) {
            return ExchangeResult.failed(ExchangeResult.Status.CANCELLED, debited, credited);
        }

        CurrencyConversionResult outcome;
        try {
            outcome = repository.executeCurrencyConversion(new CurrencyConversionRequest(
                    id, from.id(), to.id(), debited, credited, to.maxBalance(), System.currentTimeMillis()));
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to execute atomic currency conversion for " + id, e);
        }
        if (!outcome.isSuccess()) {
            return ExchangeResult.failed(switch (outcome.status()) {
                case ACCOUNT_NOT_FOUND -> ExchangeResult.Status.ACCOUNT_NOT_FOUND;
                case FROZEN -> ExchangeResult.Status.FROZEN;
                case INSUFFICIENT_FUNDS -> ExchangeResult.Status.INSUFFICIENT_FUNDS;
                case BALANCE_LIMIT -> ExchangeResult.Status.BALANCE_LIMIT;
                default -> ExchangeResult.Status.CANCELLED;
            }, debited, credited);
        }
        AccountRecord live = accountRegistry.preparePartialUpdate(id, outcome.newVersion());
        if (live != null) {
            live.applyCommittedBalances(
                    Map.of(from.id(), outcome.fromAfter(), to.id(), outcome.toAfter()),
                    outcome.newVersion(), outcome.updatedAt());
        }
        leaderboardDirtyMarker.accept(from.id());
        leaderboardDirtyMarker.accept(to.id());
        eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                id, outcome.fromBefore(), outcome.fromAfter(), BalanceChangeEvent.Reason.EXCHANGE_OUT, from.id()));
        eventDispatcher.dispatchNotification(new BalanceChangedEvent(
                id, outcome.toBefore(), outcome.toAfter(), BalanceChangeEvent.Reason.EXCHANGE_IN, to.id()));
        return ExchangeResult.success(debited, credited, outcome.fromAfter(), outcome.toAfter());
    }

    private @Nullable AccountRecord loadFreshPreview(UUID id) {
        try {
            Optional<AccountRecord> loaded = repository.loadAccount(id);
            if (loaded.isEmpty()) {
                return null;
            }
            return freshRecordApplier.apply(loaded.get());
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to load account " + id + " from storage", e);
        }
    }

    private void applyCommittedBalance(UUID id, String currencyId, BigDecimal balance,
                                       long committedVersion, long updatedAt) {
        AccountRecord live = accountRegistry.preparePartialUpdate(id, committedVersion);
        if (live != null) {
            live.applyCommittedBalance(currencyId, balance, committedVersion, updatedAt);
        }
    }

    private static FailureReason mapFailureReason(Status status) {
        return switch (status) {
            case ACCOUNT_NOT_FOUND -> FailureReason.ACCOUNT_NOT_FOUND;
            case FROZEN -> FailureReason.FROZEN;
            case INSUFFICIENT_FUNDS -> FailureReason.INSUFFICIENT_FUNDS;
            case BALANCE_LIMIT -> FailureReason.BALANCE_LIMIT;
            default -> FailureReason.CANCELLED;
        };
    }

    private static DirectTransferResult.Status mapDirectTransferStatus(Status status) {
        return switch (status) {
            case ACCOUNT_NOT_FOUND -> DirectTransferResult.Status.ACCOUNT_NOT_FOUND;
            case FROZEN -> DirectTransferResult.Status.FROZEN;
            case INSUFFICIENT_FUNDS -> DirectTransferResult.Status.INSUFFICIENT_FUNDS;
            case BALANCE_LIMIT -> DirectTransferResult.Status.BALANCE_LIMIT;
            default -> DirectTransferResult.Status.CANCELLED;
        };
    }

    private static String messageFor(Status status) {
        return switch (status) {
            case ACCOUNT_NOT_FOUND -> "Account not found";
            case FROZEN -> "Account is frozen";
            case INSUFFICIENT_FUNDS -> "Insufficient funds";
            case BALANCE_LIMIT -> "Balance limit reached";
            default -> "Operation failed";
        };
    }
}
