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

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandRegistrationFlag;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.configuration.PluginMeta;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Runs against a fake {@link Commands} that mirrors Paper's registration semantics:
 * the main label plus {@code <namespace>:<label>} and both forms for every alias.
 */
class CommandConfiguratorTest {

    private static final List<String> IDS =
            List.of("balance", "baltop", "pay", "paytoggle", "eco", "history", "openecomigrate");

    private FakeCommands commands;
    private final List<String> warnings = new ArrayList<>();
    private Logger log;

    @BeforeEach
    void setUp() {
        commands = new FakeCommands("openeco");
        log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    private void register(String yaml) throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        config.loadFromString(yaml);
        Map<String, CommandBridge> bridges = new LinkedHashMap<>();
        for (String id : IDS) {
            bridges.put(id, new CommandBridge(id, mock(TabExecutor.class)));
        }
        CommandConfigurator.registerCommands(commands, config, "openeco", bridges, log);
    }

    @Test
    void missingSectionRegistersEveryDefault() throws Exception {
        register("pay:\n  cooldown: 0\n");

        assertRegistered("balance", "bal", "money");
        assertRegistered("baltop", "balancetop", "moneytop");
        assertRegistered("pay");
        assertRegistered("paytoggle");
        assertRegistered("eco", "economy");
        assertRegistered("history", "txhistory", "ecohistory");
        assertRegistered("openecomigrate");
        assertTrue(warnings.isEmpty(), () -> "unexpected warnings: " + warnings);
    }

    @Test
    void shippedDefaultsChangeNothing() throws Exception {
        register("""
                commands:
                  fallback-prefix: openeco
                  balance: {enabled: true, name: balance, aliases: [bal, money]}
                  pay: {enabled: true, name: pay, aliases: []}
                  eco: {enabled: true, name: eco, aliases: [economy]}
                """);

        assertRegistered("balance", "bal", "money");
        assertRegistered("pay");
        assertRegistered("paytoggle");
        assertRegistered("eco", "economy");
        assertTrue(warnings.isEmpty(), () -> "unexpected warnings: " + warnings);
    }

    @Test
    void renamedCommandReplacesTheOldNameAndAliases() throws Exception {
        register("""
                commands:
                  balance:
                    name: money2
                    aliases: [m2]
                """);

        assertRegistered("money2", "m2");
        assertFalse(commands.registered.containsKey("balance"));
        assertFalse(commands.registered.containsKey("bal"));
        assertFalse(commands.registered.containsKey("money"));
        assertFalse(commands.registered.containsKey("openeco:balance"));
        assertRegistered("pay");
    }

    @Test
    void missingAliasesKeepTheDefaults() throws Exception {
        register("commands:\n  balance:\n    name: wallet\n");

        assertRegistered("wallet", "bal");
        assertFalse(commands.registered.containsKey("balance"));
    }

    @Test
    void disabledCommandIsSkippedCompletely() throws Exception {
        register("commands:\n  eco:\n    enabled: false\n");

        for (String label : List.of("eco", "economy", "openeco:eco", "openeco:economy")) {
            assertFalse(commands.registered.containsKey(label), label);
        }
        assertRegistered("pay");
    }

    @Test
    void commandsCanSwapNames() throws Exception {
        register("""
                commands:
                  pay:
                    name: eco
                    aliases: []
                  eco:
                    name: pay
                    aliases: []
                """);

        assertRegistered("eco");
        assertRegistered("pay");
        assertTrue(warnings.isEmpty(), () -> "unexpected warnings: " + warnings);
    }

    @Test
    void customFallbackPrefixAddsAnExtraLongForm() throws Exception {
        register("commands:\n  fallback-prefix: MyEco\n");

        assertTrue(commands.registered.containsKey("myeco:pay"), "custom long form missing");
        assertTrue(commands.registered.containsKey("myeco:bal"), "custom alias long form missing");
        assertTrue(commands.registered.containsKey("openeco:pay"), "plugin namespace form missing");
        assertRegistered("pay");
        assertTrue(warnings.isEmpty(), () -> "unexpected warnings: " + warnings);
    }

    @Test
    void invalidNamesFallBackToTheDefaultAndWarn() throws Exception {
        register("""
                commands:
                  pay:
                    name: "bad name!"
                  balance:
                    aliases: [ok, "no:colon", ""]
                """);

        assertRegistered("pay");
        assertTrue(commands.registered.containsKey("ok"));
        assertFalse(commands.registered.containsKey("no:colon"));
        assertEquals(3, warnings.size(), () -> "warnings: " + warnings);
    }

    @Test
    void leadingSlashAndUpperCaseAreAccepted() throws Exception {
        register("commands:\n  pay:\n    name: \"/Send\"\n");

        assertRegistered("send");
        assertFalse(commands.registered.containsKey("pay"));
    }

    @Test
    void nameTakenByAnotherPluginWarnsButKeepsTheNamespacedForm() throws Exception {
        BasicCommand other = new BasicCommand() {
            @Override
            public void execute(CommandSourceStack source, String[] args) {
            }
        };
        commands.registered.put("send", other);

        register("commands:\n  pay:\n    name: send\n");

        assertSame(other, commands.registered.get("send"));
        assertTrue(commands.registered.containsKey("openeco:send"));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("already taken")), () -> "warnings: " + warnings);
    }

    @Test
    void bridgeDelegatesExecutionAndSuggestions() throws Exception {
        CommandSender sender = mock(CommandSender.class);
        CommandSourceStack source = mock(CommandSourceStack.class);
        when(source.getSender()).thenReturn(sender);
        TabExecutor executor = mock(TabExecutor.class);
        when(executor.onTabComplete(any(), any(), any(), any())).thenReturn(List.of("Alex"));
        CommandBridge bridge = new CommandBridge("wallet", executor);

        bridge.asBasicCommand().execute(source, new String[]{"Alex"});
        verify(executor).onCommand(sender, bridge, "wallet", new String[]{"Alex"});

        Collection<String> suggestions = bridge.asBasicCommand().suggest(source, new String[]{"Al"});
        assertEquals(List.of("Alex"), suggestions);
        verify(executor).onTabComplete(sender, bridge, "wallet", new String[]{"Al"});
    }

    @Test
    void bridgeTurnsNullCompletionsIntoAnEmptyList() {
        TabExecutor executor = mock(TabExecutor.class);
        when(executor.onTabComplete(any(), any(), any(), any())).thenReturn(null);
        CommandBridge bridge = new CommandBridge("pay", executor);

        Collection<String> suggestions = bridge.asBasicCommand().suggest(
                mock(CommandSourceStack.class), new String[0]);
        assertTrue(suggestions.isEmpty());
    }

    @Test
    void commandBridgeExposesConfiguredPermissionAndCanUseGate() {
        TabExecutor executor = mock(TabExecutor.class);
        CommandBridge singlePerm = new CommandBridge("balance", executor, "openeco.command.balance");
        CommandSender denied = mock(CommandSender.class);
        CommandSender allowed = mock(CommandSender.class);
        when(denied.hasPermission("openeco.command.balance")).thenReturn(false);
        when(allowed.hasPermission("openeco.command.balance")).thenReturn(true);

        BasicCommand basic = singlePerm.asBasicCommand();
        assertEquals("openeco.command.balance", basic.permission());
        assertFalse(basic.canUse(denied));
        assertTrue(basic.canUse(allowed));

        CommandBridge predicateGate = new CommandBridge("eco", executor,
                sender -> sender.hasPermission("openeco.command.eco.give"));
        when(denied.hasPermission("openeco.command.eco.give")).thenReturn(false);
        when(allowed.hasPermission("openeco.command.eco.give")).thenReturn(true);

        assertFalse(predicateGate.asBasicCommand().canUse(denied));
        assertTrue(predicateGate.asBasicCommand().canUse(allowed));
    }

    private void assertRegistered(String name, String... aliases) {
        assertTrue(commands.registered.containsKey(name), name);
        assertTrue(commands.registered.containsKey("openeco:" + name), "openeco:" + name);
        for (String alias : aliases) {
            assertTrue(commands.registered.containsKey(alias), alias);
            assertTrue(commands.registered.containsKey("openeco:" + alias), "openeco:" + alias);
        }
    }

    private static final class FakeCommands implements Commands {

        private final String namespace;
        private final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        private final Map<String, BasicCommand> registered = new LinkedHashMap<>();

        private FakeCommands(String namespace) {
            this.namespace = namespace;
        }

        @Override
        public CommandDispatcher<CommandSourceStack> getDispatcher() {
            return dispatcher;
        }

        @Override
        public Set<String> register(LiteralCommandNode<CommandSourceStack> node, String permission,
                                    Collection<String> aliases) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> register(PluginMeta pluginMeta, LiteralCommandNode<CommandSourceStack> node,
                                    String permission, Collection<String> aliases) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> registerWithFlags(PluginMeta pluginMeta, LiteralCommandNode<CommandSourceStack> node,
                                             String permission, Collection<String> aliases,
                                             Set<CommandRegistrationFlag> flags) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> register(PluginMeta pluginMeta, String label, String permission,
                                    Collection<String> aliases, BasicCommand command) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> register(String label, String permission, Collection<String> aliases,
                                    BasicCommand command) {
            Set<String> added = new LinkedHashSet<>();
            add(label, command, added);
            add(namespace + ":" + label, command, added);
            for (String alias : aliases) {
                add(alias, command, added);
                add(namespace + ":" + alias, command, added);
            }
            return added;
        }

        private void add(String label, BasicCommand command, Set<String> added) {
            if (registered.putIfAbsent(label, command) == null) {
                added.add(label);
            }
        }
    }
}
