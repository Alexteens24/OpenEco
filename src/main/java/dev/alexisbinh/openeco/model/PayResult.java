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

import java.math.BigDecimal;

public final class PayResult {

    public enum Status { SUCCESS, UNKNOWN_CURRENCY, COOLDOWN, INSUFFICIENT_FUNDS, ACCOUNT_NOT_FOUND, BALANCE_LIMIT, CANCELLED, PAY_DISABLED, TOO_HIGH, TOO_LOW, INVALID_AMOUNT, SELF_TRANSFER, FROZEN, RECEIVER_BLOCKED, ZERO_RECEIVED }

    private final Status status;
    private final BigDecimal sent;
    private final BigDecimal received;
    private final BigDecimal tax;
    private final BigDecimal minimumAmount;
    private final long cooldownRemainingMs;
    private final long receivedTransactionId;

    private PayResult(Status status, BigDecimal sent, BigDecimal received,
                      BigDecimal tax, BigDecimal minimumAmount, long cooldownRemainingMs) {
        this(status, sent, received, tax, minimumAmount, cooldownRemainingMs, 0L);
    }

    private PayResult(Status status, BigDecimal sent, BigDecimal received,
                      BigDecimal tax, BigDecimal minimumAmount, long cooldownRemainingMs,
                      long receivedTransactionId) {
        this.receivedTransactionId = receivedTransactionId;
        this.status = status;
        this.sent = sent;
        this.received = received;
        this.tax = tax;
        this.minimumAmount = minimumAmount;
        this.cooldownRemainingMs = cooldownRemainingMs;
    }

    public static PayResult success(BigDecimal sent, BigDecimal received, BigDecimal tax) {
        return new PayResult(Status.SUCCESS, sent, received, tax, null, 0);
    }

    /**
     * @param receivedTransactionId history id of the recipient's {@code PAY_RECEIVED} row, or 0 when
     *                              the payment was not written through the database
     */
    public static PayResult success(BigDecimal sent, BigDecimal received, BigDecimal tax,
                                    long receivedTransactionId) {
        return new PayResult(Status.SUCCESS, sent, received, tax, null, 0, receivedTransactionId);
    }

    public static PayResult unknownCurrency() {
        return new PayResult(Status.UNKNOWN_CURRENCY, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult onCooldown(long remainingMs) {
        return new PayResult(Status.COOLDOWN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, remainingMs);
    }

    public static PayResult insufficientFunds() {
        return new PayResult(Status.INSUFFICIENT_FUNDS, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult accountNotFound() {
        return new PayResult(Status.ACCOUNT_NOT_FOUND, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult balanceLimit() {
        return new PayResult(Status.BALANCE_LIMIT, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult cancelled() {
        return new PayResult(Status.CANCELLED, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult zeroReceived(BigDecimal sent, BigDecimal tax) {
        return new PayResult(Status.ZERO_RECEIVED, sent, BigDecimal.ZERO, tax, null, 0);
    }

    public static PayResult disabled() {
        return new PayResult(Status.PAY_DISABLED, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult tooHigh() {
        return new PayResult(Status.TOO_HIGH, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult tooLow(BigDecimal minimum) {
        return new PayResult(Status.TOO_LOW, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, minimum, 0);
    }

    public static PayResult invalidAmount() {
        return new PayResult(Status.INVALID_AMOUNT, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult selfTransfer() {
        return new PayResult(Status.SELF_TRANSFER, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult frozen() {
        return new PayResult(Status.FROZEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public static PayResult receiverBlocked() {
        return new PayResult(Status.RECEIVER_BLOCKED, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null, 0);
    }

    public boolean isSuccess()              { return status == Status.SUCCESS; }
    public Status getStatus()               { return status; }
    public BigDecimal getSent()             { return sent; }
    public BigDecimal getReceived()         { return received; }
    public BigDecimal getTax()              { return tax; }
    public BigDecimal getMinimumAmount()    { return minimumAmount; }
    public long getCooldownRemainingMs()    { return cooldownRemainingMs; }
    /** History id of the recipient's {@code PAY_RECEIVED} row, or 0 when unknown. */
    public long getReceivedTransactionId()  { return receivedTransactionId; }
}
