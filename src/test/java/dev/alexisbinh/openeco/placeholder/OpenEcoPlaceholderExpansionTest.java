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

package dev.alexisbinh.openeco.placeholder;

import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OpenEcoPlaceholderExpansionTest {

    @Mock
    private AccountService service;

    @Mock
    private OfflinePlayer player;

    private UUID accountId;
    private OpenEcoPlaceholderExpansion expansion;

    @BeforeEach
    void setUp() {
        accountId = UUID.randomUUID();
        expansion = new OpenEcoPlaceholderExpansion(service, "test");
    }

    @Test
    void balanceFormattedCurrencyPlaceholderUsesRequestedCurrency() {
        when(player.getUniqueId()).thenReturn(accountId);
        when(service.hasCurrency("gems")).thenReturn(true);
        when(service.getBalance(accountId, "gems")).thenReturn(new BigDecimal("12.00"));
        when(service.format(new BigDecimal("12.00"), "gems")).thenReturn("12 Gems");

        assertEquals("12 Gems", expansion.onRequest(player, "balance_formatted_gems"));
    }

    @Test
    void topPlaceholdersUseCurrencySpecificLeaderboard() {
        LeaderboardEntry entry = new LeaderboardEntry(accountId, "Alice", new BigDecimal("5.00"));

        when(service.hasCurrency("gems")).thenReturn(true);
        when(service.getFractionalDigits("gems")).thenReturn(2);
        when(service.getLeaderboardEntry(1, "gems")).thenReturn(entry);
        when(service.format(new BigDecimal("5.00"), "gems")).thenReturn("5 Gems");

        assertEquals("Alice", expansion.onRequest(null, "top_1_name_gems"));
        assertEquals("5.00", expansion.onRequest(null, "top_1_balance_gems"));
        assertEquals("5 Gems", expansion.onRequest(null, "top_1_balance_formatted_gems"));
    }

    @Test
    void lazyTopPlaceholderSharesSnapshotAcrossViewers() {
        OfflinePlayer other = org.mockito.Mockito.mock(OfflinePlayer.class);
        when(service.isLazyAccountModeEnabled()).thenReturn(true);
        when(service.getLeaderboardRefreshIntervalMillis()).thenReturn(30_000L);
        when(service.hasCurrency("gems")).thenReturn(true);
        when(service.getLeaderboardEntry(1, "gems"))
                .thenReturn(new LeaderboardEntry(accountId, "Alice", new BigDecimal("5.00")));
        when(service.supplyAsync(org.mockito.ArgumentMatchers.<Supplier<String>>any()))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(
                        invocation.<Supplier<String>>getArgument(0).get()));

        expansion.onRequest(player, "top_1_name_gems");
        assertEquals("Alice", expansion.onRequest(other, "top_1_name_gems"));

        verify(service, times(1)).getLeaderboardEntry(1, "gems");
        verify(player, never()).getUniqueId();
        verify(other, never()).getUniqueId();
    }

    @Test
    void rawBalancePlaceholdersScaleToCurrencyFractionalDigits() {
        when(player.getUniqueId()).thenReturn(accountId);
        when(service.hasCurrency("gems")).thenReturn(true);
        when(service.getFractionalDigits()).thenReturn(2);
        when(service.getFractionalDigits("gems")).thenReturn(0);
        when(service.getBalance(accountId)).thenReturn(new BigDecimal("150.00000000"));
        when(service.getBalance(accountId, "gems")).thenReturn(new BigDecimal("42.00000000"));
        when(service.getLeaderboardEntry(1, "gems"))
                .thenReturn(new LeaderboardEntry(accountId, "Alice", new BigDecimal("99.12600000")));

        assertEquals("150.00", expansion.onRequest(player, "balance"));
        assertEquals("42", expansion.onRequest(player, "balance_gems"));
        assertEquals("99", expansion.onRequest(null, "top_1_balance_gems"));
    }
}
