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

package dev.alexisbinh.openeco.service;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** A slot is reserved only for the duration of a payment with a positive cooldown.
 * The monitor never spans JDBC, account locks or event listeners. */
final class PaymentCooldowns {
    private static final String GLOBAL = "";
    private final Map<UUID, Map<String, Long>> slots = new HashMap<>();
    private final LongSupplier clock;

    PaymentCooldowns(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized long remaining(UUID sender, String key) {
        var deadlines = slots.get(sender);
        if (deadlines == null) return 0;
        long until = Math.max(deadlines.getOrDefault(GLOBAL, 0L), deadlines.getOrDefault(key, 0L));
        if (key.isEmpty()) for (long value : deadlines.values()) until = Math.max(until, value);
        return until == Long.MAX_VALUE ? 1000 : Math.max(0, until - clock.getAsLong());
    }

    synchronized long reserve(UUID sender, String key, long duration) {
        long remaining = remaining(sender, key);
        if (remaining == 0 && duration > 0)
            slots.computeIfAbsent(sender, ignored -> new HashMap<>()).put(key, Long.MAX_VALUE);
        return remaining;
    }

    synchronized void finish(UUID sender, String key, long duration, boolean success) {
        var deadlines = slots.get(sender);
        if (duration == 0 || deadlines == null || deadlines.getOrDefault(key, 0L) != Long.MAX_VALUE) return;
        if (success) deadlines.put(key, clock.getAsLong() + duration);
        else deadlines.remove(key);
        if (deadlines.isEmpty()) slots.remove(sender);
    }

    synchronized void prune() {
        long now = clock.getAsLong();
        slots.values().removeIf(deadlines -> {
            deadlines.values().removeIf(deadline -> deadline <= now);
            return deadlines.isEmpty();
        });
    }

    synchronized Map<String, Long> remove(UUID sender) {
        return slots.remove(sender);
    }

    synchronized void restore(UUID sender, Map<String, Long> previous) {
        previous.values().removeIf(value -> value == Long.MAX_VALUE);
        if (!previous.isEmpty()) slots.put(sender, previous);
    }
}
