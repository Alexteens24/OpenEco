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

import dev.alexisbinh.openeco.api.*;
import dev.alexisbinh.openeco.event.BalanceChangeEvent;
import dev.alexisbinh.openeco.event.TreasuryFallbackEvent;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Event;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class OpenEcoReleaseFeaturesTest {
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"SQLITE,false", "H2,false", "H2,true"})
    void addonApiAndGuardedDeleteUseTheExistingStorage(DatabaseDialect dialect, boolean dbAuthoritative)
            throws Exception {
        var repository = new JdbcAccountRepository(dialect, directory.toString(), "release.db");
        var cfg = new YamlConfiguration();
        cfg.load(Path.of("src/main/resources/config.yml").toFile());
        cfg.set("currencies.definitions.gems.name-singular", "Gem");
        cfg.set("currencies.definitions.gems.name-plural", "Gems");
        cfg.set("currencies.definitions.gems.decimal-digits", 0);
        cfg.set("pay.per-currency.gems.tax-percent", 10);
        cfg.set("pay.per-currency.gems.tax-destination", "treasury");
        cfg.set("pay.per-currency.gems.cooldown-seconds", 30);
        cfg.set("number-format.suffixes.tr", 100);
        cfg.set("cross-server.enabled", dbAuthoritative);
        cfg.set("cross-server.write-mode", dbAuthoritative ? "db-authoritative" : "handoff");
        var events = new ArrayList<Event>();
        var cancel = new AtomicBoolean();
        var service = new AccountService(repository, Logger.getAnonymousLogger(), "release", cfg, event -> {
            events.add(event);
            if (cancel.get() && event instanceof BalanceChangeEvent balance) balance.setCancelled(true);
        });
        try {
            service.loadAll();
            var api = new OpenEcoApiImpl(service);
            UUID alice = UUID.randomUUID();
            UUID bob = UUID.randomUUID();
            assertTrue(api.getBalances(alice).isEmpty());
            assertTrue(api.createAccount(alice, "Alice").isSuccess());
            assertTrue(api.createAccount(bob, "Bob").isSuccess());
            assertEquals(10, api.getPaymentRules("GEMS").taxPercent().intValueExact());
            var blank = api.getBalances(alice).orElseThrow();
            assertEquals(0, blank.get("gems").signum());
            assertThrows(UnsupportedOperationException.class, () -> blank.clear());
            assertTrue(api.setBalance(alice, "gems", new BigDecimal("500")).isSuccess());
            assertTrue(api.setBalance(alice, "openeco", BigDecimal.TEN).isSuccess());
            assertTrue(service.setPayBlocked(bob, true));
            assertEquals(java.util.Optional.of(true), api.isPayBlocked(bob));
            var preview = api.previewPayment(alice, "Bob", "1.5tr", "gems", true);
            assertEquals(150, preview.result().sent().intValueExact());
            assertEquals(135, preview.result().received().intValueExact());
            assertEquals(0, api.getPayCooldownRemaining(alice, "gems"));
            assertEquals(TransferPreviewResult.Status.RECEIVER_BLOCKED,
                    api.previewPayment(alice, "Bob", "1.5tr", "gems", false).result().status());
            assertTrue(service.setPayBlocked(bob, false));
            assertTrue(api.transfer(alice, bob, "gems", BigDecimal.TEN).isSuccess());
            assertTrue(api.getPayCooldownRemaining(alice, "gems") > 0);
            assertEquals(1, events.stream().filter(TreasuryFallbackEvent.class::isInstance).count());

            var beforeDelete = service.findPaymentRecipient("Alice").orElseThrow().snapshot();
            var adjustment = new BalanceAdjustment(BalanceAdjustment.Operation.GIVE, alice, "gems",
                    BigDecimal.ONE, new TransactionMetadata("admin:Linh", "Hoàn đơn 438"));
            assertTrue(api.adjustBalance(adjustment, "Alice").isSuccess());
            assertEquals(AccountService.DeleteAccountStatus.CHANGED, service.deleteAccountIfUnchanged(beforeDelete));
            cancel.set(true);
            assertEquals(BalanceChangeResult.Status.CANCELLED, api.adjustBalance(adjustment).status());
            service.flushDirty();
            var give = api.getHistoryAllCurrencies(alice, 1, 10,
                    HistoryFilter.builder().kind(TransactionKind.GIVE).build());
            assertEquals(1, give.totalEntries());
            assertEquals("Hoàn đơn 438", give.entries().getFirst().note());
            assertEquals("admin:Linh", give.entries().getFirst().source());
            var history = api.getHistoryAllCurrencies(alice, 1, 10, HistoryFilter.NONE);
            assertTrue(history.entries().stream().anyMatch(entry -> "openeco".equals(entry.currencyId())));
            assertTrue(history.entries().stream().anyMatch(entry -> "gems".equals(entry.currencyId())));
            var audit = api.auditCurrencyIds("OpenEco", "gems");
            assertTrue(audit.conflictSample().contains(alice));
            assertEquals(0, api.auditCurrencyIds("retired", "unused").conflictingAccounts());
            assertThrows(IllegalArgumentException.class, () -> api.auditCurrencyIds("gems", "GEMS"));
            var latest = service.findPaymentRecipient("Alice").orElseThrow().snapshot();
            assertEquals(AccountService.DeleteAccountStatus.DELETED, service.deleteAccountIfUnchanged(latest));
        } finally {
            service.shutdown();
            repository.close();
        }
    }
}
