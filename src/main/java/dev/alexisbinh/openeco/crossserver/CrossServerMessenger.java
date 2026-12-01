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

package dev.alexisbinh.openeco.crossserver;

import dev.alexisbinh.openeco.service.AccountService;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Handles the {@code openeco:sync} plugin messaging channel for cross-server balance
 * synchronisation via a Velocity/BungeeCord proxy.
 *
 * <p>Supported incoming messages (UTF-8 text, sent by the proxy addon):
 * <ul>
 *   <li>{@code flush <uuid> [token]} — immediately write this account to the database and
 *       reply with {@code flushed <uuid> [token]} (or {@code flushfailed <uuid> [token]})
 *       through the same player's connection. The token is echoed verbatim so the proxy can
 *       ignore a late ack for a flush it already gave up on; older proxies omit it.</li>
 *   <li>{@code refresh <uuid>} — re-read this account from the database so the
 *       server has the latest balances after a cross-server transfer.</li>
 * </ul>
 */
public class CrossServerMessenger implements PluginMessageListener {

    public static final String CHANNEL = "openeco:sync";

    private final JavaPlugin plugin;
    private final AccountService service;
    private final Logger log;

    public CrossServerMessenger(JavaPlugin plugin, AccountService service, Logger log) {
        this.plugin = plugin;
        this.service = service;
        this.log = log;
    }

    public void register() {
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        log.info("Cross-server plugin messaging channel registered: " + CHANNEL);
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel)) return;
        String msg = new String(message, StandardCharsets.UTF_8).trim();
        String[] parts = msg.split("\\s+", 3);
        if (parts.length < 2) return;

        String cmd = parts[0];
        if (!"flush".equals(cmd) && !"refresh".equals(cmd)) {
            return;
        }

        UUID uuid;
        try {
            uuid = UUID.fromString(parts[1]);
        } catch (IllegalArgumentException e) {
            return; // malformed UUID — ignore
        }
        String token = parts.length == 3 && parts[2].matches("\\d{1,19}") ? " " + parts[2] : "";

        UUID playerId = player.getUniqueId();
        if (!playerId.equals(uuid)) {
            log.warning("Ignoring cross-server " + cmd + " request for " + uuid
                    + " from " + playerId + " due to UUID mismatch.");
            return;
        }

        switch (cmd) {
            case "flush" -> {
                UUID id = playerId;
                plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                    // The ack has to reflect what actually happened. Reporting success after a
                    // failed flush makes the destination server load a stale balance, silently
                    // rolling the player back to whatever was last persisted.
                    boolean flushed = service.flushAccount(id);
                    // Notify proxy whether the flush actually reached storage, echoing its token
                    // so a late ack can never satisfy a newer wait on the proxy.
                    Player online = plugin.getServer().getPlayer(id);
                    if (online != null && online.isOnline()) {
                        online.sendPluginMessage(plugin, CHANNEL,
                                ((flushed ? "flushed " : "flushfailed ") + id + token)
                                        .getBytes(StandardCharsets.UTF_8));
                    }
                });
            }
            case "refresh" -> {
                UUID id = playerId;
                plugin.getServer().getAsyncScheduler().runNow(plugin,
                        task -> refreshFromProxy(id));
            }
            default -> { /* unknown command — ignore */ }
        }
    }

    /**
     * A refresh deferred by an in-flight flush or a local mutation would leave this server
     * serving the pre-switch balance, so retry briefly before giving up with a warning.
     */
    private void refreshFromProxy(UUID id) {
        for (int attempt = 0; attempt < 5; attempt++) {
            AccountService.RefreshStatus status = service.refreshAccount(id);
            if (status != AccountService.RefreshStatus.DEFERRED_IN_USE
                    && status != AccountService.RefreshStatus.DEFERRED_DIRTY) {
                if (status == AccountService.RefreshStatus.FAILED) {
                    log.warning("Cross-server refresh for " + id
                            + " failed; this server may serve a stale balance until the next refresh.");
                }
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warning("Cross-server refresh for " + id
                + " stayed deferred after retries; the balance may be stale until the next refresh.");
    }
}
