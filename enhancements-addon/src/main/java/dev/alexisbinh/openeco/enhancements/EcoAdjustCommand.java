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

import dev.alexisbinh.openeco.api.BalanceAdjustment;
import dev.alexisbinh.openeco.api.OpenEcoApi;
import dev.alexisbinh.openeco.api.TransactionMetadata;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

final class EcoAdjustCommand {
    private final OpenEcoApi api;

    EcoAdjustCommand(OpenEcoApi api) {
        this.api = api;
    }

    AddonCommandRunner.Reply run(AddonCommandRunner.Request request) {
        String[] args = request.args();
        if (args.length < 4) throw usage();
        var operation = BalanceAdjustment.Operation.valueOf(args[0].toUpperCase(Locale.ROOT));
        int offset = operation == BalanceAdjustment.Operation.RESET ? 2 : 3;
        if (args.length <= offset + 1) throw usage();
        boolean explicitCurrency = !args[offset].equals("--reason");
        int reasonFlag = explicitCurrency ? offset + 1 : offset;
        if (args.length <= reasonFlag + 1 || !args[reasonFlag].equals("--reason")) throw usage();
        String reason = String.join(" ", Arrays.copyOfRange(args, reasonFlag + 1, args.length)).strip();
        if (reason.isBlank() || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Enter a non-empty reason without control characters.");
        }
        var currency = explicitCurrency ? args[offset] : api.getCurrencyInfo().id();
        var amount = operation == BalanceAdjustment.Operation.RESET ? null
                : api.parseAmount(args[2], operation == BalanceAdjustment.Operation.SET);
        var target = api.findByName(args[1]).orElseThrow(() -> new IllegalArgumentException("Account not found."));
        if (!request.mayAdjust().test(operation.name().toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("You do not have permission for that balance adjustment.");
        }
        String source = request.playerId() == null ? "console" : "admin:" + request.senderName();
        var adjustment = new BalanceAdjustment(operation, target.id(), currency, amount, new TransactionMetadata(source, reason));
        var result = api.adjustBalance(adjustment, args[1]);
        if (!result.isSuccess()) return new AddonCommandRunner.Reply("Balance adjustment rejected", List.of(result.status().name()));
        return new AddonCommandRunner.Reply("Balance adjusted · " + target.lastKnownName(),
                List.of(api.format(result.newBalance(), currency), reason));
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Usage: /ecoadjust <give|take|set|reset> <player> [amount] [currency] --reason <text>");
    }
}
