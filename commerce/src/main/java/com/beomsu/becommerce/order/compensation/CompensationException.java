package com.beomsu.becommerce.order.compensation;

import com.beomsu.becommerce.shared.DomainException;

/** 보상 태스크 어드민 예외. code는 10-API-스펙 문서의 에러 코드 체계와 일치한다. */
public class CompensationException extends DomainException {

    private CompensationException(String code, String message) {
        super(code, message);
    }

    static CompensationException notFound(Long id) {
        return new CompensationException("COMPENSATION_NOT_FOUND", "보상 태스크를 찾을 수 없습니다: " + id);
    }

    static CompensationException busy() {
        return new CompensationException("INVALID_STATE_TRANSITION",
                "다른 요청이 이 보상 태스크를 처리 중입니다. 잠시 후 상태를 확인하십시오.");
    }

    static CompensationException notRetryable(CompensationStatus status) {
        return new CompensationException("INVALID_STATE_TRANSITION",
                "FAILED 상태의 보상 태스크만 재시도할 수 있습니다. 현재 상태: " + status);
    }
}
