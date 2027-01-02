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
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.ui.BalancePanel;
import dev.alexisbinh.openeco.ui.RecordingDialogPresenter;
import dev.alexisbinh.openeco.ui.UiRouter;
import dev.alexisbinh.openeco.ui.UiSettings;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BalanceCommandDialogTest {

    @Mock
    private AccountService service;

    @Mock
    private JavaPlugin plugin;

    @Mock
    private Player player;

    @Mock
    private Command command;

    private Messages messages;
    private RecordingDialogPresenter recorder;
    private UiRouter router;

    @BeforeEach
    void setUp() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.balance-self", "balance <balance>");
        config.set("messages.balance-other", "<player> has <balance>");
        config.set("messages.dialog-close", "CLOSE");
        messages = new Messages(config);

        lenient().when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        recorder = new RecordingDialogPresenter();
        router = new UiRouter(Logger.getLogger("balance-dialog-test"), new UiSettings(true, true), recorder);
    }

    @Test
    void selfBalanceOpensDialogWithShortcuts() {
        UUID id = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(id);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.getBalance(id, "openeco")).thenReturn(new BigDecimal("10"));
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("10.00");

        command(new String[0]);

        assertEquals(1, recorder.balances.size());
        BalancePanel panel = recorder.balances.get(0);
        assertEquals("balance 10.00", plain(panel.body()));
        assertEquals(2, panel.shortcuts().size());
        assertEquals("/openeco:history self 1 openeco", panel.shortcuts().get(0).command());
        assertEquals("/openeco:baltop 1 openeco", panel.shortcuts().get(1).command());
        assertNull(panel.close().command());
        verify(player, org.mockito.Mockito.never()).sendMessage(any(Component.class));
    }

    @Test
    void shortcutsKeepTheExplicitCurrency() {
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.hasPermission("openeco.command.balance.others")).thenReturn(false);
        when(player.hasPermission("openeco.command.balance")).thenReturn(true);
        when(player.hasPermission("openeco.command.history")).thenReturn(true);
        when(player.hasPermission("openeco.command.baltop")).thenReturn(true);
        when(service.hasCurrency("gems")).thenReturn(true);
        when(service.getBalance(any(UUID.class), eq("gems"))).thenReturn(BigDecimal.ONE);
        when(service.format(BigDecimal.ONE, "gems")).thenReturn("1 gem");
        command(new String[]{"gems"});
        var buttons = recorder.balances.getFirst().shortcuts();
        assertEquals("/openeco:history self 1 gems", buttons.get(0).command());
        assertEquals("/openeco:baltop 1 gems", buttons.get(1).command());
    }

    @Test
    void dialogShortcutsRespectPermissions() {
        UUID id = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(id);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(player.hasPermission("openeco.command.history")).thenReturn(false);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.getBalance(id, "openeco")).thenReturn(BigDecimal.ONE);
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("1.00");

        command(new String[0]);

        assertEquals(1, recorder.balances.size());
        assertEquals(1, recorder.balances.get(0).shortcuts().size());
        assertEquals("/openeco:baltop 1 openeco", recorder.balances.get(0).shortcuts().get(0).command());
    }

    @Test
    void otherBalanceOpensDialogWithoutShortcuts() {
        UUID targetId = UUID.randomUUID();
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.hasCurrency("openeco")).thenReturn(true);
        lenient().when(service.findByName("Steve"))
                .thenReturn(Optional.of(new AccountRecord(targetId, "Steve", BigDecimal.ZERO, 1L, 1L)));
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("10.00");

        command(new String[]{"Steve"});

        assertEquals(1, recorder.balances.size());
        BalancePanel panel = recorder.balances.get(0);
        assertEquals("Steve has 10.00", plain(panel.body()));
        assertTrue(panel.shortcuts().isEmpty());
    }

    @Test
    void shortcutsCanBeDisabledByConfig() {
        UUID id = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(id);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.getBalance(id, "openeco")).thenReturn(BigDecimal.ONE);
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("1.00");
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.balance-shortcuts", false);
        router.reload(config);

        command(new String[0]);

        assertEquals(1, recorder.balances.size());
        assertTrue(recorder.balances.get(0).shortcuts().isEmpty());
    }

    @Test
    void closeButtonCanBeDisabledByConfig() {
        UUID id = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(id);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.getBalance(id, "openeco")).thenReturn(BigDecimal.ONE);
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("1.00");
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.close-button", false);
        router.reload(config);

        command(new String[0]);

        assertEquals(1, recorder.balances.size());
        assertNull(recorder.balances.get(0).close());
    }

    @Test
    void closeButtonTooltipComesFromMessages() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.balance-self", "balance <balance>");
        config.set("messages.dialog-close", "CLOSE");
        config.set("messages.dialog-close-tooltip", "go away");
        messages = new Messages(config);

        UUID id = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(id);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.getBalance(id, "openeco")).thenReturn(BigDecimal.ONE);
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("1.00");

        command(new String[0]);

        assertEquals(1, recorder.balances.size());
        assertEquals("go away", plain(recorder.balances.get(0).close().tooltip()));
    }

    @Test
    void disabledDialogsFallBackToChat() {
        UUID id = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(id);
        lenient().when(player.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.getBalance(id, "openeco")).thenReturn(BigDecimal.ONE);
        lenient().when(service.format(any(BigDecimal.class), eq("openeco"))).thenReturn("1.00");
        router = new UiRouter(Logger.getLogger("balance-dialog-test"), new UiSettings(false, true), recorder);

        command(new String[0]);

        assertTrue(recorder.balances.isEmpty());
        verify(player).sendMessage(any(Component.class));
    }

    private void command(String[] args) {
        new BalanceCommand(plugin, service, messages, router)
                .onCommand(player, command, "balance", args);
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }
}
