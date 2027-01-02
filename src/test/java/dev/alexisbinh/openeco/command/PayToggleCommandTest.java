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
import dev.alexisbinh.openeco.service.AccountService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PayToggleCommandTest {

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private AccountService service;
    private PayToggleCommand command;
    private Command bukkitCommand;
    private Player player;
    private UUID playerId;

    @BeforeEach
    void setUp() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("messages.console-player-only", "Players only");
        cfg.set("messages.no-permission", "No permission");
        cfg.set("messages.paytoggle-usage", "Usage: /<command> [on|off]");
        cfg.set("messages.paytoggle-enabled", "Accepting payments");
        cfg.set("messages.paytoggle-disabled", "Blocking payments");
        cfg.set("messages.account-not-found", "Missing <player>");

        service = mock(AccountService.class);
        command = new PayToggleCommand(service, new Messages(cfg));
        bukkitCommand = mock(Command.class);
        when(bukkitCommand.getName()).thenReturn("paytoggle");

        player = mock(Player.class);
        playerId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.getName()).thenReturn("Alice");
        when(player.hasPermission("openeco.command.paytoggle")).thenReturn(true);
    }

    @Test
    void consoleAndMissingPermissionAreRejected() {
        CommandSender console = mock(CommandSender.class);
        command.onCommand(console, bukkitCommand, "paytoggle", new String[0]);
        ArgumentCaptor<Component> consoleSent = ArgumentCaptor.forClass(Component.class);
        verify(console).sendMessage(consoleSent.capture());
        assertEquals("Players only", PLAIN.serialize(consoleSent.getValue()));

        when(player.hasPermission("openeco.command.paytoggle")).thenReturn(false);
        command.onCommand(player, bukkitCommand, "paytoggle", new String[0]);
        ArgumentCaptor<Component> denied = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(denied.capture());
        assertEquals("No permission", PLAIN.serialize(denied.getValue()));
        verify(service, never()).togglePayBlocked(playerId);
    }

    @Test
    void noArgsTogglesAndExplicitOnOffSetExactState() {
        when(service.togglePayBlocked(playerId)).thenReturn(Optional.of(true), Optional.of(false));
        when(service.setPayBlocked(playerId, false)).thenReturn(true);
        when(service.setPayBlocked(playerId, true)).thenReturn(true);

        command.onCommand(player, bukkitCommand, "paytoggle", new String[0]);
        command.onCommand(player, bukkitCommand, "paytoggle", new String[0]);
        command.onCommand(player, bukkitCommand, "paytoggle", new String[]{"off"});
        command.onCommand(player, bukkitCommand, "paytoggle", new String[]{"ON"});

        verify(service).setPayBlocked(playerId, true);
        verify(service).setPayBlocked(playerId, false);

        ArgumentCaptor<Component> sent = ArgumentCaptor.forClass(Component.class);
        verify(player, times(4)).sendMessage(sent.capture());
        assertEquals("Blocking payments", PLAIN.serialize(sent.getAllValues().get(0)));
        assertEquals("Accepting payments", PLAIN.serialize(sent.getAllValues().get(1)));
        assertEquals("Blocking payments", PLAIN.serialize(sent.getAllValues().get(2)));
        assertEquals("Accepting payments", PLAIN.serialize(sent.getAllValues().get(3)));
    }

    @Test
    void statusReadsWithoutMutatingTheAccount() {
        var account = new dev.alexisbinh.openeco.model.AccountRecord(
                playerId, "Alice", java.math.BigDecimal.ZERO, 1L, 1L);
        account.setPayBlocked(true);
        when(service.getAccount(playerId)).thenReturn(Optional.of(account));
        command.onCommand(player, bukkitCommand, "paytoggle", new String[]{"status"});
        var sent = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(sent.capture());
        assertEquals("Incoming payments are blocked.", PLAIN.serialize(sent.getValue()));
        verify(service, never()).togglePayBlocked(playerId);
        verify(service, never()).setPayBlocked(playerId, true);
    }

    @Test
    void invalidArgumentsSendUsageAndTabCompleteFiltersModes() {
        command.onCommand(player, bukkitCommand, "paytoggle", new String[]{"maybe"});
        command.onCommand(player, bukkitCommand, "paytoggle", new String[]{"on", "extra"});

        ArgumentCaptor<Component> sent = ArgumentCaptor.forClass(Component.class);
        verify(player, times(2)).sendMessage(sent.capture());
        assertEquals("Usage: /paytoggle [on|off]", PLAIN.serialize(sent.getAllValues().get(0)));
        assertEquals("Usage: /paytoggle [on|off]", PLAIN.serialize(sent.getAllValues().get(1)));

        assertEquals(List.of("on", "off", "status"),
                command.onTabComplete(player, bukkitCommand, "paytoggle", new String[]{""}));
        assertEquals(List.of("off"),
                command.onTabComplete(player, bukkitCommand, "paytoggle", new String[]{"of"}));
        assertTrue(command.onTabComplete(player, bukkitCommand, "paytoggle", new String[]{"on", ""}).isEmpty());

        when(player.hasPermission("openeco.command.paytoggle")).thenReturn(false);
        assertTrue(command.onTabComplete(player, bukkitCommand, "paytoggle", new String[]{""}).isEmpty());
    }
}
