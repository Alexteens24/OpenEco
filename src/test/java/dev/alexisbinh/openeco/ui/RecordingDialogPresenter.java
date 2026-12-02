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

import java.util.ArrayList;
import java.util.List;

/** Test double that records every panel a command tried to show. */
public final class RecordingDialogPresenter implements DialogPresenter {

    public final List<BalancePanel> balances = new ArrayList<>();
    public final List<PagedPanel> paged = new ArrayList<>();
    public final List<PayConfirmPanel> payConfirms = new ArrayList<>();

    @Override
    public void showBalance(Player player, BalancePanel panel, UiSettings settings) {
        balances.add(panel);
    }

    @Override
    public void showPaged(Player player, PagedPanel panel, UiSettings settings) {
        paged.add(panel);
    }

    @Override
    public void showPayConfirmation(Player player, PayConfirmPanel panel, UiSettings settings) {
        payConfirms.add(panel);
    }
}
