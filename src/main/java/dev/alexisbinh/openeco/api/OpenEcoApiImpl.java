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

import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.AmountBounds;
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import dev.alexisbinh.openeco.service.LeaderboardView;
import dev.alexisbinh.openeco.service.EconomyOperationResponse;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public final class OpenEcoApiImpl implements OpenEcoApi {

    private final AccountService service;

    private final java.util.function.Function<String, Optional<String>> commands;

    public OpenEcoApiImpl(AccountService service) {
        this(service, ignored -> Optional.empty());
    }

    public OpenEcoApiImpl(AccountService service, java.util.function.Function<String, Optional<String>> commands) {
        this.service = service;
        this.commands = commands;
    }

    @Override
    public Optional<Map<String, BigDecimal>> getBalances(UUID accountId) {
        return service.getAccount(requireAccountId(accountId)).map(record -> {
            var balances = new java.util.LinkedHashMap<String, BigDecimal>();
            var snapshot = record.snapshot();
            for (CurrencyInfo currency : getCurrencies()) balances.put(currency.id(), snapshot.getBalance(currency.id()));
            return java.util.Collections.unmodifiableMap(balances);
        });
    }

    @Override
    public Optional<String> getCommandInfo(String commandId) {
        return commands.apply(commandId);
    }

    @Override
    public PaymentRulesSnapshot getPaymentRules(String currencyId) {
        var id = requireKnownCurrency(currencyId);
        var rule = service.getPaymentRules(id);
        return new PaymentRulesSnapshot(id, rule.enabled(), rule.minAmount(), rule.maxAmount(), rule.taxPercent(),
                rule.destination().name().toLowerCase(java.util.Locale.ROOT), rule.cooldownMs(),
                rule.separateCooldown(), rule.confirmAbove(), rule.digits(), rule.timeoutMs());
    }

    @Override
    public Optional<Boolean> isPayBlocked(UUID accountId) {
        return service.getAccount(requireAccountId(accountId)).map(dev.alexisbinh.openeco.model.AccountRecord::isPayBlocked);
    }

    @Override
    public long getPayCooldownRemaining(UUID accountId, String currencyId) {
        return service.getPayCooldownRemaining(requireAccountId(accountId), requireKnownCurrency(currencyId));
    }

    @Override
    public PaymentPreviewSnapshot previewPayment(UUID fromId, String recipient, String rawAmount,
                                                  String currencyId, boolean bypassPayToggle) {
        requireAccountId(fromId);
        String id = requireKnownCurrency(currencyId);
        var parsed = dev.alexisbinh.openeco.command.AmountArgument.parse(rawAmount, false, service.getNumberSuffixes());
        if (!parsed.accepted()) return invalidPreview(recipient, id, TransferPreviewResult.Status.INVALID_AMOUNT);
        var target = service.findPaymentRecipient(recipient).orElse(null);
        if (target == null) return invalidPreview(recipient, id, TransferPreviewResult.Status.ACCOUNT_NOT_FOUND);
        return new PaymentPreviewSnapshot(target.getId(), target.getLastKnownName(), id,
                service.previewTransfer(fromId, target.getId(), id, parsed.amount(), bypassPayToggle));
    }

    private static PaymentPreviewSnapshot invalidPreview(String recipient, String currency,
                                                          TransferPreviewResult.Status status) {
        return new PaymentPreviewSnapshot(null, recipient, currency,
                new TransferPreviewResult(status, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, null));
    }

    @Override
    public HistoryPage getHistoryAllCurrencies(UUID accountId, int page, int pageSize, HistoryFilter filter) {
        requireAccountId(accountId);
        requirePositive(page, "page");
        requirePositive(pageSize, "pageSize");
        var query = filter == null ? HistoryFilter.NONE : filter;
        if (query.currencyId() != null) throw new IllegalArgumentException("All-currency history requires no currency filter");
        var type = query.kind() == null ? null : mapTransactionType(query.kind());
        try {
            int count = service.countTransactionsAllCurrencies(accountId, type, query.fromMs(), query.toMs());
            var entries = service.getTransactionsAllCurrencies(accountId, page, pageSize, type, query.fromMs(), query.toMs())
                    .stream().map(OpenEcoApiImpl::toTransactionSnapshot).toList();
            return new HistoryPage(page, pageSize, count, (int) Math.ceil(count / (double) pageSize), entries);
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to load history across currencies", e);
        }
    }

    @Override
    public BigDecimal parseAmount(String input, boolean allowZero) {
        var result = dev.alexisbinh.openeco.command.AmountArgument.parse(input, allowZero, service.getNumberSuffixes());
        if (!result.accepted()) throw new IllegalArgumentException("Invalid amount: " + result.reason());
        return result.amount();
    }

    @Override
    public BalanceChangeResult adjustBalance(BalanceAdjustment adjustment) {
        return adjustBalance(adjustment, null);
    }

    @Override
    public BalanceChangeResult adjustBalance(BalanceAdjustment adjustment, String expectedName) {
        String id = requireKnownCurrency(adjustment.currencyId());
        return applyBalanceChange(adjustment.accountId(), id, adjustment.amount(),
                (account, currency, amount) -> service.adjustBalance(adjustment, expectedName));
    }

    @Override
    public CurrencyAuditReport auditCurrencyIds(String oldId, String newId) {
        String oldCanonical = normalizeAuditId(oldId);
        String newCanonical = normalizeAuditId(newId);
        if (oldCanonical.equals(newCanonical)) throw new IllegalArgumentException("Choose two different currency ids.");
        return service.auditCurrencyIds(oldCanonical, newCanonical);
    }

    private static String normalizeAuditId(String id) {
        String candidate = id.strip().toLowerCase(java.util.Locale.ROOT);
        if (!candidate.matches("[a-z0-9_-]{1,32}")) throw new IllegalArgumentException("Invalid currency id.");
        return candidate;
    }

    @Override
    public Map<UUID, String> getAccountNames(java.util.Collection<UUID> accountIds) {
        if (accountIds.size() > 100) throw new IllegalArgumentException("Account name batches are limited to 100 ids.");
        try {
            return Map.copyOf(service.loadAccountNames(accountIds));
        } catch (SQLException error) {
            throw new OpenEcoApiException("Failed to load account names", error);
        }
    }

    @Override
    public boolean hasAccount(UUID accountId) {
        return service.hasAccount(requireAccountId(accountId));
    }

    @Override
    public Optional<AccountSnapshot> getAccount(UUID accountId) {
        return service.getAccount(requireAccountId(accountId)).map(OpenEcoApiImpl::toAccountSnapshot);
    }

    @Override
    public Optional<AccountSnapshot> findByName(String name) {
        return service.findByName(requireName(name)).map(OpenEcoApiImpl::toAccountSnapshot);
    }

    @Override
    public AccountOperationResult createAccount(UUID accountId, String name) {
        UUID validatedId = requireAccountId(accountId);
        String validatedName = requireName(name);

        return switch (service.createAccountDetailed(validatedId, validatedName)) {
            case CREATED -> getAccount(validatedId)
                    .map(AccountOperationResult::created)
                    .orElseGet(() -> AccountOperationResult.failed(null, "Account was created but could not be reloaded"));
            case ALREADY_EXISTS -> getAccount(validatedId)
                    .map(AccountOperationResult::alreadyExists)
                    .orElseGet(() -> AccountOperationResult.failed(null, "Account already exists but could not be reloaded"));
            case NAME_IN_USE -> AccountOperationResult.nameInUse(null);
            case INVALID_NAME -> AccountOperationResult.failed(null, "Invalid account name");
        };
    }

    @Override
    public AccountOperationResult ensureAccount(UUID accountId, String name) {
        UUID validatedId = requireAccountId(accountId);
        String validatedName = requireName(name);

        Optional<AccountSnapshot> currentOpt = getAccount(validatedId);
        if (currentOpt.isPresent()) {
            return reconcileExistingAccount(validatedId, validatedName, currentOpt.get());
        }

        return switch (service.createAccountDetailed(validatedId, validatedName)) {
            case CREATED -> getAccount(validatedId)
                    .map(AccountOperationResult::created)
                    .orElseGet(() -> AccountOperationResult.failed(null, "Account was created but could not be reloaded"));
            case ALREADY_EXISTS -> getAccount(validatedId)
                    .map(current -> reconcileExistingAccount(validatedId, validatedName, current))
                    .orElseGet(() -> AccountOperationResult.failed(null, "Account already exists but could not be reloaded"));
            case NAME_IN_USE -> AccountOperationResult.nameInUse(null);
            case INVALID_NAME -> AccountOperationResult.failed(null, "Invalid account name");
        };
    }

    @Override
    public AccountOperationResult renameAccount(UUID accountId, String newName) {
        UUID validatedId = requireAccountId(accountId);
        String validatedName = requireName(newName);

        Optional<AccountSnapshot> currentOpt = getAccount(validatedId);
        if (currentOpt.isEmpty()) {
            return AccountOperationResult.notFound();
        }

        return reconcileExistingAccount(validatedId, validatedName, currentOpt.get());
    }

    @Override
    public AccountOperationResult deleteAccount(UUID accountId) {
        UUID validatedId = requireAccountId(accountId);

        Optional<AccountSnapshot> currentOpt = getAccount(validatedId);
        if (currentOpt.isEmpty()) {
            return AccountOperationResult.notFound();
        }

        AccountSnapshot current = currentOpt.get();
        return switch (service.deleteAccountDetailed(validatedId)) {
            case DELETED -> AccountOperationResult.deleted(current);
            case NOT_FOUND -> AccountOperationResult.notFound();
            case PROTECTED -> AccountOperationResult.failed(current, "System accounts cannot be deleted");
            case FAILED, CHANGED -> AccountOperationResult.failed(current, "Account delete failed");
        };
    }

    @Override
    public BigDecimal getBalance(UUID accountId) {
        return service.getBalance(requireAccountId(accountId));
    }

    @Override
    public BigDecimal getBalance(UUID accountId, String currencyId) {
        UUID validatedId = requireAccountId(accountId);
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        return service.getBalance(validatedId, validatedCurrencyId);
    }

    @Override
    public boolean has(UUID accountId, BigDecimal amount) {
        return service.has(requireAccountId(accountId), requireNonNegativeAmount(amount));
    }

    @Override
    public boolean has(UUID accountId, String currencyId, BigDecimal amount) {
        return service.has(requireAccountId(accountId), requireKnownCurrency(currencyId), requireNonNegativeAmount(amount));
    }

    @Override
    public BalanceCheckResult canDeposit(UUID accountId, BigDecimal amount) {
        return service.canDeposit(requireAccountId(accountId), requireAmount(amount));
    }

    @Override
    public BalanceCheckResult canDeposit(UUID accountId, String currencyId, BigDecimal amount) {
        return service.canDeposit(requireAccountId(accountId), requireKnownCurrency(currencyId), requireAmount(amount));
    }

    @Override
    public BalanceCheckResult canWithdraw(UUID accountId, BigDecimal amount) {
        return service.canWithdraw(requireAccountId(accountId), requireAmount(amount));
    }

    @Override
    public BalanceCheckResult canWithdraw(UUID accountId, String currencyId, BigDecimal amount) {
        return service.canWithdraw(requireAccountId(accountId), requireKnownCurrency(currencyId), requireAmount(amount));
    }

    @Override
    public BalanceChangeResult deposit(UUID accountId, BigDecimal amount) {
        return applyBalanceChange(requireAccountId(accountId), requireAmount(amount), service::deposit);
    }

    @Override
    public BalanceChangeResult deposit(UUID accountId, String currencyId, BigDecimal amount) {
        return deposit(accountId, currencyId, amount, null);
    }

    @Override
    public BalanceChangeResult deposit(UUID accountId, String currencyId, BigDecimal amount, String source) {
        UUID validatedId = requireAccountId(accountId);
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        BigDecimal validatedAmount = requireAmount(amount);
        return applyBalanceChange(validatedId, validatedCurrencyId, validatedAmount,
                (id, currency, value) -> service.deposit(id, currency, value, source));
    }

    @Override
    public BalanceChangeResult withdraw(UUID accountId, BigDecimal amount) {
        return applyBalanceChange(requireAccountId(accountId), requireAmount(amount), service::withdraw);
    }

    @Override
    public BalanceChangeResult withdraw(UUID accountId, String currencyId, BigDecimal amount) {
        UUID validatedId = requireAccountId(accountId);
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        BigDecimal validatedAmount = requireAmount(amount);
        return applyBalanceChange(validatedId, validatedCurrencyId, validatedAmount, service::withdraw);
    }

    @Override
    public BalanceChangeResult setBalance(UUID accountId, BigDecimal amount) {
        return applyBalanceChange(requireAccountId(accountId), requireAmount(amount), service::set);
    }

    @Override
    public ExchangeResult convertCurrency(UUID accountId, String fromCurrencyId, String toCurrencyId,
                                          BigDecimal debited, BigDecimal credited) {
        UUID validatedId = requireAccountId(accountId);
        String validatedFrom = requireKnownCurrency(fromCurrencyId);
        String validatedTo = requireKnownCurrency(toCurrencyId);
        BigDecimal validatedDebited = requireAmount(debited);
        BigDecimal validatedCredited = requireAmount(credited);
        if (!service.hasAccount(validatedId)) {
            throw new OpenEcoApiException("Account not found: " + validatedId);
        }
        return service.convertCurrency(validatedId, validatedFrom, validatedTo,
                validatedDebited, validatedCredited);
    }

    @Override
    public BalanceChangeResult setBalance(UUID accountId, String currencyId, BigDecimal amount) {
        UUID validatedId = requireAccountId(accountId);
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        BigDecimal validatedAmount = requireAmount(amount);
        return applyBalanceChange(validatedId, validatedCurrencyId, validatedAmount, service::set);
    }

    @Override
    public BalanceChangeResult reset(UUID accountId) {
        UUID validatedId = requireAccountId(accountId);
        BigDecimal previousBalance = getAccount(validatedId).map(AccountSnapshot::balance).orElse(BigDecimal.ZERO);
        EconomyOperationResponse response = service.reset(validatedId);
        return new BalanceChangeResult(
                mapChangeStatus(response),
            response.amount(),
                previousBalance,
            response.transactionSuccess() ? response.balance() : previousBalance);
    }

    @Override
    public BalanceChangeResult reset(UUID accountId, String currencyId) {
        UUID validatedId = requireAccountId(accountId);
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        BigDecimal previousBalance = service.getBalance(validatedId, validatedCurrencyId);
        EconomyOperationResponse response = service.reset(validatedId, validatedCurrencyId);
        return new BalanceChangeResult(
                mapChangeStatus(response),
            response.amount(),
                previousBalance,
            response.transactionSuccess() ? response.balance() : previousBalance);
    }

    @Override
    public TransferResult transfer(UUID fromId, UUID toId, BigDecimal amount) {
        PayResult result = service.pay(requireAccountId(fromId), requireAccountId(toId), requireAmount(amount));
        return new TransferResult(
                mapTransferStatus(result.getStatus()),
                result.getSent(),
                result.getReceived(),
                result.getTax(),
                result.getCooldownRemainingMs());
    }

    @Override
    public TransferResult transfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount) {
        PayResult result = service.pay(
                requireAccountId(fromId),
                requireAccountId(toId),
                requireKnownCurrency(currencyId),
                requireAmount(amount));
        return new TransferResult(
                mapTransferStatus(result.getStatus()),
                result.getSent(),
                result.getReceived(),
                result.getTax(),
                result.getCooldownRemainingMs());
    }

    @Override
    public TransferPreviewResult previewTransfer(UUID fromId, UUID toId, BigDecimal amount) {
        return service.previewTransfer(requireAccountId(fromId), requireAccountId(toId), requireAmount(amount));
    }

    @Override
    public TransferPreviewResult previewTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount) {
        return service.previewTransfer(
                requireAccountId(fromId),
                requireAccountId(toId),
                requireKnownCurrency(currencyId),
                requireAmount(amount));
    }

    @Override
    public HistoryPage getHistory(UUID accountId, int page, int pageSize) {
        UUID validatedId = requireAccountId(accountId);
        int validatedPage = requirePositive(page, "page");
        int validatedPageSize = requirePositive(pageSize, "pageSize");
        try {
            int totalEntries = service.countTransactions(validatedId);
            List<TransactionSnapshot> entries = service.getTransactions(validatedId, validatedPage, validatedPageSize)
                    .stream()
                    .map(OpenEcoApiImpl::toTransactionSnapshot)
                    .toList();
            int totalPages = totalEntries == 0 ? 0 : (int) Math.ceil(totalEntries / (double) validatedPageSize);
            return new HistoryPage(validatedPage, validatedPageSize, totalEntries, totalPages, entries);
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to load account history", e);
        }
    }

    @Override
    public HistoryPage getHistory(UUID accountId, String currencyId, int page, int pageSize) {
        return loadHistoryPage(requireAccountId(accountId), requireKnownCurrency(currencyId), page, pageSize, null);
    }

    @Override
    public HistoryPage getHistory(UUID accountId, int page, int pageSize, HistoryFilter filter) {
        if (filter == null || filter.equals(HistoryFilter.NONE)) {
            return getHistory(accountId, page, pageSize);
        }

        if (filter.currencyId() == null) {
            UUID validatedId = requireAccountId(accountId);
            int validatedPage = requirePositive(page, "page");
            int validatedPageSize = requirePositive(pageSize, "pageSize");
            TransactionType type = filter.kind() != null ? mapTransactionType(filter.kind()) : null;
            try {
                int totalEntries = service.countTransactions(validatedId, type, filter.fromMs(), filter.toMs());
                List<TransactionSnapshot> entries = service.getTransactions(
                                validatedId, validatedPage, validatedPageSize, type, filter.fromMs(), filter.toMs())
                        .stream()
                        .map(OpenEcoApiImpl::toTransactionSnapshot)
                        .toList();
                int totalPages = totalEntries == 0 ? 0 : (int) Math.ceil(totalEntries / (double) validatedPageSize);
                return new HistoryPage(validatedPage, validatedPageSize, totalEntries, totalPages, entries);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load filtered account history", e);
            }
        }

        return loadHistoryPage(requireAccountId(accountId), requireKnownCurrency(filter.currencyId()), page, pageSize, filter);
    }

    @Override
    public HistoryPage getHistory(UUID accountId, String currencyId, int page, int pageSize, HistoryFilter filter) {
        return loadHistoryPage(requireAccountId(accountId), requireKnownCurrency(currencyId), page, pageSize, filter);
    }

    @Override
    public int getRankOf(UUID accountId) {
        return service.getRankOf(requireAccountId(accountId));
    }

    @Override
    public int getRankOf(UUID accountId, String currencyId) {
        return service.getRankOf(requireAccountId(accountId), requireKnownCurrency(currencyId));
    }

    @Override
    public BigDecimal getTotalSupply(String currencyId) {
        return service.getTotalSupply(requireKnownCurrency(currencyId));
    }

    @Override
    public BigDecimal getTreasuryBalance(String currencyId) {
        return service.getTreasuryBalance(requireKnownCurrency(currencyId));
    }

    @Override
    public Map<UUID, String> getUUIDNameMap() {
        return service.getUUIDNameMap();
    }

    @Override
    public TransferCheckResult canTransfer(UUID fromId, UUID toId, BigDecimal amount) {
        return service.canTransfer(requireAccountId(fromId), requireAccountId(toId), requireAmount(amount));
    }

    @Override
    public TransferCheckResult canTransfer(UUID fromId, UUID toId, String currencyId, BigDecimal amount) {
        return service.canTransfer(
                requireAccountId(fromId),
                requireAccountId(toId),
                requireKnownCurrency(currencyId),
                requireAmount(amount));
    }

    @Override
    public void logCustomTransaction(UUID accountId, BigDecimal amount, TransactionKind kind) {
        logCustomTransaction(accountId, amount, kind, TransactionMetadata.empty());
    }

    @Override
    public void logCustomTransaction(UUID accountId, String currencyId, BigDecimal amount, TransactionKind kind) {
        logCustomTransaction(accountId, currencyId, amount, kind, TransactionMetadata.empty());
    }

    @Override
    public void logCustomTransaction(UUID accountId, BigDecimal amount, TransactionKind kind, TransactionMetadata metadata) {
        UUID validatedId = requireAccountId(accountId);
        BigDecimal validatedAmount = requirePositiveAmount(amount);
        Objects.requireNonNull(kind, "kind");
        TransactionMetadata validatedMetadata = Objects.requireNonNull(metadata, "metadata");

        Optional<AccountSnapshot> accountOpt = getAccount(validatedId);
        if (accountOpt.isEmpty()) {
            throw new OpenEcoApiException("Account not found: " + validatedId);
        }
        BigDecimal currentBalance = accountOpt.get().balance();

        TransactionEntry entry = new TransactionEntry(
                mapTransactionType(kind),
                null,
                validatedId,
                validatedAmount,
                currentBalance,
                currentBalance,
                System.currentTimeMillis(),
                validatedMetadata.source(),
                validatedMetadata.note());
        service.logCustomTransaction(validatedId, entry);
    }

    @Override
    public void logCustomTransaction(UUID accountId, String currencyId, BigDecimal amount, TransactionKind kind, TransactionMetadata metadata) {
        UUID validatedId = requireAccountId(accountId);
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        BigDecimal validatedAmount = requirePositiveAmount(amount);
        Objects.requireNonNull(kind, "kind");
        TransactionMetadata validatedMetadata = Objects.requireNonNull(metadata, "metadata");

        if (!service.hasAccount(validatedId)) {
            throw new OpenEcoApiException("Account not found: " + validatedId);
        }
        BigDecimal currentBalance = service.getBalance(validatedId, validatedCurrencyId);

        TransactionEntry entry = new TransactionEntry(
                mapTransactionType(kind),
                null,
                validatedId,
                validatedAmount,
                currentBalance,
                currentBalance,
                System.currentTimeMillis(),
                validatedMetadata.source(),
                validatedMetadata.note(),
                validatedCurrencyId);
        service.logCustomTransaction(validatedId, entry);
    }

    @Override
    public List<AccountSnapshot> getTopAccounts(int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be >= 0");
        }
        if (limit == 0) {
            return List.of();
        }
        return service.getLeaderboardPage(0, limit).entries().stream()
                .map(this::toLeaderboardAccountSnapshot)
                .flatMap(Optional::stream)
                .toList();
    }

    @Override
    public List<AccountSnapshot> getTopAccounts(int limit, String currencyId) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be >= 0");
        }
        if (limit == 0) {
            return List.of();
        }
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        return service.getLeaderboardPage(validatedCurrencyId, 0, limit).entries().stream()
                .map(this::toLeaderboardAccountSnapshot)
                .flatMap(Optional::stream)
                .toList();
    }

    @Override
    public LeaderboardPage getTopAccounts(int page, int pageSize) {
        int validatedPage = requirePositive(page, "page");
        int validatedPageSize = requirePositive(pageSize, "pageSize");
        int fromIndex = pageOffset(validatedPage, validatedPageSize);
        LeaderboardView view = service.getLeaderboardPage(fromIndex, validatedPageSize);
        int total = view.totalEntries();
        int totalPages = total == 0 ? 0 : (int) Math.ceil(total / (double) validatedPageSize);
        List<AccountSnapshot> slice = view.entries().stream()
                .map(this::toLeaderboardAccountSnapshot).flatMap(Optional::stream).toList();
        return new LeaderboardPage(validatedPage, validatedPageSize, total, totalPages, slice);
    }

    @Override
    public LeaderboardPage getTopAccounts(int page, int pageSize, String currencyId) {
        int validatedPage = requirePositive(page, "page");
        int validatedPageSize = requirePositive(pageSize, "pageSize");
        String validatedCurrencyId = requireKnownCurrency(currencyId);
        int fromIndex = pageOffset(validatedPage, validatedPageSize);
        LeaderboardView view = service.getLeaderboardPage(
                validatedCurrencyId, fromIndex, validatedPageSize);
        int total = view.totalEntries();
        int totalPages = total == 0 ? 0 : (int) Math.ceil(total / (double) validatedPageSize);
        List<AccountSnapshot> slice = view.entries().stream()
                .map(this::toLeaderboardAccountSnapshot).flatMap(Optional::stream).toList();
        return new LeaderboardPage(validatedPage, validatedPageSize, total, totalPages, slice);
    }

    private static int pageOffset(int page, int pageSize) {
        long raw = (long) Math.max(0, page - 1) * pageSize;
        return raw >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
    }

    @Override
    public EconomyRulesSnapshot getRules() {
        return new EconomyRulesSnapshot(
                getCurrencyInfo(),
                service.getPayCooldownMs(),
                service.getPayTaxRate(),
                service.getPayMinAmount(),
                service.getBalTopCacheTtlMs(),
                service.getHistoryRetentionDays());
    }

    @Override
    public boolean freezeAccount(UUID accountId) {
        return service.freezeAccount(requireAccountId(accountId));
    }

    @Override
    public boolean unfreezeAccount(UUID accountId) {
        return service.unfreezeAccount(requireAccountId(accountId));
    }

    @Override
    public boolean isFrozen(UUID accountId) {
        return service.isFrozen(requireAccountId(accountId));
    }

    @Override
    public CurrencyInfo getCurrencyInfo() {
        return new CurrencyInfo(
                service.getCurrencyId(),
                service.getCurrencySingular(),
                service.getCurrencyPlural(),
                service.getFractionalDigits(),
                service.getStartingBalance(),
                service.getMaxBalance());
    }

    @Override
    public CurrencyInfo getCurrencyInfo(String currencyId) {
        // Returns null for an unknown currency instead of throwing: consumers such as the
        // interest task and the perm-cap listener explicitly null-check this lookup.
        if (currencyId == null || currencyId.isBlank()) {
            return null;
        }
        String validatedCurrencyId = service.getCanonicalCurrencyId(currencyId);
        if (validatedCurrencyId == null) {
            return null;
        }
        return new CurrencyInfo(
                validatedCurrencyId,
                service.getCurrencySingular(validatedCurrencyId),
                service.getCurrencyPlural(validatedCurrencyId),
                service.getFractionalDigits(validatedCurrencyId),
                service.getStartingBalance(validatedCurrencyId),
                service.getMaxBalance(validatedCurrencyId));
    }

    @Override
    public List<CurrencyInfo> getCurrencies() {
        return service.getCurrencyIds().stream()
                .map(this::getCurrencyInfo)
                .toList();
    }

    @Override
    public boolean hasCurrency(String currencyId) {
        return currencyId != null && service.hasCurrency(currencyId);
    }

    @Override
    public String format(BigDecimal amount) {
        return service.format(requireAmount(amount));
    }

    @Override
    public String format(BigDecimal amount, String currencyId) {
        return service.format(requireAmount(amount), requireKnownCurrency(currencyId));
    }

    @Override
    public boolean isPersistableAmount(BigDecimal amount) {
        return AmountBounds.fitsColumn(amount);
    }

    private BalanceChangeResult applyBalanceChange(UUID accountId, BigDecimal amount,
                                                   BalanceMutation mutation) {
        BigDecimal previousBalance = getAccount(accountId).map(AccountSnapshot::balance).orElse(BigDecimal.ZERO);
        EconomyOperationResponse response = mutation.apply(accountId, amount);
        return new BalanceChangeResult(
                mapChangeStatus(response),
            response.amount(),
                previousBalance,
            response.transactionSuccess() ? response.balance() : previousBalance);
    }

    private BalanceChangeResult applyBalanceChange(UUID accountId, String currencyId, BigDecimal amount,
                                                   CurrencyBalanceMutation mutation) {
        BigDecimal previousBalance = service.getBalance(accountId, currencyId);
        EconomyOperationResponse response = mutation.apply(accountId, currencyId, amount);
        return new BalanceChangeResult(
                mapChangeStatus(response),
            response.amount(),
                previousBalance,
            response.transactionSuccess() ? response.balance() : previousBalance);
    }

    private HistoryPage loadHistoryPage(UUID accountId, String currencyId, int page, int pageSize, HistoryFilter filter) {
        int validatedPage = requirePositive(page, "page");
        int validatedPageSize = requirePositive(pageSize, "pageSize");

        if (filter == null || filter.equals(HistoryFilter.NONE)) {
            try {
                int totalEntries = service.countTransactions(accountId, currencyId);
                List<TransactionSnapshot> entries = service.getTransactions(accountId, currencyId, validatedPage, validatedPageSize)
                        .stream()
                        .map(OpenEcoApiImpl::toTransactionSnapshot)
                        .toList();
                int totalPages = totalEntries == 0 ? 0 : (int) Math.ceil(totalEntries / (double) validatedPageSize);
                return new HistoryPage(validatedPage, validatedPageSize, totalEntries, totalPages, entries);
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load account history", e);
            }
        }

        if (filter.currencyId() != null && !currencyId.equalsIgnoreCase(filter.currencyId())) {
            throw new IllegalArgumentException("currencyId does not match HistoryFilter currencyId");
        }

        TransactionType type = filter.kind() != null ? mapTransactionType(filter.kind()) : null;
        try {
            int totalEntries = service.countTransactions(accountId, currencyId, type, filter.fromMs(), filter.toMs());
            List<TransactionSnapshot> entries = service.getTransactions(
                    accountId, currencyId, validatedPage, validatedPageSize, type, filter.fromMs(), filter.toMs())
                    .stream()
                    .map(OpenEcoApiImpl::toTransactionSnapshot)
                    .toList();
            int totalPages = totalEntries == 0 ? 0 : (int) Math.ceil(totalEntries / (double) validatedPageSize);
            return new HistoryPage(validatedPage, validatedPageSize, totalEntries, totalPages, entries);
        } catch (SQLException e) {
            throw new OpenEcoApiException("Failed to load filtered account history", e);
        }
    }

    private AccountOperationResult reconcileExistingAccount(UUID accountId, String validatedName,
                                                            AccountSnapshot current) {
        if (current.lastKnownName().equals(validatedName)) {
            return AccountOperationResult.unchanged(current);
        }

        return switch (service.renameAccountDetailed(accountId, validatedName)) {
            case RENAMED -> getAccount(accountId)
                    .map(AccountOperationResult::renamed)
                    .orElseGet(() -> AccountOperationResult.failed(current, "Account was renamed but could not be reloaded"));
            case NOT_FOUND -> AccountOperationResult.notFound();
            case UNCHANGED -> AccountOperationResult.unchanged(current);
            case NAME_IN_USE -> AccountOperationResult.nameInUse(current);
            case INVALID_NAME -> AccountOperationResult.failed(current, "Invalid account name");
            case PROTECTED -> AccountOperationResult.failed(current, "System accounts cannot be renamed");
            case CANCELLED -> AccountOperationResult.failed(current, "Account rename was cancelled or could not be applied");
        };
    }

    private static AccountSnapshot toAccountSnapshot(AccountRecord record) {
        return toAccountSnapshot(record, record.getBalance());
    }

    private static AccountSnapshot toAccountSnapshot(AccountRecord record, BigDecimal balance) {
        return new AccountSnapshot(
                record.getId(),
                record.getLastKnownName(),
                balance,
                record.getCreatedAt(),
                record.getUpdatedAt(),
                record.isFrozen());
    }

    private Optional<AccountSnapshot> toLeaderboardAccountSnapshot(LeaderboardEntry entry) {
        return service.getAccount(entry.accountId())
                .map(record -> toAccountSnapshot(record, entry.balance()));
    }

    private static TransactionSnapshot toTransactionSnapshot(TransactionEntry entry) {
        return new TransactionSnapshot(
                mapTransactionKind(entry.getType()),
                entry.getCounterpartId(),
                entry.getTargetId(),
                entry.getCurrencyId(),
                entry.getAmount(),
                entry.getBalanceBefore(),
                entry.getBalanceAfter(),
                entry.getTimestamp(),
                entry.getSource(),
                entry.getNote());
    }

    private static TransactionKind mapTransactionKind(TransactionType type) {
        return switch (type) {
            case GIVE -> TransactionKind.GIVE;
            case TAKE -> TransactionKind.TAKE;
            case SET -> TransactionKind.SET;
            case RESET -> TransactionKind.RESET;
            case PAY_SENT -> TransactionKind.PAY_SENT;
            case PAY_RECEIVED -> TransactionKind.PAY_RECEIVED;
            case EXCHANGE_OUT -> TransactionKind.EXCHANGE_OUT;
            case EXCHANGE_IN -> TransactionKind.EXCHANGE_IN;
            case TAX -> TransactionKind.TAX;
        };
    }

    private static TransactionType mapTransactionType(TransactionKind kind) {
        return switch (kind) {
            case GIVE -> TransactionType.GIVE;
            case TAKE -> TransactionType.TAKE;
            case SET -> TransactionType.SET;
            case RESET -> TransactionType.RESET;
            case PAY_SENT -> TransactionType.PAY_SENT;
            case PAY_RECEIVED -> TransactionType.PAY_RECEIVED;
            case EXCHANGE_OUT -> TransactionType.EXCHANGE_OUT;
            case EXCHANGE_IN -> TransactionType.EXCHANGE_IN;
            case TAX -> TransactionType.TAX;
        };
    }

    private static BalanceChangeResult.Status mapChangeStatus(EconomyOperationResponse response) {
        if (response.transactionSuccess()) {
            return BalanceChangeResult.Status.SUCCESS;
        }
        // Machine-readable classification: matching on error text silently broke whenever the
        // wording changed.
        return switch (response.failureReason()) {
            case UNKNOWN_CURRENCY -> BalanceChangeResult.Status.UNKNOWN_CURRENCY;
            case ACCOUNT_NOT_FOUND -> BalanceChangeResult.Status.ACCOUNT_NOT_FOUND;
            case INVALID_AMOUNT -> BalanceChangeResult.Status.INVALID_AMOUNT;
            case INSUFFICIENT_FUNDS -> BalanceChangeResult.Status.INSUFFICIENT_FUNDS;
            case BALANCE_LIMIT -> BalanceChangeResult.Status.BALANCE_LIMIT;
            case FROZEN -> BalanceChangeResult.Status.FROZEN;
            case CANCELLED -> BalanceChangeResult.Status.CANCELLED;
            case NONE -> throw new OpenEcoApiException(
                    "Unexpected balance change failure: " + response.errorMessage());
        };
    }

    private static TransferResult.Status mapTransferStatus(PayResult.Status status) {
        return switch (status) {
            case SUCCESS -> TransferResult.Status.SUCCESS;
            case UNKNOWN_CURRENCY -> TransferResult.Status.UNKNOWN_CURRENCY;
            case COOLDOWN -> TransferResult.Status.COOLDOWN;
            case INSUFFICIENT_FUNDS -> TransferResult.Status.INSUFFICIENT_FUNDS;
            case ACCOUNT_NOT_FOUND -> TransferResult.Status.ACCOUNT_NOT_FOUND;
            case BALANCE_LIMIT -> TransferResult.Status.BALANCE_LIMIT;
            case CANCELLED -> TransferResult.Status.CANCELLED;
            case PAY_DISABLED -> TransferResult.Status.PAY_DISABLED;
            case TOO_HIGH -> TransferResult.Status.TOO_HIGH;
            case ZERO_RECEIVED -> TransferResult.Status.ZERO_RECEIVED;
            case TOO_LOW -> TransferResult.Status.TOO_LOW;
            case INVALID_AMOUNT -> TransferResult.Status.INVALID_AMOUNT;
            case SELF_TRANSFER -> TransferResult.Status.SELF_TRANSFER;
            case FROZEN -> TransferResult.Status.FROZEN;
            case RECEIVER_BLOCKED -> TransferResult.Status.RECEIVER_BLOCKED;
        };
    }

    private static UUID requireAccountId(UUID accountId) {
        return Objects.requireNonNull(accountId, "accountId");
    }

    private static BigDecimal requireAmount(BigDecimal amount) {
        Objects.requireNonNull(amount, "amount");
        if (amount.precision() > 30 || amount.scale() > 18 || amount.scale() < -18) {
            throw new IllegalArgumentException("amount scale or precision is out of supported range");
        }
        return AmountBounds.requirePersistable(amount);
    }

    private String requireKnownCurrency(String currencyId) {
        Objects.requireNonNull(currencyId, "currencyId");
        String validatedCurrencyId = service.getCanonicalCurrencyId(currencyId);
        if (validatedCurrencyId == null) {
            throw new IllegalArgumentException("Unknown currency: " + currencyId);
        }
        return validatedCurrencyId;
    }

    private static BigDecimal requireNonNegativeAmount(BigDecimal amount) {
        BigDecimal validatedAmount = requireAmount(amount);
        if (validatedAmount.signum() < 0) {
            throw new IllegalArgumentException("amount must be >= 0");
        }
        return validatedAmount;
    }

    private static BigDecimal requirePositiveAmount(BigDecimal amount) {
        BigDecimal validatedAmount = requireAmount(amount);
        if (validatedAmount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be > 0");
        }
        return validatedAmount;
    }

    private static String requireName(String name) {
        Objects.requireNonNull(name, "name");
        String trimmed = name.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        if (trimmed.length() > AccountRecord.MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("name must not exceed " + AccountRecord.MAX_NAME_LENGTH + " characters");
        }
        return trimmed;
    }

    private static int requirePositive(int value, String fieldName) {
        if (value <= 0) {
            throw new IllegalArgumentException(fieldName + " must be > 0");
        }
        return value;
    }

    @FunctionalInterface
    private interface BalanceMutation {
        EconomyOperationResponse apply(UUID accountId, BigDecimal amount);
    }

    @FunctionalInterface
    private interface CurrencyBalanceMutation {
        EconomyOperationResponse apply(UUID accountId, String currencyId, BigDecimal amount);
    }
}
