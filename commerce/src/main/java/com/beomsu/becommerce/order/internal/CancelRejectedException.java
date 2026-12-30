package com.beomsu.becommerce.order.internal;

/** 아무것도 내보내거나 바꾸기 전에 거절한 취소(ADR-098). 줄 취소면 진행 표식을 풀어도 된다. */
class CancelRejectedException extends OrderException {

    CancelRejectedException(String code, String message) {
        super(code, message);
    }
}
