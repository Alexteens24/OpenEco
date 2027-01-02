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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

final class PaymentCommands {
    private final OpenEcoApi api;

    PaymentCommands(OpenEcoApi api) {
        this.api = api;
    }

    AddonCommandRunner.Reply rules(AddonCommandRunner.Request request) {
        String[] args = request.args();
        if (args.length > 1) throw new IllegalArgumentException("Usage: /payrules [currency]");
        var rules = api.getPaymentRules(args.length == 1 ? args[0] : api.getCurrencyInfo().id());
        var lines = new ArrayList<>(List.of(
                "Payments  " + (rules.enabled() ? "Enabled" : "Disabled"),
                "Minimum  " + amount(rules.minAmount(), "None", rules.currencyId()),
                "Maximum  " + amount(rules.maxAmount(), "Unlimited", rules.currencyId()),
                "Tax  " + rules.taxPercent().toPlainString() + "% · " + rules.taxDestination(),
                "Cooldown  " + rules.cooldownMs() / 1000 + "s · " + (rules.perCurrencyCooldown() ? "per currency" : "global"),
                "Confirmation threshold  " + amount(rules.confirmAbove(), "Disabled", rules.currencyId()),
                "Decimal places  " + rules.digits()));
        if (request.playerId() != null) {
            long remaining = api.getPayCooldownRemaining(request.playerId(), rules.currencyId());
            lines.add("Your remaining cooldown  " + (remaining + 999) / 1000 + "s");
        }
        return new AddonCommandRunner.Reply("Payment rules · " + rules.currencyId(), lines);
    }

    AddonCommandRunner.Reply preview(AddonCommandRunner.Request request) {
        String[] args = request.args();
        if (request.playerId() == null || args.length < 2 || args.length > 3) {
            throw new IllegalArgumentException("Usage in game: /paypreview <player> <amount> [currency]");
        }
        String currency = args.length == 3 ? args[2] : api.getCurrencyInfo().id();
        var preview = api.previewPayment(request.playerId(), args[0], args[1], currency, request.bypassPayToggle());
        var result = preview.result();
        if (!result.isAllowed()) {
            String explanation = switch (result.status()) {
                case TOO_HIGH -> "Maximum payment  " + amount(api.getPaymentRules(currency).maxAmount(), "Unlimited", currency);
                case TOO_LOW -> "Minimum payment  " + amount(result.minimumAmount(), "None", currency);
                case ZERO_RECEIVED -> "Tax would leave the recipient with nothing.";
                case COOLDOWN -> "Try again in " + (result.cooldownRemainingMs() + 999) / 1000 + "s.";
                default -> result.status().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
            };
            return new AddonCommandRunner.Reply("Payment unavailable", List.of(explanation));
        }
        String pay = api.getCommandInfo("pay").map(label -> "/" + label).orElse("/pay");
        return new AddonCommandRunner.Reply("Preview · " + preview.recipientName(), List.of(
                "Send  " + api.format(result.sent(), currency),
                "Tax  " + api.format(result.tax(), currency),
                "Recipient receives  " + api.format(result.received(), currency),
                "Use " + pay + " to send. Other plugins may still reject the payment."));
    }

    private String amount(BigDecimal amount, String fallback, String currencyId) {
        return amount == null ? fallback : api.format(amount, currencyId);
    }
}
