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

import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.model.TransactionEntry;
import dev.alexisbinh.openeco.model.TransactionType;
import dev.alexisbinh.openeco.storage.DatabaseDialect;
import dev.alexisbinh.openeco.storage.JdbcAccountRepository;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class TreasuryAccountIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void treasuryIsCreatedHiddenAndProtected() throws Exception {
        JdbcAccountRepository repository =
                new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "treasury-protection");
        try {
            AccountService service = newService(repository);
            service.loadAll();
            UUID aliceId = UUID.randomUUID();
            assertTrue(service.createAccount(aliceId, "Alice"));

            assertTrue(service.ensureTreasuryAccount());
            AccountRecord treasury = service.getAccount(AccountService.TREASURY_ACCOUNT_ID).orElseThrow();
            assertTrue(treasury.isSystemAccount());
            assertEquals("Server-Treasury", treasury.getLastKnownName());

            assertEquals(1, service.getAccountCount());
            assertFalse(service.getAccountNames().contains("Server-Treasury"));
            assertFalse(service.getUUIDNameMap().containsKey(AccountService.TREASURY_ACCOUNT_ID));
            assertTrue(service.getLeaderboardPage(0, 10).entries().stream()
                    .noneMatch(entry -> entry.accountId().equals(AccountService.TREASURY_ACCOUNT_ID)));

            assertEquals(AccountService.RenameAccountStatus.PROTECTED,
                    service.renameAccountDetailed(AccountService.TREASURY_ACCOUNT_ID, "Other"));
            assertEquals(AccountService.DeleteAccountStatus.PROTECTED,
                    service.deleteAccountDetailed(AccountService.TREASURY_ACCOUNT_ID));
            assertFalse(service.freezeAccount(AccountService.TREASURY_ACCOUNT_ID));
            assertFalse(service.unfreezeAccount(AccountService.TREASURY_ACCOUNT_ID));
            service.shutdown();

            AccountService reader = newService(repository);
            reader.loadAll();
            assertTrue(reader.getAccount(AccountService.TREASURY_ACCOUNT_ID).orElseThrow().isSystemAccount());
            assertTrue(reader.ensureTreasuryAccount());
            assertEquals(1, reader.getAccountCount());
            assertEquals(AccountService.RenameAccountStatus.PROTECTED,
                    reader.renameAccountDetailed(AccountService.TREASURY_ACCOUNT_ID, "Other"));
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void payRoutesTaxToPersistedTreasury() throws Exception {
        JdbcAccountRepository repository =
                new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "treasury-tax-routing");
        try {
            AccountService service = newService(repository);
            service.loadAll();
            UUID aliceId = UUID.randomUUID();
            UUID bobId = UUID.randomUUID();
            assertTrue(service.createAccount(aliceId, "Alice"));
            assertTrue(service.createAccount(bobId, "Bob"));
            assertTrue(service.ensureTreasuryAccount());
            assertTrue(service.deposit(aliceId, new BigDecimal("100.00")).transactionSuccess());

            PayResult result = service.pay(aliceId, bobId, new BigDecimal("10.00"));

            assertTrue(result.isSuccess());
            assertEquals(0, new BigDecimal("1.00").compareTo(result.getTax()));
            assertEquals(0, new BigDecimal("95.00").compareTo(service.getBalance(aliceId)));
            assertEquals(0, new BigDecimal("14.00").compareTo(service.getBalance(bobId)));
            assertEquals(0, new BigDecimal("1.00")
                    .compareTo(service.getBalance(AccountService.TREASURY_ACCOUNT_ID)));
            service.shutdown();

            AccountService reader = newService(repository);
            reader.loadAll();
            assertEquals(0, new BigDecimal("1.00")
                    .compareTo(reader.getBalance(AccountService.TREASURY_ACCOUNT_ID)));

            List<TransactionEntry> treasuryHistory =
                    reader.getTransactions(AccountService.TREASURY_ACCOUNT_ID, 1, 10);
            assertEquals(1, treasuryHistory.size());
            TransactionEntry taxEntry = treasuryHistory.getFirst();
            assertEquals(TransactionType.TAX, taxEntry.getType());
            assertEquals(aliceId, taxEntry.getCounterpartId());
            assertEquals(0, new BigDecimal("1.00").compareTo(taxEntry.getAmount()));
            reader.shutdown();
        } finally {
            repository.close();
        }
    }

    @Test
    void lastSeenOnlyMovesForward() throws Exception {
        JdbcAccountRepository repository =
                new JdbcAccountRepository(DatabaseDialect.H2, tempDir.toString(), "last-seen");
        try {
            AccountService service = newService(repository);
            service.loadAll();
            UUID aliceId = UUID.randomUUID();
            assertTrue(service.createAccount(aliceId, "Alice"));
            assertTrue(service.flushAccount(aliceId));

            assertEquals(0L, service.loadLastSeen(aliceId));

            service.recordLastSeen(aliceId, 1_000L);
            assertEquals(1_000L, service.loadLastSeen(aliceId));

            service.recordLastSeen(aliceId, 500L);
            assertEquals(1_000L, service.loadLastSeen(aliceId));

            service.recordLastSeen(aliceId, 2_000L);
            assertEquals(2_000L, service.loadLastSeen(aliceId));
            service.shutdown();
        } finally {
            repository.close();
        }
    }

    private static AccountService newService(JdbcAccountRepository repository) {
        return new AccountService(
                repository,
                Logger.getLogger("openeco-test"),
                "openeco-test",
                treasuryConfig(),
                event -> { }
        );
    }

    private static YamlConfiguration treasuryConfig() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currency.id", "openeco");
        config.set("currency.name-singular", "Dollar");
        config.set("currency.name-plural", "Dollars");
        config.set("currency.decimal-digits", 2);
        config.set("currency.starting-balance", 5.00);
        config.set("currency.max-balance", -1);
        config.set("pay.cooldown-seconds", 0);
        config.set("pay.tax-percent", 10.0);
        config.set("pay.tax-destination", "treasury");
        config.set("pay.treasury-account-name", "Server-Treasury");
        config.set("pay.min-amount", 0.01);
        config.set("baltop.refresh-interval-seconds", 30);
        config.set("history.retention-days", -1);
        return config;
    }
}
