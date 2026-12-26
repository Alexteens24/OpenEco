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

package dev.alexisbinh.openeco.model;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

public final class AccountRecord {

    public static final int MAX_NAME_LENGTH = 16;

    private final UUID id;
    private volatile String lastKnownName;
    private volatile String primaryCurrencyId;
    private final Map<String, BigDecimal> balances;
    private final long createdAt;
    private volatile long updatedAt;
    private volatile boolean dirty;
    private volatile boolean frozen;
    private volatile boolean payBlocked;
    private final boolean systemAccount;
    private volatile long version;
    private volatile boolean persisted;

    public AccountRecord(UUID id, String lastKnownName, BigDecimal balance, long createdAt, long updatedAt) {
        this(id, lastKnownName, "openeco", Map.of("openeco", Objects.requireNonNull(balance, "balance")), createdAt, updatedAt);
    }

    public AccountRecord(UUID id, String lastKnownName, String primaryCurrencyId,
                         Map<String, BigDecimal> balances, long createdAt, long updatedAt) {
        this(id, lastKnownName, primaryCurrencyId, balances, createdAt, updatedAt, false);
    }

    public AccountRecord(UUID id, String lastKnownName, String primaryCurrencyId,
                         Map<String, BigDecimal> balances, long createdAt, long updatedAt, boolean systemAccount) {
        this.id = id;
        this.lastKnownName = lastKnownName;
        this.primaryCurrencyId = requireCurrencyId(primaryCurrencyId);
        this.balances = new HashMap<>();
        if (balances != null) {
            for (Map.Entry<String, BigDecimal> entry : balances.entrySet()) {
                this.balances.put(requireCurrencyId(entry.getKey()), Objects.requireNonNull(entry.getValue(), "balance"));
            }
        }
        this.balances.putIfAbsent(this.primaryCurrencyId, BigDecimal.ZERO);
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.dirty = false;
        this.systemAccount = systemAccount;
    }

    public UUID getId() { return id; }
    public synchronized String getLastKnownName() { return lastKnownName; }
    public BigDecimal getBalance() { return getBalance(primaryCurrencyId); }
    public synchronized BigDecimal getBalance(String currencyId) {
        String requestedCurrencyId = requireCurrencyId(currencyId);
        String storedCurrencyId = findStoredCurrencyId(requestedCurrencyId);
        return storedCurrencyId != null ? balances.get(storedCurrencyId) : BigDecimal.ZERO;
    }
    public synchronized Map<String, BigDecimal> getBalancesSnapshot() { return Map.copyOf(balances); }
    public String getPrimaryCurrencyId() { return primaryCurrencyId; }
    public long getCreatedAt() { return createdAt; }
    public long getUpdatedAt() { return updatedAt; }
    public boolean isDirty() { return dirty; }
    public boolean isFrozen() { return frozen; }
    public boolean isPayBlocked() { return payBlocked; }
    /** System accounts (e.g. the tax treasury) are hidden from name lookups and protected from admin edits. */
    public boolean isSystemAccount() { return systemAccount; }
    public long getVersion() { return version; }
    public boolean isPersisted() { return persisted; }

    public synchronized void setLastKnownName(String name) {
        this.lastKnownName = name;
        this.updatedAt = System.currentTimeMillis();
        this.dirty = true;
    }

    public void setBalance(BigDecimal balance) {
        setBalance(primaryCurrencyId, balance);
    }

    public synchronized void setBalance(String currencyId, BigDecimal balance) {
        putBalance(requireCurrencyId(currencyId), Objects.requireNonNull(balance, "balance"), true);
    }

    public synchronized void setPrimaryCurrencyId(String currencyId) {
        String canonicalCurrencyId = requireCurrencyId(currencyId);
        String storedCurrencyId = findStoredCurrencyId(canonicalCurrencyId);
        if (storedCurrencyId != null && !storedCurrencyId.equals(canonicalCurrencyId)) {
            BigDecimal storedBalance = balances.remove(storedCurrencyId);
            balances.put(canonicalCurrencyId, storedBalance);
        }
        this.primaryCurrencyId = canonicalCurrencyId;
        this.balances.putIfAbsent(this.primaryCurrencyId, BigDecimal.ZERO);
    }

    public synchronized void setFrozen(boolean frozen) {
        this.frozen = frozen;
        this.dirty = true;
    }

    public synchronized void setPayBlocked(boolean payBlocked) {
        this.payBlocked = payBlocked;
        this.dirty = true;
    }

    public synchronized void markDirty() {
        this.dirty = true;
    }

    public synchronized void clearDirty() {
        this.dirty = false;
    }

    /**
     * Marks this record as persisted at {@code version} without ever regressing an already
     * persisted higher version (so a late flush commit cannot overwrite a newer DB mutation).
     */
    public synchronized boolean markPersisted(long version) {
        if (this.persisted && version < this.version) {
            return false;
        }
        this.persisted = true;
        this.version = version;
        return true;
    }

    /**
     * Applies a database-committed balance change only if {@code committedVersion} is at least
     * the currently cached version, so a late response never rolls back a newer committed state.
     */
    public synchronized boolean applyCommittedBalance(String currencyId, BigDecimal balance,
                                                      long committedVersion, long updatedAt) {
        if (this.persisted && committedVersion < this.version) {
            return false;
        }
        putBalance(requireCurrencyId(currencyId), Objects.requireNonNull(balance, "balance"), false);
        this.updatedAt = Math.max(this.updatedAt, updatedAt);
        this.version = committedVersion;
        this.persisted = true;
        this.dirty = false;
        return true;
    }

    public synchronized boolean applyCommittedBalances(Map<String, BigDecimal> committedBalances,
                                                       long committedVersion, long updatedAt) {
        if (this.persisted && committedVersion < this.version) {
            return false;
        }
        for (Map.Entry<String, BigDecimal> entry : committedBalances.entrySet()) {
            putBalance(requireCurrencyId(entry.getKey()), Objects.requireNonNull(entry.getValue(), "balance"), false);
        }
        this.updatedAt = Math.max(this.updatedAt, updatedAt);
        this.version = committedVersion;
        this.persisted = true;
        this.dirty = false;
        return true;
    }

    public synchronized boolean applyCommittedFrozen(boolean frozen, long committedVersion, long updatedAt) {
        if (this.persisted && committedVersion < this.version) {
            return false;
        }
        this.frozen = frozen;
        this.updatedAt = Math.max(this.updatedAt, updatedAt);
        this.version = committedVersion;
        this.persisted = true;
        this.dirty = false;
        return true;
    }

    public synchronized boolean applyCommittedPayBlocked(boolean payBlocked, long committedVersion, long updatedAt) {
        if (this.persisted && committedVersion < this.version) {
            return false;
        }
        this.payBlocked = payBlocked;
        this.updatedAt = Math.max(this.updatedAt, updatedAt);
        this.version = committedVersion;
        this.persisted = true;
        this.dirty = false;
        return true;
    }

    public synchronized boolean applyCommittedName(String name, long committedVersion, long updatedAt) {
        if (this.persisted && committedVersion < this.version) {
            return false;
        }
        this.lastKnownName = Objects.requireNonNull(name, "name");
        this.updatedAt = Math.max(this.updatedAt, updatedAt);
        this.version = committedVersion;
        this.persisted = true;
        this.dirty = false;
        return true;
    }

    public synchronized boolean canonicalizeCurrencyIds(Function<String, String> canonicalizer) {
        Objects.requireNonNull(canonicalizer, "canonicalizer");

        Map<String, BigDecimal> rewrittenBalances = new HashMap<>();
        for (Map.Entry<String, BigDecimal> entry : balances.entrySet()) {
            String currentCurrencyId = entry.getKey();
            String canonicalCurrencyId = canonicalizer.apply(currentCurrencyId);
            String resolvedCurrencyId = canonicalCurrencyId != null
                    ? requireCurrencyId(canonicalCurrencyId)
                    : currentCurrencyId;
            BigDecimal existingBalance = rewrittenBalances.get(resolvedCurrencyId);
            if (existingBalance == null || currentCurrencyId.equals(resolvedCurrencyId)) {
                rewrittenBalances.put(resolvedCurrencyId, entry.getValue());
            }
        }

        String canonicalPrimaryCurrencyId = canonicalizer.apply(primaryCurrencyId);
        String resolvedPrimaryCurrencyId = canonicalPrimaryCurrencyId != null
                ? requireCurrencyId(canonicalPrimaryCurrencyId)
                : primaryCurrencyId;
        rewrittenBalances.putIfAbsent(resolvedPrimaryCurrencyId, BigDecimal.ZERO);

        boolean changed = !resolvedPrimaryCurrencyId.equals(primaryCurrencyId) || !balances.equals(rewrittenBalances);
        if (changed) {
            balances.clear();
            balances.putAll(rewrittenBalances);
            primaryCurrencyId = resolvedPrimaryCurrencyId;
        }
        return changed;
    }

    /**
     * Replaces mutable state from a fresh snapshot while preserving this object identity.
     * This avoids races where callers still hold a reference to the current live instance.
     */
    public synchronized void overwriteFrom(AccountRecord source) {
        Objects.requireNonNull(source, "source");
        if (!id.equals(source.id)) {
            throw new IllegalArgumentException("Cannot overwrite account " + id + " from " + source.id);
        }
        if (source == this) {
            return;
        }

        this.lastKnownName = source.getLastKnownName();
        this.primaryCurrencyId = source.getPrimaryCurrencyId();
        this.balances.clear();
        this.balances.putAll(source.getBalancesSnapshot());
        this.updatedAt = source.getUpdatedAt();
        this.frozen = source.isFrozen();
        this.payBlocked = source.isPayBlocked();
        this.version = source.version;
        this.persisted = source.persisted;
        this.dirty = false;
    }

    /**
     * Atomically replaces state from a freshly loaded DB record only when this record is clean
     * and {@code source} is not older than the currently persisted version.
     */
    public boolean overwriteIfNotStale(AccountRecord source) {
        Objects.requireNonNull(source, "source");
        if (!id.equals(source.id)) {
            throw new IllegalArgumentException("Cannot overwrite account " + id + " from " + source.id);
        }
        if (source == this) {
            return false;
        }
        AccountRecord snap = source.snapshot();
        synchronized (this) {
            if (this.dirty || (this.persisted && snap.persisted && snap.version < this.version)) {
                return false;
            }
            this.lastKnownName = snap.lastKnownName;
            this.primaryCurrencyId = snap.primaryCurrencyId;
            this.balances.clear();
            this.balances.putAll(snap.balances);
            this.updatedAt = snap.updatedAt;
            this.frozen = snap.frozen;
            this.payBlocked = snap.payBlocked;
            this.version = snap.version;
            this.persisted = snap.persisted;
            this.dirty = false;
            return true;
        }
    }

    /** Returns an immutable snapshot safe to flush to DB while modifications continue. */
    public synchronized AccountRecord snapshot() {
        AccountRecord snap = new AccountRecord(
                id, lastKnownName, primaryCurrencyId, balances, createdAt, updatedAt, systemAccount);
        snap.frozen = this.frozen;
        snap.payBlocked = this.payBlocked;
        snap.version = this.version;
        snap.persisted = this.persisted;
        return snap;
    }

    private void putBalance(String currencyId, BigDecimal balance, boolean touchMetadata) {
        String storedCurrencyId = findStoredCurrencyId(currencyId);
        if (storedCurrencyId != null && !storedCurrencyId.equals(currencyId)) {
            balances.remove(storedCurrencyId);
        }
        balances.put(currencyId, balance);
        if (touchMetadata) {
            this.updatedAt = System.currentTimeMillis();
            this.dirty = true;
        }
    }

    private String findStoredCurrencyId(String currencyId) {
        if (balances.containsKey(currencyId)) {
            return currencyId;
        }
        for (String storedCurrencyId : balances.keySet()) {
            if (storedCurrencyId.equalsIgnoreCase(currencyId)) {
                return storedCurrencyId;
            }
        }
        return null;
    }

    private static String requireCurrencyId(String currencyId) {
        Objects.requireNonNull(currencyId, "currencyId");
        String trimmed = currencyId.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("currencyId must not be blank");
        }
        return trimmed;
    }
}
