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

import org.bukkit.entity.Player;

/**
 * Renders panels. Kept free of Paper dialog types so the interface itself can be
 * referenced on servers that do not ship the Dialog API.
 */
public interface DialogPresenter {

    void showBalance(Player player, BalancePanel panel, UiSettings settings);

    void showPaged(Player player, PagedPanel panel, UiSettings settings);

    void showPayConfirmation(Player player, PayConfirmPanel panel, UiSettings settings);
}
