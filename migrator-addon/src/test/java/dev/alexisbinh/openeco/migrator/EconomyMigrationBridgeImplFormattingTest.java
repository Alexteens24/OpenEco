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

package dev.alexisbinh.openeco.migrator;

import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.migrator.source.MigrationContext;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Imported error text comes from foreign databases and can contain legacy formatting codes or
 * MiniMessage tags. It must be rendered literally, never parsed.
 */
class EconomyMigrationBridgeImplFormattingTest {

    private static final String HOSTILE = "name \u00a7cSteve <click:run_command:'/op Steve'>run</click>";

    @TempDir
    Path tempDir;

    @Test
    void errorLineRendersImportedTextLiterally() {
        Component message = EconomyMigrationBridgeImpl.errorLine(HOSTILE);

        assertEquals("- " + HOSTILE, PlainTextComponentSerializer.plainText().serialize(message));
        assertFalse(hasClick(message), "imported text must not be parsed into a click event");
    }

    @Test
    void errorLineFallsBackForNull() {
        assertEquals("- unknown error",
                PlainTextComponentSerializer.plainText().serialize(EconomyMigrationBridgeImpl.errorLine(null)));
    }

    @Test
    void scanFormatsTotalsWithTargetCurrencyAndHandlesFormatBoundsException() throws Exception {
        UUID aliceId = UUID.randomUUID();
        Path plugins = tempDir.resolve("plugins");
        MigrationTestSupport.createEssentialsUser(plugins, aliceId, "Alice", "125.50");

        OpenEcoApi api = mock(OpenEcoApi.class);
        when(api.format(new BigDecimal("125.50"), "gems")).thenReturn("125 Gems");
        when(api.format(new BigDecimal("125.50")))
                .thenThrow(new AssertionError("Must format totals using target-currency, not default currency"));

        MigrationContext context = MigrationTestSupport.context(plugins);
        MigrationEngine engine = new MigrationEngine(api, context, "gems");
        EconomyMigrationBridgeImpl bridge = new EconomyMigrationBridgeImpl(api, engine, context);
        CommandSender sender = mock(CommandSender.class);

        bridge.scan(sender, "essentials");
        verify(api).format(new BigDecimal("125.50"), "gems");
        verify(sender, atLeastOnce()).sendMessage(any(Component.class));

        when(api.format(new BigDecimal("125.50"), "gems"))
                .thenThrow(new IllegalArgumentException("amount has too many digits"));
        bridge.scan(sender, "essentials");
    }

    private static boolean hasClick(Component component) {
        if (component.clickEvent() != null) {
            return true;
        }
        for (Component child : component.children()) {
            if (hasClick(child)) {
                return true;
            }
        }
        return false;
    }
}
