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

import net.kyori.adventure.text.Component;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UiRouterTest {

    private static final Logger LOGGER = Logger.getLogger("ui-router-test");

    private static final BalancePanel PANEL = new BalancePanel(
            Component.text("title"), Component.text("body"),
            List.of(), new NavButton(Component.text("Close"), null));

    @Test
    void disabledSettingFallsBackToChatEvenWithPresenter() {
        RecordingDialogPresenter recorder = new RecordingDialogPresenter();
        UiRouter router = new UiRouter(LOGGER, new UiSettings(false, true), recorder);

        assertFalse(router.showBalance(null, PANEL));
        assertTrue(recorder.balances.isEmpty());
    }

    @Test
    void missingPresenterFallsBackToChat() {
        UiRouter router = new UiRouter(LOGGER, new UiSettings(true, true), null);

        assertFalse(router.showBalance(null, PANEL));
    }

    @Test
    void successfulShowReturnsTrue() {
        RecordingDialogPresenter recorder = new RecordingDialogPresenter();
        UiRouter router = new UiRouter(LOGGER, new UiSettings(true, true), recorder);

        assertTrue(router.showBalance(null, PANEL));
        assertEquals(1, recorder.balances.size());
    }

    @Test
    void throwingPresenterFallsBackToChatWithoutPropagating() {
        DialogPresenter broken = new DialogPresenter() {
            @Override
            public void showBalance(Player player, BalancePanel panel, UiSettings settings) {
                throw new IllegalStateException("boom");
            }

            @Override
            public void showPaged(Player player, PagedPanel panel, UiSettings settings) {
                throw new IllegalStateException("boom");
            }

            @Override
            public void showPayConfirmation(Player player, PayConfirmPanel panel, UiSettings settings) {
                throw new IllegalStateException("boom");
            }
        };
        UiRouter router = new UiRouter(LOGGER, new UiSettings(true, true), broken);

        assertFalse(router.showBalance(null, PANEL));
        assertFalse(router.showBalance(null, PANEL));
    }

    @Test
    void reloadAppliesNewSettings() {
        RecordingDialogPresenter recorder = new RecordingDialogPresenter();
        UiRouter router = new UiRouter(LOGGER, new UiSettings(true, true), recorder);

        YamlConfiguration disabled = new YamlConfiguration();
        disabled.set("ui.dialogs.enabled", false);
        router.reload(disabled);

        assertFalse(router.settings().dialogsEnabled());
        assertFalse(router.showBalance(null, PANEL));
    }

    @Test
    void disabledMenuFallsBackToChatForThatSurfaceOnly() {
        RecordingDialogPresenter recorder = new RecordingDialogPresenter();
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.menus.balance", false);
        UiSettings settings = UiSettings.from(config);
        UiRouter router = new UiRouter(LOGGER, settings, recorder);

        PagedPanel paged = new PagedPanel(Component.text("title"), List.of(Component.text("row")),
                1, 1, null, null, null);

        assertFalse(router.showBalance(null, PANEL));
        assertTrue(router.showBalTop(null, paged));
        assertTrue(router.showHistory(null, paged));
        assertTrue(recorder.balances.isEmpty());
        assertEquals(2, recorder.paged.size());
    }

    @Test
    void disabledBaltopAndHistoryMenusFallBackSeparately() {
        RecordingDialogPresenter recorder = new RecordingDialogPresenter();
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.menus.baltop", false);
        config.set("ui.dialogs.menus.history", false);
        UiRouter router = new UiRouter(LOGGER, UiSettings.from(config), recorder);

        PagedPanel paged = new PagedPanel(Component.text("title"), List.of(Component.text("row")),
                1, 1, null, null, null);

        assertFalse(router.showBalTop(null, paged));
        assertFalse(router.showHistory(null, paged));
        assertTrue(recorder.paged.isEmpty());
    }
}
