package com.beomsu.becommerce.payment.pg;

/** 취소를 지원하지 않는 PG. 보내지 않았고, 다시 보내도 같다. */
public class PgCancelUnsupportedException extends UnsupportedOperationException implements PgCancelNotSent {

    public PgCancelUnsupportedException(String message) {
        super(message);
    }
}
