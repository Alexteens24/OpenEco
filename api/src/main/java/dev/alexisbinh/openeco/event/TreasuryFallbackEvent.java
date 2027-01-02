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

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

/** Fired after a successful payment whose intended treasury tax was burned. */
public final class TreasuryFallbackEvent extends Event {
    public enum Reason { UNAVAILABLE, FROZEN, BALANCE_LIMIT, UNKNOWN }

    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID payerId;
    private final UUID recipientId;
    private final String currencyId;
    private final BigDecimal tax;
    private final Reason reason;

    public TreasuryFallbackEvent(UUID payerId, UUID recipientId, String currencyId, BigDecimal tax) {
        this(payerId, recipientId, currencyId, tax, Reason.UNKNOWN);
    }

    public TreasuryFallbackEvent(UUID payerId, UUID recipientId, String currencyId, BigDecimal tax, Reason reason) {
        this.payerId = payerId;
        this.recipientId = recipientId;
        this.currencyId = currencyId;
        this.tax = tax;
        this.reason = reason;
    }

    public UUID getPayerId() { return payerId; }
    public UUID getRecipientId() { return recipientId; }
    public String getCurrencyId() { return currencyId; }
    public BigDecimal getTax() { return tax; }
    public Reason getReason() { return reason; }
    @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
