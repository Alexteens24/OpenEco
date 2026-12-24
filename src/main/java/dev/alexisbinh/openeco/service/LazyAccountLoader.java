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

import dev.alexisbinh.openeco.api.OpenEcoApiException;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.storage.AccountRepository;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Handles lazy on-demand account/name loading, singleflight deduplication, negative caching,
 * cache eviction under {@code flushLock -> persistenceLock}, and integration executor tasks.
 */
final class LazyAccountLoader {

    private static final long NEGATIVE_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);

    @FunctionalInterface
    interface RecordPreparer {
        AccountRecord prepare(AccountRecord record) throws SQLException;
    }

    private final AccountRepository repository;
    private final AccountRegistry accountRegistry;
    private final Logger log;
    private final Object flushLock;
    private final Object persistenceLock;
    private final Object accountIdentityLock;
    private final AtomicLong accountIdentityVersion;
    private final BooleanSupplier lazyModeSupplier;
    private final BooleanSupplier lazyCacheEnabledSupplier;
    private final IntSupplier lazyCacheMaxSizeSupplier;
    private final LongSupplier lazyCacheExpireNanosSupplier;
    private final RecordPreparer recordPreparer;

    private final ConcurrentHashMap<UUID, CompletableFuture<Optional<AccountRecord>>> accountLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Optional<AccountRecord>>> nameLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> missingAccounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> missingNames = new ConcurrentHashMap<>();
    private final ExecutorService accountLoader;
    private final ExecutorService integrationExecutor;

    LazyAccountLoader(AccountRepository repository,
                      AccountRegistry accountRegistry,
                      Logger log,
                      String threadNamePrefix,
                      Object flushLock,
                      Object persistenceLock,
                      Object accountIdentityLock,
                      AtomicLong accountIdentityVersion,
                      BooleanSupplier lazyModeSupplier,
                      BooleanSupplier lazyCacheEnabledSupplier,
                      IntSupplier lazyCacheMaxSizeSupplier,
                      LongSupplier lazyCacheExpireNanosSupplier,
                      RecordPreparer recordPreparer) {
        this.repository = repository;
        this.accountRegistry = accountRegistry;
        this.log = log;
        this.flushLock = flushLock;
        this.persistenceLock = persistenceLock;
        this.accountIdentityLock = accountIdentityLock;
        this.accountIdentityVersion = accountIdentityVersion;
        this.lazyModeSupplier = lazyModeSupplier;
        this.lazyCacheEnabledSupplier = lazyCacheEnabledSupplier;
        this.lazyCacheMaxSizeSupplier = lazyCacheMaxSizeSupplier;
        this.lazyCacheExpireNanosSupplier = lazyCacheExpireNanosSupplier;
        this.recordPreparer = recordPreparer;
        this.accountLoader = boundedExecutor(threadNamePrefix + "-account-loader", 512);
        this.integrationExecutor = boundedExecutor(threadNamePrefix + "-integration", 256);
    }

    Optional<AccountRecord> findByName(String name) {
        try {
            return findByNameAsync(name).join();
        } catch (CompletionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof OpenEcoApiException apiError) throw apiError;
            throw new OpenEcoApiException("Failed to load account by name", cause != null ? cause : error);
        }
    }

    CompletableFuture<Optional<AccountRecord>> findByNameAsync(String name) {
        Optional<AccountRecord> cached = accountRegistry.findSnapshotByName(name);
        if (cached.isPresent() || !lazyModeSupplier.getAsBoolean() || name == null) {
            return CompletableFuture.completedFuture(cached);
        }
        String normalized = AccountRegistry.normalizeName(name);
        if (lazyCacheEnabledSupplier.getAsBoolean() && isNegativeCached(missingNames, normalized)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        CompletableFuture<Optional<AccountRecord>> future = nameLoads.computeIfAbsent(normalized,
                ignored -> submit(accountLoader, () -> loadNameFromRepository(normalized),
                        "account name lookup queue is full"));
        future.whenComplete((ignoredResult, ignoredError) -> nameLoads.remove(normalized, future));
        return future;
    }

    boolean isAccountNameKnownMissing(String name) {
        return name != null && lazyCacheEnabledSupplier.getAsBoolean()
                && isNegativeCached(missingNames, AccountRegistry.normalizeName(name));
    }

    CompletableFuture<Optional<AccountRecord>> preloadAccount(UUID id) {
        return loadAccountAsync(id).thenApply(optional -> optional.map(AccountRecord::snapshot));
    }

    <T> CompletableFuture<T> supplyAsync(Supplier<T> supplier) {
        return submit(integrationExecutor, supplier, "async integration queue is full");
    }

    @Nullable AccountRecord getOrLoadLiveRecord(UUID id) {
        AccountRecord cached = accountRegistry.getLiveRecord(id);
        if (cached != null || !lazyModeSupplier.getAsBoolean()) return cached;
        if (lazyCacheEnabledSupplier.getAsBoolean() && isNegativeCached(missingAccounts, id)) return null;
        try {
            return loadAccountAsync(id).join().orElse(null);
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            throw new OpenEcoApiException("Failed to load account " + id, cause != null ? cause : e);
        }
    }

    @Nullable AccountLease acquireAccountLease(UUID id) {
        while (true) {
            AccountRecord record = getOrLoadLiveRecord(id);
            if (record == null) return null;
            AccountLease lease = accountRegistry.tryAcquireLease(id, record);
            if (lease != null) return lease;
        }
    }

    void maintainAccountCache() {
        if (!lazyModeSupplier.getAsBoolean()) return;
        int evicted;
        // Every path that clears a record's dirty flag runs under flushLock, so holding it
        // here means an evictable record was truly persisted; otherwise a flush that already
        // snapshotted the record could lose the write when the record leaves the registry.
        synchronized (flushLock) {
            synchronized (persistenceLock) {
                boolean retain = lazyCacheEnabledSupplier.getAsBoolean();
                long expiry = retain ? lazyCacheExpireNanosSupplier.getAsLong() : 0L;
                int maximumSize = retain ? lazyCacheMaxSizeSupplier.getAsInt() : 0;
                evicted = accountRegistry.evict(expiry, maximumSize);
            }
        }
        long cutoff = System.nanoTime() - NEGATIVE_CACHE_TTL_NANOS;
        missingAccounts.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        missingNames.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        if (evicted > 0) log.fine("Evicted " + evicted + " inactive economy accounts from cache.");
    }

    boolean evictAccountIfClean(UUID id) {
        if (!lazyModeSupplier.getAsBoolean()) return false;
        synchronized (flushLock) {
            synchronized (persistenceLock) {
                synchronized (accountIdentityLock) {
                    if (accountRegistry.evictIfClean(id)) {
                        accountIdentityVersion.incrementAndGet();
                        return true;
                    }
                    return false;
                }
            }
        }
    }

    void clearMissing(UUID id, String normalizedName) {
        missingAccounts.remove(id);
        missingNames.remove(normalizedName);
    }

    void clearMissingName(String normalizedName) {
        missingNames.remove(normalizedName);
    }

    void markAccountMissingIfCaching(UUID id) {
        if (lazyCacheEnabledSupplier.getAsBoolean()) {
            missingAccounts.put(id, System.nanoTime());
        }
    }

    void shutdown() {
        shutdownExecutor(integrationExecutor);
        shutdownExecutor(accountLoader);
    }

    private Optional<AccountRecord> loadNameFromRepository(String normalized) {
        while (true) {
            long observedIdentityVersion = accountIdentityVersion.get();
            try {
                Optional<AccountRecord> loaded = repository.loadAccountByName(normalized);
                synchronized (accountIdentityLock) {
                    Optional<AccountRecord> live = accountRegistry.findSnapshotByName(normalized);
                    if (live.isPresent()) return live;
                    if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                    if (loaded.isEmpty()) {
                        if (lazyCacheEnabledSupplier.getAsBoolean()) {
                            missingNames.put(normalized, System.nanoTime());
                        }
                        return Optional.empty();
                    }
                    AccountRecord record = recordPreparer.prepare(loaded.get());
                    if (!accountRegistry.addLoaded(record)) {
                        return accountRegistry.findSnapshotByName(normalized)
                                .or(() -> accountRegistry.getSnapshot(record.getId()));
                    }
                    missingAccounts.remove(record.getId());
                    missingNames.remove(normalized);
                    return accountRegistry.getSnapshot(record.getId());
                }
            } catch (SQLException e) {
                throw new OpenEcoApiException("Failed to load account by name", e);
            }
        }
    }

    private CompletableFuture<Optional<AccountRecord>> loadAccountAsync(UUID id) {
        AccountRecord cached = accountRegistry.getLiveRecord(id);
        if (cached != null) return CompletableFuture.completedFuture(Optional.of(cached));
        if (lazyCacheEnabledSupplier.getAsBoolean() && isNegativeCached(missingAccounts, id)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        CompletableFuture<Optional<AccountRecord>> future = accountLoads.computeIfAbsent(id,
                ignored -> submit(accountLoader, () -> {
                    while (true) {
                        long observedIdentityVersion = accountIdentityVersion.get();
                        try {
                            Optional<AccountRecord> loaded = repository.loadAccount(id);
                            synchronized (accountIdentityLock) {
                                AccountRecord live = accountRegistry.getLiveRecord(id);
                                if (live != null) return Optional.of(live);
                                if (observedIdentityVersion != accountIdentityVersion.get()) continue;
                                if (loaded.isEmpty()) {
                                    markAccountMissingIfCaching(id);
                                    return Optional.empty();
                                }
                                AccountRecord record = recordPreparer.prepare(loaded.get());
                                if (!accountRegistry.addLoaded(record)) {
                                    return Optional.ofNullable(accountRegistry.getLiveRecord(id));
                                }
                                clearMissing(id, AccountRegistry.normalizeName(record.getLastKnownName()));
                                return Optional.of(record);
                            }
                        } catch (SQLException e) {
                            throw new CompletionException(e);
                        }
                    }
                }, "account load queue is full"));
        future.whenComplete((ignoredResult, ignoredError) -> accountLoads.remove(id, future));
        return future;
    }

    private static boolean isNegativeCached(ConcurrentHashMap<?, Long> cache, Object key) {
        Long cachedAt = cache.get(key);
        if (cachedAt == null) return false;
        if (System.nanoTime() - cachedAt < NEGATIVE_CACHE_TTL_NANOS) return true;
        cache.remove(key, cachedAt);
        return false;
    }

    private static ExecutorService boundedExecutor(String threadName, int queueCapacity) {
        return new ThreadPoolExecutor(
                4,
                4,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, threadName);
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static <T> CompletableFuture<T> submit(
            ExecutorService executor, Supplier<T> supplier, String rejectionMessage) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    future.complete(supplier.get());
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException error) {
            future.completeExceptionally(new OpenEcoApiException(rejectionMessage, error));
        }
        return future;
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
