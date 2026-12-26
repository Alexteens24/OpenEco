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
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.ui.PagedPanel;
import dev.alexisbinh.openeco.ui.RecordingDialogPresenter;
import dev.alexisbinh.openeco.ui.UiRouter;
import dev.alexisbinh.openeco.ui.UiSettings;
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HistoryCommandDialogTest {

    @Mock
    private AccountService service;

    @Mock
    private JavaPlugin plugin;

    @Mock
    private Server server;

    @Mock
    private AsyncScheduler asyncScheduler;

    @Mock
    private EntityScheduler entityScheduler;

    @Mock
    private Player player;

    @Mock
    private Command command;

    private RecordingDialogPresenter recorder;
    private Messages messages;

    @BeforeEach
    void setUp() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.history-header", "<player> <page>/<total>");
        config.set("messages.history-empty", "empty");
        config.set("messages.history-give", "give <amount>");
        config.set("messages.no-permission", "no-permission");
        config.set("messages.console-player-only", "console-only");
        config.set("messages.account-not-found", "missing <player>");
        config.set("messages.unknown-currency", "unknown-currency");
        config.set("messages.history-error", "history-error");
        config.set("messages.dialog-prev", "PREV");
        config.set("messages.dialog-next", "NEXT");
        messages = new Messages(config);

        recorder = new RecordingDialogPresenter();

        lenient().when(plugin.getServer()).thenReturn(server);
        lenient().when(plugin.getLogger()).thenReturn(Logger.getLogger("history-dialog-test"));
        lenient().when(server.getAsyncScheduler()).thenReturn(asyncScheduler);
        lenient().when(player.getScheduler()).thenReturn(entityScheduler);
        lenient().when(player.hasPermission("openeco.command.history")).thenReturn(true);
        lenient().when(player.hasPermission("openeco.command.history.others")).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("coins");
        lenient().when(service.format(any(BigDecimal.class), anyString()))
                .thenAnswer(invocation -> invocation.<BigDecimal>getArgument(0).toPlainString());

        lenient().doAnswer(invocation -> {
            invocation.<Consumer<ScheduledTask>>getArgument(1).accept(null);
            return null;
        }).when(asyncScheduler).runNow(eq(plugin), any());

        lenient().doAnswer(invocation -> {
            invocation.<Consumer<ScheduledTask>>getArgument(1).accept(null);
            return null;
        }).when(entityScheduler).run(eq(plugin), any(), any());
    }

    @Test
    void selfHistoryNavigationUsesSelfPrefix() throws Exception {
        UUID selfId = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(selfId);
        lenient().when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(25);
        when(service.getTransactions(selfId, "coins", 1, 10)).thenReturn(entries(selfId));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        lenient().when(command.getName()).thenReturn("history");

        command(new String[0], true);

        PagedPanel panel = singlePage();
        assertEquals(1, panel.page());
        assertEquals(3, panel.totalPages());
        assertNull(panel.prev());
        assertEquals("/openeco:history self 2 coins", panel.next().command());
    }

    @Test
    void otherHistoryNavigationUsesTargetName() throws Exception {
        UUID targetId = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        lenient().when(service.hasCurrency(anyString())).thenReturn(true);
        when(service.findByName("Steve"))
                .thenReturn(Optional.of(new AccountRecord(targetId, "Steve", BigDecimal.ZERO, 1L, 1L)));
        when(service.countTransactions(targetId, "coins")).thenReturn(25);
        when(service.getTransactions(targetId, "coins", 1, 10)).thenReturn(entries(targetId));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        lenient().when(command.getName()).thenReturn("history");

        command(new String[]{"Steve"}, true);

        assertEquals("/openeco:history Steve 2 coins", singlePage().next().command());
    }

    @Test
    void emptyHistoryShowsSinglePageDialog() throws Exception {
        UUID selfId = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(selfId);
        lenient().when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(0);
        when(service.getTransactions(selfId, "coins", 1, 10)).thenReturn(List.of());
        lenient().when(command.getName()).thenReturn("history");

        command(new String[0], true);

        PagedPanel panel = singlePage();
        assertEquals(1, panel.totalPages());
        assertNull(panel.prev());
        assertNull(panel.next());
        assertEquals("empty", PlainTextComponentSerializer.plainText()
                .serialize(panel.lines().get(panel.lines().size() - 1)));
    }

    @Test
    void chatFallbackAppendsClickablePagination() throws Exception {
        UUID selfId = UUID.randomUUID();
        lenient().when(player.getUniqueId()).thenReturn(selfId);
        lenient().when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(25);
        when(service.getTransactions(selfId, "coins", 2, 10)).thenReturn(entries(selfId));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        lenient().when(command.getName()).thenReturn("history");

        command(new String[]{"2"}, false);

        assertTrue(recorder.paged.isEmpty());
        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, atLeastOnce()).sendMessage(captor.capture());
        Component last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertEquals(List.of("/openeco:history self 1 coins", "/openeco:history self 3 coins"),
                clickCommands(last));
    }

    private void command(String[] args, boolean dialogsEnabled) {
        UiRouter router = new UiRouter(Logger.getLogger("history-dialog-test"),
                new UiSettings(dialogsEnabled, true), recorder);
        new HistoryCommand(service, plugin, messages, router)
                .onCommand(player, command, "history", args);
    }

    private PagedPanel singlePage() {
        assertEquals(1, recorder.paged.size());
        return recorder.paged.get(0);
    }

    private static List<TransactionEntry> entries(UUID targetId) {
        List<TransactionEntry> entries = new ArrayList<>(2);
        for (int i = 0; i < 2; i++) {
            entries.add(new TransactionEntry(TransactionType.GIVE, null, targetId,
                    new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("10"),
                    System.currentTimeMillis()));
        }
        return entries;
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
