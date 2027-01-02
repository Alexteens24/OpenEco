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

import dev.alexisbinh.openeco.api.TransactionKind;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Locale;

record HistoryQuery(String target, String currency, boolean allCurrencies, int page,
                    TransactionKind kind, long from, long to) {
    static HistoryQuery parse(String[] args, long now) {
        var positional = new ArrayList<String>();
        boolean allCurrencies = false;
        int page = 1;
        TransactionKind kind = null;
        long from = 0;
        long to = now;
        var seen = new java.util.HashSet<String>();
        for (int i = 0; i < args.length; i++) {
            String token = args[i];
            if (!token.startsWith("--")) {
                positional.add(token);
                continue;
            }
            if (!seen.add(token)) throw new IllegalArgumentException("Duplicate option " + token);
            if (token.equals("--all-currencies")) {
                allCurrencies = true;
                continue;
            }
            if (i + 1 == args.length) throw new IllegalArgumentException("Missing value for " + token);
            String value = args[++i];
            switch (token) {
                case "--page" -> page = Integer.parseInt(value);
                case "--type" -> kind = TransactionKind.valueOf(value.toUpperCase(Locale.ROOT));
                case "--since" -> from = since(value, now);
                case "--from" -> from = Long.parseLong(value);
                case "--to" -> to = Long.parseLong(value);
                default -> throw new IllegalArgumentException("Unknown option " + token);
            }
        }
        if (seen.contains("--since")) {
            if (seen.contains("--from") || seen.contains("--to")) throw new IllegalArgumentException("Choose one time filter.");
            to = now;
        }
        if (page < 1 || from < 0 || from > to || positional.size() > 2 || allCurrencies && positional.size() == 2) {
            throw new IllegalArgumentException("Usage: /transactions [self|player] [currency] [--type kind] [--since 7d] [--page 1]");
        }
        return new HistoryQuery(positional.isEmpty() ? "self" : positional.getFirst(),
                positional.size() == 2 ? positional.get(1) : null, allCurrencies, page, kind, from, to);
    }

    private static long since(String raw, long now) {
        if (!raw.matches("[1-9][0-9]{0,8}[mhd]")) throw new IllegalArgumentException("Use a duration such as 30m, 24h or 7d.");
        long value = Long.parseLong(raw.substring(0, raw.length() - 1));
        var duration = switch (raw.charAt(raw.length() - 1)) {
            case 'm' -> Duration.ofMinutes(value);
            case 'h' -> Duration.ofHours(value);
            default -> Duration.ofDays(value);
        };
        return Math.max(0, now - duration.toMillis());
    }

    String command(int newPage) {
        return "/openecoenhancements:transactions " + target
                + (allCurrencies ? " --all-currencies" : currency == null ? "" : " " + currency)
                + " --page " + newPage + " --from " + from + " --to " + to
                + (kind == null ? "" : " --type " + kind.name().toLowerCase(Locale.ROOT));
    }
}
