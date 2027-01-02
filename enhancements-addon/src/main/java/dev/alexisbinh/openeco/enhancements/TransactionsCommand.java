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

import dev.alexisbinh.openeco.api.HistoryFilter;
import dev.alexisbinh.openeco.api.OpenEcoApi;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.time.Instant;

final class TransactionsCommand {
    private final OpenEcoApi api;
    private final int pageSize;

    TransactionsCommand(OpenEcoApi api, int pageSize) {
        this.api = api;
        this.pageSize = Math.clamp(pageSize, 1, 50);
    }

    AddonCommandRunner.Reply run(AddonCommandRunner.Request request) {
        var query = HistoryQuery.parse(request.args(), System.currentTimeMillis());
        boolean self = query.target().equalsIgnoreCase("self");
        UUID id;
        if (self) {
            if (request.playerId() == null || !request.history()) {
                throw new IllegalArgumentException("Specify a player you have permission to inspect.");
            }
            id = request.playerId();
        } else {
            if (!request.historyOthers()) throw new IllegalArgumentException("You cannot view another player's history.");
            if (query.target().length() == 36) {
                id = UUID.fromString(query.target());
            } else {
                id = api.findByName(query.target()).orElseThrow(() -> new IllegalArgumentException("Account not found.")).id();
            }
        }
        String currency = query.currency() == null ? api.getCurrencyInfo().id() : query.currency();
        var filter = new HistoryFilter(query.kind(), query.from(), query.to());
        var history = query.allCurrencies() ? api.getHistoryAllCurrencies(id, query.page(), pageSize, filter)
                : api.getHistory(id, currency, query.page(), pageSize, filter);
        var fixedQuery = new HistoryQuery(self ? "self" : id.toString(),
                currency, query.allCurrencies(), query.page(), query.kind(), query.from(), query.to());
        List<String> rows = new ArrayList<>();
        var counterpartIds = history.entries().stream().map(entry -> entry.counterpartId())
                .filter(java.util.Objects::nonNull).distinct().toList();
        var counterpartNames = counterpartIds.isEmpty() ? java.util.Map.<UUID, String>of()
                : api.getAccountNames(counterpartIds);
        for (var entry : history.entries()) {
            String entryCurrency = entry.currencyId() == null ? currency : entry.currencyId();
            String value = api.hasCurrency(entryCurrency) ? api.format(entry.amount(), entryCurrency)
                    : entry.amount().toPlainString() + " " + entryCurrency;
            String sign = switch (entry.kind()) {
                case GIVE, PAY_RECEIVED, EXCHANGE_IN, TAX -> "+";
                case TAKE, PAY_SENT, EXCHANGE_OUT -> "-";
                default -> "";
            };
            String counterpart = entry.counterpartId() == null ? ""
                    : " · " + counterpartNames.getOrDefault(entry.counterpartId(), entry.counterpartId().toString());
            rows.add(Instant.ofEpochMilli(entry.timestamp()) + "  " + entry.kind() + "  " + sign + value
                    + counterpart + (entry.source() == null ? "" : " · " + entry.source())
                    + (entry.note() == null ? "" : " · " + entry.note()));
        }
        if (rows.isEmpty()) rows.add("No transactions for this page.");
        var links = new ArrayList<AddonViews.Link>();
        if (query.page() > 1) links.add(new AddonViews.Link("Previous", fixedQuery.command(
                Math.max(1, Math.min(query.page() - 1, history.totalPages())))));
        if (query.page() < history.totalPages()) links.add(new AddonViews.Link("Next", fixedQuery.command(query.page() + 1)));
        var access = self ? AddonCommandRunner.HistoryAccess.OWN : AddonCommandRunner.HistoryAccess.OTHERS;
        return new AddonCommandRunner.Reply("Transactions · " + query.target(), rows, links, access);
    }
}
