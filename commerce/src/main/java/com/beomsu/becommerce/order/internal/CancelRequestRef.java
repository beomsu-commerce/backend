package com.beomsu.becommerce.order.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 고객 취소 요청의 식별과 내용(ADR-098). 요청 키는 경로와 멱등키를 함께 해시해, 멱등 기록과 범위가 같다.
 *
 * @param orderItemId 줄 취소의 줄, 금액 취소면 null
 * @param amount      금액 취소의 금액, 줄 취소면 null
 */
record CancelRequestRef(String requestKey, Long orderItemId, Long amount) {

    static CancelRequestRef ofAmount(String idempotencyKey, long amount) {
        return new CancelRequestRef(hash("amount\n" + idempotencyKey), null, amount);
    }

    static CancelRequestRef ofLine(String idempotencyKey, long orderItemId) {
        return new CancelRequestRef(hash("line/" + orderItemId + "\n" + idempotencyKey), orderItemId, null);
    }

    boolean sameContent(CustomerCancel recorded) {
        return Objects.equals(orderItemId, recorded.getOrderItemId()) && Objects.equals(amount, recorded.getCancelAmount());
    }

    private static String hash(String input) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
