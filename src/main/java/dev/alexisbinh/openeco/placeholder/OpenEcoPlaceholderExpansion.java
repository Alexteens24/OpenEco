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

package dev.alexisbinh.openeco.placeholder;

import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.LeaderboardEntry;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class OpenEcoPlaceholderExpansion extends PlaceholderExpansion {

    private final AccountService service;
    private final String version;
    private final PlaceholderSnapshotCache snapshots = new PlaceholderSnapshotCache(10_000);

    private final java.util.function.Supplier<dev.alexisbinh.openeco.api.PaymentPlaceholderProvider> payPlaceholders;

    public OpenEcoPlaceholderExpansion(AccountService service, String version) {
        this(service, version, () -> null);
    }

    public OpenEcoPlaceholderExpansion(AccountService service, String version,
            java.util.function.Supplier<dev.alexisbinh.openeco.api.PaymentPlaceholderProvider> payPlaceholders) {
        this.service = service;
        this.version = version;
        this.payPlaceholders = payPlaceholders;
    }

    @Override
    public @NotNull String getIdentifier() { return "openeco"; }

    @Override
    public @NotNull String getAuthor() { return "alexisbinh"; }

    @Override
    public @NotNull String getVersion() { return version; }

    @Override
    public boolean persist() { return true; }

    @Override
    public @Nullable String onRequest(OfflinePlayer player, @NotNull String params) {
        if (params.startsWith("pay_")) {
            var provider = payPlaceholders.get();
            if (provider == null) return null;
            try {
                return provider.resolve(player == null ? null : player.getUniqueId(), params);
            } catch (RuntimeException failure) {
                return "";
            }
        }
        if (params.equals("balance") || params.startsWith("balance_")) {
            return player == null ? "" : resolveBalance(player.getUniqueId(), params);
        }
        if (!service.isLazyAccountModeEnabled() || !isStorageBacked(params)) {
            return resolveRequest(player, params);
        }
        if (player == null && !isGlobalPlaceholder(params)) return "";
        String fallback = fallback(params);
        if (fallback == null) return resolveRequest(player, params);
        // Leaderboard and aggregate placeholders return global data, so one snapshot serves every viewer.
        String owner = player == null || isGlobalPlaceholder(params)
                ? "global"
                : player.getUniqueId().toString();
        long ttl = params.startsWith("rank") || isGlobalPlaceholder(params)
                ? TimeUnit.MILLISECONDS.toNanos(service.getLeaderboardRefreshIntervalMillis())
                : TimeUnit.SECONDS.toNanos(1);
        return snapshots.get(owner + ':' + params, ttl, fallback,
                () -> resolveRequest(player, params), service::supplyAsync);
    }

    private String resolveBalance(UUID id, String params) {
        String field;
        if (params.equals("balance_formatted") || params.startsWith("balance_formatted_")) {
            field = "balance_formatted";
        } else if (params.equals("balance_short") || params.startsWith("balance_short_")) {
            field = "balance_short";
        } else {
            field = "balance";
        }
        String currencyId = params.equals(field) ? null : params.substring(field.length() + 1);
        if (currencyId != null && !service.hasCurrency(currencyId)) return "";

        if (service.isLazyAccountModeEnabled()) {
            BigDecimal cached = service.getCachedBalance(id, currencyId);
            if (cached != null) return formatBalance(field, currencyId, cached);
            // A cold lookup must not block the server thread or display a fictitious zero.
            return snapshots.get(id + ":" + params, TimeUnit.SECONDS.toNanos(1), "",
                    () -> loadBalance(id, field, currencyId), service::supplyAsync);
        }
        return loadBalance(id, field, currencyId);
    }

    private String loadBalance(UUID id, String field, @Nullable String currencyId) {
        BigDecimal amount = currencyId == null ? service.getBalance(id) : service.getBalance(id, currencyId);
        return formatBalance(field, currencyId, amount);
    }

    private String formatBalance(String field, @Nullable String currencyId, BigDecimal amount) {
        return switch (field) {
            case "balance_formatted" -> currencyId == null ? service.format(amount) : service.format(amount, currencyId);
            case "balance_short" -> currencyId == null ? service.formatShort(amount) : service.formatShort(amount, currencyId);
            default -> currencyId == null ? formatRaw(amount) : formatRaw(amount, currencyId);
        };
    }

    private @Nullable String resolveRequest(OfflinePlayer player, String params) {
        if (params.equals("rank")) {
            if (player == null) return "";
            int rank = service.getRankOf(player.getUniqueId());
            return rank == -1 ? "" : String.valueOf(rank);
        }
        if (params.startsWith("rank_")) {
            if (player == null) return "";
            String currencyId = params.substring("rank_".length());
            if (!service.hasCurrency(currencyId)) return "";
            int rank = service.getRankOf(player.getUniqueId(), currencyId);
            return rank == -1 ? "" : String.valueOf(rank);
        }
        if (params.equals("currency_singular")) {
            return service.getCurrencySingular();
        }
        if (params.startsWith("currency_singular_")) {
            String currencyId = params.substring("currency_singular_".length());
            return service.hasCurrency(currencyId) ? service.getCurrencySingular(currencyId) : "";
        }
        if (params.equals("currency_plural")) {
            return service.getCurrencyPlural();
        }
        if (params.startsWith("currency_plural_")) {
            String currencyId = params.substring("currency_plural_".length());
            return service.hasCurrency(currencyId) ? service.getCurrencyPlural(currencyId) : "";
        }
        if (params.equals("frozen")) {
            if (player == null) return "";
            return String.valueOf(service.isFrozen(player.getUniqueId()));
        }
        if (params.equals("total_supply")) {
            return formatRaw(service.getTotalSupply());
        }
        if (params.startsWith("total_supply_")) {
            String currencyId = params.substring("total_supply_".length());
            return service.hasCurrency(currencyId) ? formatRaw(service.getTotalSupply(currencyId), currencyId) : "";
        }
        if (params.equals("treasury_balance")) {
            return formatRaw(service.getTreasuryBalance());
        }
        if (params.startsWith("treasury_balance_")) {
            String currencyId = params.substring("treasury_balance_".length());
            return service.hasCurrency(currencyId) ? formatRaw(service.getTreasuryBalance(currencyId), currencyId) : "";
        }

        // ── Baltop placeholders: top_<n>_name / top_<n>_balance ─────────────
        // e.g. %openeco_top_1_name%, %openeco_top_3_balance%
        if (params.startsWith("top_")) {
            String rest = params.substring(4); // "1_name" or "3_balance"
            int underscore = rest.indexOf('_');
            if (underscore < 1) return "";
            int rank;
            try {
                rank = Integer.parseInt(rest.substring(0, underscore));
            } catch (NumberFormatException e) {
                return "";
            }
            if (rank < 1) return "";
            String descriptor = rest.substring(underscore + 1);
            ParsedTopField parsed = parseTopField(descriptor);
            if (parsed == null) return "";

            LeaderboardEntry entry = service.getLeaderboardEntry(rank, parsed.currencyId());
            if (entry == null) {
                return switch (parsed.field()) {
                    case "name" -> "---";
                    case "balance" -> "0";
                    case "balance_formatted" -> service.format(BigDecimal.ZERO, parsed.currencyId());
                    case "balance_short" -> service.formatShort(BigDecimal.ZERO, parsed.currencyId());
                    default -> "";
                };
            }
            return switch (parsed.field()) {
                case "name" -> entry.name();
                case "balance" -> formatRaw(entry.balance(), parsed.currencyId());
                case "balance_formatted" -> service.format(entry.balance(), parsed.currencyId());
                case "balance_short" -> service.formatShort(entry.balance(), parsed.currencyId());
                default -> "";
            };
        }

        return null; // unknown placeholder
    }

    private static boolean isGlobalPlaceholder(String params) {
        return params.startsWith("top_")
                || params.equals("total_supply")
                || params.startsWith("total_supply_")
                || params.equals("treasury_balance")
                || params.startsWith("treasury_balance_");
    }

    private boolean isStorageBacked(String params) {
        return params.equals("rank")
                || params.startsWith("rank_")
                || params.equals("frozen")
                || isGlobalPlaceholder(params);
    }

    private @Nullable String fallback(String params) {
        if (params.equals("rank") || params.startsWith("rank_")) return "";
        if (params.equals("frozen")) return "false";
        if (params.equals("total_supply") || params.equals("treasury_balance")) return "0";
        if (params.startsWith("total_supply_")) {
            String currencyId = params.substring("total_supply_".length());
            return service.hasCurrency(currencyId) ? "0" : null;
        }
        if (params.startsWith("treasury_balance_")) {
            String currencyId = params.substring("treasury_balance_".length());
            return service.hasCurrency(currencyId) ? "0" : null;
        }
        if (params.startsWith("top_")) {
            String rest = params.substring(4);
            int underscore = rest.indexOf('_');
            if (underscore < 1) return null;
            ParsedTopField parsed = parseTopField(rest.substring(underscore + 1));
            if (parsed == null) return null;
            return switch (parsed.field()) {
                case "name" -> "---";
                case "balance" -> "0";
                case "balance_formatted" -> service.format(BigDecimal.ZERO, parsed.currencyId());
                case "balance_short" -> service.formatShort(BigDecimal.ZERO, parsed.currencyId());
                default -> null;
            };
        }
        return null;
    }

    private String formatRaw(BigDecimal amount) {
        return amount.setScale(service.getFractionalDigits(), RoundingMode.HALF_UP).toPlainString();
    }

    private String formatRaw(BigDecimal amount, String currencyId) {
        return amount.setScale(service.getFractionalDigits(currencyId), RoundingMode.HALF_UP).toPlainString();
    }

    private @Nullable ParsedTopField parseTopField(String descriptor) {
        for (String field : List.of("balance_formatted", "balance_short", "balance", "name")) {
            if (descriptor.equals(field)) {
                return new ParsedTopField(field, service.getCurrencyId());
            }
            if (descriptor.startsWith(field + "_")) {
                String currencyId = descriptor.substring(field.length() + 1);
                if (service.hasCurrency(currencyId)) {
                    return new ParsedTopField(field, currencyId);
                }
            }
        }
        return null;
    }

    private record ParsedTopField(String field, String currencyId) {}
}
