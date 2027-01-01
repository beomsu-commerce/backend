package com.beomsu.becommerce.catalog;

import com.beomsu.becommerce.shared.DomainException;

/** 상품 카탈로그 도메인 예외. code는 10-API-스펙 문서의 에러 코드 체계와 일치한다. */
public class CatalogException extends DomainException {

    // internal 의 Product 와 CatalogQueryService 가 던지므로 public 이다
    public CatalogException(String code, String message) {
        super(code, message);
    }

    public static CatalogException productNotFound(long productId) {
        return new CatalogException("PRODUCT_NOT_FOUND", "상품을 찾을 수 없습니다: " + productId);
    }
}
