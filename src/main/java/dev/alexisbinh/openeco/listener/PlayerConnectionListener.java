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

package dev.alexisbinh.openeco.listener;

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.service.AccountService;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public class PlayerConnectionListener implements Listener {

    private static final DateTimeFormatter OFFLINE_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final AccountService service;
    private final Messages messages;
    private final Logger log;
    private final JavaPlugin plugin;
    private record LoginPin(AsyncPlayerPreLoginEvent event, AccountService.PreparedLoginAccount prepared) {
    }

    private final ConcurrentHashMap<UUID, LoginPin> loginPins = new ConcurrentHashMap<>();

    public PlayerConnectionListener(AccountService service, Messages messages, Logger log, JavaPlugin plugin) {
        this.service = service;
        this.messages = messages;
        this.log = log;
        this.plugin = plugin;
    }

    /** Performs all storage-backed identity work after earlier ban/whitelist checks pass. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        AsyncPlayerPreLoginEvent.Result loginResult = event.getLoginResult();
        if (loginResult != null && loginResult != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        UUID id = event.getUniqueId();
        AccountService.PreparedLoginAccount prepared;
        try {
            prepared = prepareWithStalePinRecovery(id, event.getName());
        } catch (AccountService.LoginPreparationException error) {
            log.severe("Denying login for " + event.getName() + " (" + id
                    + ") because the economy account could not be prepared: " + error.getMessage());
            event.disallow(
                    AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    error.reason() == AccountService.LoginFailureReason.NAME_CONFLICT
                            ? messages.get("account-name-conflict", Placeholder.unparsed("player", event.getName()))
                            : messages.get("login-storage-error"));
            return;
        } catch (RuntimeException error) {
            log.severe("Denying login for " + event.getName() + " (" + id
                    + ") because the economy account could not be prepared: " + error.getMessage());
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("login-storage-error"));
            return;
        }

        // Replaces any earlier pin atomically; the displaced pin belongs to a concurrent
        // pre-login for the same UUID and must be released here or it leaks its lease and
        // permanently blocks cross-server refreshes for this account.
        LoginPin pin = new LoginPin(event, prepared);
        LoginPin previous = loginPins.put(id, pin);
        if (previous != null) {
            previous.prepared().close();
        }
        // The boundary between this login's offline summary and its live notifications is fixed here,
        // before the player is online.
        service.prepareReceivedPaymentTracking(id);
        if (plugin != null) {
            plugin.getServer().getAsyncScheduler().runDelayed(plugin, ignored -> {
                if (loginPins.remove(id, pin)) pin.prepared().close();
            }, 30L, TimeUnit.SECONDS);
        }
    }

    /** Releases any login pin immediately if a later HIGHEST handler disallows the login. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLoginMonitor(AsyncPlayerPreLoginEvent event) {
        AsyncPlayerPreLoginEvent.Result loginResult = event.getLoginResult();
        if (loginResult != null && loginResult != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            UUID id = event.getUniqueId();
            LoginPin pin = loginPins.get(id);
            if (pin != null && pin.event() == event && loginPins.remove(id, pin)) {
                pin.prepared().close();
            }
        }
    }

    private AccountService.PreparedLoginAccount prepareWithStalePinRecovery(UUID id, String name) {
        try {
            return service.prepareLoginAccount(id, name);
        } catch (AccountService.LoginPreparationException error) {
            if (error.reason() != AccountService.LoginFailureReason.DEFERRED_IN_USE) {
                throw error;
            }
            // A prior pre-login that aborted before PlayerJoinEvent keeps its lease in loginPins
            // for up to 30s; release only that stale pre-login pin so reconnects are not locked out.
            LoginPin stalePin = loginPins.get(id);
            if (stalePin == null || !loginPins.remove(id, stalePin)) {
                throw error;
            }
            stalePin.prepared().close();
            return service.prepareLoginAccount(id, name);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        service.markAccountOnline(uuid);
        LoginPin pin = loginPins.remove(uuid);
        if (pin != null) {
            if (pin.prepared().status() == AccountService.LoginAccountStatus.READY_WITH_STALE_NAME) {
                messages.send(event.getPlayer(), "account-sync-failed");
            }
            pin.prepared().close();
        }
        handleJoinPresence(event.getPlayer(), uuid);
    }

    /** Cross-server: flush account to DB when the player disconnects (before joining another server). */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        LoginPin pin = loginPins.remove(uuid);
        if (pin != null) pin.prepared().close();
        service.markAccountOffline(uuid);
        if (plugin != null) {
            if (service.isCrossServerEnabled() || service.isLazyAccountModeEnabled()) {
                plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                    boolean flushed = service.flushAccount(uuid);
                    if (flushed && service.isCrossServerEnabled()) {
                        service.evictAccountIfClean(uuid);
                    }
                });
            }
            long quitAt = System.currentTimeMillis();
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                if (plugin.isEnabled()) service.recordLastSeen(uuid, quitAt);
            });
        }
    }

    private void handleJoinPresence(Player player, UUID uuid) {
        if (plugin == null) {
            return;
        }
        long now = System.currentTimeMillis();
        // Created here, on the join event, so the session identifies this login and no later one.
        AccountService.PaymentTrackingSession session = service.beginReceivedPaymentTracking(uuid);
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            if (!plugin.isEnabled()) {
                return;
            }
            long boundary = service.completeReceivedPaymentTracking(session);
            if (boundary == AccountService.TRACKING_SUPERSEDED) {
                return; // the player left or reconnected: that login does its own join work
            }
            if (service.isOfflinePaymentNotificationsEnabled()) {
                long lastSeen;
                try {
                    lastSeen = service.loadLastSeen(uuid);
                } catch (SQLException e) {
                    log.warning("Failed to read last login for " + player.getName() + ": " + e.getMessage());
                    return;
                }
                if (lastSeen > 0) {
                    try {
                        notifyOfflinePayments(player, uuid, lastSeen, now, boundary);
                    } catch (SQLException e) {
                        log.warning("Failed to load offline payments for " + player.getName() + ": "
                                + e.getMessage());
                        return; // do not advance last_seen so the summary can be retried
                    }
                }
            }
            service.recordLastSeen(uuid, now);
        });
    }

    private void notifyOfflinePayments(Player player, UUID uuid, long lastSeen, long now, long boundary)
            throws SQLException {
        long since = Math.max(lastSeen, now - service.getOfflinePaymentNotificationMaxAgeDays() * 86_400_000L);
        int maxLines = service.getOfflinePaymentNotificationMaxLines();
        List<TransactionEntry> entries = service.getRecentReceivedPayments(uuid, since, maxLines, boundary);
        if (entries.isEmpty()) {
            return;
        }
        int total = service.countReceivedPayments(uuid, since, boundary);
        Map<UUID, String> names = service.loadAccountNames(entries.stream()
                .map(TransactionEntry::getCounterpartId)
                .filter(Objects::nonNull)
                .distinct()
                .toList());
        player.getScheduler().run(plugin,
                scheduled -> {
                    sendOfflinePaymentSummary(player, entries, total, names);
                    var services = plugin.getServer().getServicesManager();
                    var provider = services == null ? null
                            : services.load(dev.alexisbinh.openeco.api.OfflineHistoryLinkProvider.class);
                    if (provider != null) {
                        var link = provider.link(player, since, now);
                        if (link != null) player.sendMessage(link);
                    }
                }, () -> { });
    }

    private void sendOfflinePaymentSummary(Player player, List<TransactionEntry> entries, int total,
                                           Map<UUID, String> names) {
        messages.send(player, "offline-payments-header",
                Placeholder.unparsed("count", String.valueOf(total)));
        for (TransactionEntry entry : entries) {
            String currencyId = entry.hasCurrencyId() ? entry.getCurrencyId() : service.getCurrencyId();
            String counterpart = entry.getCounterpartId() != null
                    ? names.getOrDefault(entry.getCounterpartId(), entry.getCounterpartId().toString())
                    : "Admin";
            messages.send(player, "offline-payments-entry",
                    Placeholder.unparsed("date",
                            OFFLINE_DATE_FORMAT.format(Instant.ofEpochMilli(entry.getTimestamp()))),
                    Placeholder.unparsed("amount", service.format(entry.getAmount(), currencyId)),
                    Placeholder.unparsed("player", counterpart));
        }
        int remaining = total - entries.size();
        if (remaining > 0) {
            messages.send(player, "offline-payments-more",
                    Placeholder.unparsed("count", String.valueOf(remaining)));
        }
    }
}
