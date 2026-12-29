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

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EconomyConfigSnapshotTest {

    @Test
    void legacyCurrencyBlockIsLiftedIntoDefaultCurrencyRegistry() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currency.id", "coins");
        config.set("currency.name-singular", "Coin");
        config.set("currency.name-plural", "Coins");
        config.set("currency.decimal-digits", 3);
        config.set("currency.starting-balance", 1.234);
        config.set("currency.max-balance", 999.999);

        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(config);

        assertEquals("coins", snapshot.currencyId());
        assertEquals("Coin", snapshot.currencySingular());
        assertEquals("Coins", snapshot.currencyPlural());
        assertEquals(3, snapshot.fractionalDigits());
        assertEquals(new BigDecimal("1.234"), snapshot.startingBalance());
        assertEquals(new BigDecimal("999.999"), snapshot.maxBalance());
        assertEquals(1, snapshot.currencies().size());
        assertEquals("coins", snapshot.currencies().defaultCurrencyId());
        assertEquals("coins", snapshot.defaultCurrency().id());
    }

    @Test
    void multiCurrencyCatalogUsesConfiguredDefaultCurrency() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "gems");
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.openeco.starting-balance", 0.0);
        config.set("currencies.definitions.openeco.max-balance", -1.0);
        config.set("currencies.definitions.gems.name-singular", "Gem");
        config.set("currencies.definitions.gems.name-plural", "Gems");
        config.set("currencies.definitions.gems.decimal-digits", 0);
        config.set("currencies.definitions.gems.starting-balance", 5.0);
        config.set("currencies.definitions.gems.max-balance", 5000.0);
        config.set("pay.min-amount", 1.0);

        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(config);

        assertEquals("gems", snapshot.currencyId());
        assertEquals("Gem", snapshot.currencySingular());
        assertEquals("Gems", snapshot.currencyPlural());
        assertEquals(0, snapshot.fractionalDigits());
        assertEquals(new BigDecimal("5"), snapshot.startingBalance());
        assertEquals(new BigDecimal("5000"), snapshot.maxBalance());
        assertEquals(2, snapshot.currencies().size());
        assertTrue(snapshot.currencies().has("openeco"));
        assertTrue(snapshot.currencies().has("GEMS"));
        assertNotNull(snapshot.currencies().get("openeco"));
    }

    @Test
    void nonPositiveHistoryRetentionIsNormalizedToKeepForever() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("history.retention-days", 0);

        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(config);

        assertEquals(-1, snapshot.historyRetentionDays());
    }

    @Test
    void positiveHistoryRetentionIsPreserved() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("history.retention-days", 7);

        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(config);

        assertEquals(7, snapshot.historyRetentionDays());
        assertTrue(snapshot.historyRetentionDays() > 0);
    }

    @Test
    void missingDefaultCurrencyInCatalogFailsFast() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.definitions.coins.name-singular", "Coin");
        config.set("currencies.definitions.coins.name-plural", "Coins");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(config));

        assertTrue(error.getMessage().contains("currencies.default"));
    }

    /**
     * Currency ids end up in DDL defaults and YAML paths, so characters that could break either
     * must be rejected at startup instead of corrupting the schema or the config.
     */
    @Test
    void currencyIdsWithUnsupportedCharactersAreRejected() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "bad id");
        config.set("currencies.definitions.bad id.name-singular", "Bad");
        config.set("currencies.definitions.bad id.name-plural", "Bads");
        config.set("currencies.definitions.bad id.decimal-digits", 2);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(config));
        assertTrue(error.getMessage().contains("bad id"), () -> "message=" + error.getMessage());
    }

    @Test
    void duplicateCurrencyIdsIgnoringCaseAreRejected() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "coins");
        config.set("currencies.definitions.coins.name-singular", "Coin");
        config.set("currencies.definitions.coins.name-plural", "Coins");
        config.set("currencies.definitions.Coins.name-singular", "Alt Coin");
        config.set("currencies.definitions.Coins.name-plural", "Alt Coins");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(config));

        assertTrue(error.getMessage().contains("Duplicate currency id"));
    }

    @Test
    void currencyFormattingSupportsPatternsGroupingAndCustomSeparators() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "euro");
        config.set("currencies.definitions.euro.name-singular", "Euro");
        config.set("currencies.definitions.euro.name-plural", "Euros");
        config.set("currencies.definitions.euro.decimal-digits", 2);
        config.set("currencies.definitions.euro.format", "<amount> <name> [<currency>]");
        config.set("currencies.definitions.euro.grouping", true);
        config.set("currencies.definitions.euro.decimal-separator", ",");
        config.set("currencies.definitions.euro.grouping-separator", ".");

        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(config);

        assertEquals("1.234.567,89 Euros [euro]",
                snapshot.defaultCurrency().format(new BigDecimal("1234567.89")));
        assertEquals("1,00 Euro [euro]",
                snapshot.defaultCurrency().format(BigDecimal.ONE));
    }

    @Test
    void invalidCurrencyFormatIsRejectedWithItsConfigPath() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "coins");
        config.set("currencies.definitions.coins.name-singular", "Coin");
        config.set("currencies.definitions.coins.name-plural", "Coins");
        config.set("currencies.definitions.coins.format", "Coins only");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(config));

        assertTrue(error.getMessage().contains("currencies.definitions.coins.format"));
    }

    @Test
    void invalidPageSizeIsRejectedWithItsConfigPath() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("baltop.page-size", 0);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(config));

        assertTrue(error.getMessage().contains("baltop.page-size"));
    }

    @Test
    void perCurrencyPayRulesOverrideGlobalCaseInsensitivelyAndZeroDisables() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "openeco");
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.gems.name-singular", "Gem");
        config.set("currencies.definitions.gems.name-plural", "Gems");
        config.set("currencies.definitions.gems.decimal-digits", 0);
        config.set("currencies.definitions.tokens.name-singular", "Token");
        config.set("currencies.definitions.tokens.name-plural", "Tokens");
        config.set("currencies.definitions.tokens.decimal-digits", 2);
        config.set("pay.min-amount", 0.50);
        config.set("pay.confirm-above", 100.0);
        config.set("pay.per-currency.GEMS.min-amount", 1);
        config.set("pay.per-currency.GEMS.confirm-above", 10);
        config.set("pay.per-currency.tokens.min-amount", 0);
        config.set("pay.per-currency.tokens.confirm-above", 0);

        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(config);

        assertEquals(0, new BigDecimal("0.50").compareTo(snapshot.payMinAmount("openeco")));
        assertEquals(0, new BigDecimal("100").compareTo(snapshot.payConfirmAbove("openeco")));
        assertEquals(0, new BigDecimal("1").compareTo(snapshot.payMinAmount("gems")));
        assertEquals(0, new BigDecimal("10").compareTo(snapshot.payConfirmAbove("GEMS")));
        assertEquals(null, snapshot.payMinAmount("tokens"));
        assertEquals(null, snapshot.payConfirmAbove("tokens"));
    }

    @Test
    void invalidPerCurrencyPayRulesAreRejected() {
        YamlConfiguration unknownCurrency = multiCurrencyPayConfig();
        unknownCurrency.set("pay.per-currency.missing.min-amount", 1);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(unknownCurrency)).getMessage().contains("missing"));

        YamlConfiguration unknownOption = multiCurrencyPayConfig();
        unknownOption.set("pay.per-currency.gems.tax-percent-typo", 5);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(unknownOption)).getMessage().contains("tax-percent"));

        YamlConfiguration duplicateCase = multiCurrencyPayConfig();
        duplicateCase.set("pay.per-currency.gems.min-amount", 1);
        duplicateCase.set("pay.per-currency.GEMS.min-amount", 2);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(duplicateCase)).getMessage().contains("Duplicate"));

        YamlConfiguration negative = multiCurrencyPayConfig();
        negative.set("pay.per-currency.gems.min-amount", -1);
        assertThrows(IllegalArgumentException.class, () -> EconomyConfigSnapshot.from(negative));

        YamlConfiguration nan = multiCurrencyPayConfig();
        nan.set("pay.per-currency.gems.confirm-above", Double.NaN);
        assertThrows(IllegalArgumentException.class, () -> EconomyConfigSnapshot.from(nan));

        YamlConfiguration inf = multiCurrencyPayConfig();
        inf.set("pay.per-currency.gems.min-amount", Double.POSITIVE_INFINITY);
        assertThrows(IllegalArgumentException.class, () -> EconomyConfigSnapshot.from(inf));

        YamlConfiguration text = multiCurrencyPayConfig();
        text.set("pay.per-currency.gems.min-amount", "ten");
        assertThrows(IllegalArgumentException.class, () -> EconomyConfigSnapshot.from(text));
    }

    private static YamlConfiguration multiCurrencyPayConfig() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("currencies.default", "openeco");
        config.set("currencies.definitions.openeco.name-singular", "Dollar");
        config.set("currencies.definitions.openeco.name-plural", "Dollars");
        config.set("currencies.definitions.openeco.decimal-digits", 2);
        config.set("currencies.definitions.gems.name-singular", "Gem");
        config.set("currencies.definitions.gems.name-plural", "Gems");
        config.set("currencies.definitions.gems.decimal-digits", 0);
        return config;
    }

    @Test
    void payReceivedSoundIsDisabledByDefault() {
        EconomyConfigSnapshot snapshot = EconomyConfigSnapshot.from(new YamlConfiguration());

        assertFalse(snapshot.payReceivedSound().enabled());
        assertEquals("minecraft:entity.experience_orb.pickup", snapshot.payReceivedSound().key().asString());
        assertEquals(1.0F, snapshot.payReceivedSound().volume());
        assertEquals(1.2F, snapshot.payReceivedSound().pitch());
    }

    @Test
    void payReceivedSoundReadsConfiguredValues() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("notifications.pay-received.sound.enabled", true);
        config.set("notifications.pay-received.sound.key", "Minecraft:Block.Note_Block.Bell");
        config.set("notifications.pay-received.sound.volume", 0.5);
        config.set("notifications.pay-received.sound.pitch", 2.0);

        NotificationSound sound = EconomyConfigSnapshot.from(config).payReceivedSound();

        assertTrue(sound.enabled());
        assertEquals("minecraft:block.note_block.bell", sound.key().asString());
        assertEquals(0.5F, sound.volume());
        assertEquals(2.0F, sound.pitch());
    }

    @Test
    void payReceivedSoundRejectsInvalidValues() {
        for (String[] bad : new String[][] {
                {"key", "not a valid key!"},
                {"volume", "-1"},
                {"pitch", "0.1"},
                {"pitch", "2.5"}}) {
            YamlConfiguration config = new YamlConfiguration();
            config.set("notifications.pay-received.sound." + bad[0],
                    bad[0].equals("key") ? bad[1] : Double.valueOf(bad[1]));
            assertThrows(IllegalArgumentException.class, () -> EconomyConfigSnapshot.from(config), bad[0]);
        }
    }

    @Test
    void paySentSoundIsDisabledByDefaultAndReadsConfiguredValues() {
        assertFalse(EconomyConfigSnapshot.from(new YamlConfiguration()).paySentSound().enabled());

        YamlConfiguration config = new YamlConfiguration();
        config.set("notifications.pay-sent.sound.enabled", true);
        config.set("notifications.pay-sent.sound.key", "minecraft:entity.player.levelup");
        config.set("notifications.pay-sent.sound.volume", 0.25);
        config.set("notifications.pay-sent.sound.pitch", 0.5);

        NotificationSound sound = EconomyConfigSnapshot.from(config).paySentSound();

        assertTrue(sound.enabled());
        assertEquals("minecraft:entity.player.levelup", sound.key().asString());
        assertEquals(0.25F, sound.volume());
        assertEquals(0.5F, sound.pitch());
    }

    @Test
    void paySentSoundRejectsInvalidValuesAndNamesTheSetting() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("notifications.pay-sent.sound.pitch", 3.0);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> EconomyConfigSnapshot.from(config));

        assertTrue(error.getMessage().contains("notifications.pay-sent.sound"));
    }
}
