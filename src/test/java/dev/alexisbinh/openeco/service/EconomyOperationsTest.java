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
import dev.alexisbinh.openeco.api.TransferPreviewResult;
import dev.alexisbinh.openeco.api.TransferCheckResult;
import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.event.BalanceChangedEvent;
import dev.alexisbinh.openeco.event.PayEvent;
import dev.alexisbinh.openeco.event.PayCompletedEvent;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.DirectTransferResult;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class EconomyOperationsTest {

    private AccountRegistry registry;
    private EconomyConfigSnapshot config;
    private List<TransactionEntry> logged;
    private List<Event> dispatchedEvents;
    private EconomyOperations ops;

    private UUID aliceId;
    private UUID bobId;

    @BeforeEach
    void setUp() {
        registry = new AccountRegistry();
        logged = new ArrayList<>();
        dispatchedEvents = new ArrayList<>();

        aliceId = UUID.randomUUID();
        bobId = UUID.randomUUID();

        config = configWith(0.0, 0, null, 2);

        registry.create(account(aliceId, "Alice", new BigDecimal("10.00")));
        registry.create(account(bobId, "Bob", new BigDecimal("5.00")));

        ops = buildOps(event -> { });
    }

    @Test
    void paymentPolicyAppliesAtPreviewAndCommit() {
        config = configWith(0, 0, null, 2, 0.01, cfg -> {
            cfg.set("pay.per-currency.test.tax-percent", 10);
            cfg.set("pay.per-currency.test.max-amount", 5);
        });
        assertEquals(TransferPreviewResult.Status.TOO_HIGH, ops.previewTransfer(aliceId, bobId, BigDecimal.TEN).status());
        assertEquals(PayResult.Status.TOO_HIGH, ops.pay(aliceId, bobId, BigDecimal.TEN).getStatus());
        assertTrue(logged.isEmpty());
        assertEquals(new BigDecimal("4.50"), ops.pay(aliceId, bobId, BigDecimal.valueOf(5)).getReceived());
        config = configWith(0, 0, null, 2, 0.01, cfg -> cfg.set("pay.per-currency.test.enabled", false));
        assertEquals(PayResult.Status.PAY_DISABLED, ops.pay(aliceId, bobId, BigDecimal.ONE).getStatus());
        assertEquals(TransferPreviewResult.Status.PAY_DISABLED, ops.previewTransfer(aliceId, bobId, BigDecimal.ONE).status());
    }

    @Test
    void cooldownReservationsRespectScopeAndReleaseOnFailure() {
        var clock = new java.util.concurrent.atomic.AtomicLong(1000);
        var cooldown = new PaymentCooldowns(clock::get);
        var gems = cooldown.reserve(aliceId, "gems", 3000);
        assertEquals(0, gems.waitMillis());
        assertTrue(cooldown.reserve(aliceId, "gems", 3000).waitMillis() > 0);
        assertTrue(cooldown.reserve(aliceId, "", 0).waitMillis() > 0);
        var coins = cooldown.reserve(aliceId, "coins", 1000);
        assertEquals(0, coins.waitMillis());
        cooldown.finish(aliceId, "coins", coins, 1000, false);
        cooldown.finish(aliceId, "gems", gems, 3000, true);
        assertEquals(0, cooldown.remaining(aliceId, "coins"));
        assertEquals(3000, cooldown.remaining(aliceId, ""));
        clock.addAndGet(3000);
        var global = cooldown.reserve(aliceId, "", 500);
        assertEquals(0, global.waitMillis());
        cooldown.finish(aliceId, "", global, 500, true);
        assertEquals(500, cooldown.remaining(aliceId, "coins"));
    }

    @Test
    void finishingAnOldPaymentKeepsTheNewAccountsReservation() {
        var cooldown = new PaymentCooldowns(() -> 1000);
        var old = cooldown.reserve(aliceId, "", 500);
        cooldown.remove(aliceId);
        var current = cooldown.reserve(aliceId, "", 500);

        cooldown.finish(aliceId, "", old, 500, false);
        assertTrue(cooldown.reserve(aliceId, "", 500).waitMillis() > 0);
        cooldown.finish(aliceId, "", current, 500, true);
        assertEquals(500, cooldown.remaining(aliceId, ""));
    }

    // ── deposit ──────────────────────────────────────────────────────────────

    @Test
    void deposit_updatesBalanceAndLogsTransaction() {
        EconomyOperationResponse resp = ops.deposit(aliceId, new BigDecimal("3.50"));

        assertTrue(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("13.50").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(1, logged.size());
        assertEquals(TransactionType.GIVE, logged.getFirst().getType());
        assertEquals(0, new BigDecimal("3.50").compareTo(logged.getFirst().getAmount()));
        assertEquals(List.of(BalanceChangeEvent.class, BalanceChangedEvent.class),
            dispatchedEvents.stream().map(Event::getClass).toList());
    }

    @Test
    void deposit_cancelledByEvent_doesNotMutateBalance() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent e) e.setCancelled(true);
        });

        EconomyOperationResponse resp = ops.deposit(aliceId, new BigDecimal("3.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals(EconomyOperationResponse.FailureReason.CANCELLED, resp.failureReason());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
        assertEquals(List.of(BalanceChangeEvent.class), dispatchedEvents.stream().map(Event::getClass).toList());
    }

    @Test
    void deposit_exceedsMaxBalance_returnsFailure() {
        config = configWith(0.0, 0, new BigDecimal("12.00"), 2);
        ops = buildOps(event -> { });

        EconomyOperationResponse resp = ops.deposit(aliceId, new BigDecimal("5.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals(EconomyOperationResponse.FailureReason.BALANCE_LIMIT, resp.failureReason());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void deposit_nonPositiveAmount_returnsFailure() {
        EconomyOperationResponse resp = ops.deposit(aliceId, BigDecimal.ZERO);

        assertFalse(resp.transactionSuccess());
        assertEquals(EconomyOperationResponse.FailureReason.INVALID_AMOUNT, resp.failureReason());
        assertTrue(logged.isEmpty());
    }

    @Test
    void deposit_unknownAccount_returnsFailure() {
        EconomyOperationResponse resp = ops.deposit(UUID.randomUUID(), new BigDecimal("1.00"));

        assertFalse(resp.transactionSuccess());
        assertTrue(logged.isEmpty());
    }

    @Test
    void deposit_listenerMayMutateSameAccountBeforeApply() {
        AtomicBoolean nested = new AtomicBoolean();
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent balanceEvent
                    && balanceEvent.getReason() == BalanceChangeEvent.Reason.GIVE
                    && nested.compareAndSet(false, true)) {
                EconomyOperationResponse nestedResp = ops.withdraw(aliceId, new BigDecimal("1.00"));
                assertTrue(nestedResp.transactionSuccess());
            }
        });

        EconomyOperationResponse resp = ops.deposit(aliceId, new BigDecimal("3.00"));

        assertTrue(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("12.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
    }

    @Test
    void deposit_frozenByListenerBeforeCommit_isRejected() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent balanceEvent
                    && balanceEvent.getReason() == BalanceChangeEvent.Reason.GIVE) {
                AccountRecord record = registry.getLiveRecord(aliceId);
                synchronized (record) {
                    record.setFrozen(true);
                }
            }
        });

        EconomyOperationResponse resp = ops.deposit(aliceId, new BigDecimal("3.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals("Account is frozen", resp.errorMessage());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
        assertEquals(List.of(BalanceChangeEvent.class), dispatchedEvents.stream().map(Event::getClass).toList());
    }

    // ── withdraw ─────────────────────────────────────────────────────────────

    @Test
    void withdraw_updatesBalanceAndLogsTransaction() {
        EconomyOperationResponse resp = ops.withdraw(aliceId, new BigDecimal("4.00"));

        assertTrue(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("6.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(1, logged.size());
        assertEquals(TransactionType.TAKE, logged.getFirst().getType());
    }

    @Test
    void withdraw_cancelledByEvent_doesNotMutateBalance() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent e) e.setCancelled(true);
        });

        EconomyOperationResponse resp = ops.withdraw(aliceId, new BigDecimal("4.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void withdraw_insufficientFunds_returnsFailure() {
        EconomyOperationResponse resp = ops.withdraw(aliceId, new BigDecimal("99.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void withdraw_frozenByListenerBeforeCommit_isRejected() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent balanceEvent
                    && balanceEvent.getReason() == BalanceChangeEvent.Reason.TAKE) {
                AccountRecord record = registry.getLiveRecord(aliceId);
                synchronized (record) {
                    record.setFrozen(true);
                }
            }
        });

        EconomyOperationResponse resp = ops.withdraw(aliceId, new BigDecimal("4.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals("Account is frozen", resp.errorMessage());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
        assertEquals(List.of(BalanceChangeEvent.class), dispatchedEvents.stream().map(Event::getClass).toList());
    }

    // ── set ───────────────────────────────────────────────────────────────────

    @Test
    void set_updatesBalanceToExactValue() {
        EconomyOperationResponse resp = ops.set(aliceId, new BigDecimal("7.00"));

        assertTrue(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("7.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(1, logged.size());
        assertEquals(TransactionType.SET, logged.getFirst().getType());
    }

    @Test
    void set_cancelledByEvent_doesNotMutateBalance() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent e) e.setCancelled(true);
        });

        EconomyOperationResponse resp = ops.set(aliceId, new BigDecimal("7.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void set_exceedsMaxBalance_returnsFailure() {
        config = configWith(0.0, 0, new BigDecimal("5.00"), 2);
        ops = buildOps(event -> { });

        EconomyOperationResponse resp = ops.set(aliceId, new BigDecimal("6.00"));

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
    }

    @Test
    void set_negativeAmount_returnsFailure() {
        EconomyOperationResponse resp = ops.set(aliceId, new BigDecimal("-1.00"));

        assertFalse(resp.transactionSuccess());
        assertTrue(logged.isEmpty());
    }

    @Test
    void set_zeroIsAllowed() {
        EconomyOperationResponse resp = ops.set(aliceId, BigDecimal.ZERO);

        assertTrue(resp.transactionSuccess());
        assertEquals(0, BigDecimal.ZERO.compareTo(registry.getLiveRecord(aliceId).getBalance()));
    }

    // ── reset ─────────────────────────────────────────────────────────────────

    @Test
    void reset_restoresStartingBalance() {
        EconomyOperationResponse resp = ops.reset(aliceId);

        assertTrue(resp.transactionSuccess());
        // starting balance in our test config is 5.00
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(1, logged.size());
        assertEquals(TransactionType.RESET, logged.getFirst().getType());
    }

    @Test
    void reset_cancelledByEvent_doesNotMutateBalance() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent e) e.setCancelled(true);
        });

        EconomyOperationResponse resp = ops.reset(aliceId);

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    // ── audit source ──────────────────────────────────────────────────────────

    @Test
    void deposit_persistsAuditSource() {
        ops.deposit(aliceId, config.currencyId(), new BigDecimal("1.00"), "admin:Alex");

        assertEquals("admin:Alex", logged.getFirst().getSource());
    }

    @Test
    void withdraw_persistsAuditSource() {
        ops.withdraw(aliceId, config.currencyId(), new BigDecimal("1.00"), "admin:Alex");

        assertEquals("admin:Alex", logged.getFirst().getSource());
    }

    @Test
    void set_persistsAuditSource() {
        ops.set(aliceId, config.currencyId(), new BigDecimal("7.00"), "admin:Alex");

        assertEquals("admin:Alex", logged.getFirst().getSource());
    }

    @Test
    void reset_persistsAuditSource() {
        ops.reset(aliceId, config.currencyId(), "console");

        assertEquals("console", logged.getFirst().getSource());
    }

    @Test
    void withdraw_withoutSource_logsNullSource() {
        ops.withdraw(aliceId, config.currencyId(), new BigDecimal("1.00"));

        assertNull(logged.getFirst().getSource());
    }

    // ── pay ───────────────────────────────────────────────────────────────────

    @Test
    void pay_successTransfersExactAmounts() {
        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("4.00").compareTo(result.getSent()));
        assertEquals(0, new BigDecimal("4.00").compareTo(result.getReceived()));
        assertEquals(0, BigDecimal.ZERO.compareTo(result.getTax()));
        assertEquals(0, new BigDecimal("6.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("9.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        // Two transaction entries: PAY_SENT and PAY_RECEIVED
        assertEquals(2, logged.size());
        assertTrue(logged.stream().anyMatch(e -> e.getType() == TransactionType.PAY_SENT));
        assertTrue(logged.stream().anyMatch(e -> e.getType() == TransactionType.PAY_RECEIVED));
        assertEquals(List.of(PayEvent.class, PayCompletedEvent.class, BalanceChangedEvent.class, BalanceChangedEvent.class),
            dispatchedEvents.stream().map(Event::getClass).toList());
    }

    @Test
    void rejectsPayWhenRoundedTaxConsumesThePayment() {
        config = configWith(50, 60, null, 2);
        var amount = new BigDecimal("0.01");
        assertEquals(TransferPreviewResult.Status.ZERO_RECEIVED,
                ops.previewTransfer(aliceId, bobId, amount).status());
        assertEquals(PayResult.Status.ZERO_RECEIVED, ops.pay(aliceId, bobId, amount).getStatus());
        assertTrue(logged.isEmpty());
        assertTrue(dispatchedEvents.isEmpty());
        assertEquals(new BigDecimal("10.00"), registry.getLiveRecord(aliceId).getBalance());
        assertEquals(new BigDecimal("5.00"), registry.getLiveRecord(bobId).getBalance());
        assertEquals(new BigDecimal("0.01"), ops.pay(aliceId, bobId, new BigDecimal("0.02")).getReceived());
        config = configWith(100, 60, null, 2);
        assertEquals(TransferPreviewResult.Status.ZERO_RECEIVED,
                ops.previewTransfer(aliceId, bobId, BigDecimal.ONE).status());
        assertEquals(PayResult.Status.ZERO_RECEIVED, ops.pay(aliceId, bobId, BigDecimal.ONE).getStatus());
    }

    @Test
    void pay_withTaxDeductsTaxFromReceived() {
        config = configWith(10.0, 0, null, 2); // 10% tax
        ops = buildOps(event -> { });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("4.00").compareTo(result.getSent()));
        assertEquals(0, new BigDecimal("0.40").compareTo(result.getTax()));
        assertEquals(0, new BigDecimal("3.60").compareTo(result.getReceived()));
        assertEquals(0, new BigDecimal("6.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("8.60").compareTo(registry.getLiveRecord(bobId).getBalance()));
    }

    @Test
    void pay_withTreasuryTaxDestinationCreditsTreasury() {
        config = configWith(10.0, 0, null, 2, 0.01,
                cfg -> cfg.set("pay.tax-destination", "treasury"));
        registry.create(treasuryAccount(new BigDecimal("1.00")));
        ops = buildOps(event -> { });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("0.40").compareTo(result.getTax()));
        assertEquals(0, new BigDecimal("8.60").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertEquals(0, new BigDecimal("1.40").compareTo(
                registry.getLiveRecord(AccountService.TREASURY_ACCOUNT_ID).getBalance()));
        assertEquals(3, logged.size());
        TransactionEntry taxEntry = logged.stream()
                .filter(e -> e.getType() == TransactionType.TAX)
                .findFirst()
                .orElseThrow();
        assertEquals(AccountService.TREASURY_ACCOUNT_ID, taxEntry.getTargetId());
        assertEquals(aliceId, taxEntry.getCounterpartId());
        assertEquals(0, new BigDecimal("0.40").compareTo(taxEntry.getAmount()));
        assertEquals(List.of(PayEvent.class, PayCompletedEvent.class, BalanceChangedEvent.class,
                        BalanceChangedEvent.class, BalanceChangedEvent.class),
                dispatchedEvents.stream().map(Event::getClass).toList());
        assertEquals(5, dispatchedEvents.size());
    }

    @Test
    void pay_withTreasuryTaxDestinationBurnsTaxWhenTreasuryMissing() {
        config = configWith(10.0, 0, null, 2, 0.01,
                cfg -> cfg.set("pay.tax-destination", "treasury"));
        ops = buildOps(event -> { });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("0.40").compareTo(result.getTax()));
        assertEquals(0, new BigDecimal("8.60").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertEquals(2, logged.size());
        assertTrue(logged.stream().noneMatch(e -> e.getType() == TransactionType.TAX));
    }

    @Test
    void pay_withTreasuryTaxDestinationBurnsTaxWhenTreasuryFrozen() {
        config = configWith(10.0, 0, null, 2, 0.01,
                cfg -> cfg.set("pay.tax-destination", "treasury"));
        registry.create(treasuryAccount(new BigDecimal("1.00")));
        AccountRecord treasury = registry.getLiveRecord(AccountService.TREASURY_ACCOUNT_ID);
        synchronized (treasury) {
            treasury.setFrozen(true);
        }
        ops = buildOps(event -> { });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("0.40").compareTo(result.getTax()));
        assertEquals(0, new BigDecimal("8.60").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertEquals(0, new BigDecimal("1.00").compareTo(
                registry.getLiveRecord(AccountService.TREASURY_ACCOUNT_ID).getBalance()));
        assertEquals(2, logged.size());
    }

    @Test
    void pay_fromTreasuryBurnsTaxInsteadOfCreditingItself() {
        config = configWith(10.0, 0, null, 2, 0.01,
                cfg -> cfg.set("pay.tax-destination", "treasury"));
        registry.create(treasuryAccount(new BigDecimal("10.00")));
        ops = buildOps(event -> { });

        PayResult result = ops.pay(AccountService.TREASURY_ACCOUNT_ID, bobId, new BigDecimal("2.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("0.20").compareTo(result.getTax()));
        assertEquals(0, new BigDecimal("1.80").compareTo(result.getReceived()));
        assertEquals(0, new BigDecimal("8.00").compareTo(
                registry.getLiveRecord(AccountService.TREASURY_ACCOUNT_ID).getBalance()));
        assertEquals(0, new BigDecimal("6.80").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.stream().noneMatch(e -> e.getType() == TransactionType.TAX));
    }

    @Test
    void pay_cancelledByPayEvent_doesNotMutateBalances() {
        ops = buildOps(event -> {
            if (event instanceof PayEvent e) e.setCancelled(true);
        });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertEquals(PayResult.Status.CANCELLED, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
        assertEquals(List.of(PayEvent.class), dispatchedEvents.stream().map(Event::getClass).toList());
    }

    @Test
    void pay_listenerMayMutateSenderBeforeApply() {
        AtomicBoolean nested = new AtomicBoolean();
        ops = buildOps(event -> {
            if (event instanceof PayEvent && nested.compareAndSet(false, true)) {
                EconomyOperationResponse nestedResp = ops.deposit(aliceId, new BigDecimal("2.00"));
                assertTrue(nestedResp.transactionSuccess());
            }
        });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("8.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("9.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
    }

    @Test
    void pay_frozenByListenerBeforeCommit_isRejected() {
        ops = buildOps(event -> {
            if (event instanceof PayEvent) {
                AccountRecord senderRecord = registry.getLiveRecord(aliceId);
                synchronized (senderRecord) {
                    senderRecord.setFrozen(true);
                }
            }
        });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertEquals(PayResult.Status.FROZEN, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
        assertEquals(List.of(PayEvent.class), dispatchedEvents.stream().map(Event::getClass).toList());
    }

    @Test
    void namedPayRejectsRecipientRenamedDuringPayEvent() {
        ops = buildOps(event -> {
            if (event instanceof PayEvent) {
                registry.getLiveRecord(bobId).setLastKnownName("Robert");
            }
        });

        PayResult result = ops.pay(aliceId, bobId, config.currencyId(), BigDecimal.ONE, false, "BOB");

        assertEquals(PayResult.Status.ACCOUNT_NOT_FOUND, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
        assertEquals(List.of(PayEvent.class), dispatchedEvents.stream().map(Event::getClass).toList());
        assertTrue(ops.pay(aliceId, bobId, BigDecimal.ONE).isSuccess());
    }

    @Test
    void pay_balanceLimitPreventsRecipientFromExceeding() {
        config = configWith(0.0, 0, new BigDecimal("6.00"), 2);
        ops = buildOps(event -> { });

        // Bob has 5.00, max is 6.00 — receiving 4.00 would push him to 9.00
        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("4.00"));

        assertEquals(PayResult.Status.BALANCE_LIMIT, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void pay_cooldownBlocksPayBeforeCooldownExpires() {
        config = configWith(0.0, 60, null, 2); // 60 second cooldown
        PaymentCooldowns cooldownMap = new PaymentCooldowns(System::currentTimeMillis);
        var reservation = cooldownMap.reserve(aliceId, "", 60000);
        cooldownMap.finish(aliceId, "", reservation, 60000, true); // just paid now
        ops = new EconomyOperations(registry, () -> config, cooldownMap, logged::add, event -> { }, ignored -> { }, registry::acquireLease);

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("1.00"));

        assertEquals(PayResult.Status.COOLDOWN, result.getStatus());
        assertTrue(result.getCooldownRemainingMs() > 0);
        assertTrue(logged.isEmpty());
    }

    @Test
    void pay_tooLowAmountIsRejected() {
        config = configWith(0.0, 0, null, 2, 0.10);
        ops = buildOps(event -> { });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("0.05"));

        assertEquals(PayResult.Status.TOO_LOW, result.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(result.getSent()));
        assertEquals(0, new BigDecimal("0.10").compareTo(result.getMinimumAmount()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void pay_amountRoundedToZeroIsInvalidWhenMinimumDisabled() {
        config = configWith(0.0, 0, null, 2, 0.0);
        ops = buildOps(event -> { });

        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("0.001"));

        assertEquals(PayResult.Status.INVALID_AMOUNT, result.getStatus());
        assertTrue(logged.isEmpty());
    }

    @Test
    void pay_nonPositiveAmountIsInvalidAmount() {
        PayResult result = ops.pay(aliceId, bobId, BigDecimal.ZERO);

        assertEquals(PayResult.Status.INVALID_AMOUNT, result.getStatus());
    }

    @Test
    void pay_selfTransferIsRejected() {
        PayResult result = ops.pay(aliceId, aliceId, new BigDecimal("1.00"));

        assertEquals(PayResult.Status.SELF_TRANSFER, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void pay_insufficientFundsReturnFailure() {
        PayResult result = ops.pay(aliceId, bobId, new BigDecimal("100.00"));

        assertEquals(PayResult.Status.INSUFFICIENT_FUNDS, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void pay_unknownRecipient_returnsAccountNotFound() {
        PayResult result = ops.pay(aliceId, UUID.randomUUID(), new BigDecimal("1.00"));

        assertEquals(PayResult.Status.ACCOUNT_NOT_FOUND, result.getStatus());
        assertTrue(logged.isEmpty());
    }

    @Test
    void previewTransfer_reportsAllowedAmountsWithoutMutatingState() {
        config = configWith(10.0, 0, null, 2);
        ops = buildOps(event -> { });

        TransferPreviewResult result = ops.previewTransfer(aliceId, bobId, new BigDecimal("4.00"));

        assertEquals(TransferPreviewResult.Status.ALLOWED, result.status());
        assertEquals(0, new BigDecimal("4.00").compareTo(result.sent()));
        assertEquals(0, new BigDecimal("0.40").compareTo(result.tax()));
        assertEquals(0, new BigDecimal("3.60").compareTo(result.received()));
        assertFalse(result.hasMinimumAmount());
        assertNull(result.minimumAmount());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void previewTransfer_reportsCooldownBeforeMutation() {
        config = configWith(0.0, 60, null, 2);
        PaymentCooldowns cooldownMap = new PaymentCooldowns(System::currentTimeMillis);
        var reservation = cooldownMap.reserve(aliceId, "", 60000);
        cooldownMap.finish(aliceId, "", reservation, 60000, true);
        ops = new EconomyOperations(registry, () -> config, cooldownMap, logged::add, event -> { }, ignored -> { }, registry::acquireLease);

        TransferPreviewResult result = ops.previewTransfer(aliceId, bobId, new BigDecimal("1.00"));

        assertEquals(TransferPreviewResult.Status.COOLDOWN, result.status());
        assertTrue(result.cooldownRemainingMs() > 0);
        assertEquals(0, new BigDecimal("1.00").compareTo(result.sent()));
        assertFalse(result.hasMinimumAmount());
        assertNull(result.minimumAmount());
        assertTrue(logged.isEmpty());
    }

    @Test
    void previewTransfer_reportsMinimumAmountWhenTooLow() {
        config = configWith(0.0, 0, null, 2, 0.10);
        ops = buildOps(event -> { });

        TransferPreviewResult result = ops.previewTransfer(aliceId, bobId, new BigDecimal("0.05"));

        assertEquals(TransferPreviewResult.Status.TOO_LOW, result.status());
        assertTrue(result.hasMinimumAmount());
        assertEquals(0, new BigDecimal("0.10").compareTo(result.minimumAmount()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void previewTransfer_amountRoundedToZeroIsInvalidWhenMinimumDisabled() {
        config = configWith(0.0, 0, null, 2, 0.0);
        ops = buildOps(event -> { });

        TransferPreviewResult result = ops.previewTransfer(aliceId, bobId, new BigDecimal("0.001"));

        assertEquals(TransferPreviewResult.Status.INVALID_AMOUNT, result.status());
        assertTrue(logged.isEmpty());
    }

    @Test
    void previewTransfer_frozenRecipientIsRejected() {
        AccountRecord recipient = registry.getLiveRecord(bobId);
        synchronized (recipient) {
            recipient.setFrozen(true);
        }

        TransferPreviewResult result = ops.previewTransfer(aliceId, bobId, new BigDecimal("1.00"));

        assertEquals(TransferPreviewResult.Status.FROZEN, result.status());
        assertTrue(logged.isEmpty());
    }

    @Test
    void payBlockedRecipientRejectsPayAndPreviewUnlessBypassedButAllowsDepositAndDirectTransfer() {
        AccountRecord recipient = registry.getLiveRecord(bobId);
        synchronized (recipient) {
            recipient.setPayBlocked(true);
        }

        TransferPreviewResult blockedPreview = ops.previewTransfer(aliceId, bobId, config.currencyId(), new BigDecimal("1.00"), false);
        assertEquals(TransferPreviewResult.Status.RECEIVER_BLOCKED, blockedPreview.status());
        TransferPreviewResult bypassedPreview = ops.previewTransfer(aliceId, bobId, config.currencyId(), new BigDecimal("1.00"), true);
        assertEquals(TransferPreviewResult.Status.ALLOWED, bypassedPreview.status());

        PayResult blockedPay = ops.pay(aliceId, bobId, config.currencyId(), new BigDecimal("1.00"), false);
        assertEquals(PayResult.Status.RECEIVER_BLOCKED, blockedPay.getStatus());
        assertTrue(logged.isEmpty());

        assertTrue(ops.deposit(bobId, new BigDecimal("2.00")).transactionSuccess());
        assertTrue(ops.directTransfer(aliceId, bobId, new BigDecimal("1.00")).isSuccess());
        assertTrue(ops.pay(aliceId, bobId, config.currencyId(), new BigDecimal("1.00"), true).isSuccess());
        assertEquals(0, new BigDecimal("8.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("9.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
    }

    @Test
    void payBlockedEnabledInsidePayEventIsRejectedOnPostEventRecheck() {
        ops = buildOps(event -> {
            if (event instanceof PayEvent) {
                registry.getLiveRecord(bobId).setPayBlocked(true);
            }
        });

        PayResult result = ops.pay(aliceId, bobId, config.currencyId(), new BigDecimal("1.00"), false);

        assertEquals(PayResult.Status.RECEIVER_BLOCKED, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void payUsesPerCurrencyMinimumAmountAndZeroOverrideDisablesGlobalMinimum() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("currencies.default", "coins");
        cfg.set("currencies.definitions.coins.name-singular", "Coin");
        cfg.set("currencies.definitions.coins.name-plural", "Coins");
        cfg.set("currencies.definitions.coins.decimal-digits", 2);
        cfg.set("currencies.definitions.gems.name-singular", "Gem");
        cfg.set("currencies.definitions.gems.name-plural", "Gems");
        cfg.set("currencies.definitions.gems.decimal-digits", 2);
        cfg.set("currencies.definitions.tokens.name-singular", "Token");
        cfg.set("currencies.definitions.tokens.name-plural", "Tokens");
        cfg.set("currencies.definitions.tokens.decimal-digits", 2);
        cfg.set("pay.min-amount", 0.50);
        cfg.set("pay.per-currency.gems.min-amount", 2.00);
        cfg.set("pay.per-currency.tokens.min-amount", 0);
        config = EconomyConfigSnapshot.from(cfg);

        registry.clear();
        registry.create(new AccountRecord(aliceId, "Alice", "coins",
                Map.of("coins", new BigDecimal("10.00"), "gems", new BigDecimal("10.00"), "tokens", new BigDecimal("10.00")), 1L, 1L));
        registry.create(new AccountRecord(bobId, "Bob", "coins",
                Map.of("coins", BigDecimal.ZERO, "gems", BigDecimal.ZERO, "tokens", BigDecimal.ZERO), 1L, 1L));
        ops = buildOps(event -> { });

        PayResult gemsTooLow = ops.pay(aliceId, bobId, "gems", new BigDecimal("1.00"));
        assertEquals(PayResult.Status.TOO_LOW, gemsTooLow.getStatus());
        assertEquals(0, new BigDecimal("2.00").compareTo(gemsTooLow.getMinimumAmount()));

        PayResult coinsTooLow = ops.pay(aliceId, bobId, "coins", new BigDecimal("0.25"));
        assertEquals(PayResult.Status.TOO_LOW, coinsTooLow.getStatus());
        assertEquals(0, new BigDecimal("0.50").compareTo(coinsTooLow.getMinimumAmount()));

        PayResult tokensAllowed = ops.pay(aliceId, bobId, "tokens", new BigDecimal("0.01"));
        assertEquals(PayResult.Status.SUCCESS, tokensAllowed.getStatus());
    }

    @Test
    void directTransfer_bypassesPayTaxAndCooldown() {
        config = configWith(10.0, 60, null, 2, 0.10);
        PaymentCooldowns cooldownMap = new PaymentCooldowns(System::currentTimeMillis);
        var reservation = cooldownMap.reserve(aliceId, "", 60000);
        cooldownMap.finish(aliceId, "", reservation, 60000, true);
        ops = new EconomyOperations(registry, () -> config, cooldownMap, logged::add, event -> { }, ignored -> { }, registry::acquireLease);

        DirectTransferResult result = ops.directTransfer(aliceId, bobId, new BigDecimal("0.05"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("9.95").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.05").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertEquals(2, logged.size());
        assertTrue(dispatchedEvents.stream().noneMatch(PayEvent.class::isInstance));
    }

    /**
     * Vault/API transfers previously dispatched only post-hoc events, so a listener such as the
     * perm-cap enhancement could not veto them. The recipient-side pre-event must be cancellable.
     */
    @Test
    void directTransfer_cancelledRecipientEvent_doesNotMoveMoney() {
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent change
                    && change.getReason() == BalanceChangeEvent.Reason.PAY_RECEIVED) {
                change.setCancelled(true);
            }
        });

        DirectTransferResult result = ops.directTransfer(aliceId, bobId, new BigDecimal("1.00"));

        assertEquals(DirectTransferResult.Status.CANCELLED, result.status());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertEquals(0, new BigDecimal("5.00").compareTo(registry.getLiveRecord(bobId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    // ── canDeposit / canWithdraw ───────────────────────────────────────────────

    @Test
    void canDeposit_withinLimitSucceeds() {
        config = configWith(0.0, 0, new BigDecimal("15.00"), 2);
        ops = buildOps(event -> { });

        BalanceCheckResult resp = ops.canDeposit(aliceId, new BigDecimal("3.00"));

        assertTrue(resp.isAllowed());
        assertEquals(0, new BigDecimal("13.00").compareTo(resp.resultingBalance()));
    }

    @Test
    void canDeposit_wouldExceedMaxBalanceFails() {
        config = configWith(0.0, 0, new BigDecimal("12.00"), 2);
        ops = buildOps(event -> { });

        // Alice has 10.00, max 12.00, depositing 5.00 would give 15.00 > 12.00
        BalanceCheckResult resp = ops.canDeposit(aliceId, new BigDecimal("5.00"));

        assertFalse(resp.isAllowed());
    }

    @Test
    void canDeposit_amountRoundedToZeroFails() {
        BalanceCheckResult resp = ops.canDeposit(aliceId, new BigDecimal("0.001"));

        assertFalse(resp.isAllowed());
        assertEquals(BalanceCheckResult.Status.INVALID_AMOUNT, resp.status());
    }

    @Test
    void canWithdraw_sufficientFundsSucceeds() {
        BalanceCheckResult resp = ops.canWithdraw(aliceId, new BigDecimal("8.00"));

        assertTrue(resp.isAllowed());
        assertEquals(0, new BigDecimal("2.00").compareTo(resp.resultingBalance()));
    }

    @Test
    void canWithdraw_insufficientFundsFails() {
        BalanceCheckResult resp = ops.canWithdraw(aliceId, new BigDecimal("15.00"));

        assertFalse(resp.isAllowed());
    }

    @Test
    void canWithdraw_amountRoundedToZeroFails() {
        BalanceCheckResult resp = ops.canWithdraw(aliceId, new BigDecimal("0.001"));

        assertFalse(resp.isAllowed());
        assertEquals(BalanceCheckResult.Status.INVALID_AMOUNT, resp.status());
    }

    @Test
    void deposit_amountRoundedToZeroFailsWithoutMutation() {
        EconomyOperationResponse resp = ops.deposit(aliceId, new BigDecimal("0.001"));

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void withdraw_amountRoundedToZeroFailsWithoutMutation() {
        EconomyOperationResponse resp = ops.withdraw(aliceId, new BigDecimal("0.001"));

        assertFalse(resp.transactionSuccess());
        assertEquals(0, new BigDecimal("10.00").compareTo(registry.getLiveRecord(aliceId).getBalance()));
        assertTrue(logged.isEmpty());
    }

    @Test
    void canTransfer_amountRoundedToZeroIsInvalidWhenMinimumDisabled() {
        config = configWith(0.0, 0, null, 2, 0.0);
        ops = buildOps(event -> { });

        TransferCheckResult result = ops.canTransfer(aliceId, bobId, new BigDecimal("0.001"));

        assertEquals(TransferCheckResult.Status.INVALID_AMOUNT, result.status());
    }

    @Test
    void canTransfer_frozenRecipientIsRejected() {
        AccountRecord recipient = registry.getLiveRecord(bobId);
        synchronized (recipient) {
            recipient.setFrozen(true);
        }

        TransferCheckResult result = ops.canTransfer(aliceId, bobId, new BigDecimal("1.00"));

        assertEquals(TransferCheckResult.Status.FROZEN, result.status());
    }

    @Test
    void operationsRejectAmountsOrResultingBalancesBeyondStorageColumnCapacity() {
        BigDecimal unpersistable = new BigDecimal("1E+30");
        BigDecimal nearMax = new BigDecimal("9999999999999999999999.00");

        assertEquals(BalanceCheckResult.Status.INVALID_AMOUNT, ops.canDeposit(aliceId, unpersistable).status());
        assertEquals(EconomyOperationResponse.FailureReason.INVALID_AMOUNT, ops.deposit(aliceId, unpersistable).failureReason());
        assertEquals(EconomyOperationResponse.FailureReason.INVALID_AMOUNT, ops.withdraw(aliceId, unpersistable).failureReason());
        assertEquals(EconomyOperationResponse.FailureReason.BALANCE_LIMIT, ops.set(aliceId, unpersistable).failureReason());
        assertEquals(DirectTransferResult.Status.INVALID_AMOUNT, ops.directTransfer(aliceId, bobId, unpersistable).status());
        assertEquals(PayResult.Status.INVALID_AMOUNT, ops.pay(aliceId, bobId, unpersistable).getStatus());

        assertTrue(ops.set(aliceId, nearMax).transactionSuccess());
        assertEquals(BalanceCheckResult.Status.BALANCE_LIMIT, ops.canDeposit(aliceId, new BigDecimal("10.00")).status());
        assertEquals(EconomyOperationResponse.FailureReason.BALANCE_LIMIT, ops.deposit(aliceId, new BigDecimal("10.00")).failureReason());
    }

    @Test
    void convertCurrency_insufficientFundsDoesNotDispatchPreEvents() {
        config = multiCurrencyConfig(new BigDecimal("1000.00"));
        UUID convertId = UUID.randomUUID();
        AccountRecord convertAccount = new AccountRecord(convertId, "ConvertUser", "coins",
                Map.of("coins", new BigDecimal("10.00"), "gems", BigDecimal.ZERO), 1L, 1L);
        registry.create(convertAccount);
        ops = buildOps(event -> { });

        dev.alexisbinh.openeco.api.ExchangeResult result = ops.convertCurrency(
                convertId, "coins", "gems", new BigDecimal("25.00"), new BigDecimal("5"));

        assertEquals(dev.alexisbinh.openeco.api.ExchangeResult.Status.INSUFFICIENT_FUNDS, result.status());
        assertTrue(dispatchedEvents.isEmpty(),
                "convertCurrency must not dispatch BalanceChangeEvent with a negative newBalance");
    }

    @Test
    void convertCurrency_balanceLimitDoesNotDispatchPreEvents() {
        config = multiCurrencyConfig(new BigDecimal("100.00"));
        UUID convertId = UUID.randomUUID();
        AccountRecord convertAccount = new AccountRecord(convertId, "ConvertUser", "coins",
                Map.of("coins", new BigDecimal("500.00"), "gems", new BigDecimal("95.00")), 1L, 1L);
        registry.create(convertAccount);
        ops = buildOps(event -> { });

        dev.alexisbinh.openeco.api.ExchangeResult result = ops.convertCurrency(
                convertId, "coins", "gems", new BigDecimal("50.00"), new BigDecimal("10.00"));

        assertEquals(dev.alexisbinh.openeco.api.ExchangeResult.Status.BALANCE_LIMIT, result.status());
        assertTrue(dispatchedEvents.isEmpty(),
                "convertCurrency must not dispatch BalanceChangeEvent when destination exceeds max-balance");
    }

    @Test
    void convertCurrency_successDispatchesEventsWithExactCommittedBalances() {
        config = multiCurrencyConfig(new BigDecimal("1000.00"));
        UUID convertId = UUID.randomUUID();
        AccountRecord convertAccount = new AccountRecord(convertId, "ConvertUser", "coins",
                Map.of("coins", new BigDecimal("100.00"), "gems", new BigDecimal("20.00")), 1L, 1L);
        registry.create(convertAccount);
        ops = buildOps(event -> { });

        dev.alexisbinh.openeco.api.ExchangeResult result = ops.convertCurrency(
                convertId, "coins", "gems", new BigDecimal("40.00"), new BigDecimal("10.00"));

        assertTrue(result.isSuccess());
        assertEquals(0, new BigDecimal("60.00").compareTo(result.fromBalanceAfter()));
        assertEquals(0, new BigDecimal("30.00").compareTo(result.toBalanceAfter()));
        assertEquals(4, dispatchedEvents.size());
        BalanceChangedEvent debitChanged = (BalanceChangedEvent) dispatchedEvents.get(2);
        BalanceChangedEvent creditChanged = (BalanceChangedEvent) dispatchedEvents.get(3);
        assertEquals(0, new BigDecimal("60.00").compareTo(debitChanged.getNewBalance()));
        assertEquals(0, new BigDecimal("30.00").compareTo(creditChanged.getNewBalance()));
    }

    @Test
    void payAbortsWhenSenderIsDeletedDuringPayEvent() {
        UUID senderId = UUID.randomUUID();
        UUID receiverId = UUID.randomUUID();
        AccountRecord sender = account(senderId, "Sender", new BigDecimal("100.00"));
        AccountRecord receiver = account(receiverId, "Receiver", new BigDecimal("10.00"));
        registry.create(sender);
        registry.create(receiver);
        ops = buildOps(event -> {
            if (event instanceof PayEvent) {
                registry.remove(senderId, sender);
            }
        });

        PayResult result = ops.pay(senderId, receiverId, new BigDecimal("25.00"));

        assertEquals(PayResult.Status.ACCOUNT_NOT_FOUND, result.getStatus());
        assertEquals(0, new BigDecimal("10.00").compareTo(receiver.getBalance()));
        assertEquals(0, logged.size());
    }

    @Test
    void directTransferAbortsWhenSenderIsDeletedDuringBalanceChangeEvent() {
        UUID senderId = UUID.randomUUID();
        UUID receiverId = UUID.randomUUID();
        AccountRecord sender = account(senderId, "Sender", new BigDecimal("100.00"));
        AccountRecord receiver = account(receiverId, "Receiver", new BigDecimal("10.00"));
        registry.create(sender);
        registry.create(receiver);
        ops = buildOps(event -> {
            if (event instanceof BalanceChangeEvent change && change.getPlayerId().equals(senderId)) {
                registry.remove(senderId, sender);
            }
        });

        DirectTransferResult result = ops.directTransfer(senderId, receiverId, config.currencyId(), new BigDecimal("25.00"));

        assertEquals(DirectTransferResult.Status.ACCOUNT_NOT_FOUND, result.status());
        assertEquals(0, new BigDecimal("10.00").compareTo(receiver.getBalance()));
        assertEquals(0, logged.size());
    }

    private static EconomyConfigSnapshot multiCurrencyConfig(BigDecimal gemsMaxBalance) {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("currencies.default", "coins");
        cfg.set("currencies.definitions.coins.name-singular", "Coin");
        cfg.set("currencies.definitions.coins.name-plural", "Coins");
        cfg.set("currencies.definitions.coins.decimal-digits", 2);
        cfg.set("currencies.definitions.coins.starting-balance", 0.0);
        cfg.set("currencies.definitions.coins.max-balance", -1);
        cfg.set("currencies.definitions.gems.name-singular", "Gem");
        cfg.set("currencies.definitions.gems.name-plural", "Gems");
        cfg.set("currencies.definitions.gems.decimal-digits", 2);
        cfg.set("currencies.definitions.gems.starting-balance", 0.0);
        cfg.set("currencies.definitions.gems.max-balance", gemsMaxBalance != null ? gemsMaxBalance.doubleValue() : -1);
        return EconomyConfigSnapshot.from(cfg);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private EconomyOperations buildOps(Consumer<Event> listener) {
        return new EconomyOperations(registry, () -> config, new PaymentCooldowns(System::currentTimeMillis),
                logged::add, event -> {
                    dispatchedEvents.add(event);
                    listener.accept(event);
                }, ignored -> { }, registry::acquireLease);
    }

    private AccountRecord account(UUID id, String name, BigDecimal balance) {
        return new AccountRecord(id, name, config.currencyId(), Map.of(config.currencyId(), balance), 1L, 1L);
    }

    private AccountRecord treasuryAccount(BigDecimal balance) {
        return new AccountRecord(AccountService.TREASURY_ACCOUNT_ID, "Server-Treasury",
                config.currencyId(), Map.of(config.currencyId(), balance), 1L, 1L, true);
    }

    private static EconomyConfigSnapshot configWith(double taxPercent, long cooldownSec,
                                                     BigDecimal maxBalance, int decimals) {
        return configWith(taxPercent, cooldownSec, maxBalance, decimals, 0.01);
    }

    private static EconomyConfigSnapshot configWith(double taxPercent, long cooldownSec,
                                                     BigDecimal maxBalance, int decimals,
                                                     double minAmount) {
        return configWith(taxPercent, cooldownSec, maxBalance, decimals, minAmount, cfg -> { });
    }

    private static EconomyConfigSnapshot configWith(double taxPercent, long cooldownSec,
                                                     BigDecimal maxBalance, int decimals,
                                                     double minAmount,
                                                     Consumer<YamlConfiguration> customizer) {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("currency.id", "test");
        cfg.set("currency.name-singular", "Dollar");
        cfg.set("currency.name-plural", "Dollars");
        cfg.set("currency.decimal-digits", decimals);
        cfg.set("currency.starting-balance", 5.00);
        cfg.set("currency.max-balance", maxBalance != null ? maxBalance.doubleValue() : -1);
        cfg.set("pay.cooldown-seconds", cooldownSec);
        cfg.set("pay.tax-percent", taxPercent);
        cfg.set("pay.min-amount", minAmount);
        cfg.set("baltop.refresh-interval-seconds", 30);
        cfg.set("history.retention-days", -1);
        customizer.accept(cfg);
        return EconomyConfigSnapshot.from(cfg);
    }
}
