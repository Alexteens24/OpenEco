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
import dev.alexisbinh.openeco.api.PaymentPlaceholderProvider;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class EnhancementPlaceholders implements PaymentPlaceholderProvider {
    private record Snapshot(String value, long expiresAt) {}
    private final OpenEcoEnhancementsPlugin plugin;
    private final OpenEcoApi api;
    private final ConcurrentHashMap<UUID, Snapshot> accepting = new ConcurrentHashMap<>();

    EnhancementPlaceholders(OpenEcoEnhancementsPlugin plugin, OpenEcoApi api) {
        this.plugin = plugin;
        this.api = api;
    }

    @Override public String resolve(UUID id, String parameter) {
        if (parameter.equals("pay_accepting")) {
            return id == null ? "" : accepting(id);
        }
        for (String field : new String[]{"pay_tax", "pay_max", "pay_cooldown_remaining"}) {
            if (!parameter.equals(field) && !parameter.startsWith(field + "_")) continue;
            String currency = parameter.equals(field) ? api.getCurrencyInfo().id() : parameter.substring(field.length() + 1);
            if (!api.hasCurrency(currency)) return "";
            return switch (field) {
                case "pay_tax" -> api.getPaymentRules(currency).taxPercent().toPlainString();
                case "pay_max" -> {
                    var max = api.getPaymentRules(currency).maxAmount();
                    yield max == null ? "0" : max.toPlainString();
                }
                default -> id == null ? "" : Long.toString((api.getPayCooldownRemaining(id, currency) + 999) / 1000);
            };
        }
        return null;
    }

    private String accepting(UUID id) {
        long now = System.currentTimeMillis();
        var present = accepting.get(id);
        if (present != null && now < present.expiresAt()) return present.value();
        if (accepting.size() >= 4096) {
            accepting.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
            if (!accepting.containsKey(id) && accepting.size() >= 4096) return "";
        }
        var pending = new Snapshot(present == null ? "" : present.value(), now + 5000);
        boolean reserved = present == null ? accepting.putIfAbsent(id, pending) == null : accepting.replace(id, present, pending);
        if (reserved) {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                String value;
                try {
                    value = api.isPayBlocked(id).map(blocked -> Boolean.toString(!blocked)).orElse("");
                } catch (RuntimeException failure) {
                    value = "";
                }
                accepting.replace(id, pending, new Snapshot(value, System.currentTimeMillis() + 1000));
            });
        }
        return pending.value();
    }
}
