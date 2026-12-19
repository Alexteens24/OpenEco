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
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HistoryCommandTest {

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

    private HistoryCommand historyCommand;

    @BeforeEach
    void setUp() throws Exception {
        YamlConfiguration messagesConfig = new YamlConfiguration();
        messagesConfig.set("messages.history-header", "<player> <page>/<total>");
        messagesConfig.set("messages.history-empty", "empty");
        messagesConfig.set("messages.no-permission", "no-permission");
        messagesConfig.set("messages.console-player-only", "console-only");
        messagesConfig.set("messages.account-not-found", "missing <player>");
        messagesConfig.set("messages.unknown-currency", "unknown-currency");
        messagesConfig.set("messages.history-error", "history-error");
        messagesConfig.set("messages.history-give", "give src=<source> amount=<amount>");
        messagesConfig.set("messages.history-exchange-out", "ex-out <amount> (<note>)");
        messagesConfig.set("messages.history-exchange-in", "ex-in <amount> (<note>)");
        messagesConfig.set("messages.history-custom", "custom src=<source>");

        historyCommand = new HistoryCommand(service, plugin, new Messages(messagesConfig));

        lenient().when(plugin.getServer()).thenReturn(server);
        lenient().when(plugin.getLogger()).thenReturn(Logger.getLogger("history-command-test"));
        lenient().when(server.getAsyncScheduler()).thenReturn(asyncScheduler);
        lenient().when(player.getScheduler()).thenReturn(entityScheduler);
        lenient().when(player.hasPermission("openeco.command.history")).thenReturn(true);
        lenient().when(player.hasPermission("openeco.command.history.others")).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("coins");
        lenient().when(service.getUUIDNameMap()).thenReturn(Map.of());
        lenient().when(service.getTransactions(any(UUID.class), anyString(), anyInt(), anyInt())).thenReturn(List.of());
        lenient().when(service.countTransactions(any(UUID.class), anyString())).thenReturn(0);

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
    void prefersExistingPlayerNameOverPageShortcut() throws Exception {
        UUID targetId = UUID.randomUUID();
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.findByName("2")).thenReturn(Optional.of(new AccountRecord(targetId, "2", BigDecimal.ZERO, 1L, 1L)));

        historyCommand.onCommand(player, command, "history", new String[]{"2"});

        verify(service).countTransactions(targetId, "coins");
        verify(service).getTransactions(targetId, "coins", 1, 10);
        verify(service, never()).hasCurrency("2");
    }

    @Test
    void selfKeywordDisambiguatesOwnCurrencyHistory() throws Exception {
        UUID selfId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(selfId);
        when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("gems")).thenReturn(true);

        historyCommand.onCommand(player, command, "history", new String[]{"self", "gems"});

        verify(service).countTransactions(selfId, "gems");
        verify(service).getTransactions(selfId, "gems", 1, 10);
        verify(service, never()).findByName("gems");
    }

    @Test
    void rendersAuditSourceInStandardHistoryLine() throws Exception {
        UUID selfId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(selfId);
        when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(1);
        when(service.getTransactions(selfId, "coins", 1, 10)).thenReturn(List.of(
                new TransactionEntry(TransactionType.GIVE, null, selfId,
                        new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("10"),
                        System.currentTimeMillis(), "admin:Alex", null, "coins")));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        when(service.format(any(BigDecimal.class), anyString())).thenReturn("5");

        historyCommand.onCommand(player, command, "history", new String[]{"self"});

        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, atLeastOnce()).sendMessage(captor.capture());
        String rendered = captor.getAllValues().stream()
                .map(PlainTextComponentSerializer.plainText()::serialize)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(rendered.contains("src=admin:Alex"), rendered);
    }

    @Test
    void addonSourceOnAdminTypeStillRendersCustomLine() throws Exception {
        UUID selfId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(selfId);
        when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(1);
        when(service.getTransactions(selfId, "coins", 1, 10)).thenReturn(List.of(
                new TransactionEntry(TransactionType.GIVE, null, selfId,
                        new BigDecimal("5"), new BigDecimal("5"), new BigDecimal("10"),
                        System.currentTimeMillis(), "quest-plugin", null, "coins")));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        when(service.format(any(BigDecimal.class), anyString())).thenReturn("5");

        historyCommand.onCommand(player, command, "history", new String[]{"self"});

        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, atLeastOnce()).sendMessage(captor.capture());
        String rendered = captor.getAllValues().stream()
                .map(PlainTextComponentSerializer.plainText()::serialize)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(rendered.contains("custom src=quest-plugin"), rendered);
    }

    @Test
    void builtInExchangeEntriesRenderDedicatedExchangeMessages() throws Exception {
        UUID selfId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(selfId);
        when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(2);
        long now = System.currentTimeMillis();
        when(service.getTransactions(selfId, "coins", 1, 10)).thenReturn(List.of(
                new TransactionEntry(TransactionType.EXCHANGE_OUT, null, selfId,
                        new BigDecimal("10"), new BigDecimal("100"), new BigDecimal("90"),
                        now, null, "to gems", "coins"),
                new TransactionEntry(TransactionType.EXCHANGE_IN, null, selfId,
                        new BigDecimal("5"), new BigDecimal("0"), new BigDecimal("5"),
                        now - 1, null, "from coins", "coins")));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        when(service.format(any(BigDecimal.class), anyString())).thenAnswer(inv -> inv.<BigDecimal>getArgument(0).toPlainString());

        historyCommand.onCommand(player, command, "history", new String[]{"self"});

        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, atLeastOnce()).sendMessage(captor.capture());
        String rendered = captor.getAllValues().stream()
                .map(PlainTextComponentSerializer.plainText()::serialize)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(rendered.contains("ex-out 10 (to gems)"), rendered);
        assertTrue(rendered.contains("ex-in 5 (from coins)"), rendered);
    }

    @Test
    void customSourcedExchangeStillRendersCustomLine() throws Exception {
        UUID selfId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(selfId);
        when(player.getName()).thenReturn("Caller");
        when(service.hasCurrency("coins")).thenReturn(true);
        when(service.countTransactions(selfId, "coins")).thenReturn(1);
        when(service.getTransactions(selfId, "coins", 1, 10)).thenReturn(List.of(
                new TransactionEntry(TransactionType.EXCHANGE_OUT, null, selfId,
                        new BigDecimal("10"), new BigDecimal("100"), new BigDecimal("90"),
                        System.currentTimeMillis(), "npc-trader", "to gems", "coins")));
        when(service.loadAccountNames(any())).thenReturn(Map.of());
        when(service.format(any(BigDecimal.class), anyString())).thenAnswer(inv -> inv.<BigDecimal>getArgument(0).toPlainString());

        historyCommand.onCommand(player, command, "history", new String[]{"self"});

        ArgumentCaptor<Component> captor = ArgumentCaptor.forClass(Component.class);
        verify(player, atLeastOnce()).sendMessage(captor.capture());
        String rendered = captor.getAllValues().stream()
                .map(PlainTextComponentSerializer.plainText()::serialize)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(rendered.contains("custom src=npc-trader"), rendered);
    }
}