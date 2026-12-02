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
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Routes player-facing panels to dialogs when possible and reports whether the
 * caller should fall back to chat.
 *
 * <p>Every {@code show*} returns {@code false} when dialogs are disabled, the
 * server lacks the Dialog API, or the presenter failed — callers then keep
 * their existing chat output. Must be called from the player's owning thread
 * (command execution or the existing reply schedulers).
 */
public final class UiRouter {

    private final Logger logger;
    private final @Nullable DialogPresenter presenter;
    private final AtomicBoolean failureLogged = new AtomicBoolean();
    private volatile UiSettings settings;

    public UiRouter(Logger logger, UiSettings settings, @Nullable DialogPresenter presenter) {
        this.logger = logger;
        this.settings = settings;
        this.presenter = presenter;
    }

    public UiSettings settings() {
        return settings;
    }

    /** Applies {@code ui.*} changes from a reloaded configuration. */
    public void reload(FileConfiguration config) {
        settings = UiSettings.from(config);
    }

    public boolean showBalance(Player player, BalancePanel panel) {
        UiSettings current = settings;
        return show(current, current.balanceDialogs(),
                dialog -> dialog.showBalance(player, panel, current));
    }

    public boolean showBalTop(Player player, PagedPanel panel) {
        UiSettings current = settings;
        return show(current, current.baltopDialogs(),
                dialog -> dialog.showPaged(player, panel, current));
    }

    public boolean showHistory(Player player, PagedPanel panel) {
        UiSettings current = settings;
        return show(current, current.historyDialogs(),
                dialog -> dialog.showPaged(player, panel, current));
    }

    public boolean showPayConfirmation(Player player, PayConfirmPanel panel) {
        UiSettings current = settings;
        return show(current, current.payDialogs(),
                dialog -> dialog.showPayConfirmation(player, panel, current));
    }

    private boolean show(UiSettings current, boolean menuEnabled, Consumer<DialogPresenter> action) {
        DialogPresenter active = presenter;
        if (active == null || !current.dialogsEnabled() || !menuEnabled) {
            return false;
        }
        try {
            action.accept(active);
            return true;
        } catch (RuntimeException | LinkageError e) {
            if (failureLogged.compareAndSet(false, true)) {
                logger.warning("Failed to open a dialog; falling back to chat: " + e);
            }
            return false;
        }
    }
}
