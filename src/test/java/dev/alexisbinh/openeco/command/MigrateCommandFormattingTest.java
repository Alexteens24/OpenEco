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

import dev.alexisbinh.openeco.OpenEcoPlugin;
import dev.alexisbinh.openeco.service.AccountService;
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Migration output includes exception messages and imported data, which may contain legacy
 * formatting codes or MiniMessage tags. Concatenating that text into the template either threw
 * a parse exception (masking the real migration error) or rendered it as components.
 */
class MigrateCommandFormattingTest {

    private static final String HOSTILE = "bad \u00a7cvalue <click:open_url:'https://example.invalid'>click me</click> <bold>";

    @Test
    void migrationFailureRendersDynamicTextLiterally() {
        Component message = MigrateCommand.migrationFailed(HOSTILE);

        assertEquals("Migration failed: " + HOSTILE, plain(message));
        assertNoClick(message);
    }

    @Test
    void migrationErrorLineRendersDynamicTextLiterally() {
        Component message = MigrateCommand.migrationErrorLine(HOSTILE);

        assertEquals("- " + HOSTILE, plain(message));
        assertNoClick(message);
    }

    @Test
    void nullReasonFallsBackInsteadOfPrintingNull() {
        assertEquals("Migration failed: unknown error", plain(MigrateCommand.migrationFailed(null)));
        assertEquals("- unknown error", plain(MigrateCommand.migrationErrorLine(null)));
    }

    @Test
    void fileAndDatabaseSourcesRunAsyncWhileVaultRunsSynchronously() throws Exception {
        OpenEcoPlugin plugin = mock(OpenEcoPlugin.class);
        Server server = mock(Server.class);
        AsyncScheduler asyncScheduler = mock(AsyncScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("migrate-cmd-test"));
        when(server.getAsyncScheduler()).thenReturn(asyncScheduler);

        AccountService service = mock(AccountService.class);
        MigrateCommand.MigrationBridge bridge = mock(MigrateCommand.MigrationBridge.class);
        when(bridge.isAvailable()).thenReturn(true);

        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("openeco.migrator.admin")).thenReturn(true);
        Command cmd = mock(Command.class);

        MigrateCommand subject = new MigrateCommand(plugin, service, null, bridge);

        // Vault must run on the caller thread without using AsyncScheduler
        subject.onCommand(sender, cmd, "openecomigrate", new String[]{"vault", "--scan"});
        verify(bridge).scan(sender, "vault");
        verify(asyncScheduler, never()).runNow(any(), any());

        // File/SQLite sources (e.g. essentials) must schedule via AsyncScheduler
        subject.onCommand(sender, cmd, "openecomigrate", new String[]{"essentials", "--scan"});
        verify(bridge, never()).scan(sender, "essentials");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<ScheduledTask>> captor = ArgumentCaptor.forClass(Consumer.class);
        verify(asyncScheduler).runNow(eq(plugin), captor.capture());
        captor.getValue().accept(mock(ScheduledTask.class));
        verify(bridge).scan(sender, "essentials");
    }

    @Test
    void parsesAllRemoteDialectStorageRoutesAndExposesThemInTabComplete() {
        for (String route : List.of(
                "sqlitetomysql", "mysqltosqlite",
                "sqlitetomariadb", "mariadbtosqlite",
                "sqlitetopostgresql", "postgresqltosqlite")) {
            assertTrue(MigrateCommand.parseStorageRoute(route) != null, "Expected route: " + route);
        }
        assertTrue(MigrateCommand.parseStorageRoute("sqlitetopostgres") != null);
        assertTrue(MigrateCommand.parseStorageRoute("postgrestosqlite") != null);
        assertTrue(MigrateCommand.parseStorageRoute("h2tomariadb") != null);
        assertTrue(MigrateCommand.parseStorageRoute("postgresqltoh2") != null);

        OpenEcoPlugin plugin = mock(OpenEcoPlugin.class);
        MigrateCommand.MigrationBridge bridge = mock(MigrateCommand.MigrationBridge.class);
        when(bridge.isAvailable()).thenReturn(false);
        MigrateCommand subject = new MigrateCommand(plugin, mock(AccountService.class), null, bridge);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("openeco.command.storage")).thenReturn(true);

        List<String> completions = subject.onTabComplete(sender, mock(Command.class), "openecomigrate", new String[]{""});
        assertEquals(List.of(
                "sqlitetomysql", "mysqltosqlite",
                "sqlitetomariadb", "mariadbtosqlite",
                "sqlitetopostgresql", "postgresqltosqlite"), completions);
    }

    @Test
    void storageMigrationAbortsWhenFlushDirtyFails() throws Exception {
        OpenEcoPlugin plugin = mock(OpenEcoPlugin.class);
        Server server = mock(Server.class);
        org.bukkit.configuration.file.YamlConfiguration config = new org.bukkit.configuration.file.YamlConfiguration();
        config.set("storage.type", "sqlite");
        config.set("storage.sqlite.file", "economy.db");
        config.set("storage.mysql.host", "127.0.0.1");
        config.set("storage.mysql.database", "openeco");
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("migrate-cmd-test"));
        io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler globalScheduler =
                mock(io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler.class);
        when(server.getGlobalRegionScheduler()).thenReturn(globalScheduler);
        org.mockito.Mockito.doAnswer(inv -> {
            inv.<Consumer<ScheduledTask>>getArgument(1).accept(mock(ScheduledTask.class));
            return null;
        }).when(globalScheduler).run(eq(plugin), any());

        AccountService service = mock(AccountService.class);
        when(service.flushDirty()).thenReturn(false);

        dev.alexisbinh.openeco.storage.JdbcAccountRepository source =
                mock(dev.alexisbinh.openeco.storage.JdbcAccountRepository.class);
        dev.alexisbinh.openeco.storage.JdbcAccountRepository target =
                mock(dev.alexisbinh.openeco.storage.JdbcAccountRepository.class);
        when(source.dialect()).thenReturn(dev.alexisbinh.openeco.storage.DatabaseDialect.SQLITE);
        when(source.countAllAccounts()).thenReturn(1);
        when(source.countTransactions()).thenReturn(0);

        CommandSender sender = mock(CommandSender.class);
        MigrateCommand subject = new MigrateCommand(plugin, service, null, mock(MigrateCommand.MigrationBridge.class));

        subject.runStorageMigration(sender, source, target,
                dev.alexisbinh.openeco.storage.DatabaseDialect.MYSQL, false, false, false);

        verify(service).flushDirty();
        verify(source, never()).loadBatches(org.mockito.ArgumentMatchers.anyInt(), any());
        ArgumentCaptor<Component> msg = ArgumentCaptor.forClass(Component.class);
        verify(sender).sendMessage(msg.capture());
        assertTrue(plain(msg.getValue()).contains("Failed to flush dirty"), plain(msg.getValue()));
    }

    @Test
    void remoteToLocalBlocksOverwritingActiveLocalDatabaseEvenWithBackupSourceConfigured() throws Exception {
        OpenEcoPlugin plugin = mock(OpenEcoPlugin.class);
        Server server = mock(Server.class);
        AsyncScheduler asyncScheduler = mock(AsyncScheduler.class);
        io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler globalScheduler =
                mock(io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler.class);
        org.bukkit.configuration.file.YamlConfiguration config = new org.bukkit.configuration.file.YamlConfiguration();
        config.set("storage.type", "sqlite");
        config.set("storage.sqlite.file", "economy.db");
        config.set("storage.migration.source-file", "old-backup.db");
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("migrate-cmd-test"));
        when(server.getAsyncScheduler()).thenReturn(asyncScheduler);
        when(server.getGlobalRegionScheduler()).thenReturn(globalScheduler);
        org.mockito.Mockito.doAnswer(inv -> {
            inv.<Consumer<ScheduledTask>>getArgument(1).accept(mock(ScheduledTask.class));
            return null;
        }).when(asyncScheduler).runNow(eq(plugin), any());
        org.mockito.Mockito.doAnswer(inv -> {
            inv.<Consumer<ScheduledTask>>getArgument(1).accept(mock(ScheduledTask.class));
            return null;
        }).when(globalScheduler).run(eq(plugin), any());

        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("openeco.migrator.admin")).thenReturn(true);
        MigrateCommand subject = new MigrateCommand(plugin, mock(AccountService.class), null, mock(MigrateCommand.MigrationBridge.class));

        subject.onCommand(sender, mock(Command.class), "openecomigrate", new String[]{"mysqltosqlite"});

        ArgumentCaptor<Component> msg = ArgumentCaptor.forClass(Component.class);
        verify(sender, org.mockito.Mockito.atLeastOnce()).sendMessage(msg.capture());
        String all = msg.getAllValues().stream().map(MigrateCommandFormattingTest::plain)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(all.toLowerCase(java.util.Locale.ROOT).contains("active local database"), all);
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static void assertNoClick(Component component) {
        assertFalse(hasClick(component), "dynamic text must not be parsed into a click event");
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
