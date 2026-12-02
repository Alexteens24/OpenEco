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

package dev.alexisbinh.openeco.ui;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UiSettingsTest {

    @Test
    void defaultsToEnabledWhenSectionIsMissing() {
        UiSettings settings = UiSettings.from(new YamlConfiguration());

        assertTrue(settings.dialogsEnabled());
        assertTrue(settings.balanceDialogs());
        assertTrue(settings.baltopDialogs());
        assertTrue(settings.historyDialogs());
        assertTrue(settings.payDialogs());
        assertTrue(settings.clickablePagination());
        assertTrue(settings.canCloseWithEscape());
        assertTrue(settings.closeButton());
        assertTrue(settings.balanceShortcuts());
        assertEquals(UiSettings.DEFAULT_BUTTON_WIDTH, settings.buttonWidth());
        assertEquals(UiSettings.DEFAULT_BUTTON_COLUMNS, settings.buttonColumns());
    }

    @Test
    void readsExplicitOverrides() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.enabled", false);
        config.set("ui.dialogs.menus.balance", false);
        config.set("ui.dialogs.menus.baltop", false);
        config.set("ui.dialogs.menus.history", false);
        config.set("ui.dialogs.menus.pay", false);
        config.set("ui.chat.clickable-pagination", false);
        config.set("ui.dialogs.button-width", 64);
        config.set("ui.dialogs.button-columns", 3);
        config.set("ui.dialogs.can-close-with-escape", false);
        config.set("ui.dialogs.close-button", false);
        config.set("ui.dialogs.balance-shortcuts", false);

        UiSettings settings = UiSettings.from(config);

        assertFalse(settings.dialogsEnabled());
        assertFalse(settings.balanceDialogs());
        assertFalse(settings.baltopDialogs());
        assertFalse(settings.historyDialogs());
        assertFalse(settings.payDialogs());
        assertFalse(settings.clickablePagination());
        assertFalse(settings.canCloseWithEscape());
        assertFalse(settings.closeButton());
        assertFalse(settings.balanceShortcuts());
        assertEquals(64, settings.buttonWidth());
        assertEquals(3, settings.buttonColumns());
    }

    @Test
    void malformedValuesFallBackToDefaults() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.enabled", "not-a-boolean");
        config.set("ui.dialogs.menus.pay", "not-a-boolean");
        config.set("ui.chat.clickable-pagination", 42);
        config.set("ui.dialogs.button-width", "wide");

        UiSettings settings = UiSettings.from(config);

        assertTrue(settings.dialogsEnabled());
        assertTrue(settings.payDialogs());
        assertTrue(settings.clickablePagination());
        assertEquals(UiSettings.DEFAULT_BUTTON_WIDTH, settings.buttonWidth());
    }

    @Test
    void buttonWidthAndColumnsAreClamped() {
        YamlConfiguration tooSmall = new YamlConfiguration();
        tooSmall.set("ui.dialogs.button-width", -5);
        tooSmall.set("ui.dialogs.button-columns", 0);

        UiSettings low = UiSettings.from(tooSmall);
        assertEquals(UiSettings.MIN_BUTTON_WIDTH, low.buttonWidth());
        assertEquals(UiSettings.MIN_BUTTON_COLUMNS, low.buttonColumns());

        YamlConfiguration tooLarge = new YamlConfiguration();
        tooLarge.set("ui.dialogs.button-width", 99999);
        tooLarge.set("ui.dialogs.button-columns", 100);

        UiSettings high = UiSettings.from(tooLarge);
        assertEquals(UiSettings.MAX_BUTTON_WIDTH, high.buttonWidth());
        assertEquals(UiSettings.MAX_BUTTON_COLUMNS, high.buttonColumns());
    }
}
