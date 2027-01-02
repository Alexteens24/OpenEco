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

package dev.alexisbinh.openeco.enhancements;

import dev.alexisbinh.openeco.api.OpenEcoApi;

import java.util.ArrayList;
import java.util.List;

final class WalletCommand {
    private static final int PAGE_SIZE = 10;
    private final OpenEcoApi api;
    private final boolean hideZero;

    WalletCommand(OpenEcoApi api, boolean hideZero) {
        this.api = api;
        this.hideZero = hideZero;
    }

    AddonCommandRunner.Reply run(AddonCommandRunner.Request request) {
        if (request.playerId() == null || request.args().length > 1) {
            throw new IllegalArgumentException("Usage in game: /wallet [page]");
        }
        int requested = request.args().length == 0 ? 1 : Integer.parseInt(request.args()[0]);
        if (requested < 1) throw new IllegalArgumentException("Page must be positive.");
        var balances = api.getBalances(request.playerId())
                .orElseThrow(() -> new IllegalArgumentException("Economy account not found."));
        var entries = balances.entrySet().stream()
                .filter(entry -> !hideZero || entry.getValue().signum() != 0).toList();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.min(requested, pages);
        var lines = new ArrayList<String>();
        var links = new ArrayList<AddonViews.Link>();
        for (int i = (page - 1) * PAGE_SIZE; i < Math.min(entries.size(), page * PAGE_SIZE); i++) {
            var entry = entries.get(i);
            lines.add(entry.getKey() + "  " + api.format(entry.getValue(), entry.getKey()));
            if (request.history()) api.getCommandInfo("history").ifPresent(label ->
                    links.add(new AddonViews.Link("History · " + entry.getKey(), "/" + label + " self 1 " + entry.getKey())));
        }
        if (lines.isEmpty()) lines.add("No balances to show.");
        if (page > 1) links.add(new AddonViews.Link("Previous", "/openecoenhancements:wallet " + (page - 1)));
        if (page < pages) links.add(new AddonViews.Link("Next", "/openecoenhancements:wallet " + (page + 1)));
        return new AddonCommandRunner.Reply("Wallet (" + page + "/" + pages + ")", lines, links);
    }
}
