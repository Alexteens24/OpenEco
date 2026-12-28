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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Detects {@code PAY_RECEIVED} rows written by other backends for players who are online here.
 *
 * <p>Each tracked player has a cursor: the highest {@code transactions.id} already handled. It
 * starts at the current {@code MAX(id)} when tracking begins. Rows are read for the accounts the
 * caller flags (a stale version found by the poll, or a cache refresh that skipped over a write) in
 * one batched query, and only the id decides what is new; timestamps are never compared, because
 * each backend writes them with its own clock.
 *
 * <p>The announcement of one payment is claimed exactly once. The {@code /pay} command that wrote
 * the row claims it by id through {@link #claimLocal}; the poll claims every other row it reads.
 * Both go through the same cursor, so a payment is neither announced twice nor skipped, whichever
 * of the two gets there first and wherever the payer is connected at that moment.
 *
 * <p>Within one recipient the ids follow commit order, because a {@code db-authoritative} payment
 * holds the recipient's row lock while it inserts the row.
 */
final class ReceivedPaymentTracker {

    /** Upper bound of individual notifications per player and poll; the rest only advance the cursor. */
    static final int MAX_NOTIFICATIONS_PER_POLL = 10;

    /**
     * Locally announced payments remembered per player until the cursor passes them. Reaching
     * {@link #RECONCILE_AT_LOCAL_CLAIMS} schedules a lookup that clears them, so this hard cap is only
     * a safety net: evicting a claim would announce that payment a second time.
     */
    static final int MAX_LOCAL_CLAIMS = 4096;

    /** Local claims of one player that make the next poll read the history to clear them. */
    static final int RECONCILE_AT_LOCAL_CLAIMS = 64;

    /** Boundaries read before login that never reached a join; bounds the memory of aborted logins. */
    private static final int MAX_PENDING_BOUNDARIES = 4096;

    /** One tracking session of one player. A reconnect creates a new instance. */
    static final class Cursor {
        private static final long UNINITIALIZED = -1L;

        private long id;
        /** Where this session started; fixed, unlike {@link #id}, which advances as payments are announced. */
        private long startId;
        /** Ids announced by {@code /pay} on this backend that the cursor has not passed yet. */
        private final TreeSet<Long> announcedLocally = new TreeSet<>();

        Cursor(long id) {
            this.id = id;
            this.startId = id;
        }

        /** A cursor for a session whose starting point is still being read. */
        Cursor() {
            this(UNINITIALIZED);
        }

        synchronized long id() {
            return id;
        }

        synchronized boolean ready() {
            return id != UNINITIALIZED;
        }

        /** Sets the starting point once; later calls and calls on a ready cursor change nothing. */
        synchronized void initialize(long startId) {
            if (id != UNINITIALIZED) {
                return;
            }
            id = startId;
            this.startId = startId;
            announcedLocally.headSet(id, true).clear();
        }

        synchronized long startId() {
            return startId;
        }

        synchronized int localClaims() {
            return announcedLocally.size();
        }

        /** Marks a payment as announced here. False when the cursor already handled it. */
        synchronized boolean claimLocal(long transactionId) {
            if (transactionId <= id) {
                return false;
            }
            announcedLocally.add(transactionId);
            while (announcedLocally.size() > MAX_LOCAL_CLAIMS) {
                announcedLocally.pollFirst();
            }
            return true;
        }

        /**
         * Moves the cursor to a row read from the database.
         *
         * @return true when the row is new and nobody announced it yet
         */
        synchronized boolean advanceTo(long transactionId) {
            if (transactionId <= id) {
                return false;
            }
            id = transactionId;
            boolean announcedHere = announcedLocally.contains(transactionId);
            announcedLocally.headSet(id, true).clear();
            return !announcedHere;
        }
    }

    private final AccountRepository repository;
    private final Logger log;
    private final Map<UUID, Cursor> cursors = new ConcurrentHashMap<>();
    /** Players to check on the next poll: a failed query, or a refresh that may have hidden a payment. */
    private final Set<UUID> recheck = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> boundaries = new ConcurrentHashMap<>();

    ReceivedPaymentTracker(AccountRepository repository, Logger log) {
        this.repository = repository;
        this.log = log;
    }

    /**
     * Reads the id from which live notifications will start for this player's next session. Called
     * before the player is online, so every payment that commits after it is delivered live and
     * every earlier one belongs to the offline summary.
     */
    void prepare(UUID accountId) throws SQLException {
        long boundary = repository.loadMaxTransactionId();
        if (boundaries.size() >= MAX_PENDING_BOUNDARIES) {
            boundaries.clear();
        }
        boundaries.put(accountId, boundary);
    }

    /**
     * Starts the tracking session of a player who just joined; replaces any earlier session. Does
     * no I/O: the cursor starts at the boundary read by {@link #prepare} or, without one, stays
     * unready until {@link #complete}.
     */
    Cursor begin(UUID accountId) {
        Long boundary = boundaries.remove(accountId);
        Cursor cursor = boundary != null ? new Cursor(boundary) : new Cursor();
        cursors.put(accountId, cursor);
        return cursor;
    }

    /**
     * Makes sure the session has a starting point.
     *
     * @return the id from which live notifications start, or -1 when the session is no longer the
     *         current one (the player left, reconnected, or tracking was turned off)
     */
    long complete(UUID accountId, Cursor session) throws SQLException {
        if (cursors.get(accountId) != session) {
            return -1L;
        }
        if (!session.ready()) {
            session.initialize(repository.loadMaxTransactionId());
        }
        return cursors.get(accountId) == session ? session.startId() : -1L;
    }

    /** Starts tracking every listed player that is not tracked yet, with a single query. */
    void startAll(Collection<UUID> accountIds) throws SQLException {
        List<UUID> missing = new ArrayList<>();
        for (UUID id : accountIds) {
            if (!cursors.containsKey(id)) missing.add(id);
        }
        if (missing.isEmpty()) {
            return;
        }
        long max = repository.loadMaxTransactionId();
        for (UUID id : missing) {
            cursors.putIfAbsent(id, new Cursor(max));
        }
    }

    void stop(UUID accountId) {
        cursors.remove(accountId);
        boundaries.remove(accountId);
        recheck.remove(accountId);
    }

    /** Drops the session only if it is still the current one. */
    void stopSession(UUID accountId, Cursor session) {
        cursors.remove(accountId, session);
    }

    void stopAll() {
        cursors.clear();
        boundaries.clear();
        recheck.clear();
    }

    boolean isTracking(UUID accountId) {
        return cursors.containsKey(accountId);
    }

    /**
     * Asks for a payment lookup for this player on the next poll. Called when the cached account was
     * refreshed from the database outside the poll, because the poll then sees an up-to-date version
     * and would never look for the payment that caused the refresh.
     */
    void markForCheck(UUID accountId) {
        if (cursors.containsKey(accountId)) {
            recheck.add(accountId);
        }
    }

    /**
     * Claims the announcement of a payment the {@code /pay} command just wrote.
     *
     * @return true when the caller must announce it; false when the poll already did
     */
    boolean claimLocal(UUID recipientId, long transactionId) {
        Cursor cursor = cursors.get(recipientId);
        if (cursor == null || transactionId <= 0L) {
            return true;
        }
        boolean claimed = cursor.claimLocal(transactionId);
        if (claimed && cursor.localClaims() >= RECONCILE_AT_LOCAL_CLAIMS) {
            recheck.add(recipientId);
        }
        return claimed;
    }

    /**
     * Handles one version poll.
     *
     * @param stale accounts whose database version was newer than the cached one
     */
    void onPoll(Collection<UUID> stale, ReceivedPaymentSink sink) {
        // Work on the cursor objects of this moment: a player can leave or rejoin while the query
        // runs, and an old session's poll must never touch the new one.
        Map<UUID, Cursor> checked = new LinkedHashMap<>();
        for (UUID id : stale) {
            Cursor cursor = cursors.get(id);
            if (cursor != null && cursor.ready()) checked.put(id, cursor);
        }
        for (UUID id : List.copyOf(recheck)) {
            Cursor cursor = cursors.get(id);
            if (cursor != null && cursor.ready()) {
                checked.put(id, cursor);
            } else {
                recheck.remove(id);
            }
        }
        if (checked.isEmpty()) {
            return;
        }
        // Cleared before the query so a refresh that happens meanwhile is kept for the next poll.
        recheck.removeAll(checked.keySet());

        long afterId = Long.MAX_VALUE;
        for (Cursor cursor : checked.values()) {
            afterId = Math.min(afterId, cursor.id());
        }
        List<ReceivedPayment> rows;
        try {
            rows = repository.loadReceivedPaymentsAfter(checked.keySet(), afterId);
        } catch (SQLException e) {
            log.warning("Failed to read received payments for cross-server notifications: " + e.getMessage());
            recheck.addAll(checked.keySet());
            return;
        }

        Map<UUID, Integer> notified = new HashMap<>();
        List<ReceivedPayment> pending = new ArrayList<>();
        for (ReceivedPayment row : rows) {
            Cursor cursor = checked.get(row.targetId());
            if (cursor == null || !cursor.advanceTo(row.id())) {
                continue;
            }
            if (row.senderId() == null) {
                continue;
            }
            if (notified.merge(row.targetId(), 1, Integer::sum) > MAX_NOTIFICATIONS_PER_POLL) {
                continue;
            }
            pending.add(row);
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
            if (cursors.get(row.targetId()) != checked.get(row.targetId())) {
                continue; // the player left, or left and came back, while this poll was running
            }
            String name = names.getOrDefault(row.senderId(), row.senderId().toString());
            try {
                sink.onPaymentReceived(row.targetId(), row, name);
            } catch (RuntimeException e) {
                log.warning("Failed to deliver a cross-server payment notification: " + e.getMessage());
            }
        }
    }
}
