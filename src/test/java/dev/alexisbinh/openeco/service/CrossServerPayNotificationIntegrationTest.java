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
        serverB.startReceivedPaymentTracking(receiver);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertEquals(List.of(receiver + ":10.00:PayerA"), notifications);

        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(1, notifications.size(), "a second poll must not repeat the notification");
    }

    @Test
    void paymentsFromAnotherBackendArriveInOrderAndEachOnce() {
        serverB.startReceivedPaymentTracking(receiver);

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
        serverB.startReceivedPaymentTracking(receiver);

        assertTrue(serverA.deposit(receiver, "openeco", new BigDecimal("5.00")).transactionSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty());
    }

    @Test
    void localWritesOnTheRecipientsBackendNeverMarkItStale() {
        serverB.startReceivedPaymentTracking(receiver);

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

        serverB.startReceivedPaymentTracking(receiver);
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty());
    }

    @Test
    void paymentFromAPlayerOnlineOnTheSameBackendIsNotAnnouncedAgain() {
        serverB.startReceivedPaymentTracking(receiver);
        // Loaded like a connected player's account; only loaded accounts can be marked online.
        assertEquals(0, serverB.getBalance(payer, "openeco").compareTo(new BigDecimal("1000.00")));
        serverB.markAccountOnline(payer);

        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("10.00")).isSuccess());
        serverB.refreshOnlineAccountsFromStorage();

        assertTrue(notifications.isEmpty(), "/pay already announced it on the backend both players share");

        serverB.markAccountOffline(payer);
        assertTrue(serverA.pay(payer, receiver, "openeco", new BigDecimal("2.00")).isSuccess());
        serverB.refreshOnlineAccountsFromStorage();
        assertEquals(List.of(receiver + ":2.00:PayerA"), notifications);
    }

    @Test
    void aFlurryOfPaymentsIsCappedPerPollButStillAdvancesTheCursor() {
        serverB.startReceivedPaymentTracking(receiver);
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
        serverB.startReceivedPaymentTracking(receiver);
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
            off.startReceivedPaymentTracking(receiver);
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
