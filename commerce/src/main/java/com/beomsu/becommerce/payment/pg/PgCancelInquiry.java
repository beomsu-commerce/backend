package com.beomsu.becommerce.payment.pg;

import java.util.List;

/**
 * 강제 취소용 PG 조회 결과(ADR-095). 읽지 못한 것과 "취소가 없음"을 섞지 않는다.
 * {@code balanceAmount} 와 {@code cancels} 는 {@link Kind#FOUND} 일 때만 뜻이 있다.
 */
public record PgCancelInquiry(Kind kind, long balanceAmount, List<PgCancelEntry> cancels) {

    public enum Kind {
        /** 승인된 결제(전액 · 부분 취소 포함)의 정상 응답 */
        FOUND,
        /** 404, 빈 응답, 그 밖의 상태, 조회 미지원 */
        UNKNOWN,
        /** 취소 자체를 지원하지 않는 PG */
        CANCEL_UNSUPPORTED
    }

    public static PgCancelInquiry found(long balanceAmount, List<PgCancelEntry> cancels) {
        return new PgCancelInquiry(Kind.FOUND, balanceAmount, List.copyOf(cancels));
    }

    public static PgCancelInquiry unknown() {
        return new PgCancelInquiry(Kind.UNKNOWN, 0, List.of());
    }

    public static PgCancelInquiry cancelUnsupported() {
        return new PgCancelInquiry(Kind.CANCEL_UNSUPPORTED, 0, List.of());
    }
}
