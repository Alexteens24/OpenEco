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

package dev.alexisbinh.openeco;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigMigratorTest {

    /**
     * {@code accounts.load-strategy} predates {@code account-loading.mode} and uses the same
     * eager/lazy vocabulary. Deleting it instead of migrating the value silently reverted
     * operators who chose lazy mode back to eager after an upgrade.
     */
    @Test
    void migratesLegacyAccountLoadStrategyValue() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("accounts.load-strategy", "lazy");
        current.set("pay.cooldown-seconds", 12);

        YamlConfiguration migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertEquals("lazy", migrated.getString("account-loading.mode"));
        assertFalse(migrated.contains("accounts.load-strategy"));
        assertFalse(migrated.isConfigurationSection("accounts"));
        assertEquals(12, migrated.getInt("pay.cooldown-seconds"));
    }

    /** A value already present in the new key must win over the legacy one. */
    @Test
    void existingAccountLoadingModeIsNotOverwrittenByLegacyStrategy() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("accounts.load-strategy", "lazy");
        current.set("account-loading.mode", "eager");

        YamlConfiguration migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertEquals("eager", migrated.getString("account-loading.mode"));
        assertFalse(migrated.contains("accounts.load-strategy"));
    }

    @Test
    void rewritesLegacyCurrencyBlockInTemplateOrder() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("currency.id", "coins");
        current.set("currency.name-singular", "Coin");
        current.set("currency.name-plural", "Coins");
        current.set("currency.decimal-digits", 3);
        current.set("currency.starting-balance", 1.234);
        current.set("currency.max-balance", 999.999);
        current.set("custom.feature.enabled", true);

        YamlConfiguration defaults = loadBundledDefaultConfig();
        YamlConfiguration migrated = ConfigMigrator.rewrite(current, defaults);
        String yaml = migrated.saveToString();
        int currenciesIndex = yaml.indexOf("currencies:");
        int storageIndex = yaml.indexOf("storage:");
        int persistenceIndex = yaml.indexOf("persistence:");
        int payIndex = yaml.indexOf("pay:");
        int baltopIndex = yaml.indexOf("baltop:");
        int historyIndex = yaml.indexOf("history:");
        int crossServerIndex = yaml.indexOf("\ncross-server:");

        assertFalse(yaml.contains("\ncurrency:"), yaml);
        assertTrue(currenciesIndex >= 0, yaml);
        assertTrue(storageIndex >= 0, yaml);
        assertTrue(persistenceIndex >= 0, yaml);
        assertTrue(payIndex >= 0, yaml);
        assertTrue(baltopIndex >= 0, yaml);
        assertTrue(historyIndex >= 0, yaml);
        assertTrue(crossServerIndex >= 0, yaml);
        assertTrue(currenciesIndex < storageIndex,
            () -> "currencies=" + currenciesIndex + " storage=" + storageIndex + "\n" + yaml);
        assertTrue(storageIndex < persistenceIndex,
            () -> "storage=" + storageIndex + " persistence=" + persistenceIndex + "\n" + yaml);
        assertTrue(persistenceIndex < payIndex,
            () -> "persistence=" + persistenceIndex + " pay=" + payIndex + "\n" + yaml);
        assertTrue(payIndex < baltopIndex,
            () -> "pay=" + payIndex + " baltop=" + baltopIndex + "\n" + yaml);
        assertTrue(baltopIndex < historyIndex,
            () -> "baltop=" + baltopIndex + " history=" + historyIndex + "\n" + yaml);
        assertTrue(historyIndex < crossServerIndex,
            () -> "history=" + historyIndex + " crossServer=" + crossServerIndex + "\n" + yaml);
        assertTrue(yaml.contains("default: coins"));
        assertTrue(migrated.getBoolean("custom.feature.enabled"));
        assertTrue(yaml.contains("custom:"), yaml);
        assertTrue(yaml.contains("  coins:"));
    }

    @Test
    void migratesRenamedIntervalsWithoutOverwritingNewValues() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("autosave-interval", 45);
        current.set("baltop.cache-ttl-seconds", 60);

        YamlConfiguration migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertEquals(45, migrated.getLong("persistence.autosave-interval-seconds"));
        assertEquals(60, migrated.getLong("baltop.refresh-interval-seconds"));
        assertFalse(migrated.contains("autosave-interval"));
        assertFalse(migrated.contains("baltop.cache-ttl-seconds"));

        current.set("persistence.autosave-interval-seconds", 90);
        current.set("baltop.refresh-interval-seconds", 120);
        migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertEquals(90, migrated.getLong("persistence.autosave-interval-seconds"));
        assertEquals(120, migrated.getLong("baltop.refresh-interval-seconds"));
    }

    @Test
    void migratesExperimentalAccountCacheSettings() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("account-cache.mode", "lazy");
        current.set("account-cache.enabled", false);
        current.set("account-cache.maximum-size", 1234);
        current.set("account-cache.expire-after-access-minutes", 7);

        YamlConfiguration migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertEquals("lazy", migrated.getString("account-loading.mode"));
        assertFalse(migrated.getBoolean("account-loading.lazy.cache.enabled"));
        assertEquals(1234, migrated.getInt("account-loading.lazy.cache.maximum-size"));
        assertEquals(7, migrated.getLong("account-loading.lazy.cache.expire-after-access-minutes"));
        assertFalse(migrated.contains("account-cache"));
    }

    @Test
    void keepsCustomCurrenciesInsideTheCurrenciesSection() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("currencies.default", "gems");
        current.set("currencies.definitions.gems.name-singular", "Gem");
        current.set("currencies.definitions.gems.name-plural", "Gems");
        current.set("currencies.definitions.gems.decimal-digits", 0);
        current.set("currencies.definitions.gems.starting-balance", 5.0);
        current.set("currencies.definitions.gems.max-balance", 5000.0);
        current.set("custom.feature.enabled", true);

        YamlConfiguration defaults = loadBundledDefaultConfig();
        YamlConfiguration migrated = ConfigMigrator.rewrite(current, defaults);
        String yaml = migrated.saveToString();
        int gemsIndex = yaml.indexOf("gems:");
        int storageIndex = yaml.indexOf("storage:");

        assertEquals("gems", migrated.getString("currencies.default"));
        assertEquals("Gem", migrated.getString("currencies.definitions.gems.name-singular"));
        assertEquals("Gems", migrated.getString("currencies.definitions.gems.name-plural"));
        assertFalse(migrated.contains("accounts.load-strategy"));
        assertFalse(migrated.contains("currencies.definitions.openeco"),
            () -> "Non-empty custom currencies must not resurrect default openeco definition\n" + yaml);
        assertTrue(gemsIndex >= 0, yaml);
        assertTrue(storageIndex >= 0, yaml);
        assertTrue(gemsIndex < storageIndex,
            () -> "gems=" + gemsIndex + " storage=" + storageIndex + "\n" + yaml);
        assertTrue(migrated.getBoolean("custom.feature.enabled"));
        assertTrue(yaml.contains("custom:"), yaml);
    }

    @Test
    void backfillsUiSettingsAndDialogMessagesIntoExistingConfig() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("history.retention-days", 5);

        YamlConfiguration migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertTrue(migrated.getBoolean("ui.dialogs.enabled"));
        assertTrue(migrated.getBoolean("ui.chat.clickable-pagination"));
        assertEquals(5, migrated.getInt("history.retention-days"));
        assertTrue(migrated.contains("messages.dialog-close"), migrated.saveToString());
        assertTrue(migrated.contains("messages.baltop-nav"), migrated.saveToString());
        assertTrue(migrated.getComments("ui.dialogs.enabled").stream()
                        .anyMatch(line -> line.contains("Paper dialog menus")),
                () -> "bundled ui comments missing: " + migrated.getComments("ui.dialogs.enabled"));
    }

    @Test
    void keepsOperatorUiOverridesOnUpgrade() {
        YamlConfiguration current = new YamlConfiguration();
        current.set("ui.dialogs.enabled", false);

        YamlConfiguration migrated = ConfigMigrator.rewrite(current, loadBundledDefaultConfig());

        assertFalse(migrated.getBoolean("ui.dialogs.enabled"));
        assertTrue(migrated.getBoolean("ui.chat.clickable-pagination"));
    }

    @Test
    void doesNotResurrectIntentionallyDeletedCurrenciesOrMessagesAcrossRestarts() {
        YamlConfiguration defaults = loadBundledDefaultConfig();

        // Simulate an already-installed / already-migrated config.yml
        YamlConfiguration installed = loadBundledDefaultConfig();
        installed.set("currencies.default", "gems");
        installed.set("currencies.definitions.gems.name-singular", "Gem");
        installed.set("currencies.definitions.gems.name-plural", "Gems");
        installed.set("currencies.definitions.gems.decimal-digits", 0);
        installed.set("currencies.definitions.gems.starting-balance", 5.0);
        installed.set("currencies.definitions.gems.max-balance", 5000.0);
        installed.set("currencies.definitions.openeco", null);
        installed.set("messages.account-name-conflict", null);

        java.util.Set<String> before = ConfigMigrator.keyPaths(installed);
        YamlConfiguration afterRestart = ConfigMigrator.rewrite(installed, defaults);

        assertFalse(afterRestart.contains("currencies.definitions.openeco"),
                "Deleted starter currency must stay deleted across restarts");
        assertFalse(afterRestart.contains("messages.account-name-conflict"),
                "Deleted optional keys must stay deleted on the same schema version");
        assertEquals(before, ConfigMigrator.keyPaths(afterRestart),
                "Unchanged schema restart must not mark config.yml dirty for rewrite");
    }

    @Test
    void upgradingSchemaVersionAddsNewDefaultsWithoutResurrectingDeletedStarterCurrency() {
        YamlConfiguration current = loadBundledDefaultConfig();
        current.set("currencies.default", "gems");
        current.set("currencies.definitions.gems.name-singular", "Gem");
        current.set("currencies.definitions.gems.name-plural", "Gems");
        current.set("currencies.definitions.gems.decimal-digits", 0);
        current.set("currencies.definitions.gems.starting-balance", 5.0);
        current.set("currencies.definitions.gems.max-balance", 5000.0);
        current.set("currencies.definitions.openeco", null);

        YamlConfiguration upgradedTemplate = loadBundledDefaultConfig();
        int nextVersion = current.getInt("config-version") + 1;
        upgradedTemplate.set("config-version", nextVersion);
        upgradedTemplate.set("experimental.new-setting", true);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(current, upgradedTemplate);

        assertEquals(nextVersion, upgraded.getInt("config-version"));
        assertTrue(upgraded.getBoolean("experimental.new-setting"));
        assertFalse(upgraded.contains("currencies.definitions.openeco"),
                "Upgrading schema version must not resurrect previously deleted starter currency");
    }

    @Test
    void upgradingFromConfigVersion1AddsNumberFormatAndShortFormatDefaults() {
        YamlConfiguration v1 = loadBundledDefaultConfig();
        v1.set("config-version", 1);
        v1.set("number-format", null);
        v1.set("baltop.short-format", null);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(v1, loadBundledDefaultConfig());

        assertEquals(7, upgraded.getInt("config-version"));
        assertEquals(1000, upgraded.getInt("number-format.suffixes.k"));
        assertEquals(1, upgraded.getInt("number-format.short-decimal-digits"));
        assertFalse(upgraded.getBoolean("baltop.short-format"));
        assertEquals("handoff", upgraded.getString("cross-server.write-mode"));
        assertEquals(2, upgraded.getInt("cross-server.refresh-interval-seconds"));
        assertTrue(upgraded.getBoolean("commands.paytoggle.enabled"));
        assertTrue(upgraded.contains("messages.pay-receiver-blocked"));
    }

    @Test
    void upgradingFromConfigVersion2AddsCrossServerWriteModeDefault() {
        YamlConfiguration v2 = loadBundledDefaultConfig();
        v2.set("config-version", 2);
        v2.set("cross-server.write-mode", null);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(v2, loadBundledDefaultConfig());

        assertEquals(7, upgraded.getInt("config-version"));
        assertEquals("handoff", upgraded.getString("cross-server.write-mode"));
        assertEquals(2, upgraded.getInt("cross-server.refresh-interval-seconds"));
        assertTrue(upgraded.getBoolean("commands.paytoggle.enabled"));
    }

    @Test
    void upgradingFromConfigVersion4AddsPayReceivedSoundDefaults() {
        YamlConfiguration v4 = loadBundledDefaultConfig();
        v4.set("config-version", 4);
        v4.set("notifications.pay-received", null);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(v4, loadBundledDefaultConfig());

        assertEquals(7, upgraded.getInt("config-version"));
        assertFalse(upgraded.getBoolean("notifications.pay-received.sound.enabled"));
        assertEquals("entity.experience_orb.pickup", upgraded.getString("notifications.pay-received.sound.key"));
        assertEquals(1.0, upgraded.getDouble("notifications.pay-received.sound.volume"));
        assertEquals(1.2, upgraded.getDouble("notifications.pay-received.sound.pitch"));
    }

    @Test
    void upgradingFromConfigVersion6AddsCrossServerPayReceivedDefault() {
        YamlConfiguration v6 = loadBundledDefaultConfig();
        v6.set("config-version", 6);
        v6.set("notifications.pay-received.cross-server", null);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(v6, loadBundledDefaultConfig());

        assertEquals(7, upgraded.getInt("config-version"));
        assertTrue(upgraded.contains("notifications.pay-received.cross-server"));
        assertFalse(upgraded.getBoolean("notifications.pay-received.cross-server"));
    }

    @Test
    void upgradingFromConfigVersion5AddsPaySentSoundDefaults() {
        YamlConfiguration v5 = loadBundledDefaultConfig();
        v5.set("config-version", 5);
        v5.set("notifications.pay-sent", null);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(v5, loadBundledDefaultConfig());

        assertEquals(7, upgraded.getInt("config-version"));
        assertFalse(upgraded.getBoolean("notifications.pay-sent.sound.enabled"));
        assertEquals("block.note_block.chime", upgraded.getString("notifications.pay-sent.sound.key"));
        assertEquals(1.0, upgraded.getDouble("notifications.pay-sent.sound.volume"));
        assertEquals(1.0, upgraded.getDouble("notifications.pay-sent.sound.pitch"));
    }

    @Test
    void upgradingFromConfigVersion3AddsPayToggleDefaults() {
        YamlConfiguration v3 = loadBundledDefaultConfig();
        v3.set("config-version", 3);
        v3.set("commands.paytoggle", null);
        v3.set("messages.pay-receiver-blocked", null);
        v3.set("messages.paytoggle-usage", null);
        v3.set("messages.paytoggle-enabled", null);
        v3.set("messages.paytoggle-disabled", null);
        v3.set("messages.eco-info-accepting-pay", null);
        v3.set("cross-server.refresh-interval-seconds", null);

        YamlConfiguration upgraded = ConfigMigrator.rewrite(v3, loadBundledDefaultConfig());

        assertEquals(7, upgraded.getInt("config-version"));
        assertEquals(2, upgraded.getInt("cross-server.refresh-interval-seconds"));
        assertTrue(upgraded.getBoolean("commands.paytoggle.enabled"));
        assertEquals("paytoggle", upgraded.getString("commands.paytoggle.name"));
        assertTrue(upgraded.contains("messages.pay-receiver-blocked"));
        assertTrue(upgraded.contains("messages.paytoggle-usage"));
        assertTrue(upgraded.contains("messages.paytoggle-enabled"));
        assertTrue(upgraded.contains("messages.paytoggle-disabled"));
        assertTrue(upgraded.contains("messages.eco-info-accepting-pay"));
    }

    private static YamlConfiguration loadBundledDefaultConfig() {
        try (InputStream input = Objects.requireNonNull(
                ConfigMigratorTest.class.getClassLoader().getResourceAsStream("config.yml"),
                "Bundled config.yml is missing");
             InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return YamlConfiguration.loadConfiguration(reader);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load bundled config.yml", e);
        }
    }
}
