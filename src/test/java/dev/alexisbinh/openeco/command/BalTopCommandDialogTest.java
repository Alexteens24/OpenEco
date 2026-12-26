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
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import dev.alexisbinh.openeco.service.LeaderboardView;
import dev.alexisbinh.openeco.ui.PagedPanel;
import dev.alexisbinh.openeco.ui.RecordingDialogPresenter;
import dev.alexisbinh.openeco.ui.UiRouter;
import dev.alexisbinh.openeco.ui.UiSettings;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BalTopCommandDialogTest {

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

    @BeforeEach
    void setUp() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.baltop-header", "<page>/<total>");
        config.set("messages.baltop-entry", "#<rank> <player> <balance>");
        config.set("messages.baltop-empty", "EMPTY");
        config.set("messages.dialog-prev", "PREV");
        config.set("messages.dialog-next", "NEXT");
        config.set("messages.dialog-close", "CLOSE");
        messages = new Messages(config);

        recorder = new RecordingDialogPresenter();
        lenient().when(player.hasPermission("openeco.command.baltop")).thenReturn(true);
        lenient().when(service.getBalTopPageSize()).thenReturn(10);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.hasCurrency("openeco")).thenReturn(true);
        lenient().when(service.format(any(BigDecimal.class), anyString()))
                .thenAnswer(invocation -> invocation.<BigDecimal>getArgument(0).toPlainString());
    }

    @Test
    void firstPageDialogHasNextButNoPrev() {
        when(service.getLeaderboardPage("openeco", 0, 10)).thenReturn(new LeaderboardView(25, List.of(
                new LeaderboardEntry(UUID.randomUUID(), "Steve", new BigDecimal("100")),
                new LeaderboardEntry(UUID.randomUUID(), "Alex", new BigDecimal("50")))));
        lenient().when(command.getName()).thenReturn("baltop");

        command(new String[0], true);

        PagedPanel panel = singlePage();
        assertEquals(1, panel.page());
        assertEquals(3, panel.totalPages());
        assertNull(panel.prev());
        assertEquals("/openeco:baltop 2 openeco", panel.next().command());
        assertEquals(List.of("1/3", "#1 Steve 100", "#2 Alex 50"), plainLines(panel));
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void lastPageDialogHasPrevButNoNext() {
        when(service.getLeaderboardPage("openeco", 20, 10)).thenReturn(new LeaderboardView(25, List.of(
                new LeaderboardEntry(UUID.randomUUID(), "Steve", new BigDecimal("100")))));
        lenient().when(command.getName()).thenReturn("baltop");

        command(new String[]{"3"}, true);

        PagedPanel panel = singlePage();
        assertEquals(3, panel.page());
        assertEquals("/openeco:baltop 2 openeco", panel.prev().command());
        assertNull(panel.next());
    }

    @Test
    void navigationUsesRenamedCommand() {
        when(service.getLeaderboardPage("openeco", 0, 10)).thenReturn(new LeaderboardView(25, List.of(
                new LeaderboardEntry(UUID.randomUUID(), "Steve", new BigDecimal("100")))));
        when(command.getName()).thenReturn("moneytop");

        command(new String[0], true);

        assertEquals("/openeco:moneytop 2 openeco", singlePage().next().command());
    }

    @Test
    void closeButtonCanBeDisabledByConfig() {
        when(service.getLeaderboardPage("openeco", 0, 10)).thenReturn(new LeaderboardView(25, List.of(
                new LeaderboardEntry(UUID.randomUUID(), "Steve", new BigDecimal("100")))));
        lenient().when(command.getName()).thenReturn("baltop");
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.close-button", false);
        UiRouter router = new UiRouter(Logger.getLogger("baltop-dialog-test"),
                UiSettings.from(config), recorder);

        new BalTopCommand(plugin, service, messages, router)
                .onCommand(player, command, "baltop", new String[0]);

        assertNull(singlePage().close());
    }

    @Test
    void emptyLeaderboardShowsEmptyDialogLine() {
        when(service.getLeaderboardPage("openeco", 0, 10))
                .thenReturn(new LeaderboardView(0, List.of()));
        lenient().when(command.getName()).thenReturn("baltop");

        command(new String[0], true);

        PagedPanel panel = singlePage();
        assertEquals(List.of("EMPTY"), plainLines(panel));
        assertNull(panel.prev());
        assertNull(panel.next());
    }

    @Test
    void chatFallbackAppendsClickablePagination() {
        when(service.getLeaderboardPage("openeco", 10, 10)).thenReturn(new LeaderboardView(25, List.of(
                new LeaderboardEntry(UUID.randomUUID(), "Steve", new BigDecimal("100")))));
        lenient().when(command.getName()).thenReturn("baltop");

        command(new String[]{"2"}, false);

        assertTrue(recorder.paged.isEmpty());
        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, atLeastOnce()).sendMessage(captor.capture());
        Component last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertEquals(List.of("/openeco:baltop 1 openeco", "/openeco:baltop 3 openeco"),
                clickCommands(last));
    }

    private void command(String[] args, boolean dialogsEnabled) {
        UiRouter router = new UiRouter(Logger.getLogger("baltop-dialog-test"),
                new UiSettings(dialogsEnabled, true), recorder);
        new BalTopCommand(plugin, service, messages, router)
                .onCommand(player, command, "baltop", args);
    }

    private PagedPanel singlePage() {
        assertEquals(1, recorder.paged.size());
        return recorder.paged.get(0);
    }

    private static List<String> plainLines(PagedPanel panel) {
        List<String> lines = new ArrayList<>(panel.lines().size());
        for (Component line : panel.lines()) {
            lines.add(PlainTextComponentSerializer.plainText().serialize(line));
        }
        return lines;
    }

    private static List<String> clickCommands(Component component) {
        List<String> commands = new ArrayList<>();
        collect(component, commands);
        return commands;
    }

    private static void collect(Component component, List<String> out) {
        ClickEvent<?> click = component.clickEvent();
        if (click != null && click.payload() instanceof ClickEvent.Payload.Text text) {
            out.add(text.value());
        }
        for (Component child : component.children()) {
            collect(child, out);
        }
    }
}
