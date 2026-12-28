/*
 * Copyright 2026 alexisbinh
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package dev.alexisbinh.openeco.listener;

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.api.OpenEcoApiException;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.service.AccountService;
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PlayerConnectionListenerTest {

    @Mock private AccountService service;
    @Mock private AsyncPlayerPreLoginEvent preLoginEvent;
    @Mock private PlayerJoinEvent joinEvent;
    @Mock private Player player;
    @Mock private AccountService.PreparedLoginAccount prepared;
    @Mock private JavaPlugin plugin;
    @Mock private Server server;
    @Mock private AsyncScheduler asyncScheduler;
    @Mock private EntityScheduler entityScheduler;

    private PlayerConnectionListener listener;

    @BeforeEach
    void setUp() {
        listener = new PlayerConnectionListener(service, new Messages(testConfig()),
                Logger.getLogger("listener-test"), plugin);
        lenient().when(plugin.getServer()).thenReturn(server);
        lenient().when(server.getAsyncScheduler()).thenReturn(asyncScheduler);
    }

    @Test
    void preLoginDeniesPlayerWhenStoragePreparationFails() {
        UUID accountId = UUID.randomUUID();
        when(preLoginEvent.getUniqueId()).thenReturn(accountId);
        when(preLoginEvent.getName()).thenReturn("Alice");
        when(service.prepareLoginAccount(accountId, "Alice"))
                .thenThrow(new OpenEcoApiException("database unavailable"));

        listener.onPreLogin(preLoginEvent);

        verify(preLoginEvent).disallow(
                org.mockito.ArgumentMatchers.eq(AsyncPlayerPreLoginEvent.Result.KICK_OTHER), any(Component.class));
    }

    @Test
    void joinMarksPreparedAccountOnlineAndReleasesPin() {
        UUID accountId = UUID.randomUUID();
        when(preLoginEvent.getUniqueId()).thenReturn(accountId);
        when(preLoginEvent.getName()).thenReturn("Alice");
        when(service.prepareLoginAccount(accountId, "Alice")).thenReturn(prepared);
        when(prepared.status()).thenReturn(AccountService.LoginAccountStatus.READY);
        when(joinEvent.getPlayer()).thenReturn(player);
        when(player.getUniqueId()).thenReturn(accountId);

        listener.onPreLogin(preLoginEvent);
        listener.onJoin(joinEvent);

        verify(service).markAccountOnline(accountId);
        verify(prepared).close();
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void joinSendsOfflinePaymentSummaryAndAdvancesLastSeen() throws Exception {
        UUID accountId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        long lastSeen = System.currentTimeMillis() - 60_000L;
        when(joinEvent.getPlayer()).thenReturn(player);
        when(player.getUniqueId()).thenReturn(accountId);
        when(plugin.isEnabled()).thenReturn(true);
        when(service.isOfflinePaymentNotificationsEnabled()).thenReturn(true);
        when(service.loadLastSeen(accountId)).thenReturn(lastSeen);
        when(service.getOfflinePaymentNotificationMaxAgeDays()).thenReturn(30);
        when(service.getOfflinePaymentNotificationMaxLines()).thenReturn(5);
        TransactionEntry entry = new TransactionEntry(TransactionType.PAY_RECEIVED, senderId, accountId,
                new BigDecimal("2.00"), new BigDecimal("5.00"), new BigDecimal("7.00"),
                lastSeen + 1_000L, null, null, "openeco");
        when(service.completeReceivedPaymentTracking(any())).thenReturn(AccountService.TRACKING_OFF);
        when(service.getRecentReceivedPayments(accountId, lastSeen, 5, AccountService.TRACKING_OFF))
                .thenReturn(List.of(entry));
        when(service.countReceivedPayments(accountId, lastSeen, AccountService.TRACKING_OFF)).thenReturn(1);
        when(service.loadAccountNames(List.of(senderId))).thenReturn(Map.of(senderId, "Bob"));
        when(service.format(new BigDecimal("2.00"), "openeco")).thenReturn("$2.00");
        when(player.getScheduler()).thenReturn(entityScheduler);

        listener.onJoin(joinEvent);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<ScheduledTask>> asyncTask = ArgumentCaptor.forClass(Consumer.class);
        verify(asyncScheduler).runNow(eq(plugin), asyncTask.capture());
        asyncTask.getValue().accept(mock(ScheduledTask.class));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<ScheduledTask>> entityTask = ArgumentCaptor.forClass(Consumer.class);
        verify(entityScheduler).run(eq(plugin), entityTask.capture(), any(Runnable.class));
        entityTask.getValue().accept(mock(ScheduledTask.class));

        verify(player, times(2)).sendMessage(any(Component.class));
        verify(service).recordLastSeen(eq(accountId), anyLong());
    }

    @Test
    void quitRecordsLastSeen() {
        UUID accountId = UUID.randomUUID();
        org.bukkit.event.player.PlayerQuitEvent quitEvent =
                mock(org.bukkit.event.player.PlayerQuitEvent.class);
        when(quitEvent.getPlayer()).thenReturn(player);
        when(player.getUniqueId()).thenReturn(accountId);
        when(plugin.isEnabled()).thenReturn(true);

        listener.onQuit(quitEvent);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<ScheduledTask>> asyncTask = ArgumentCaptor.forClass(Consumer.class);
        verify(asyncScheduler).runNow(eq(plugin), asyncTask.capture());
        asyncTask.getValue().accept(mock(ScheduledTask.class));

        verify(service).recordLastSeen(eq(accountId), anyLong());
    }

    @Test
    void joinWarnsWhenLoginKeptThePreviousAccountName() {
        UUID accountId = UUID.randomUUID();
        when(preLoginEvent.getUniqueId()).thenReturn(accountId);
        when(preLoginEvent.getName()).thenReturn("Alice");
        when(service.prepareLoginAccount(accountId, "Alice")).thenReturn(prepared);
        when(prepared.status()).thenReturn(AccountService.LoginAccountStatus.READY_WITH_STALE_NAME);
        when(joinEvent.getPlayer()).thenReturn(player);
        when(player.getUniqueId()).thenReturn(accountId);

        listener.onPreLogin(preLoginEvent);
        listener.onJoin(joinEvent);

        verify(player).sendMessage(any(Component.class));
        verify(prepared).close();
    }

    /**
     * Two concurrent pre-logins for the same UUID (double client, rejoin spam) must not leak a
     * pin. The displaced pin used to be overwritten without being closed, keeping a lease
     * forever and permanently failing cross-server refreshes for the account.
     */
    @Test
    void concurrentPreLoginsCloseEveryPinExactlyOnce() throws Exception {
        UUID accountId = UUID.randomUUID();
        AccountService.PreparedLoginAccount firstPin = mock(AccountService.PreparedLoginAccount.class);
        AccountService.PreparedLoginAccount secondPin = mock(AccountService.PreparedLoginAccount.class);
        AsyncPlayerPreLoginEvent firstEvent = mock(AsyncPlayerPreLoginEvent.class);
        AsyncPlayerPreLoginEvent secondEvent = mock(AsyncPlayerPreLoginEvent.class);
        when(firstEvent.getUniqueId()).thenReturn(accountId);
        when(firstEvent.getName()).thenReturn("Alice");
        when(secondEvent.getUniqueId()).thenReturn(accountId);
        when(secondEvent.getName()).thenReturn("Alice");

        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(service.prepareLoginAccount(accountId, "Alice")).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown();
                releaseFirst.await(5, TimeUnit.SECONDS);
                return firstPin;
            }
            return secondPin;
        });
        when(joinEvent.getPlayer()).thenReturn(player);
        when(player.getUniqueId()).thenReturn(accountId);
        when(firstPin.status()).thenReturn(AccountService.LoginAccountStatus.READY);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> blockedLogin = executor.submit(() -> listener.onPreLogin(firstEvent));
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "first pre-login must be blocked in prepare");

            // Second pre-login wins the map; the first one is still inside prepareLoginAccount.
            listener.onPreLogin(secondEvent);
            releaseFirst.countDown();
            blockedLogin.get(5, TimeUnit.SECONDS);

            // Whichever pin ends up in the map, the joined player releases it...
            listener.onJoin(joinEvent);

            // ...and the displaced pin must have been closed by the overwrite.
            verify(firstPin).close();
            verify(secondPin).close();
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void preLoginUsesHighestPriorityAndSkipsAlreadyDisallowedLogin() throws Exception {
        EventHandler annotation = PlayerConnectionListener.class
                .getMethod("onPreLogin", AsyncPlayerPreLoginEvent.class)
                .getAnnotation(EventHandler.class);
        assertEquals(EventPriority.HIGHEST, annotation.priority());

        when(preLoginEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.KICK_BANNED);

        listener.onPreLogin(preLoginEvent);

        verify(service, never()).prepareLoginAccount(any(), any());
    }

    @Test
    void preLoginMonitorReleasesPinWhenDisallowedByLaterPlugin() {
        UUID accountId = UUID.randomUUID();
        when(preLoginEvent.getUniqueId()).thenReturn(accountId);
        when(preLoginEvent.getName()).thenReturn("Alice");
        when(preLoginEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
        when(service.prepareLoginAccount(accountId, "Alice")).thenReturn(prepared);

        listener.onPreLogin(preLoginEvent);

        when(preLoginEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.KICK_WHITELIST);
        listener.onPreLoginMonitor(preLoginEvent);

        verify(prepared).close();
    }

    @Test
    void disallowedConcurrentPreLoginDoesNotCloseAnotherLoginsPin() {
        UUID accountId = UUID.randomUUID();
        AsyncPlayerPreLoginEvent firstEvent = mock(AsyncPlayerPreLoginEvent.class);
        AsyncPlayerPreLoginEvent secondEvent = mock(AsyncPlayerPreLoginEvent.class);
        when(firstEvent.getUniqueId()).thenReturn(accountId);
        when(firstEvent.getName()).thenReturn("Alice");
        when(firstEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
        when(secondEvent.getUniqueId()).thenReturn(accountId);
        when(secondEvent.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.KICK_BANNED);
        when(service.prepareLoginAccount(accountId, "Alice")).thenReturn(prepared);

        listener.onPreLogin(firstEvent);
        listener.onPreLogin(secondEvent);
        listener.onPreLoginMonitor(secondEvent);

        verify(prepared, never()).close();

        when(joinEvent.getPlayer()).thenReturn(player);
        when(player.getUniqueId()).thenReturn(accountId);
        when(prepared.status()).thenReturn(AccountService.LoginAccountStatus.READY);
        listener.onJoin(joinEvent);

        verify(service).markAccountOnline(accountId);
        verify(prepared).close();
    }

    @Test
    void onQuitHandlesNullPluginGracefullyEvenWhenFlushModeIsEnabled() {
        UUID accountId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(accountId);
        org.bukkit.event.player.PlayerQuitEvent quitEvent = mock(org.bukkit.event.player.PlayerQuitEvent.class);
        when(quitEvent.getPlayer()).thenReturn(player);

        PlayerConnectionListener headless = new PlayerConnectionListener(
                service, new Messages(testConfig()), Logger.getLogger("listener-test"), null);
        headless.onQuit(quitEvent);

        verify(service).markAccountOffline(accountId);
        verify(service, never()).flushAccount(any());
    }

    private static YamlConfiguration testConfig() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.account-sync-failed", "<red>sync failed");
        config.set("messages.account-name-conflict",
                "<red>Your economy account could not use the name <yellow><player><red> because it is already linked to another account.");
        config.set("messages.login-storage-error", "<red>storage unavailable");
        config.set("messages.offline-payments-header", "<gold>You received <count> payment(s):");
        config.set("messages.offline-payments-entry", "<gray>[<date>] <green>+<amount> <gray>from <player>");
        config.set("messages.offline-payments-more", "<gray>... and <count> more");
        return config;
    }
}
