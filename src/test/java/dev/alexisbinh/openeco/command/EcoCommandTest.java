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
}
