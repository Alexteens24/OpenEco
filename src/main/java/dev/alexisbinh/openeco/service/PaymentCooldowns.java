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

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** A slot is reserved only for the duration of a payment with a positive cooldown.
 * The monitor never spans JDBC, account locks or event listeners. */
final class PaymentCooldowns {
    private static final String GLOBAL = "";
    private final Map<UUID, Map<String, Slot>> slots = new HashMap<>();
    private final LongSupplier clock;

    record Reservation(long waitMillis) {}
    private record Slot(long deadline, @Nullable Reservation owner) {}

    PaymentCooldowns(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized long remaining(UUID sender, String key) {
        var deadlines = slots.get(sender);
        if (deadlines == null) return 0;
        long until = Math.max(deadline(deadlines.get(GLOBAL)), deadline(deadlines.get(key)));
        if (key.isEmpty()) for (Slot slot : deadlines.values()) until = Math.max(until, slot.deadline());
        return until == Long.MAX_VALUE ? 1000 : Math.max(0, until - clock.getAsLong());
    }

    private static long deadline(@Nullable Slot slot) {
        return slot == null ? 0 : slot.deadline();
    }

    synchronized Reservation reserve(UUID sender, String key, long duration) {
        var reservation = new Reservation(remaining(sender, key));
        if (reservation.waitMillis() == 0 && duration > 0) {
            slots.computeIfAbsent(sender, ignored -> new HashMap<>()).put(key, new Slot(Long.MAX_VALUE, reservation));
        }
        return reservation;
    }

    synchronized void finish(UUID sender, String key, Reservation reservation, long duration, boolean success) {
        var deadlines = slots.get(sender);
        var slot = deadlines == null ? null : deadlines.get(key);
        // Deleting and recreating an account can give the same UUID a new reservation.
        if (slot == null || slot.owner() != reservation) return;
        if (success) deadlines.put(key, new Slot(clock.getAsLong() + duration, null));
        else deadlines.remove(key);
        if (deadlines.isEmpty()) slots.remove(sender);
    }

    synchronized void prune() {
        long now = clock.getAsLong();
        slots.values().removeIf(deadlines -> {
            deadlines.values().removeIf(slot -> slot.deadline() <= now);
            return deadlines.isEmpty();
        });
    }

    synchronized void remove(UUID sender) {
        slots.remove(sender);
    }
}
