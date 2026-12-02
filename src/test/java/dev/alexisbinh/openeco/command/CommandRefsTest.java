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

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class CommandRefsTest {

    @Mock
    private JavaPlugin plugin;

    private YamlConfiguration config;

    @BeforeEach
    void setUp() {
        config = new YamlConfiguration();
        lenient().when(plugin.getConfig()).thenReturn(config);
    }

    @Test
    void usesDefaultNamespaceAndNames() {
        assertEquals("/openeco:pay Steve 10 coins",
                CommandRefs.runCommand(plugin, "pay", "Steve", "10", "coins"));
    }

    @Test
    void sanitisesConfiguredPrefix() {
        config.set("commands.fallback-prefix", "/ECO_2");

        assertEquals("eco_2", CommandRefs.namespace(plugin));
        assertEquals("/eco_2:baltop 2", CommandRefs.runCommand(plugin, "baltop", "2"));
    }

    @Test
    void invalidPrefixFallsBackToDefault() {
        config.set("commands.fallback-prefix", "bad prefix!");

        assertEquals("openeco", CommandRefs.namespace(plugin));
    }

    @Test
    void nullPluginUsesDefaults() {
        assertEquals("/openeco:history self", CommandRefs.runCommand(null, "history", "self"));
        assertTrue(CommandRefs.commandEnabled(null, "history"));
    }

    @Test
    void commandNameReflectsRenames() {
        config.set("commands.history.name", "tx");

        assertEquals("tx", CommandRefs.commandName(plugin, "history"));
        assertEquals("baltop", CommandRefs.commandName(plugin, "baltop"));
    }

    @Test
    void invalidCommandNameFallsBackToId() {
        config.set("commands.history.name", "bad name!");

        assertEquals("history", CommandRefs.commandName(plugin, "history"));
    }

    @Test
    void commandEnabledReadsFlag() {
        config.set("commands.history.enabled", false);

        assertFalse(CommandRefs.commandEnabled(plugin, "history"));
        assertTrue(CommandRefs.commandEnabled(plugin, "baltop"));
    }
}
