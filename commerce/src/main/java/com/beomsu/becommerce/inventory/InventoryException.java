package com.beomsu.becommerce.inventory;

import com.beomsu.becommerce.shared.DomainException;

/** 재고 도메인 예외. code는 10-API-스펙 문서의 에러 코드 체계와 일치한다. */
public class InventoryException extends DomainException {

    // internal 의 Stock 도 던지므로 public 이다
    public InventoryException(String code, String message) {
        super(code, message);
    }

    public static InventoryException outOfStock(long productId) {
        return new InventoryException("OUT_OF_STOCK", "재고가 부족합니다: 상품 " + productId);
    }
}
