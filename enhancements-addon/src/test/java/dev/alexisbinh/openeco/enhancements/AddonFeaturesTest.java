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

package dev.alexisbinh.openeco.enhancements;

import dev.alexisbinh.openeco.api.*;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AddonFeaturesTest {
    private final OpenEcoApi api = mock(OpenEcoApi.class);
    private final UUID player = UUID.randomUUID();

    @Test void walletHidesZeroBalancesAndKeepsCurrencyInHistoryLink() {
        var balances = new LinkedHashMap<String, BigDecimal>();
        balances.put("gems", BigDecimal.ZERO);
        balances.put("coins", BigDecimal.TEN);
        when(api.getBalances(player)).thenReturn(Optional.of(balances));
        when(api.format(BigDecimal.TEN, "coins")).thenReturn("10 coins");
        when(api.getCommandInfo("history")).thenReturn(Optional.of("eco:ledger"));
        var reply = new WalletCommand(api, true).run(request());
        assertEquals(List.of("coins  10 coins"), reply.lines());
        assertEquals("/eco:ledger self 1 coins", reply.links().getFirst().command());
    }

    @Test void previewCallsTheReadOnlyApiWithoutExecutingATransfer() {
        var preview = new TransferPreviewResult(TransferPreviewResult.Status.ALLOWED, BigDecimal.TEN,
                BigDecimal.valueOf(9), BigDecimal.ONE, 0, null);
        when(api.previewPayment(player, "Bob", "10", "gems", false))
                .thenReturn(new PaymentPreviewSnapshot(UUID.randomUUID(), "Bob", "gems", preview));
        when(api.getCommandInfo("pay")).thenReturn(Optional.of("openeco:pay"));
        var result = new PaymentCommands(api).preview(request("Bob", "10", "gems"));
        assertEquals("Preview · Bob", result.heading());
        verify(api, never()).transfer(any(), any(), anyString(), any());
    }

    @Test void historyKeepsATimeWindowAcrossPages() {
        long now = 1_000_000_000;
        var query = HistoryQuery.parse(new String[]{"self", "--all-currencies", "--type", "pay_received", "--since", "7d"}, now);
        var next = HistoryQuery.parse(query.command(2).split(" ", 2)[1].split(" "), now + 1000);
        assertEquals(2, next.page());
        assertEquals(query.from(), next.from());
        assertEquals(now, next.to());
        assertEquals(TransactionKind.PAY_RECEIVED, next.kind());
        assertTrue(next.allCurrencies());
        assertThrows(IllegalArgumentException.class, () -> HistoryQuery.parse(
                new String[]{"self", "gems", "--all-currencies"}, now));
    }

    @Test void transactionRepliesRequireThePermissionForTheirOwnTarget() {
        UUID other = UUID.randomUUID();
        when(api.getHistory(any(), eq("gems"), eq(1), eq(10), any(HistoryFilter.class)))
                .thenReturn(new HistoryPage(1, 10, 0, 0, List.of()));
        var command = new TransactionsCommand(api, 10);
        var ownReply = command.run(request("self", "gems"));
        var otherReply = command.run(new AddonCommandRunner.Request(player, "Alice", false,
                true, true, ignored -> false, new String[]{other.toString(), "gems"}));
        var sender = mock(CommandSender.class);
        when(sender.hasPermission("openeco.command.history")).thenReturn(true, false);
        when(sender.hasPermission("openeco.command.history.others")).thenReturn(true);
        when(sender.hasPermission("openeco.enhancements.transactions.others")).thenReturn(true, false);

        assertTrue(ownReply.mayShowTo(sender));
        assertFalse(ownReply.mayShowTo(sender));
        assertTrue(otherReply.mayShowTo(sender));
        assertFalse(otherReply.mayShowTo(sender));
        assertTrue(new AddonCommandRunner.Reply("Wallet", List.of()).mayShowTo(sender));
    }

    @Test void adjustsOnlyAllowedOperationsAndKeepsTheReason() {
        var target = new AccountSnapshot(UUID.randomUUID(), "Bob", BigDecimal.ZERO, 0, 0, false);
        when(api.findByName("Bob")).thenReturn(Optional.of(target));
        when(api.parseAmount("10", false)).thenReturn(BigDecimal.TEN);
        when(api.format(BigDecimal.TEN, "gems")).thenReturn("10 gems");
        when(api.adjustBalance(any(), eq("Bob"))).thenAnswer(call -> {
            BalanceAdjustment request = call.getArgument(0);
            assertEquals(new TransactionMetadata("admin:Alice", "Hoàn đơn"), request.metadata());
            return new BalanceChangeResult(BalanceChangeResult.Status.SUCCESS, BigDecimal.TEN,
                    BigDecimal.ZERO, BigDecimal.TEN);
        });
        var command = new EcoAdjustCommand(api);
        assertThrows(IllegalArgumentException.class, () -> command.run(request("take", "Bob", "10", "gems", "--reason", "Test")));
        assertEquals("Balance adjusted · Bob", command.run(request("give", "Bob", "10", "gems", "--reason", "Hoàn", "đơn")).heading());
        verify(api, times(1)).adjustBalance(any(), anyString());
    }

    @Test void reportsCurrencyRulesAndRemainingSecondsThroughThePlaceholderProvider() {
        when(api.hasCurrency("test_gems")).thenReturn(true);
        when(api.getPaymentRules("test_gems")).thenReturn(new PaymentRulesSnapshot("test_gems", true,
                null, null, BigDecimal.TWO, "treasury", 30000, false, BigDecimal.TEN, 0, 30000));
        when(api.getPayCooldownRemaining(player, "test_gems")).thenReturn(1001L);
        var provider = new EnhancementPlaceholders(null, api);
        assertEquals("2", provider.resolve(null, "pay_tax_test_gems"));
        assertEquals("0", provider.resolve(player, "pay_max_test_gems"));
        assertEquals("2", provider.resolve(player, "pay_cooldown_remaining_test_gems"));
        assertEquals("", provider.resolve(null, "pay_cooldown_remaining_test_gems"));
    }

    private AddonCommandRunner.Request request(String... args) {
        return new AddonCommandRunner.Request(player, "Alice", false, true, false, "give"::equals, args);
    }
}
