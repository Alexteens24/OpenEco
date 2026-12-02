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

import org.bukkit.configuration.file.FileConfiguration;

/**
 * Player-facing UI settings from the {@code ui} config section.
 *
 * <p>Deliberately tolerant: a malformed value falls back to the default instead of
 * rejecting the reload, because a typo here must never disable an economy plugin.
 */
public record UiSettings(boolean dialogsEnabled,
                         boolean balanceDialogs,
                         boolean baltopDialogs,
                         boolean historyDialogs,
                         boolean payDialogs,
                         boolean clickablePagination,
                         int buttonWidth,
                         int buttonColumns,
                         boolean canCloseWithEscape,
                         boolean closeButton,
                         boolean balanceShortcuts) {

    public static final int DEFAULT_BUTTON_WIDTH = 100;
    public static final int MIN_BUTTON_WIDTH = 1;
    public static final int MAX_BUTTON_WIDTH = 1024;
    public static final int DEFAULT_BUTTON_COLUMNS = 2;
    public static final int MIN_BUTTON_COLUMNS = 1;
    public static final int MAX_BUTTON_COLUMNS = 9;

    /** All defaults except the two historic toggles; keeps older call sites source-compatible. */
    public UiSettings(boolean dialogsEnabled, boolean clickablePagination) {
        this(dialogsEnabled, true, true, true, true, clickablePagination,
                DEFAULT_BUTTON_WIDTH, DEFAULT_BUTTON_COLUMNS, true, true, true);
    }

    public static UiSettings from(FileConfiguration config) {
        return new UiSettings(
                config.getBoolean("ui.dialogs.enabled", true),
                config.getBoolean("ui.dialogs.menus.balance", true),
                config.getBoolean("ui.dialogs.menus.baltop", true),
                config.getBoolean("ui.dialogs.menus.history", true),
                config.getBoolean("ui.dialogs.menus.pay", true),
                config.getBoolean("ui.chat.clickable-pagination", true),
                clamp(config.getInt("ui.dialogs.button-width", DEFAULT_BUTTON_WIDTH),
                        MIN_BUTTON_WIDTH, MAX_BUTTON_WIDTH),
                clamp(config.getInt("ui.dialogs.button-columns", DEFAULT_BUTTON_COLUMNS),
                        MIN_BUTTON_COLUMNS, MAX_BUTTON_COLUMNS),
                config.getBoolean("ui.dialogs.can-close-with-escape", true),
                config.getBoolean("ui.dialogs.close-button", true),
                config.getBoolean("ui.dialogs.balance-shortcuts", true));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
