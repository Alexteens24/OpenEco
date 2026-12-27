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

import dev.alexisbinh.openeco.model.ReceivedPayment;
import dev.alexisbinh.openeco.storage.AccountRepository;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Detects {@code PAY_RECEIVED} rows written by other backends for players who are online here.
 *
 * <p>Each tracked player has a cursor: the highest {@code transactions.id} already handled, plus a
 * timestamp that only serves as an index-friendly lower bound. The cursor starts at the current
 * {@code MAX(id)} when the player joins. Rows are read only for accounts the version poller found
 * stale (a write from another backend), in one batched query, and the id decides what is new.
 * Within one recipient the ids follow commit order, because a {@code db-authoritative} payment
 * holds the recipient's row lock while it inserts the row.
 */
final class ReceivedPaymentTracker {

    /** Tolerated clock difference between backends for the {@code ts} lower bound. */
    static final long CLOCK_SKEW_WINDOW_MS = 60_000L;

    /** Upper bound of individual notifications per player and poll; the rest only advance the cursor. */
    static final int MAX_NOTIFICATIONS_PER_POLL = 10;

    private static final class Cursor {
        volatile long id;
        volatile long timestamp;

        Cursor(long id, long timestamp) {
            this.id = id;
            this.timestamp = timestamp;
        }
    }

    private final AccountRepository repository;
    private final Logger log;
    private final Map<UUID, Cursor> cursors = new ConcurrentHashMap<>();
    /** Recipients whose last query failed; they are checked again on the next poll. */
    private final Set<UUID> retry = ConcurrentHashMap.newKeySet();

    ReceivedPaymentTracker(AccountRepository repository, Logger log) {
        this.repository = repository;
        this.log = log;
    }

    void start(UUID accountId, long nowMs) throws SQLException {
        cursors.put(accountId, new Cursor(repository.loadMaxTransactionId(), nowMs));
    }

    void stop(UUID accountId) {
        cursors.remove(accountId);
        retry.remove(accountId);
    }

    boolean isTracking(UUID accountId) {
        return cursors.containsKey(accountId);
    }

    /**
     * Handles one version poll.
     *
     * @param polled      every online account whose version was checked
     * @param stale       accounts whose database version was newer than the cached one
     * @param onlineHere  accounts online on this backend; a payment from one of them was already
     *                    announced by the {@code /pay} command itself
     * @param pollStartMs wall-clock time at which the version poll started
     */
    void onPoll(Collection<UUID> polled, Collection<UUID> stale, Collection<UUID> onlineHere,
                long pollStartMs, ReceivedPaymentSink sink) {
        Set<UUID> toCheck = new LinkedHashSet<>();
        for (UUID id : stale) {
            if (cursors.containsKey(id)) toCheck.add(id);
        }
        for (UUID id : retry) {
            if (cursors.containsKey(id)) toCheck.add(id);
        }
        long slidingBound = pollStartMs - CLOCK_SKEW_WINDOW_MS;
        for (UUID id : polled) {
            Cursor cursor = cursors.get(id);
            if (cursor != null && !toCheck.contains(id)) {
                // An account that is not stale has no unseen remote write, so the lower bound can advance.
                cursor.timestamp = Math.max(cursor.timestamp, slidingBound);
            }
        }
        if (toCheck.isEmpty()) {
            return;
        }

        long afterId = Long.MAX_VALUE;
        long sinceTimestamp = Long.MAX_VALUE;
        for (UUID id : toCheck) {
            Cursor cursor = cursors.get(id);
            afterId = Math.min(afterId, cursor.id);
            sinceTimestamp = Math.min(sinceTimestamp, cursor.timestamp - CLOCK_SKEW_WINDOW_MS);
        }
        List<ReceivedPayment> rows;
        try {
            rows = repository.loadReceivedPaymentsAfter(toCheck, afterId, Math.max(0L, sinceTimestamp));
        } catch (SQLException e) {
            log.warning("Failed to read received payments for cross-server notifications: " + e.getMessage());
            retry.addAll(toCheck);
            return;
        }
        retry.removeAll(toCheck);

        Set<UUID> online = Set.copyOf(onlineHere);
        Map<UUID, Integer> notified = new HashMap<>();
        List<ReceivedPayment> pending = new ArrayList<>();
        for (ReceivedPayment row : rows) {
            Cursor cursor = cursors.get(row.targetId());
            if (cursor == null || row.id() <= cursor.id) {
                continue;
            }
            cursor.id = row.id();
            if (row.senderId() == null || online.contains(row.senderId())) {
                continue;
            }
            if (notified.merge(row.targetId(), 1, Integer::sum) > MAX_NOTIFICATIONS_PER_POLL) {
                continue;
            }
            pending.add(row);
        }
        for (UUID id : toCheck) {
            Cursor cursor = cursors.get(id);
            if (cursor != null) cursor.timestamp = Math.max(cursor.timestamp, slidingBound);
        }
        if (pending.isEmpty()) {
            return;
        }

        Map<UUID, String> names = Map.of();
        try {
            names = repository.loadNames(pending.stream().map(ReceivedPayment::senderId).distinct().toList());
        } catch (SQLException e) {
            log.warning("Failed to resolve payer names for cross-server notifications: " + e.getMessage());
        }
        for (ReceivedPayment row : pending) {
            String name = names.getOrDefault(row.senderId(), row.senderId().toString());
            try {
                sink.onPaymentReceived(row.targetId(), row, name);
            } catch (RuntimeException e) {
                log.warning("Failed to deliver a cross-server payment notification: " + e.getMessage());
            }
        }
    }
}
