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

package dev.alexisbinh.openeco.model;

import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * A {@code PAY_RECEIVED} transaction row together with its storage id, used to notify a recipient
 * about a payment that was written by another backend.
 *
 * @param id          monotonically increasing {@code transactions.id}
 * @param targetId    account that received the money
 * @param senderId    account that sent it, or {@code null} when unknown
 * @param amount      amount credited to the recipient
 * @param currencyId  currency of the payment, or {@code null} for legacy rows (default currency)
 * @param timestamp   {@code ts} of the row in milliseconds, taken from the writing backend's clock
 */
public record ReceivedPayment(long id, UUID targetId, @Nullable UUID senderId, BigDecimal amount,
                              @Nullable String currencyId, long timestamp) {
}
