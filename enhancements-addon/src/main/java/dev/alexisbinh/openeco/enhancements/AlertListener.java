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

package dev.alexisbinh.openeco.enhancements;

import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.event.PayCompletedEvent;
import dev.alexisbinh.openeco.event.TreasuryFallbackEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.EventPriority;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

final class AlertListener implements Listener {
    private record Key(String category, String currency) {}
    private record Totals(int count, BigDecimal amount) {
        Totals plus(BigDecimal additional) { return new Totals(count + 1, amount.add(additional)); }
    }

    private final OpenEcoEnhancementsPlugin plugin;
    private final OpenEcoApi api;
    private final Map<Key, Totals> pending = new HashMap<>();

    AlertListener(OpenEcoEnhancementsPlugin plugin, OpenEcoApi api) {
        this.plugin = plugin;
        this.api = api;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onFallback(TreasuryFallbackEvent event) {
        if (plugin.getConfig().getBoolean("alerts.treasury-fallback")) {
            record("Treasury tax burned", event.getCurrencyId(), event.getTax());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPayment(PayCompletedEvent event) {
        if (!plugin.getConfig().getBoolean("alerts.large-transfers.enabled")) return;
        String currency = event.getCurrencyId() == null ? api.getCurrencyInfo().id() : event.getCurrencyId();
        var config = plugin.getConfig();
        String raw = config.getString("alerts.large-transfers.per-currency." + currency,
                config.getString("alerts.large-transfers.threshold", "1000000"));
        BigDecimal threshold;
        try {
            threshold = new BigDecimal(raw);
        } catch (NumberFormatException invalid) {
            return;
        }
        if (threshold.signum() > 0 && event.getSent().compareTo(threshold) >= 0) {
            record("Large payment", currency, event.getSent());
        }
    }

    private synchronized void record(String category, String currency, BigDecimal amount) {
        pending.compute(new Key(category, currency),
                (key, totals) -> totals == null ? new Totals(1, amount) : totals.plus(amount));
    }

    void flush() {
        Map<Key, Totals> batch;
        synchronized (this) {
            if (pending.isEmpty()) return;
            batch = Map.copyOf(pending);
            pending.clear();
        }
        for (var entry : batch.entrySet()) {
            var key = entry.getKey();
            var totals = entry.getValue();
            String message = key.category() + " · " + key.currency() + " · " + totals.count()
                    + " payment(s) · " + api.format(totals.amount(), key.currency());
            if (plugin.getConfig().getBoolean("alerts.log-to-console", true)) plugin.getLogger().warning(message);
            plugin.getServer().getOnlinePlayers().forEach(player -> player.getScheduler().run(plugin, task -> {
                if (player.hasPermission("openeco.enhancements.alerts")) player.sendMessage(message);
            }, () -> {}));
        }
    }
}
