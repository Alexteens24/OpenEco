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

package dev.alexisbinh.openeco.enhancements.interest;

import dev.alexisbinh.openeco.api.BalanceChangeResult;
import dev.alexisbinh.openeco.api.CurrencyInfo;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.api.TransactionMetadata;
import org.bukkit.Server;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Iterates eligible accounts and credits interest based on the configured rate and interval.
 *
 * <p>Runs on Folia/Paper's async scheduler (the plugin schedules it there): iterating accounts
 * and reading balances can hit blocking JDBC reads in lazy mode, so it must never run on the
 * primary thread. Balance mutations marshal back to the primary thread inside the API, so multiple
 * payouts run in bounded concurrent waves so deposits coalesce across ticks instead of serializing
 * one account per tick.
 */
public class InterestTask implements Runnable {

    private static final int MAX_CONCURRENT_ACCOUNTS = 32;

    private final OpenEcoApi api;
    private final JavaPlugin plugin;
    private final Logger log;
    private final AtomicBoolean cycleRunning = new AtomicBoolean();

    public InterestTask(OpenEcoApi api, JavaPlugin plugin) {
        this.api = api;
        this.plugin = plugin;
        this.log = plugin.getLogger();
    }

    @Override
    public void run() {
        if (!cycleRunning.compareAndSet(false, true)) {
            log.warning("[Interest] Skipping cycle because the previous interest cycle is still running.");
            return;
        }
        try {
            runInterestCycle();
        } finally {
            cycleRunning.set(false);
        }
    }

    private void runInterestCycle() {
        FileConfiguration config = plugin.getConfig();
        double rate = config.getDouble("interest.rate", 5.0);
        long intervalSeconds = config.getLong("interest.interval-seconds", 3600);
        if (!Double.isFinite(rate) || rate <= 0 || intervalSeconds <= 0) {
            return;
        }

        double minBalanceRaw = config.getDouble("interest.min-balance", 0);
        double maxPerIntervalRaw = config.getDouble("interest.max-per-interval", 0);
        if (!Double.isFinite(minBalanceRaw) || !Double.isFinite(maxPerIntervalRaw)) {
            log.warning("[Interest] Ignoring interest cycle due to non-finite threshold configuration.");
            return;
        }

        String configuredCurrencyId = config.getString("interest.currency");
        boolean explicitCurrency = configuredCurrencyId != null && !configuredCurrencyId.isBlank();
        String currencyId = explicitCurrency ? configuredCurrencyId : api.getRules().currency().id();
        CurrencyInfo currency = explicitCurrency ? api.getCurrencyInfo(currencyId) : api.getRules().currency();
        if (explicitCurrency && currency == null) {
            plugin.getLogger().warning("[Interest] Unknown configured currency '" + currencyId + "'; skipping interest cycle.");
            return;
        }
        int fractionalDigits = currency.fractionalDigits();
        String source;
        try {
            source = TransactionMetadata.normalizeSource(config.getString("interest.source", "interest"));
        } catch (IllegalArgumentException error) {
            plugin.getLogger().warning("[Interest] Invalid interest.source (" + error.getMessage()
                    + "). Skipping interest cycle.");
            return;
        }
        BigDecimal minBalance = BigDecimal.valueOf(minBalanceRaw)
            .setScale(fractionalDigits, RoundingMode.HALF_UP);
        BigDecimal maxPerInterval = BigDecimal.valueOf(maxPerIntervalRaw)
            .setScale(fractionalDigits, RoundingMode.HALF_UP);

        // Factor = rate% / 100 / (seconds per year / interval)
        double secondsPerYear = 365.25 * 24 * 3600;
        BigDecimal factor = BigDecimal.valueOf(rate / 100.0 / (secondsPerYear / intervalSeconds));

        Collection<UUID> targetAccounts = resolveTargetAccounts(config.getBoolean("interest.online-only", false));
        AtomicInteger credited = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();

        if (targetAccounts.size() <= 1) {
            for (UUID id : targetAccounts) {
                processAccountSafe(id, currencyId, factor, minBalance, maxPerInterval, fractionalDigits, source, credited, skipped);
            }
        } else {
            Semaphore concurrencyLimit = new Semaphore(MAX_CONCURRENT_ACCOUNTS);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (UUID id : targetAccounts) {
                    concurrencyLimit.acquire();
                    try {
                        executor.submit(() -> {
                            try {
                                processAccountSafe(id, currencyId, factor, minBalance, maxPerInterval, fractionalDigits, source, credited, skipped);
                            } finally {
                                concurrencyLimit.release();
                            }
                        });
                    } catch (RuntimeException submitFailure) {
                        concurrencyLimit.release();
                        throw submitFailure;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warning("[Interest] Interrupted while waiting for interest payouts.");
            }
        }
        int creditedCount = credited.get();
        int skippedCount = skipped.get();
        Level summaryLevel = creditedCount == 0 && skippedCount == 0 ? Level.FINE : Level.INFO;
        log.log(summaryLevel, "[Interest] Cycle complete — credited: " + creditedCount
                + ", skipped/error: " + skippedCount);
    }

    private Collection<UUID> resolveTargetAccounts(boolean onlineOnly) {
        if (!onlineOnly) {
            return api.getUUIDNameMap().keySet();
        }
        Server server = plugin.getServer();
        if (server == null) {
            return List.of();
        }
        Set<UUID> onlineIds = new LinkedHashSet<>();
        for (Player player : server.getOnlinePlayers()) {
            onlineIds.add(player.getUniqueId());
        }
        return onlineIds;
    }

    private void processAccountSafe(UUID id,
                                    String currencyId,
                                    BigDecimal factor,
                                    BigDecimal minBalance,
                                    BigDecimal maxPerInterval,
                                    int fractionalDigits,
                                    String source,
                                    AtomicInteger credited,
                                    AtomicInteger skipped) {
        try {
            if (processAccount(id, currencyId, factor, minBalance, maxPerInterval, fractionalDigits, source)) {
                credited.incrementAndGet();
            }
        } catch (Exception e) {
            log.warning("[Interest] Error processing account " + id + ": " + e.getMessage());
            skipped.incrementAndGet();
        }
    }

    private boolean processAccount(UUID id, String currencyId, BigDecimal factor, BigDecimal minBalance,
                                   BigDecimal maxPerInterval, int fractionalDigits, String source) {
        BigDecimal balance = api.getBalance(id, currencyId);
        if (balance.compareTo(minBalance) < 0) return false;

        BigDecimal interest = balance.multiply(factor)
                .setScale(fractionalDigits, RoundingMode.HALF_UP);
        if (interest.compareTo(BigDecimal.ZERO) <= 0) return false;

        if (maxPerInterval.compareTo(BigDecimal.ZERO) > 0
                && interest.compareTo(maxPerInterval) > 0) {
            interest = maxPerInterval;
        }

        BalanceChangeResult result = api.deposit(id, currencyId, interest, source);
        return result.isSuccess();
    }
}
