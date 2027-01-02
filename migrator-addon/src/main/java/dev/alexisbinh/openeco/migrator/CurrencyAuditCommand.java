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

import dev.alexisbinh.openeco.api.CurrencyAuditReport;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;

final class CurrencyAuditCommand implements BasicCommand {
    private final OpenEcoMigratorPlugin plugin;
    private final OpenEcoApi api;

    CurrencyAuditCommand(OpenEcoMigratorPlugin plugin, OpenEcoApi api) {
        this.plugin = plugin;
        this.api = api;
    }

    @Override public boolean canUse(CommandSender sender) {
        return sender.hasPermission("openeco.migrator.audit") && sender.hasPermission("openeco.migrator.admin");
    }

    @Override public void execute(CommandSourceStack stack, String[] args) {
        var sender = stack.getSender();
        if (!canUse(sender)) return;
        if (args.length != 2) {
            sender.sendMessage("Usage: /currencyaudit <old_id> <new_id>");
            return;
        }
        String from = args[0];
        String to = args[1];
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            List<String> lines;
            try {
                lines = describe(api.auditCurrencyIds(from, to));
            } catch (UnsupportedOperationException | LinkageError unavailable) {
                lines = List.of("Update OpenEco core to use currency audit.");
            } catch (IllegalArgumentException | IllegalStateException invalid) {
                lines = List.of(java.util.Objects.requireNonNullElse(invalid.getMessage(),
                        "The currency audit could not be completed."));
            } catch (RuntimeException failure) {
                lines = List.of("Storage could not complete the currency audit.");
            }
            var response = lines;
            Runnable reply = () -> {
                if (plugin.isEnabled() && canUse(sender)) response.forEach(sender::sendMessage);
            };
            if (sender instanceof Player player) player.getScheduler().run(plugin, complete -> reply.run(), () -> {});
            else plugin.getServer().getGlobalRegionScheduler().run(plugin, complete -> reply.run());
        });
    }

    static List<String> describe(CurrencyAuditReport report) {
        return List.of("Currency audit · stored balances and history",
                describe(report.oldCurrency()), describe(report.newCurrency()),
                "Accounts with both ids: " + report.conflictingAccounts(),
                "Conflict sample: " + report.conflictSample(),
                "Legacy history rows without a currency id: " + report.legacyHistoryRows(),
                "Pending in-memory changes may be absent. Back up data and resolve conflicts before migrating.",
                "Stop all writers before changing ids. Review currency settings, exchange rates and placeholders.");
    }

    private static String describe(CurrencyAuditReport.CurrencyStats stats) {
        return stats.id() + " · accounts " + stats.accounts() + " · balance rows " + stats.balanceRows()
                + " · balance " + stats.totalBalance().toPlainString() + " · history " + stats.historyRows()
                + " · inconsistent normalized ids " + stats.nonCanonicalBalanceRows();
    }
}
