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
 * Fired before a /pay transaction is processed.
 * Cancelling this event aborts the transfer entirely.
 *
 * <p><strong>Threading note:</strong> This event is dispatched synchronously on the dispatch thread
 * while OpenEco holds the participating account locks so concurrent payments cannot both pass a
 * veto check against a stale balance. Listeners should only inspect state and optionally cancel
 * the event — do not call account lifecycle, flush, or refresh methods, or block waiting on
 * off-thread account access, as doing so can deadlock against the held locks.
 */
public class PayEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID fromId;
    private final UUID toId;
    private final String currencyId;
    private final BigDecimal amount;
    private final BigDecimal tax;
    private final BigDecimal received;
    private boolean cancelled = false;

    public PayEvent(UUID fromId, UUID toId, BigDecimal amount, BigDecimal tax, BigDecimal received) {
        this(fromId, toId, amount, tax, received, null);
    }

    public PayEvent(UUID fromId, UUID toId, BigDecimal amount, BigDecimal tax, BigDecimal received,
                    @Nullable String currencyId) {
        this.fromId = fromId;
        this.toId = toId;
        this.currencyId = currencyId;
        this.amount = amount;
        this.tax = tax;
        this.received = received;
    }

    /** The player sending money. */
    public UUID getFromId() { return fromId; }

    /** The player receiving money. */
    public UUID getToId() { return toId; }

    /** Currency being transferred, or null for legacy callers that did not supply one. */
    public @Nullable String getCurrencyId() { return currencyId; }

    public boolean hasCurrencyId() { return currencyId != null; }

    /** Total amount deducted from sender. */
    public BigDecimal getAmount() { return amount; }

    /** Tax component (0 if disabled). */
    public BigDecimal getTax() { return tax; }

    /** Amount credited to receiver (amount - tax). */
    public BigDecimal getReceived() { return received; }

    @Override
    public boolean isCancelled() { return cancelled; }

    @Override
    public void setCancelled(boolean cancel) { this.cancelled = cancel; }

    @Override
    public @NotNull HandlerList getHandlers() { return HANDLERS; }

    public static HandlerList getHandlerList() { return HANDLERS; }
}
