package com.beomsu.becommerce.payment.pg;

/** 취소를 보낼 경로가 없거나 어느 경로에도 닿지 않았다. 보내지 않았다. */
public class PgRouteUnavailableException extends IllegalStateException implements PgCancelNotSent {

    public PgRouteUnavailableException(String message) {
        super(message);
    }
}
