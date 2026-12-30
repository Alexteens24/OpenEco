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

package dev.alexisbinh.openeco.enhancements.interest;

import dev.alexisbinh.openeco.api.BalanceChangeResult;
import dev.alexisbinh.openeco.api.CurrencyInfo;
import dev.alexisbinh.openeco.api.EconomyRulesSnapshot;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.api.TransactionKind;
import dev.alexisbinh.openeco.api.TransactionMetadata;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InterestTaskTest {

    @Mock
    private OpenEcoApi api;

    @Mock
    private JavaPlugin plugin;

    @Mock
    private Logger logger;

    private YamlConfiguration config;
    private UUID accountId;
    private InterestTask task;

    @BeforeEach
    void setUp() {
        config = new YamlConfiguration();
        config.set("interest.rate", 5.0);
        config.set("interest.interval-seconds", 31557600L);
        config.set("interest.min-balance", 0.0);
        config.set("interest.max-per-interval", 0.0);

        accountId = UUID.randomUUID();

        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(logger);
        lenient().when(api.getRules()).thenReturn(new EconomyRulesSnapshot(
                new CurrencyInfo("coins", "coin", "coins", 2, BigDecimal.ZERO, null),
                0,
                BigDecimal.ZERO,
                null,
                0,
                0));
        lenient().when(api.getUUIDNameMap()).thenReturn(Map.of(accountId, "Alice"));
        lenient().when(api.getBalance(accountId, "coins")).thenReturn(new BigDecimal("100.00"));
        lenient().when(api.deposit(eq(accountId), eq("coins"), eq(new BigDecimal("5.00")), eq("interest")))
                .thenReturn(new BalanceChangeResult(
                        BalanceChangeResult.Status.SUCCESS,
                        new BigDecimal("5.00"),
                        new BigDecimal("100.00"),
                        new BigDecimal("105.00")));

        task = new InterestTask(api, plugin);
    }

    /**
     * The cycle runs on the async scheduler (the plugin schedules it there). It must not hop to
     * the global region scheduler, and the deposit must carry the configured source tag so
     * interest is distinguishable from admin gifts in history.
     */
    @Test
    void successfulInterestDepositUsesConfiguredSourceWithoutDuplicateHistory() {
        task.run();

        verify(api).deposit(accountId, "coins", new BigDecimal("5.00"), "interest");
        verify(logger).log(Level.INFO, "[Interest] Cycle complete — credited: 1, skipped/error: 0");
        verify(api, never()).logCustomTransaction(
            eq(accountId),
            any(BigDecimal.class),
            any(TransactionKind.class),
            any(TransactionMetadata.class));
    }

    @Test
    void cycleWithNoOnlinePlayersLogsAtFine() {
        config.set("interest.online-only", true);
        Server server = mock(Server.class);
        doReturn(List.of()).when(server).getOnlinePlayers();
        when(plugin.getServer()).thenReturn(server);

        task.run();

        verify(logger).log(Level.FINE, "[Interest] Cycle complete — credited: 0, skipped/error: 0");
    }

    @Test
    void cycleWithAnAccountErrorLogsAtInfoEvenWithoutCredits() {
        when(api.getBalance(accountId, "coins")).thenThrow(new IllegalStateException("Balance unavailable"));

        task.run();

        verify(logger).warning("[Interest] Error processing account " + accountId + ": Balance unavailable");
        verify(logger).log(Level.INFO, "[Interest] Cycle complete — credited: 0, skipped/error: 1");
    }

    @Test
    void blankSourceIsPassedAsNull() {
        config.set("interest.source", "");
        when(api.deposit(eq(accountId), eq("coins"), eq(new BigDecimal("5.00")), isNull()))
                .thenReturn(new BalanceChangeResult(
                        BalanceChangeResult.Status.SUCCESS,
                        new BigDecimal("5.00"),
                        new BigDecimal("100.00"),
                        new BigDecimal("105.00")));

        task.run();

        verify(api).deposit(accountId, "coins", new BigDecimal("5.00"), null);
    }

    @Test
    void onlineOnlyCreditsOnlinePlayersWithoutScanningAllAccounts() {
        config.set("interest.online-only", true);
        Server server = mock(Server.class);
        Player onlinePlayer = mock(Player.class);
        when(onlinePlayer.getUniqueId()).thenReturn(accountId);
        doReturn(List.of(onlinePlayer)).when(server).getOnlinePlayers();
        when(plugin.getServer()).thenReturn(server);

        task.run();

        verify(api, never()).getUUIDNameMap();
        verify(api).deposit(accountId, "coins", new BigDecimal("5.00"), "interest");
    }

    @Test
    void multiAccountCycleCreditsEveryAccountInConcurrentWaves() {
        Map<UUID, String> manyAccounts = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            UUID id = UUID.randomUUID();
            manyAccounts.put(id, "Player" + i);
            when(api.getBalance(id, "coins")).thenReturn(new BigDecimal("100.00"));
            when(api.deposit(eq(id), eq("coins"), eq(new BigDecimal("5.00")), eq("interest")))
                    .thenReturn(new BalanceChangeResult(
                            BalanceChangeResult.Status.SUCCESS,
                            new BigDecimal("5.00"),
                            new BigDecimal("100.00"),
                            new BigDecimal("105.00")));
        }
        when(api.getUUIDNameMap()).thenReturn(manyAccounts);

        task.run();

        for (UUID id : manyAccounts.keySet()) {
            verify(api).deposit(id, "coins", new BigDecimal("5.00"), "interest");
        }
    }

    @Test
    void invalidSourceSkipsCycleBeforeScanningAccounts() {
        config.set("interest.source", "x".repeat(65));

        task.run();

        verify(api, never()).getUUIDNameMap();
        verify(api, never()).deposit(any(), any(), any(), any());
    }

    @Test
    void nonFiniteRateSkipsCycleWithoutThrowing() {
        config.set("interest.rate", Double.NaN);

        task.run();

        verify(api, never()).getUUIDNameMap();
        verify(api, never()).deposit(any(), any(), any(), any());
    }
}
