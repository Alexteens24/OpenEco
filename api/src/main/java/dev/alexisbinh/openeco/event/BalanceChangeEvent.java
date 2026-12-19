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

package dev.alexisbinh.openeco.event;

import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Fired before a balance change is applied (admin give, take, set, reset, API/Vault direct
 * transfers with {@link Reason#PAY_SENT}/{@link Reason#PAY_RECEIVED}, and currency conversions
 * with {@link Reason#EXCHANGE_OUT}/{@link Reason#EXCHANGE_IN}).
 * Cancelling this event prevents the change from taking effect.
 * The {@code /pay} command fires {@link PayEvent} instead.
 *
 * <p><strong>Threading note:</strong> This event is dispatched synchronously on the dispatch thread
 * while OpenEco holds the participating account lock(s). Listeners should avoid calling account
 * lifecycle, flush, or refresh methods, or blocking on off-thread account access, as doing so can
 * deadlock against the held locks. {@link BalanceChangedEvent} carries the authoritative
 * post-commit state.
 */
public class BalanceChangeEvent extends Event implements Cancellable {

    public enum Reason { GIVE, TAKE, SET, RESET, PAY_SENT, PAY_RECEIVED, EXCHANGE_OUT, EXCHANGE_IN }

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID playerId;
    private final BigDecimal oldBalance;
    private final BigDecimal newBalance;
    private final String currencyId;
    private final Reason reason;
    private boolean cancelled = false;

    public BalanceChangeEvent(UUID playerId, BigDecimal oldBalance, BigDecimal newBalance, Reason reason) {
        this(playerId, oldBalance, newBalance, reason, null);
    }

    public BalanceChangeEvent(UUID playerId, BigDecimal oldBalance, BigDecimal newBalance, Reason reason,
                              @Nullable String currencyId) {
        this.playerId = playerId;
        this.oldBalance = oldBalance;
        this.newBalance = newBalance;
        this.reason = reason;
        this.currencyId = currencyId;
    }

    /** The player whose balance is changing. */
    public UUID getPlayerId() { return playerId; }

    /** Balance before the change. */
    public BigDecimal getOldBalance() { return oldBalance; }

    /** Balance after the change (if not cancelled). */
    public BigDecimal getNewBalance() { return newBalance; }

    /** What caused this change. */
    public Reason getReason() { return reason; }

    /** Currency affected by the change, or null for legacy callers that did not supply one. */
    public @Nullable String getCurrencyId() { return currencyId; }

    public boolean hasCurrencyId() { return currencyId != null; }

    @Override
    public boolean isCancelled() { return cancelled; }

    @Override
    public void setCancelled(boolean cancel) { this.cancelled = cancel; }

    @Override
    public @NotNull HandlerList getHandlers() { return HANDLERS; }

    public static HandlerList getHandlerList() { return HANDLERS; }
}
