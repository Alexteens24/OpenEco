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
    private final ConcurrentHashMap<UUID, AccountService.PreparedLoginAccount> loginPins = new ConcurrentHashMap<>();

    public PlayerConnectionListener(AccountService service, Messages messages, Logger log, JavaPlugin plugin) {
        this.service = service;
        this.messages = messages;
        this.log = log;
        this.plugin = plugin;
    }

    /** Performs all storage-backed identity work before the player is admitted. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        UUID id = event.getUniqueId();
        AccountService.PreparedLoginAccount prepared;
        try {
            // Prepared before touching the map: a failed attempt must not remove or close a pin
            // that belongs to a concurrent login attempt for the same UUID.
            prepared = service.prepareLoginAccount(id, event.getName());
        } catch (RuntimeException error) {
            log.severe("Denying login for " + event.getName() + " (" + id
                    + ") because the economy account could not be prepared: " + error.getMessage());
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("login-storage-error"));
            return;
        }

        // Replaces any earlier pin atomically; the displaced pin belongs to a concurrent
        // pre-login for the same UUID and must be released here or it leaks its lease and
        // permanently blocks cross-server refreshes for this account.
        AccountService.PreparedLoginAccount previous = loginPins.put(id, prepared);
        if (previous != null) {
            previous.close();
        }
        if (plugin != null) {
            plugin.getServer().getAsyncScheduler().runDelayed(plugin, ignored -> {
                if (loginPins.remove(id, prepared)) prepared.close();
            }, 30L, TimeUnit.SECONDS);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        service.markAccountOnline(uuid);
        AccountService.PreparedLoginAccount prepared = loginPins.remove(uuid);
        if (prepared != null) {
            if (prepared.status() == AccountService.LoginAccountStatus.READY_WITH_STALE_NAME) {
                messages.send(event.getPlayer(), "account-sync-failed");
            }
            prepared.close();
        }
        handleJoinPresence(event.getPlayer(), uuid);
    }

    /** Cross-server: flush account to DB when the player disconnects (before joining another server). */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        AccountService.PreparedLoginAccount prepared = loginPins.remove(uuid);
        if (prepared != null) prepared.close();
        service.markAccountOffline(uuid);
        if (service.isCrossServerEnabled() || service.isLazyAccountModeEnabled()) {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> service.flushAccount(uuid));
        }
        if (plugin != null) {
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
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            if (!plugin.isEnabled()) {
                return;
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
                        notifyOfflinePayments(player, uuid, lastSeen, now);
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

    private void notifyOfflinePayments(Player player, UUID uuid, long lastSeen, long now) throws SQLException {
        long since = Math.max(lastSeen, now - service.getOfflinePaymentNotificationMaxAgeDays() * 86_400_000L);
        int maxLines = service.getOfflinePaymentNotificationMaxLines();
        List<TransactionEntry> entries = service.getRecentReceivedPayments(uuid, since, maxLines);
        if (entries.isEmpty()) {
            return;
        }
        int total = service.countReceivedPayments(uuid, since);
        Map<UUID, String> names = service.loadAccountNames(entries.stream()
                .map(TransactionEntry::getCounterpartId)
                .filter(Objects::nonNull)
                .distinct()
                .toList());
        player.getScheduler().run(plugin,
                scheduled -> sendOfflinePaymentSummary(player, entries, total, names), () -> { });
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
