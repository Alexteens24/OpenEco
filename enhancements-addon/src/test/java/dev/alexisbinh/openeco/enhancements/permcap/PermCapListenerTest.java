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

package dev.alexisbinh.openeco.enhancements.permcap;

import dev.alexisbinh.openeco.api.CurrencyInfo;
import dev.alexisbinh.openeco.api.EconomyRulesSnapshot;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.event.PayEvent;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PermCapListenerTest {

    @Mock
    private OpenEcoApi api;

    @Mock
    private JavaPlugin plugin;

    @Mock
    private Server server;

    @Mock
    private Player recipient;

    private YamlConfiguration config;
    private PermCapListener listener;
    private UUID recipientId;

    @BeforeEach
    void setUp() {
        config = new YamlConfiguration();
        config.set("perm-cap.enabled", true);
        config.set("perm-cap.tiers", List.of(Map.of(
                "permission", "openeco.cap.vip",
                "cap", 100.0)));

        recipientId = UUID.randomUUID();

        lenient().when(plugin.getConfig()).thenReturn(config);
        lenient().when(plugin.getServer()).thenReturn(server);
        lenient().when(server.getPlayer(recipientId)).thenReturn(recipient);
        lenient().when(recipient.hasPermission("openeco.enhancements.bypass.permcap")).thenReturn(false);
        lenient().when(recipient.hasPermission("openeco.cap.vip")).thenReturn(true);
        lenient().when(api.getRules()).thenReturn(new EconomyRulesSnapshot(
                new CurrencyInfo("coins", "coin", "coins", 2, BigDecimal.ZERO, null),
                0,
                BigDecimal.ZERO,
                null,
                0,
                0));

        listener = new PermCapListener(api, plugin);
    }

    @Test
    void payCapCheckUsesRecipientReceivedAmount() {
        when(api.getBalance(recipientId)).thenReturn(new BigDecimal("90.00"));
        PayEvent event = new PayEvent(
                UUID.randomUUID(),
                recipientId,
                new BigDecimal("20.00"),
                new BigDecimal("10.00"),
                new BigDecimal("10.00"));

        listener.onPay(event);

        assertFalse(event.isCancelled());
    }

    @Test
    void payIsCancelledWhenRecipientWouldExceedCap() {
        when(api.getBalance(recipientId)).thenReturn(new BigDecimal("91.00"));
        PayEvent event = new PayEvent(
                UUID.randomUUID(),
                recipientId,
                new BigDecimal("20.00"),
                new BigDecimal("10.00"),
                new BigDecimal("10.00"));

        listener.onPay(event);

        assertTrue(event.isCancelled());
    }

    @Test
    void balanceChangeAllowsDecreasesEvenWhenBalanceRemainsAboveCap() {
        BalanceChangeEvent event = new BalanceChangeEvent(
                recipientId,
                new BigDecimal("500.00"),
                new BigDecimal("400.00"),
                BalanceChangeEvent.Reason.TAKE);

        listener.onBalanceChange(event);

        assertFalse(event.isCancelled());
    }

    @Test
    void balanceChangeCancelsIncreasesAboveCap() {
        BalanceChangeEvent withinCapToAbove = new BalanceChangeEvent(
                recipientId,
                new BigDecimal("90.00"),
                new BigDecimal("110.00"),
                BalanceChangeEvent.Reason.GIVE);
        BalanceChangeEvent alreadyAboveStillIncreasing = new BalanceChangeEvent(
                recipientId,
                new BigDecimal("150.00"),
                new BigDecimal("160.00"),
                BalanceChangeEvent.Reason.GIVE);

        listener.onBalanceChange(withinCapToAbove);
        listener.onBalanceChange(alreadyAboveStillIncreasing);

        assertTrue(withinCapToAbove.isCancelled());
        assertTrue(alreadyAboveStillIncreasing.isCancelled());
    }
}