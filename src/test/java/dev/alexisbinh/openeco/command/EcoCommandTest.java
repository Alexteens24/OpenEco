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

package dev.alexisbinh.openeco.command;

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.OpenEcoPlugin;
import dev.alexisbinh.openeco.service.AccountService;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EcoCommandTest {

    private AccountService service;
    private EcoCommand command;
    private Command bukkitCommand;
    private CommandSender partialAdmin;
    private CommandSender unauthorized;

    @BeforeEach
    void setUp() {
        service = mock(AccountService.class);
        when(service.getAccountNames()).thenReturn(List.of("Alice", "Bob"));
        when(service.getCurrencyIds()).thenReturn(List.of("openeco", "gems"));

        command = new EcoCommand(service, mock(OpenEcoPlugin.class), new Messages(new YamlConfiguration()));
        bukkitCommand = mock(Command.class);

        partialAdmin = mock(CommandSender.class);
        when(partialAdmin.hasPermission("openeco.command.eco.give")).thenReturn(true);

        unauthorized = mock(CommandSender.class);
    }

    @Test
    void tabCompleteFiltersSubcommandsAndArgumentsByPermission() {
        assertEquals(List.of("give"),
                command.onTabComplete(partialAdmin, bukkitCommand, "eco", new String[]{""}));
        assertTrue(command.onTabComplete(unauthorized, bukkitCommand, "eco", new String[]{""}).isEmpty());

        // Allowed subcommand suggests account names and currencies
        assertEquals(List.of("Alice"),
                command.onTabComplete(partialAdmin, bukkitCommand, "eco", new String[]{"give", "Al"}));
        assertEquals(List.of("gems"),
                command.onTabComplete(partialAdmin, bukkitCommand, "eco", new String[]{"give", "Alice", "10", "g"}));

        // Disallowed subcommand must leak neither account names nor currencies
        assertTrue(command.onTabComplete(partialAdmin, bukkitCommand, "eco", new String[]{"take", "Al"}).isEmpty());
        assertTrue(command.onTabComplete(partialAdmin, bukkitCommand, "eco", new String[]{"take", "Alice", "10", "g"}).isEmpty());
        assertTrue(command.onTabComplete(partialAdmin, bukkitCommand, "eco", new String[]{"reset", "Alice", "g"}).isEmpty());

        assertFalse(EcoCommand.hasAnySubcommandPermission(unauthorized));
        assertTrue(EcoCommand.hasAnySubcommandPermission(partialAdmin));
    }

    @Test
    void configDiffUsesItsOwnPermissionAndDoesNotReload() {
        var plugin = mock(OpenEcoPlugin.class);
        var command = new EcoCommand(service, plugin, new Messages(new YamlConfiguration()));
        var sender = mock(CommandSender.class);
        command.onCommand(sender, bukkitCommand, "eco", new String[]{"config", "diff"});
        org.mockito.Mockito.verifyNoInteractions(plugin);
        when(sender.hasPermission("openeco.command.eco.config.diff")).thenReturn(true);
        command.onCommand(sender, bukkitCommand, "eco", new String[]{"config", "diff"});
        org.mockito.Mockito.verify(plugin).describeSettings(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verifyNoMoreInteractions(plugin);
    }

    @Test
    void giveTakeSetDistinguishFrozenCancelledAndInsufficientFunds() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("messages.account-frozen", "<red>Account frozen");
        cfg.set("messages.eco-failed", "<red>Failed: <gray><reason>");
        cfg.set("messages.eco-give-failed", "<red>Give failed for <player>");
        cfg.set("messages.eco-take-failed", "<red>Take failed for <player>. Insufficient funds.");
        cfg.set("messages.eco-set-failed", "<red>Set failed for <player>");
        cfg.set("messages.eco-balance-limit", "<red>Limit <limit> for <player>");
        EcoCommand cmd = new EcoCommand(service, mock(OpenEcoPlugin.class), new Messages(cfg));

        java.util.UUID targetId = java.util.UUID.randomUUID();
        dev.alexisbinh.openeco.model.AccountRecord alice = new dev.alexisbinh.openeco.model.AccountRecord(
                targetId, "Alice", java.math.BigDecimal.TEN, 1L, 1L);
        when(service.findByName("Alice")).thenReturn(java.util.Optional.of(alice));
        when(service.getCurrencyId()).thenReturn("openeco");
        when(service.hasCurrency("openeco")).thenReturn(true);
        CommandSender admin = mock(CommandSender.class);
        when(admin.hasPermission(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);

        when(service.withdraw(org.mockito.ArgumentMatchers.eq(targetId), org.mockito.ArgumentMatchers.eq("openeco"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new dev.alexisbinh.openeco.service.EconomyOperationResponse(
                        java.math.BigDecimal.TEN, java.math.BigDecimal.TEN,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.ResponseType.FAILURE,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.FailureReason.FROZEN,
                        "Account is frozen"));
        cmd.onCommand(admin, bukkitCommand, "eco", new String[]{"take", "Alice", "10"});

        when(service.deposit(org.mockito.ArgumentMatchers.eq(targetId), org.mockito.ArgumentMatchers.eq("openeco"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new dev.alexisbinh.openeco.service.EconomyOperationResponse(
                        java.math.BigDecimal.TEN, java.math.BigDecimal.TEN,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.ResponseType.FAILURE,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.FailureReason.CANCELLED,
                        "Cancelled by plugin"));
        cmd.onCommand(admin, bukkitCommand, "eco", new String[]{"give", "Alice", "10"});

        when(service.withdraw(org.mockito.ArgumentMatchers.eq(targetId), org.mockito.ArgumentMatchers.eq("openeco"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new dev.alexisbinh.openeco.service.EconomyOperationResponse(
                        java.math.BigDecimal.TEN, java.math.BigDecimal.ZERO,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.ResponseType.FAILURE,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.FailureReason.INSUFFICIENT_FUNDS,
                        "Insufficient funds"));
        cmd.onCommand(admin, bukkitCommand, "eco", new String[]{"take", "Alice", "10"});

        when(service.getFormattedMaxBalance("openeco")).thenReturn("100");
        when(service.set(org.mockito.ArgumentMatchers.eq(targetId), org.mockito.ArgumentMatchers.eq("openeco"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new dev.alexisbinh.openeco.service.EconomyOperationResponse(
                        java.math.BigDecimal.TEN, java.math.BigDecimal.ZERO,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.ResponseType.FAILURE,
                        dev.alexisbinh.openeco.service.EconomyOperationResponse.FailureReason.BALANCE_LIMIT,
                        "Balance limit reached"));
        cmd.onCommand(admin, bukkitCommand, "eco", new String[]{"set", "Alice", "200"});

        org.mockito.ArgumentCaptor<net.kyori.adventure.text.Component> sent =
                org.mockito.ArgumentCaptor.forClass(net.kyori.adventure.text.Component.class);
        org.mockito.Mockito.verify(admin, org.mockito.Mockito.times(4)).sendMessage(sent.capture());
        var serializer = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        assertEquals("Account frozen", serializer.serialize(sent.getAllValues().get(0)));
        assertEquals("Failed: Cancelled by plugin", serializer.serialize(sent.getAllValues().get(1)));
        assertEquals("Take failed for Alice. Insufficient funds.", serializer.serialize(sent.getAllValues().get(2)));
        assertEquals("Limit 100 for Alice", serializer.serialize(sent.getAllValues().get(3)));
    }

    @Test
    void supplyAndInfoSubcommandsRespectPermissionsAndRenderDetails() throws Exception {
        CommandSender admin = mock(CommandSender.class);
        when(admin.hasPermission(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        when(service.hasCurrency("openeco")).thenReturn(true);
        when(service.getCanonicalCurrencyId("openeco")).thenReturn("openeco");
        when(service.getCurrencyId()).thenReturn("openeco");
        when(service.getTotalSupply("openeco")).thenReturn(new java.math.BigDecimal("1500.00"));
        when(service.isTreasuryTaxRoutingEnabled("openeco")).thenReturn(true);
        when(service.getTreasuryAccountName()).thenReturn("Server-Treasury");
        when(service.getTreasuryBalance("openeco")).thenReturn(new java.math.BigDecimal("200.00"));
        when(service.format(new java.math.BigDecimal("1500.00"), "openeco")).thenReturn("1500.00 Dollars");
        when(service.formatShort(new java.math.BigDecimal("1500.00"), "openeco")).thenReturn("1.5k Dollars");
        when(service.format(new java.math.BigDecimal("200.00"), "openeco")).thenReturn("200.00 Dollars");
        when(service.formatShort(new java.math.BigDecimal("200.00"), "openeco")).thenReturn("200.00 Dollars");

        assertEquals(List.of("gems", "openeco"),
                command.onTabComplete(admin, bukkitCommand, "eco", new String[]{"supply", ""}));
        assertEquals(List.of("Alice"),
                command.onTabComplete(admin, bukkitCommand, "eco", new String[]{"info", "Al"}));
        assertTrue(command.onTabComplete(unauthorized, bukkitCommand, "eco", new String[]{"supply", ""}).isEmpty());

        command.onCommand(admin, bukkitCommand, "eco", new String[]{"supply"});

        java.util.UUID aliceId = java.util.UUID.randomUUID();
        dev.alexisbinh.openeco.model.AccountRecord alice = new dev.alexisbinh.openeco.model.AccountRecord(
                aliceId, "Alice", "openeco",
                java.util.Map.of("openeco", new java.math.BigDecimal("1500.00"), "gems", java.math.BigDecimal.TEN),
                1L, 1L);
        alice.setFrozen(true);
        alice.setPayBlocked(true);
        when(service.findByName("Alice")).thenReturn(java.util.Optional.of(alice));
        when(service.loadLastSeen(aliceId)).thenReturn(0L);
        when(service.countAllTransactions(aliceId)).thenReturn(7);
        when(service.format(java.math.BigDecimal.TEN, "gems")).thenReturn("10 Gems");
        when(service.formatShort(java.math.BigDecimal.TEN, "gems")).thenReturn("10 Gems");

        command.onCommand(admin, bukkitCommand, "eco", new String[]{"info", "Alice"});

        org.mockito.ArgumentCaptor<net.kyori.adventure.text.Component> sent =
                org.mockito.ArgumentCaptor.forClass(net.kyori.adventure.text.Component.class);
        org.mockito.Mockito.verify(admin, org.mockito.Mockito.atLeastOnce()).sendMessage(sent.capture());
        var serializer = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        String output = sent.getAllValues().stream().map(serializer::serialize).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(output.contains("1500.00 Dollars (1.5k Dollars)"), output);
        assertTrue(output.contains("Treasury (Server-Treasury): 200.00 Dollars"), output);
        assertTrue(output.contains("Frozen: Yes"), output);
        assertTrue(output.contains("Accepting /pay: No"), output);
        assertTrue(output.contains("Last seen: Never"), output);
        assertTrue(output.contains("Transactions: 7"), output);
        assertTrue(output.contains("gems: 10 Gems"), output);
    }
}
