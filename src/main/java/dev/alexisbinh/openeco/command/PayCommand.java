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

package dev.alexisbinh.openeco.command;

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.api.TransferPreviewResult;
import dev.alexisbinh.openeco.model.AccountRecord;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.service.PaymentRules;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.NotificationSound;
import dev.alexisbinh.openeco.ui.NavButton;
import dev.alexisbinh.openeco.ui.PayConfirmPanel;
import dev.alexisbinh.openeco.ui.UiRouter;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class PayCommand implements TabExecutor {

    private final AccountService service;
    private final Messages messages;
    private final JavaPlugin plugin;
    private final @Nullable UiRouter uiRouter;
    private final ConcurrentHashMap<UUID, PendingConfirmation> pendingConfirmations = new ConcurrentHashMap<>();

    private record PendingConfirmation(UUID targetId, String currencyId, BigDecimal amount, long expiresAt,
                                       UUID token, PaymentRules rules) {
    }

    public PayCommand(AccountService service, Messages messages) {
        this(null, service, messages, null);
    }

    public PayCommand(JavaPlugin plugin, AccountService service, Messages messages) {
        this(plugin, service, messages, null);
    }

    public PayCommand(JavaPlugin plugin, AccountService service, Messages messages,
                      @Nullable UiRouter uiRouter) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
        this.uiRouter = uiRouter;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player payer)) {
            messages.send(sender, "console-player-only");
            return true;
        }
        if (!payer.hasPermission("openeco.command.pay")) {
            messages.send(payer, "no-permission");
            return true;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("--cancel")) {
            var pending = pendingConfirmations.get(payer.getUniqueId());
            if (pending != null && pending.token().toString().equals(args[1])
                    && pendingConfirmations.remove(payer.getUniqueId(), pending)
                    && pending.expiresAt() > System.currentTimeMillis()) {
                messages.sendOrDefault(payer, "pay-confirm-cancelled", "<yellow>Payment cancelled.");
            } else {
                messages.send(payer, "pay-confirm-expired");
            }
            return true;
        }
        boolean clicked = args.length == 4 && args[3].startsWith("confirm-");
        if (args.length < 2 || args.length > 3 && !clicked) {
            messages.sendOrDefault(payer, "pay-usage",
                    "<red>Usage: /<command> <player> <amount> [currency]",
                    Placeholder.unparsed("command", command.getName()));
            return true;
        }

        AmountArgument.AmountParse parsed = AmountArgument.parse(args[1], false, service.getNumberSuffixes());
        if (!parsed.accepted()) {
            messages.send(payer, parsed.messageKey(), Placeholder.unparsed("reason", parsed.reason()));
            return true;
        }
        BigDecimal amount = parsed.amount();

        boolean explicitCurrency = args.length >= 3;
        String currencyId = explicitCurrency ? args[2] : service.getCurrencyId();
        if (explicitCurrency && !service.hasCurrency(currencyId)) {
            messages.send(payer, "unknown-currency");
            return true;
        }

        if (!service.isDbAuthoritativeCrossServerEnabled()
                && CommandAccountResolver.deferColdLookup(plugin, service, messages, payer, args[0],
                        () -> onCommand(sender, command, label, args.clone()))) return true;

        boolean bypassPayToggle = payer.hasPermission("openeco.command.pay.bypass-toggle");
        String recipientName = args[0];
        runMutation(payer, () -> handlePayment(payer, command, recipientName, currencyId,
                clicked ? args[3] : null, amount, bypassPayToggle));
        return true;
    }

    private void handlePayment(Player payer, Command command, String recipientName, String currencyId,
                               String clickToken, BigDecimal amount, boolean bypassPayToggle) {
        var optTarget = service.findPaymentRecipient(recipientName);
        if (optTarget.isEmpty()) {
            dispatchPlayerReply(payer, () -> messages.send(payer, "account-not-found",
                    Placeholder.unparsed("player", recipientName)));
            return;
        }
        var target = optTarget.get();
        if (target.getId().equals(payer.getUniqueId())) {
            dispatchPlayerReply(payer, () -> messages.send(payer, "self-pay"));
            return;
        }

        PaymentRules rules = service.getPaymentRules(currencyId);
        if (rules == null) {
            dispatchPlayerReply(payer, () -> messages.send(payer, "unknown-currency"));
            return;
        }
        BigDecimal confirmAbove = rules.confirmAbove();
        UUID payerId = payer.getUniqueId();
        PendingConfirmation pending = pendingConfirmations.get(payerId);
        BigDecimal confirmAmount = confirmAbove != null || pending != null
                ? amount.setScale(rules.digits(), java.math.RoundingMode.HALF_UP)
                : amount;
        boolean matches = pending != null && pending.targetId().equals(target.getId())
                && pending.currencyId().equalsIgnoreCase(currencyId)
                && pending.amount().compareTo(confirmAmount) == 0;
        if (clickToken != null && (!matches || !clickToken.equals("confirm-" + pending.token())
                || pending.expiresAt() <= System.currentTimeMillis())) {
            dispatchPlayerReply(payer, () -> messages.send(payer, "pay-confirm-expired"));
            return;
        }
        boolean confirmed = matches && pending.expiresAt() > System.currentTimeMillis()
                && java.util.Objects.equals(pending.rules(), rules);
        if (confirmed && !pendingConfirmations.remove(payerId, pending)) return;
        if (!confirmed && (matches || confirmAbove != null && confirmAmount.compareTo(confirmAbove) >= 0)) {
            TransferPreviewResult preview = service.previewTransfer(
                    payer.getUniqueId(), target.getId(), currencyId, amount, bypassPayToggle);
            if (!rules.equals(service.getPaymentRules(currencyId))) {
                dispatchPlayerReply(payer, () -> messages.send(payer, "pay-confirm-expired"));
                return;
            }
            dispatchPlayerReply(payer, () -> {
                if (plugin != null && !payer.isOnline()) return;
                if (!preview.isAllowed()) {
                    sendPreviewFailure(payer, target, currencyId, preview);
                    return;
                }
                long now = System.currentTimeMillis();
                pendingConfirmations.entrySet().removeIf(entry -> !entry.getKey().equals(payerId)
                        && entry.getValue().expiresAt() <= now);
                UUID token = UUID.randomUUID();
                var next = new PendingConfirmation(
                        target.getId(), currencyId, confirmAmount, now + rules.timeoutMs(), token, rules);
                boolean installed = pending == null
                        ? pendingConfirmations.putIfAbsent(payerId, next) == null
                        : pendingConfirmations.replace(payerId, pending, next);
                if (!installed) return;
                String clickCommand = CommandRefs.runCommand(plugin, command.getName(),
                        target.getLastKnownName(), amount.toPlainString(), currencyId, "confirm-" + token);
                String cancelCommand = CommandRefs.runCommand(plugin, command.getName(), "--cancel", token.toString());
                long timeoutSeconds = Math.max(1L, rules.timeoutMs() / 1000L);
                if (uiRouter != null && uiRouter.showPayConfirmation(payer, confirmPanel(
                        target.getLastKnownName(), currencyId, preview, timeoutSeconds, clickCommand, cancelCommand))) {
                    return;
                }

                Component confirm = Component.text("[Confirm]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand(clickCommand))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to confirm this payment")));
                Component cancel = Component.text("[Cancel]", NamedTextColor.RED)
                        .clickEvent(ClickEvent.runCommand(cancelCommand));
                boolean separateCancel = messages.templateContains("pay-confirm-required", "<cancel>");
                messages.send(payer, "pay-confirm-required",
                        Placeholder.unparsed("player", target.getLastKnownName()),
                        Placeholder.unparsed("amount", service.format(preview.sent(), currencyId)),
                        Placeholder.unparsed("received", service.format(preview.received(), currencyId)),
                        Placeholder.unparsed("seconds", String.valueOf(timeoutSeconds)),
                        Placeholder.component("confirm", separateCancel ? confirm
                                : confirm.append(Component.space()).append(cancel)),
                        Placeholder.component("cancel", cancel));
            });
            return;
        }

        PayResult result = service.payNamedRecipient(payerId, target.getId(), recipientName, currencyId,
                amount, bypassPayToggle, rules);
        dispatchPlayerReply(payer, () -> sendPaymentResult(payer, target, currencyId, result));
        if (result.isSuccess()) {
            Player onlineTarget = payer.getServer().getPlayer(target.getId());
            // Claim by transaction id: false means the cross-server poll already announced this payment.
            if (onlineTarget != null && service.claimPayAnnouncement(target.getId(), result.getReceivedTransactionId())) {
                dispatchPlayerReply(onlineTarget, () -> {
                    messages.send(onlineTarget, "pay-received",
                            Placeholder.unparsed("amount", service.format(result.getReceived(), currencyId)),
                            Placeholder.unparsed("player", payer.getName()));
                    playPayReceivedSound(onlineTarget);
                });
            }
        }
    }

    public void clearPending(UUID playerId) {
        pendingConfirmations.remove(playerId);
    }

    private void playPayReceivedSound(Player recipient) {
        playSound(recipient, service.getPayReceivedSound());
    }

    private void playPaySentSound(Player payer) {
        playSound(payer, service.getPaySentSound());
    }

    private static void playSound(Player player, @Nullable NotificationSound sound) {
        if (sound != null && sound.enabled()) {
            player.playSound(sound.toSound());
        }
    }

    private void sendPaymentResult(Player payer, AccountRecord target, String currencyId, PayResult result) {
        switch (result.getStatus()) {
            case UNKNOWN_CURRENCY    -> messages.send(payer, "unknown-currency");
            case INVALID_AMOUNT      -> messages.send(payer, "invalid-amount", Placeholder.unparsed("reason", ""));
            case SELF_TRANSFER      -> messages.send(payer, "self-pay");
            case INSUFFICIENT_FUNDS -> messages.send(payer, "insufficient-funds");
            case PAY_DISABLED -> messages.send(payer, "pay-disabled");
            case TOO_HIGH -> messages.send(payer, "pay-too-high");
            case ZERO_RECEIVED -> messages.sendOrDefault(payer, "pay-zero-received",
                    "<red>Tax would leave the recipient with nothing. Increase the amount or contact an administrator.");
            case TOO_LOW            -> messages.send(payer, "pay-too-low",
                Placeholder.unparsed("min", service.format(result.getMinimumAmount(), currencyId)));
            case CANCELLED          -> messages.send(payer, "pay-cancelled");
            case BALANCE_LIMIT      -> messages.send(payer, "pay-balance-limit",
                    Placeholder.unparsed("player", target.getLastKnownName()));
            case ACCOUNT_NOT_FOUND  -> messages.send(payer, "account-not-found",
                    Placeholder.unparsed("player", target.getLastKnownName()));
            case FROZEN             -> messages.send(payer, "account-frozen");
            case RECEIVER_BLOCKED   -> messages.send(payer, "pay-receiver-blocked",
                    Placeholder.unparsed("player", target.getLastKnownName()));
            case COOLDOWN -> {
                long secs = (result.getCooldownRemainingMs() + 999) / 1000;
                messages.send(payer, "pay-cooldown",
                        Placeholder.unparsed("seconds", String.valueOf(secs)));
            }
            case SUCCESS -> {
                messages.send(payer, "pay-sent",
                        Placeholder.unparsed("player", target.getLastKnownName()),
                        Placeholder.unparsed("amount", service.format(result.getSent(), currencyId)));
                if (result.getTax().compareTo(BigDecimal.ZERO) > 0) {
                    messages.send(payer, "pay-tax",
                            Placeholder.unparsed("tax", service.format(result.getTax(), currencyId)));
                }
                playPaySentSound(payer);
            }
        }
    }

    private void runMutation(CommandSender sender, Runnable action) {
        if (plugin == null || !service.isDbAuthoritativeCrossServerEnabled()) {
            action.run();
            return;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                action.run();
            } catch (RuntimeException error) {
                plugin.getLogger().warning("Async /pay failed: " + error.getMessage());
                dispatchPlayerReply(sender, () -> messages.send(sender, "storage-error"));
            }
        });
    }

    private void dispatchPlayerReply(CommandSender sender, Runnable reply) {
        if (plugin == null || !service.isDbAuthoritativeCrossServerEnabled() || plugin.getServer().isPrimaryThread()) {
            reply.run();
            return;
        }
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, task -> reply.run(), () -> { });
            return;
        }
        plugin.getServer().getGlobalRegionScheduler().run(plugin, task -> reply.run());
    }

    private void sendPreviewFailure(Player payer, AccountRecord target, String currencyId,
                                    TransferPreviewResult preview) {
        switch (preview.status()) {
            case UNKNOWN_CURRENCY -> messages.send(payer, "unknown-currency");
            case INVALID_AMOUNT -> messages.send(payer, "invalid-amount",
                    Placeholder.unparsed("reason", ""));
            case SELF_TRANSFER -> messages.send(payer, "self-pay");
            case PAY_DISABLED -> messages.send(payer, "pay-disabled");
            case TOO_HIGH -> messages.send(payer, "pay-too-high");
            case ZERO_RECEIVED -> messages.sendOrDefault(payer, "pay-zero-received",
                    "<red>Tax would leave the recipient with nothing. Increase the amount or contact an administrator.");
            case TOO_LOW -> messages.send(payer, "pay-too-low", Placeholder.unparsed("min",
                    service.format(preview.minimumAmount() != null ? preview.minimumAmount() : BigDecimal.ZERO,
                            currencyId)));
            case INSUFFICIENT_FUNDS -> messages.send(payer, "insufficient-funds");
            case ACCOUNT_NOT_FOUND -> messages.send(payer, "account-not-found",
                    Placeholder.unparsed("player", target.getLastKnownName()));
            case FROZEN -> messages.send(payer, "account-frozen");
            case RECEIVER_BLOCKED -> messages.send(payer, "pay-receiver-blocked",
                    Placeholder.unparsed("player", target.getLastKnownName()));
            case BALANCE_LIMIT -> messages.send(payer, "pay-balance-limit",
                    Placeholder.unparsed("player", target.getLastKnownName()));
            case COOLDOWN -> {
                long secs = (preview.cooldownRemainingMs() + 999) / 1000;
                messages.send(payer, "pay-cooldown",
                        Placeholder.unparsed("seconds", String.valueOf(secs)));
            }
            case ALLOWED -> { }
        }
    }

    private PayConfirmPanel confirmPanel(String targetName, String currencyId,
                                         TransferPreviewResult preview, long timeoutSeconds,
                                         String clickCommand, String cancelCommand) {
        return new PayConfirmPanel(
                messages.getOrDefault("dialog-pay-title", "<gold><bold>Confirm Payment</bold></gold>"),
                messages.getOrDefault("pay-confirm-dialog",
                        "<yellow>Send <white><amount> <yellow>to <white><player><yellow>? "
                                + "They receive <white><received><yellow>. "
                                + "<gray>This confirmation expires in <seconds>s.",
                        Placeholder.unparsed("player", targetName),
                        Placeholder.unparsed("amount", service.format(preview.sent(), currencyId)),
                        Placeholder.unparsed("received", service.format(preview.received(), currencyId)),
                        Placeholder.unparsed("seconds", String.valueOf(timeoutSeconds))),
                new NavButton(messages.getOrDefault("dialog-confirm", "<green>Confirm"),
                        messages.getOrNull("dialog-confirm-tooltip"), clickCommand),
                new NavButton(messages.getOrDefault("dialog-cancel", "<red>Cancel"),
                        messages.getOrNull("dialog-cancel-tooltip"), cancelCommand));
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        if (args.length == 1 && sender.hasPermission("openeco.command.pay")) {
            String prefix = args[0].toLowerCase();
            return service.getAccountNames().stream()
                    .filter(n -> n.toLowerCase().startsWith(prefix))
                    .sorted()
                    .toList();
        }
        if (args.length == 3 && sender.hasPermission("openeco.command.pay")) {
            String prefix = args[2].toLowerCase();
            return service.getCurrencyIds().stream()
                    .filter(id -> id.toLowerCase().startsWith(prefix))
                    .sorted()
                    .toList();
        }
        return Collections.emptyList();
    }
}
