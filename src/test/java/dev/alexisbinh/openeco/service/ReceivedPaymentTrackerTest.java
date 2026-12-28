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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The tracker against a scripted repository, for races the two-backend tests cannot reach. */
class ReceivedPaymentTrackerTest {

    private AccountRepository repository;
    private ReceivedPaymentTracker tracker;
    private final List<Long> announced = new ArrayList<>();
    private final ReceivedPaymentSink sink = (recipient, payment, name) -> announced.add(payment.id());
    private final java.util.concurrent.atomic.AtomicLong maxId = new java.util.concurrent.atomic.AtomicLong(100L);
    private UUID recipient;
    private UUID payer;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(AccountRepository.class);
        when(repository.loadMaxTransactionId()).thenAnswer(call -> maxId.get());
        when(repository.loadNames(anyCollection())).thenReturn(java.util.Map.of());
        tracker = new ReceivedPaymentTracker(repository, Logger.getLogger("tracker-test"));
        recipient = UUID.randomUUID();
        payer = UUID.randomUUID();
    }

    private ReceivedPayment payment(long id, long timestamp) {
        return new ReceivedPayment(id, recipient, payer, BigDecimal.TEN, "openeco", timestamp);
    }

    @Test
    void aRecipientWhoLeavesWhileThePollRunsDoesNotBreakIt() throws Exception {
        tracker.start(recipient);
        UUID other = UUID.randomUUID();
        tracker.start(other);
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong())).thenAnswer(call -> {
            tracker.stop(recipient); // disconnects after the poll picked its players, before rows are read
            return List.of(payment(101, 1L),
                    new ReceivedPayment(102, other, payer, BigDecimal.ONE, "openeco", 1L));
        });

        tracker.onPoll(List.of(recipient, other), sink);

        assertEquals(List.of(102L), announced, "the player who left is skipped; the rest of the batch still runs");
    }

    @Test
    void anOldPollDoesNotTouchAPlayerWhoReconnectedMeanwhile() throws Exception {
        tracker.start(recipient);
        AtomicReference<Collection<UUID>> asked = new AtomicReference<>();
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong())).thenAnswer(call -> {
            asked.set(call.getArgument(0));
            tracker.stop(recipient);
            maxId.set(500L);
            tracker.start(recipient); // a new session with a newer cursor
            return List.of(payment(101, 1L));
        });

        tracker.onPoll(List.of(recipient), sink);

        assertTrue(announced.isEmpty(), "a payment found by the old session is not delivered to the new one");
        // The new session's cursor is intact: it still announces what happens after it started.
        org.mockito.Mockito.doReturn(List.of(payment(501, 1L)))
                .when(repository).loadReceivedPaymentsAfter(anyCollection(), anyLong());
        tracker.onPoll(List.of(recipient), sink);
        assertEquals(List.of(501L), announced);
    }

    @Test
    void theIdDecidesEvenWhenTheRowsClockIsFarBehind() throws Exception {
        tracker.start(recipient);
        // A backend whose clock is hours behind wrote this row: its timestamp is meaningless here.
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong()))
                .thenReturn(List.of(payment(101, 1L)));

        tracker.onPoll(List.of(recipient), sink);

        assertEquals(List.of(101L), announced);
    }

    @Test
    void aFailedQueryIsRetriedOnTheNextPoll() throws Exception {
        tracker.start(recipient);
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong()))
                .thenThrow(new SQLException("down"))
                .thenReturn(List.of(payment(101, 1L)));

        tracker.onPoll(List.of(recipient), sink);
        assertTrue(announced.isEmpty());
        tracker.onPoll(List.of(), sink); // nothing stale, but the failed player is checked again

        assertEquals(List.of(101L), announced);
    }

    @Test
    void aPlayerFlaggedAfterACacheRefreshIsCheckedEvenWhenNotStale() throws Exception {
        tracker.start(recipient);
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong()))
                .thenReturn(List.of(payment(101, 1L)));

        tracker.markForCheck(recipient);
        tracker.onPoll(List.of(), sink);

        assertEquals(List.of(101L), announced);
    }

    @Test
    void claimsAreExactlyOnceInEitherOrder() throws Exception {
        tracker.start(recipient);

        // The command claims first: the poll then only moves the cursor.
        assertTrue(tracker.claimLocal(recipient, 101));
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong())).thenReturn(List.of(payment(101, 1L)));
        tracker.onPoll(List.of(recipient), sink);
        assertTrue(announced.isEmpty());

        // The poll claims first: the command is told not to announce.
        when(repository.loadReceivedPaymentsAfter(anyCollection(), anyLong())).thenReturn(List.of(payment(102, 1L)));
        tracker.onPoll(List.of(recipient), sink);
        assertEquals(List.of(102L), announced);
        assertFalse(tracker.claimLocal(recipient, 102));

        // Untracked players and unknown ids are the command's to announce.
        assertTrue(tracker.claimLocal(UUID.randomUUID(), 103));
        assertTrue(tracker.claimLocal(recipient, 0));
    }
}
