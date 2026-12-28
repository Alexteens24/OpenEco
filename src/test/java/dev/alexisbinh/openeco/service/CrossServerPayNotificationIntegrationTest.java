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
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/** Two backends sharing one H2 database, as in {@link CrossServerDbAuthoritativeIntegrationTest}. */
class CrossServerPayNotificationIntegrationTest {

    @TempDir
    Path tempDir;

    private JdbcAccountRepository repoA;
    private JdbcAccountRepository repoB;
    private AccountService serverA;
    private AccountService serverB;
    private final List<String> notifications = new ArrayList<>();
    private UUID payer;
    private UUID receiver;

    @BeforeEach
    void setUp() throws Exception {
        repoA = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "pay-notify", "openeco");
        repoB = new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "pay-notify", "openeco");
        serverA = new AccountService(repoA, Logger.getLogger("ServerA"), "server-a", config(true), event -> {});
        serverB = new AccountService(repoB, Logger.getLogger("ServerB"), "server-b", config(true), event -> {});
        serverB.setReceivedPaymentSink((recipientId, payment, senderName) ->
                notifications.add(recipientId + ":" + payment.amount().setScale(2).toPlainString() + ":" + senderName));
        payer = UUID.randomUUID();
        receiver = UUID.randomUUID();
        assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(payer, "PayerA"));
        assertEquals(AccountService.CreateAccountStatus.CREATED, serverA.createAccountDetailed(receiver, "RecvB"));
        assertTrue(serverA.deposit(payer, "openeco", new BigDecimal("1000.00")).transactionSuccess());
        // Recipient is online on server B and has been loaded there.
        assertEquals(0, serverB.getBalance(receiver, "openeco").compareTo(BigDecimal.ZERO));
        serverB.markAccountOnline(receiver);
    }

    @AfterEach
    void tearDown() throws Exception {
        serverA.shutdown();
        serverB.shutdown();
        repoA.close();
        repoB.close();
    }

    @Test
    void paymentWrittenByAnotherBackendNotifiesTheRecipientOnce() {
        track(serverB, receiver);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertEquals(List.of(receiver + ":10.00:PayerA"), notifications);

        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(1, notifications.size(), "a second poll must not repeat the notification");
    }

    @Test
    void paymentsFromAnotherBackendArriveInOrderAndEachOnce() {
        track(serverB, receiver);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("1.00")).isSuccess());
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("2.00")).isSuccess());
        serverB.refreshOnlineAccountsFromStorage();
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("3.00")).isSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertEquals(List.of(
                receiver + ":1.00:PayerA", receiver + ":2.00:PayerA", receiver + ":3.00:PayerA"), notifications);
    }

    @Test
    void writesThatAreNotPaymentsDoNotNotify() {
        track(serverB, receiver);

        assertTrue(serverA.deposit(receiver, "openeco", new BigDecimal("5.00")).transactionSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty());
    }

    @Test
    void localWritesOnTheRecipientsBackendNeverMarkItStale() {
        track(serverB, receiver);

        for (int i = 0; i < 5; i++) {
            assertTrue(serverB.deposit(receiver, "openeco", BigDecimal.ONE).transactionSuccess());
        }

        assertEquals(0, serverB.refreshOnlineAccountsFromStorage(),
                "the poll must find nothing stale after purely local writes");
        assertTrue(notifications.isEmpty());
    }

    @Test
    void paymentsBeforeTheRecipientJoinedAreIgnored() {
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());

        track(serverB, receiver);
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty());
    }

    @Test
    void aBalanceReadBeforeThePollDoesNotHideARemotePayment() {
        track(serverB, receiver);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
        // /balance reads the account from the database and brings the cached version up to date.
        serverB.refreshAccountFromStorage(receiver);
        assertEquals(0, serverB.refreshOnlineAccountsFromStorage(),
                "the cache is already current, so the version poll finds nothing stale");

        assertEquals(List.of(receiver + ":10.00:PayerA"), notifications);
    }

    @Test
    void aLocalWriteThatJumpsOverARemotePaymentDoesNotHideIt() {
        track(serverB, receiver);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
        // A write on the recipient's own backend lands on top of a version it has not seen yet.
        assertTrue(serverB.deposit(receiver, "openeco", BigDecimal.ONE).transactionSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertEquals(List.of(receiver + ":10.00:PayerA"), notifications);
    }

    @Test
    void aPaymentMadeHereIsAnnouncedByTheCommandAndNeverByThePoll() {
        track(serverB, receiver);
        // The payer pays from the recipient's own backend, as /pay does for two players on one server.
        assertEquals(0, serverB.getBalance(payer, "openeco").compareTo(new BigDecimal("1000.00")));
        var result = serverB.pay(payer, receiver, "openeco", new BigDecimal("10.00"));
        assertTrue(result.isSuccess());
        assertTrue(result.getReceivedTransactionId() > 0, "a database payment reports its history id");

        assertTrue(serverB.claimPayAnnouncement(receiver, result.getReceivedTransactionId()),
                "the command announces it");
        // Another backend writes something, so the next poll scans the recipient.
        assertTrue(serverA.deposit(receiver, "openeco", BigDecimal.ONE).transactionSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty(), "the poll must not announce what the command already did");
    }

    @Test
    void deduplicationDoesNotDependOnWhereThePayerIsConnected() {
        track(serverB, receiver);
        assertEquals(0, serverB.getBalance(payer, "openeco").compareTo(new BigDecimal("1000.00")));

        // Remote payment, and the payer joins the recipient's backend before the poll runs.
        var remote = serverA.pay(payer, receiver, "openeco", new BigDecimal("3.00"));
        serverB.markAccountOnline(payer);
        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(List.of(receiver + ":3.00:PayerA"), notifications,
                "a remote payment must still be announced when the payer shows up here");
        assertFalse(serverB.claimPayAnnouncement(receiver, remote.getReceivedTransactionId()),
                "and the poll's claim closes the id for good");

        // Local payment, and the payer has left again by the time a later remote write triggers a scan.
        notifications.clear();
        var local = serverB.pay(payer, receiver, "openeco", new BigDecimal("4.00"));
        assertTrue(serverB.claimPayAnnouncement(receiver, local.getReceivedTransactionId()));
        serverB.markAccountOffline(payer);
        assertTrue(serverA.deposit(receiver, "openeco", BigDecimal.ONE).transactionSuccess());
        serverB.refreshOnlineAccountsFromStorage();
        assertTrue(notifications.isEmpty(), "a local payment must not be announced a second time");
    }

    @Test
    void enablingTheSettingOnReloadTracksPlayersAlreadyOnline() throws Exception {
        JdbcAccountRepository repo = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "pay-notify", "openeco");
        AccountService late = new AccountService(repo, Logger.getLogger("Late"), "late", config(false), event -> {});
        late.setReceivedPaymentSink((id, payment, name) -> notifications.add(id + ":" + name));
        try {
            assertEquals(0, late.getBalance(receiver, "openeco").compareTo(BigDecimal.ZERO));
            late.markAccountOnline(receiver);
            assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("1.00")).isSuccess());

            late.reloadConfig(config(true));
            assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("2.00")).isSuccess());
            late.refreshOnlineAccountsFromStorage();
            assertEquals(List.of(receiver + ":PayerA"), notifications,
                    "only the payment after the reload is announced, and the player was tracked without rejoining");

            late.reloadConfig(config(false));
            notifications.clear();
            assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("3.00")).isSuccess());
            late.refreshOnlineAccountsFromStorage();
            assertTrue(notifications.isEmpty(), "disabling the setting drops the cursors");

            late.reloadConfig(config(true));
            late.refreshOnlineAccountsFromStorage();
            assertTrue(notifications.isEmpty(), "payments made while it was off are not replayed");
        } finally {
            late.shutdown();
            repo.close();
        }
    }

    @Test
    void aFlurryOfPaymentsIsCappedPerPollButStillAdvancesTheCursor() {
        track(serverB, receiver);
        int total = ReceivedPaymentTracker.MAX_NOTIFICATIONS_PER_POLL + 4;

        for (int i = 0; i < total; i++) {
            assertTrue(serverA.pay(payer, receiver, "openeco", BigDecimal.ONE).isSuccess());
        }
        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(ReceivedPaymentTracker.MAX_NOTIFICATIONS_PER_POLL, notifications.size());

        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(ReceivedPaymentTracker.MAX_NOTIFICATIONS_PER_POLL, notifications.size(),
                "skipped payments must not be announced on a later poll");
    }

    @Test
    void recipientWhoLeftIsNoLongerTracked() {
        track(serverB, receiver);
        serverB.markAccountOffline(receiver);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
        serverB.markAccountOnline(receiver);
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty());
    }

    @Test
    void settingIsOffByDefaultAndTracksNothing() throws Exception {
        JdbcAccountRepository repo = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "pay-notify-off", "openeco");
        AccountService off = new AccountService(repo, Logger.getLogger("Off"), "off", config(false), event -> {});
        try {
            assertFalse(off.isCrossServerPayNotificationEnabled());
            track(off, receiver);
            off.setReceivedPaymentSink((id, payment, name) -> notifications.add("unexpected"));
            off.refreshOnlineAccountsFromStorage();
            assertTrue(notifications.isEmpty());
        } finally {
            off.shutdown();
            repo.close();
        }
    }

    @Test
    void settingRequiresDbAuthoritativeMode() throws Exception {
        YamlConfiguration handoff = config(true);
        handoff.set("cross-server.write-mode", "handoff");
        JdbcAccountRepository repo = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "pay-notify-handoff", "openeco");
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> new AccountService(repo, Logger.getLogger("Handoff"), "handoff", handoff, event -> {}));
        } finally {
            repo.close();
        }
    }

    private static long track(AccountService server, UUID id) {
        server.prepareReceivedPaymentTracking(id);
        return server.completeReceivedPaymentTracking(server.beginReceivedPaymentTracking(id));
    }

    @Test
    void aPaymentDuringJoinIsCoveredOnceByTheSummaryOrByTheLiveNotice() throws Exception {
        // Before the pre-login read: the summary's, never announced live.
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("1.00")).isSuccess());
        serverB.prepareReceivedPaymentTracking(receiver);
        // After the read but before the join finished: live, never in the summary.
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("2.00")).isSuccess());
        long boundary = serverB.completeReceivedPaymentTracking(serverB.beginReceivedPaymentTracking(receiver));
        // After the join finished: live.
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("3.00")).isSuccess());

        assertEquals(1, serverB.countReceivedPayments(receiver, 0L, boundary));
        assertEquals(1, serverB.getRecentReceivedPayments(receiver, 0L, 10, boundary).size());
        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(List.of(receiver + ":2.00:PayerA", receiver + ":3.00:PayerA"), notifications);
    }

    @Test
    void aFirstJoinDoesNotLoseAPaymentMadeBeforeTheCursorIsRead() {
        serverB.prepareReceivedPaymentTracking(receiver);
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("5.00")).isSuccess());
        serverB.completeReceivedPaymentTracking(serverB.beginReceivedPaymentTracking(receiver));

        serverB.refreshOnlineAccountsFromStorage();

        assertEquals(List.of(receiver + ":5.00:PayerA"), notifications);
    }

    @Test
    void aStaleJoinTaskDoesNotReplayAPaymentMadeWhileThePlayerWasOffline() {
        AccountService.PaymentTrackingSession first = serverB.beginReceivedPaymentTracking(receiver);
        serverB.markAccountOffline(receiver);
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("7.00")).isSuccess());
        serverB.markAccountOnline(receiver);
        long boundary = track(serverB, receiver);

        assertEquals(AccountService.TRACKING_SUPERSEDED, serverB.completeReceivedPaymentTracking(first));
        assertTrue(serverA.deposit(receiver, "openeco", BigDecimal.ONE).transactionSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty(), "the offline payment belongs to the summary, up to " + boundary);
    }

    @Test
    void localPayoutsDoNotAskForPaymentHistory() throws Exception {
        JdbcAccountRepository base = new JdbcAccountRepository(
                DatabaseDialect.H2, tempDir.toString(), "pay-notify", "openeco");
        JdbcAccountRepository counting = spy(base);
        AccountService local = new AccountService(counting, Logger.getLogger("Local"), "local", config(true), event -> {});
        try {
            local.setReceivedPaymentSink((id, payment, name) -> notifications.add("unexpected"));
            assertEquals(0, local.getBalance(receiver, "openeco").compareTo(BigDecimal.ZERO));
            local.markAccountOnline(receiver);
            track(local, receiver);

            for (int i = 0; i < 5; i++) {
                assertTrue(local.deposit(receiver, "openeco", BigDecimal.ONE).transactionSuccess());
                local.refreshOnlineAccountsFromStorage();
            }

            verify(counting, never()).loadReceivedPaymentsAfter(anyCollection(), anyLong());
            assertTrue(notifications.isEmpty());
        } finally {
            local.shutdown();
            base.close();
        }
    }

    @Test
    void aPollBeforeTheJoinTaskCompletesDoesNotMoveTheSummaryBoundary() throws Exception {
        serverB.prepareReceivedPaymentTracking(receiver);
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("4.00")).isSuccess());
        AccountService.PaymentTrackingSession session = serverB.beginReceivedPaymentTracking(receiver);
        serverB.refreshOnlineAccountsFromStorage(); // the live notice goes out first
        long boundary = serverB.completeReceivedPaymentTracking(session);

        assertEquals(List.of(receiver + ":4.00:PayerA"), notifications);
        assertEquals(0, serverB.countReceivedPayments(receiver, 0L, boundary),
                "the payment already announced live must not also be an offline entry");
    }

    private static YamlConfiguration config(boolean crossServerNotifications) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "openeco");
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.openeco.starting-balance", 0.0);
        config.set("currencies.definitions.openeco.max-balance", -1.0);
        config.set("account-loading.mode", "lazy");
        config.set("account-loading.lazy.cache.enabled", true);
        config.set("account-loading.lazy.cache.maximum-size", 1000);
        config.set("account-loading.lazy.cache.expire-after-access-minutes", 30);
        config.set("cross-server.enabled", true);
        config.set("cross-server.write-mode", "db-authoritative");
        config.set("pay.tax-percent", 0.0);
        config.set("pay.tax-destination", "burn");
        config.set("pay.min-amount", 0.01);
        config.set("notifications.pay-received.cross-server", crossServerNotifications);
        return config;
    }
}
