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

package dev.alexisbinh.openeco.listener;

import dev.alexisbinh.openeco.Messages;
import dev.alexisbinh.openeco.model.ReceivedPayment;
import dev.alexisbinh.openeco.service.AccountService;
import dev.alexisbinh.openeco.service.NotificationSound;
import dev.alexisbinh.openeco.service.ReceivedPaymentSink;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.UUID;

/**
 * Tells an online player about a {@code /pay} that was written by another backend, using the same
 * {@code pay-received} message and sound as a payment made on this backend.
 */
public final class ReceivedPaymentNotifier implements ReceivedPaymentSink {

    private final JavaPlugin plugin;
    private final AccountService service;
    private final Messages messages;

    public ReceivedPaymentNotifier(JavaPlugin plugin, AccountService service, Messages messages) {
        this.plugin = plugin;
        this.service = service;
        this.messages = messages;
    }

    @Override
    public void onPaymentReceived(UUID recipientId, ReceivedPayment payment, String senderName) {
        Player recipient = plugin.getServer().getPlayer(recipientId);
        if (recipient == null) {
            return;
        }
        String currencyId = payment.currencyId() != null && !payment.currencyId().isBlank()
                ? payment.currencyId()
                : service.getCurrencyId();
        String amount = service.format(payment.amount(), currencyId);
        recipient.getScheduler().run(plugin, task -> {
            messages.send(recipient, "pay-received",
                    Placeholder.unparsed("amount", amount),
                    Placeholder.unparsed("player", senderName));
            NotificationSound sound = service.getPayReceivedSound();
            if (sound != null && sound.enabled()) {
                recipient.playSound(sound.toSound());
            }
        }, () -> { });
    }
}
