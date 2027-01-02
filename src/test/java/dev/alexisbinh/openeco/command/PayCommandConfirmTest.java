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
import dev.alexisbinh.openeco.service.PaymentRules;
import dev.alexisbinh.openeco.service.TaxDestination;
import dev.alexisbinh.openeco.model.PayResult;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.NotificationSound;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Server;
import dev.alexisbinh.openeco.ui.PayConfirmPanel;
import dev.alexisbinh.openeco.ui.RecordingDialogPresenter;
import dev.alexisbinh.openeco.ui.UiRouter;
import dev.alexisbinh.openeco.ui.UiSettings;
import net.kyori.adventure.text.Component;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PayCommandConfirmTest {

    @Mock
    private AccountService service;

    @Mock
    private JavaPlugin plugin;

    @Mock
    private Player payer;

    @Mock
    private Command command;

    private RecordingDialogPresenter recorder;
    private Messages messages;
    private UUID payerId;
    private UUID targetId;
    private AccountRecord target;

    private static PaymentRules rules(BigDecimal threshold) {
        return new PaymentRules(true, null, null, BigDecimal.ZERO, TaxDestination.BURN, 0, false, threshold, 2, 30000);
    }

    @BeforeEach
    void setUp() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.pay-confirm-required",
                "send <amount> to <player>? <confirm> (<seconds>s)");
        config.set("messages.dialog-confirm", "CONFIRM");
        config.set("messages.dialog-cancel", "CANCEL");
        messages = new Messages(config);

        YamlConfiguration pluginConfig = new YamlConfiguration();
        lenient().when(plugin.getConfig()).thenReturn(pluginConfig);
        // A real service lets the command announce unless the cross-server poll already did.
        lenient().when(service.claimPayAnnouncement(any(), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);

        recorder = new RecordingDialogPresenter();
        payerId = UUID.randomUUID();
        targetId = UUID.randomUUID();
        lenient().when(payer.isOnline()).thenReturn(true);
        lenient().when(payer.getUniqueId()).thenReturn(payerId);
        lenient().when(payer.getName()).thenReturn("Payer");
        lenient().when(payer.hasPermission(anyString())).thenReturn(true);
        lenient().when(service.getCurrencyId()).thenReturn("openeco");
        lenient().when(service.hasCurrency("openeco")).thenReturn(true);
        target = new AccountRecord(targetId, "Steve", BigDecimal.ZERO, 1L, 1L);
        lenient().when(service.findPaymentRecipient("Steve")).thenReturn(Optional.of(target));
        lenient().when(service.getPaymentRules(anyString())).thenReturn(rules(BigDecimal.ONE));
        lenient().when(service.format(any(BigDecimal.class), anyString()))
                .thenAnswer(invocation -> invocation.<BigDecimal>getArgument(0).toPlainString());
        lenient().when(service.previewTransfer(eq(payerId), eq(targetId), anyString(), any(BigDecimal.class), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new TransferPreviewResult(TransferPreviewResult.Status.ALLOWED,
                        new BigDecimal("10"), new BigDecimal("9.50"), new BigDecimal("0.50"), 0L, null));
    }

    @Test
    void clickingTheSameConfirmationTwiceOnlyExecutesOnce() {
        when(command.getName()).thenReturn("pay");
        var router = new UiRouter(Logger.getAnonymousLogger(), new UiSettings(true, true), recorder);
        var handler = new PayCommand(plugin, service, messages, router);
        handler.onCommand(payer, command, "pay", args("Steve", "10"));
        String[] click = recorder.payConfirms.getFirst().confirm().command().split(" ", 2)[1].split(" ");
        when(service.payNamedRecipient(payerId, targetId, "Steve", "openeco", BigDecimal.TEN, true, rules(BigDecimal.ONE)))
                .thenReturn(PayResult.insufficientFunds());
        handler.onCommand(payer, command, "pay", click);
        handler.onCommand(payer, command, "pay", click);
        verify(service).payNamedRecipient(payerId, targetId, "Steve", "openeco", BigDecimal.TEN, true, rules(BigDecimal.ONE));
    }

    @Test
    void oldButtonCannotPayAfterRulesChangeOrAfterItWasReplaced() {
        when(command.getName()).thenReturn("pay");
        var router = new UiRouter(Logger.getAnonymousLogger(), new UiSettings(true, true), recorder);
        var handler = new PayCommand(plugin, service, messages, router);
        handler.onCommand(payer, command, "pay", args("Steve", "10"));
        String[] click = recorder.payConfirms.getFirst().confirm().command().split(" ", 2)[1].split(" ");
        var changed = new dev.alexisbinh.openeco.service.PaymentRules(true, null, null, BigDecimal.TEN,
                TaxDestination.BURN, 0, false, null, 2, 30000);
        when(service.getPaymentRules("openeco")).thenReturn(changed);
        handler.onCommand(payer, command, "pay", click);
        assertEquals(2, recorder.payConfirms.size());
        handler.onCommand(payer, command, "pay", click);
        assertEquals(2, recorder.payConfirms.size());
        verify(service, never()).payNamedRecipient(any(), any(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    @Test
    void cancellingRequiresANewConfirmationAndAnOldCancelDoesNotClearIt() {
        when(command.getName()).thenReturn("pay");
        var handler = new PayCommand(plugin, service, messages,
                new UiRouter(Logger.getAnonymousLogger(), new UiSettings(true, true), recorder));
        var pay = args("Steve", "10");
        handler.onCommand(payer, command, "pay", pay);
        var cancel = recorder.payConfirms.getFirst().cancel().command().split(" ", 2)[1].split(" ");
        handler.onCommand(payer, command, "pay", cancel);
        handler.onCommand(payer, command, "pay", pay);
        assertEquals(2, recorder.payConfirms.size());
        verify(service, never()).payNamedRecipient(any(), any(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any());
        handler.onCommand(payer, command, "pay", cancel);
        when(service.payNamedRecipient(payerId, targetId, "Steve", "openeco", BigDecimal.TEN, true, rules(BigDecimal.ONE)))
                .thenReturn(PayResult.insufficientFunds());
        handler.onCommand(payer, command, "pay", pay);
        verify(service).payNamedRecipient(payerId, targetId, "Steve", "openeco", BigDecimal.TEN, true, rules(BigDecimal.ONE));
    }

    @Test
    void confirmationAboveThresholdOpensDialog() {
        lenient().when(command.getName()).thenReturn("pay");

        pay(args("Steve", "10"), true);

        assertEquals(1, recorder.payConfirms.size());
        PayConfirmPanel panel = recorder.payConfirms.get(0);
        assertTrue(panel.confirm().command().startsWith("/openeco:pay Steve 10 openeco confirm-"));
        assertTrue(panel.cancel().command().startsWith("/openeco:pay --cancel "));
        verify(payer, never()).sendMessage(any(Component.class));
    }

    @Test
    void confirmCommandIncludesCurrencyArgument() {
        when(service.hasCurrency("coins")).thenReturn(true);
        lenient().when(command.getName()).thenReturn("pay");

        pay(args("Steve", "10", "coins"), true);

        assertTrue(recorder.payConfirms.get(0).confirm().command().startsWith("/openeco:pay Steve 10 coins confirm-"));
    }

    @Test
    void disabledDialogsFallBackToChatConfirmation() {
        lenient().when(command.getName()).thenReturn("pay");

        pay(args("Steve", "10"), false);

        assertTrue(recorder.payConfirms.isEmpty());
        var sent = org.mockito.ArgumentCaptor.forClass(Component.class);
        verify(payer).sendMessage(sent.capture());
        assertTrue(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(sent.getValue()).contains("[Cancel]"));
    }

    @Test
    void disabledPayMenuFallsBackToChatConfirmation() {
        lenient().when(command.getName()).thenReturn("pay");
        YamlConfiguration config = new YamlConfiguration();
        config.set("ui.dialogs.menus.pay", false);
        UiRouter router = new UiRouter(Logger.getLogger("pay-confirm-test"),
                UiSettings.from(config), recorder);

        new PayCommand(plugin, service, messages, router)
                .onCommand(payer, command, "pay", args("Steve", "10"));

        assertTrue(recorder.payConfirms.isEmpty());
        verify(payer).sendMessage(any(Component.class));
    }

    @Test
    void confirmTooltipComesFromMessages() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.dialog-confirm", "CONFIRM");
        config.set("messages.dialog-cancel", "CANCEL");
        config.set("messages.dialog-confirm-tooltip", "yes, really");
        Messages withTooltip = new Messages(config);
        lenient().when(command.getName()).thenReturn("pay");
        UiRouter router = new UiRouter(Logger.getLogger("pay-confirm-test"),
                new UiSettings(true, true), recorder);

        new PayCommand(plugin, service, withTooltip, router)
                .onCommand(payer, command, "pay", args("Steve", "10"));

        assertEquals("yes, really", net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                .plainText().serialize(recorder.payConfirms.get(0).confirm().tooltip()));
    }

    @Test
    void invalidAmountResultRendersReasonPlaceholderWithoutRawTag() {
        lenient().when(command.getName()).thenReturn("pay");
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.invalid-amount", "<red>Invalid amount. <gray><reason>");
        Messages withInvalid = new Messages(config);
        when(service.getPaymentRules("openeco")).thenReturn(rules(new BigDecimal("100")));
        when(service.payNamedRecipient(payerId, targetId, "Steve", "openeco", new BigDecimal("0.001"), true, rules(new BigDecimal("100"))))
                .thenReturn(dev.alexisbinh.openeco.model.PayResult.invalidAmount());

        UiRouter router = new UiRouter(Logger.getLogger("pay-confirm-test"),
                new UiSettings(false, false), recorder);
        new PayCommand(plugin, service, withInvalid, router)
                .onCommand(payer, command, "pay", args("Steve", "0.001"));

        org.mockito.ArgumentCaptor<Component> captor = org.mockito.ArgumentCaptor.forClass(Component.class);
        verify(payer).sendMessage(captor.capture());
        String rendered = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                .plainText().serialize(captor.getValue());
        assertTrue(!rendered.contains("<reason>"), "rendered message must not contain literal <reason>: " + rendered);
    }

    @Test
    void amountRoundingUpToConfirmThresholdStillRequiresConfirmation() {
        lenient().when(command.getName()).thenReturn("pay");
        when(service.getPaymentRules("openeco")).thenReturn(rules(new BigDecimal("100.00")));

        pay(args("Steve", "99.999"), true);

        assertEquals(1, recorder.payConfirms.size());
        verify(service, never()).payNamedRecipient(any(), any(), anyString(), anyString(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    @Test
    void blockedReceiverIsRejectedAtPreviewAndPayWithoutBypassPermission() {
        lenient().when(command.getName()).thenReturn("pay");
        when(payer.hasPermission("openeco.command.pay.bypass-toggle")).thenReturn(false);
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.pay-receiver-blocked", "<red><player> blocked payments");
        Messages withBlocked = new Messages(config);
        UiRouter router = new UiRouter(Logger.getLogger("pay-confirm-test"),
                new UiSettings(true, true), recorder);

        when(service.getPaymentRules("openeco")).thenReturn(rules(BigDecimal.ONE));
        when(service.previewTransfer(payerId, targetId, "openeco", new BigDecimal("10"), false))
                .thenReturn(new TransferPreviewResult(TransferPreviewResult.Status.RECEIVER_BLOCKED,
                        new BigDecimal("10"), new BigDecimal("10"), BigDecimal.ZERO, 0L, null));
        new PayCommand(plugin, service, withBlocked, router)
                .onCommand(payer, command, "pay", args("Steve", "10"));
        assertTrue(recorder.payConfirms.isEmpty());

        when(service.getPaymentRules("openeco")).thenReturn(rules(new BigDecimal("100")));
        when(service.payNamedRecipient(payerId, targetId, "Steve", "openeco", new BigDecimal("5"), false, rules(new BigDecimal("100"))))
                .thenReturn(dev.alexisbinh.openeco.model.PayResult.receiverBlocked());
        new PayCommand(plugin, service, withBlocked, router)
                .onCommand(payer, command, "pay", args("Steve", "5"));

        org.mockito.ArgumentCaptor<Component> sent = org.mockito.ArgumentCaptor.forClass(Component.class);
        verify(payer, org.mockito.Mockito.times(2)).sendMessage(sent.capture());
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        assertEquals("Steve blocked payments", plain.serialize(sent.getAllValues().get(0)));
        assertEquals("Steve blocked payments", plain.serialize(sent.getAllValues().get(1)));
    }

    @Test
    void perCurrencyConfirmThresholdUsesRequestedCurrency() {
        lenient().when(command.getName()).thenReturn("pay");
        when(service.hasCurrency("gems")).thenReturn(true);
        when(service.getPaymentRules("gems")).thenReturn(rules(new BigDecimal("5")));

        pay(args("Steve", "5", "gems"), true);

        assertEquals(1, recorder.payConfirms.size());
        verify(service, org.mockito.Mockito.atLeastOnce()).getPaymentRules("gems");
    }

    @Test
    void invalidAmountIsRejectedBeforeColdLookup() {
        lenient().when(command.getName()).thenReturn("pay");
        lenient().when(service.isLazyAccountModeEnabled()).thenReturn(true);

        pay(args("UnknownPlayer", "not-a-number"), false);

        verify(service, never()).isAccountNameCached(anyString());
        verify(service, never()).findByNameAsync(anyString());
    }

    @Test
    void amountArgumentRejectsMinValueScaleCleanly() {
        AmountArgument.AmountParse parsed = AmountArgument.parse("1E+2147483648", false);
        assertEquals("invalid-amount", parsed.messageKey());
    }

    @Test
    void enabledPayReceivedSoundIsPlayedToOnlineRecipient() {
        Player recipient = onlineRecipientAfterSuccessfulPay();
        when(service.getPayReceivedSound()).thenReturn(new NotificationSound(
                true, Key.key("entity.experience_orb.pickup"), 0.8F, 1.5F));

        pay(args("Steve", "5"), true);

        org.mockito.ArgumentCaptor<Sound> played = org.mockito.ArgumentCaptor.forClass(Sound.class);
        verify(recipient).playSound(played.capture());
        assertEquals(Key.key("entity.experience_orb.pickup"), played.getValue().name());
        assertEquals(0.8F, played.getValue().volume());
        assertEquals(1.5F, played.getValue().pitch());
    }

    @Test
    void disabledPayReceivedSoundIsNotPlayed() {
        Player recipient = onlineRecipientAfterSuccessfulPay();
        when(service.getPayReceivedSound()).thenReturn(NotificationSound.PAY_RECEIVED_DEFAULT);

        pay(args("Steve", "5"), true);

        verify(recipient).sendMessage(any(Component.class));
        verify(recipient, never()).playSound(any(Sound.class));
    }

    @Test
    void enabledPaySentSoundIsPlayedToPayerOnSuccess() {
        onlineRecipientAfterSuccessfulPay();
        when(service.getPaySentSound()).thenReturn(new NotificationSound(
                true, Key.key("block.note_block.chime"), 0.7F, 1.0F));

        pay(args("Steve", "5"), true);

        org.mockito.ArgumentCaptor<Sound> played = org.mockito.ArgumentCaptor.forClass(Sound.class);
        verify(payer).playSound(played.capture());
        assertEquals(Key.key("block.note_block.chime"), played.getValue().name());
        assertEquals(0.7F, played.getValue().volume());
    }

    @Test
    void paySentSoundIsNotPlayedWhenPaymentFails() {
        lenient().when(command.getName()).thenReturn("pay");
        when(service.getPaymentRules("openeco")).thenReturn(rules(null));
        when(service.payNamedRecipient(payerId, targetId, "Steve", "openeco", new BigDecimal("5"), true, rules(null)))
                .thenReturn(PayResult.insufficientFunds());
        lenient().when(service.getPaySentSound()).thenReturn(new NotificationSound(
                true, Key.key("block.note_block.chime"), 1.0F, 1.0F));

        pay(args("Steve", "5"), true);

        verify(payer, never()).playSound(any(Sound.class));
    }

    private Player onlineRecipientAfterSuccessfulPay() {
        lenient().when(command.getName()).thenReturn("pay");
        Player recipient = org.mockito.Mockito.mock(Player.class);
        Server server = org.mockito.Mockito.mock(Server.class);
        when(payer.getServer()).thenReturn(server);
        when(server.getPlayer(targetId)).thenReturn(recipient);
        when(service.getPaymentRules("openeco")).thenReturn(rules(null));
        when(service.payNamedRecipient(payerId, targetId, "Steve", "openeco", new BigDecimal("5"), true, rules(null)))
                .thenReturn(PayResult.success(new BigDecimal("5"), new BigDecimal("5"), BigDecimal.ZERO));
        return recipient;
    }

    private void pay(String[] args, boolean dialogsEnabled) {
        UiRouter router = new UiRouter(Logger.getLogger("pay-confirm-test"),
                new UiSettings(dialogsEnabled, true), recorder);
        new PayCommand(plugin, service, messages, router)
                .onCommand(payer, command, "pay", args);
    }

    private static String[] args(String... values) {
        return values;
    }
}
