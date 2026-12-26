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

package dev.alexisbinh.openeco.enhancements.exchange;

import dev.alexisbinh.openeco.api.BalanceCheckResult;
import dev.alexisbinh.openeco.api.CurrencyInfo;
import dev.alexisbinh.openeco.api.ExchangeResult;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

public class ExchangeCommand implements CommandExecutor, TabCompleter {

    private final OpenEcoApi api;
    private final JavaPlugin plugin;
    private final MiniMessage mm = MiniMessage.miniMessage();

    public ExchangeCommand(OpenEcoApi api, JavaPlugin plugin) {
        this.api = api;
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(mm.deserialize("<red>Only players can use /exchange."));
            return true;
        }

        FileConfiguration config = plugin.getConfig();

        if (args.length != 3) {
            String usage = config.getString("exchange.messages.usage",
                    "<red>Usage: /exchange <amount> <from> <to>");
            player.sendMessage(mm.deserialize(usage));
            return true;
        }

        String amountStr = args[0];
        String fromId = args[1];
        String toId = args[2];

        BigDecimal amount;
        try {
            amount = new BigDecimal(amountStr);
        } catch (NumberFormatException e) {
            String msg = config.getString("exchange.messages.invalid-amount", "<red>Invalid amount.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }

        if (amount.compareTo(BigDecimal.ZERO) <= 0
                || amount.precision() > 30
                || amount.scale() > 18
                || amount.scale() < -18
                || !api.isPersistableAmount(amount)) {
            String msg = config.getString("exchange.messages.invalid-amount", "<red>Invalid amount.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }

        if (!api.hasCurrency(fromId)) {
            String msg = config.getString("exchange.messages.unknown-currency",
                    "<red>Unknown currency: <yellow><currency>");
            player.sendMessage(mm.deserialize(msg, Placeholder.unparsed("currency", fromId)));
            return true;
        }

        if (!api.hasCurrency(toId)) {
            String msg = config.getString("exchange.messages.unknown-currency",
                    "<red>Unknown currency: <yellow><currency>");
            player.sendMessage(mm.deserialize(msg, Placeholder.unparsed("currency", toId)));
            return true;
        }

        CurrencyInfo fromCurrency = api.getCurrencyInfo(fromId);
        CurrencyInfo toCurrency = api.getCurrencyInfo(toId);
        String canonicalFrom = fromCurrency != null ? fromCurrency.id() : fromId;
        String canonicalTo = toCurrency != null ? toCurrency.id() : toId;

        if (canonicalFrom.equalsIgnoreCase(canonicalTo)) {
            String msg = config.getString("exchange.messages.same-currency",
                    "<red>Cannot exchange a currency for itself.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }

        Double rate = findRate(config, canonicalFrom, canonicalTo);
        if (rate == null || !Double.isFinite(rate) || rate <= 0) {
            String msg = config.getString("exchange.messages.no-rate",
                    "<red>No exchange rate configured for that currency pair.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }

        if (fromCurrency == null || toCurrency == null) {
            String msg = config.getString("exchange.messages.failed", "<red>Exchange failed.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }

        double feePercent = config.getDouble("exchange.fee-percent", 0.0);
        if (!Double.isFinite(feePercent) || feePercent < 0 || feePercent >= 100.0) {
            String msg = config.getString("exchange.messages.failed", "<red>Exchange failed.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }

        try {
            BigDecimal scaledAmount = amount.setScale(fromCurrency.fractionalDigits(), RoundingMode.HALF_UP);

            BigDecimal multiplier = BigDecimal.valueOf(rate)
                    .multiply(BigDecimal.ONE.subtract(BigDecimal.valueOf(feePercent).movePointLeft(2)));
            // Never credit more than the exact quote, even for currencies with no fractional units.
            BigDecimal toAmount = scaledAmount.multiply(multiplier)
                    .setScale(toCurrency.fractionalDigits(), RoundingMode.DOWN);

            if (scaledAmount.compareTo(BigDecimal.ZERO) <= 0 || toAmount.compareTo(BigDecimal.ZERO) <= 0) {
                String msg = config.getString("exchange.messages.invalid-amount", "<red>Invalid amount.");
                player.sendMessage(mm.deserialize(msg));
                return true;
            }

            // Precheck both sides without mutating
            BalanceCheckResult withdrawCheck = api.canWithdraw(player.getUniqueId(), canonicalFrom, scaledAmount);
            if (!withdrawCheck.isAllowed()) {
                String msg = switch (withdrawCheck.status()) {
                    case INSUFFICIENT_FUNDS -> config.getString("exchange.messages.insufficient-funds",
                            "<red>Insufficient funds.");
                    case FROZEN -> config.getString("exchange.messages.frozen",
                            "<red>Your account is frozen.");
                    case INVALID_AMOUNT -> config.getString("exchange.messages.invalid-amount",
                            "<red>Invalid amount.");
                    default -> config.getString("exchange.messages.failed", "<red>Exchange failed.");
                };
                player.sendMessage(mm.deserialize(msg));
                return true;
            }

            BalanceCheckResult depositCheck = api.canDeposit(player.getUniqueId(), canonicalTo, toAmount);
            if (!depositCheck.isAllowed()) {
                String msg = switch (depositCheck.status()) {
                    case BALANCE_LIMIT -> config.getString("exchange.messages.balance-limit",
                            "<red>Exchange would exceed your balance limit.");
                    case FROZEN -> config.getString("exchange.messages.frozen",
                            "<red>Your account is frozen.");
                    case INVALID_AMOUNT -> config.getString("exchange.messages.invalid-amount",
                            "<red>Invalid amount.");
                    default -> config.getString("exchange.messages.failed", "<red>Exchange failed.");
                };
                player.sendMessage(mm.deserialize(msg));
                return true;
            }

            // Execute: a single atomic conversion. Both currency legs are applied together or not
            // at all, so there is no window in which the source balance is debited while the target
            // has not been credited, and no compensating deposit that another listener could reject.
            ExchangeResult result = api.convertCurrency(
                    player.getUniqueId(), canonicalFrom, canonicalTo, scaledAmount, toAmount);
            if (!result.isSuccess()) {
                String msg = switch (result.status()) {
                    case UNKNOWN_CURRENCY -> config.getString("exchange.messages.unknown-currency",
                            "<red>Unknown currency: <yellow><currency>");
                    case SAME_CURRENCY -> config.getString("exchange.messages.same-currency",
                            "<red>Cannot exchange a currency for itself.");
                    case INVALID_AMOUNT -> config.getString("exchange.messages.invalid-amount", "<red>Invalid amount.");
                    case INSUFFICIENT_FUNDS -> config.getString("exchange.messages.insufficient-funds",
                            "<red>Insufficient funds.");
                    case BALANCE_LIMIT -> config.getString("exchange.messages.balance-limit",
                            "<red>Exchange would exceed your balance limit.");
                    case FROZEN -> config.getString("exchange.messages.frozen",
                            "<red>Your account is frozen.");
                    case CANCELLED -> config.getString("exchange.messages.cancelled",
                            "<red>Another plugin blocked this exchange.");
                    case ACCOUNT_NOT_FOUND, SUCCESS -> config.getString("exchange.messages.failed",
                            "<red>Exchange failed.");
                };
                player.sendMessage(mm.deserialize(msg, Placeholder.unparsed("currency", canonicalFrom)));
                return true;
            }

            String successMsg = config.getString("exchange.messages.success",
                    "<green>Exchanged <yellow><from_amount> <from_currency></yellow> for <yellow><to_amount> <to_currency></yellow>.");
            player.sendMessage(mm.deserialize(successMsg,
                    Placeholder.unparsed("from_amount", api.format(result.debited(), canonicalFrom)),
                    Placeholder.unparsed("from_currency", fromCurrency.pluralName()),
                    Placeholder.unparsed("to_amount", api.format(result.credited(), canonicalTo)),
                    Placeholder.unparsed("to_currency", toCurrency.pluralName())));
            return true;
        } catch (IllegalArgumentException | ArithmeticException ex) {
            String msg = config.getString("exchange.messages.invalid-amount", "<red>Invalid amount.");
            player.sendMessage(mm.deserialize(msg));
            return true;
        }
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (!(sender instanceof Player)) return List.of();
        if (!sender.hasPermission("openeco.enhancements.exchange")) return List.of();
        if (!plugin.getConfig().getBoolean("exchange.enabled", false)) return List.of();

        if (args.length == 1) {
            return List.of();
        }

        List<String> currencies = new ArrayList<>(api.getCurrencies()
                .stream().map(dev.alexisbinh.openeco.api.CurrencyInfo::id).toList());

        if (args.length == 2) {
            String prefix = args[1].toLowerCase();
            return currencies.stream().filter(c -> c.toLowerCase().startsWith(prefix)).toList();
        }

        if (args.length == 3) {
            String fromId = args[1];
            String prefix = args[2].toLowerCase();
            FileConfiguration config = plugin.getConfig();
            List<?> rates = config.getMapList("exchange.rates");
            return rates.stream()
                    .filter(r -> r instanceof java.util.Map<?, ?> m
                            && m.get("from") instanceof String cfgFrom
                            && cfgFrom.equalsIgnoreCase(fromId))
                    .map(r -> ((java.util.Map<?, ?>) r).get("to"))
                    .filter(to -> to instanceof String s && s.toLowerCase().startsWith(prefix))
                    .map(String.class::cast)
                    .toList();
        }

        return List.of();
    }

    static Double findRate(FileConfiguration config, String fromId, String toId) {
        List<?> rates = config.getMapList("exchange.rates");
        for (Object entry : rates) {
            if (!(entry instanceof java.util.Map<?, ?> map)) continue;
            if (map.get("from") instanceof String cfgFrom && cfgFrom.equalsIgnoreCase(fromId)
                    && map.get("to") instanceof String cfgTo && cfgTo.equalsIgnoreCase(toId)) {
                Object rateVal = map.get("rate");
                if (rateVal instanceof Number n) return n.doubleValue();
            }
        }
        return null;
    }
}
