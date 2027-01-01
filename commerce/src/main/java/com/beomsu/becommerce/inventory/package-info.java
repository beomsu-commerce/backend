/**
 * 재고(inventory) 모듈. 재고 수량, 예약, 차감 전략을 소유한다(ADR-100).
 *
 * <p>승인 시점 차감은 결제 확정과 한 DB 트랜잭션이어야 하므로, 재고 메서드는 호출한 쪽의 트랜잭션에 합류한다.
 *
 * <p>밖에 내주는 것은 루트의 타입뿐이다. {@code order}는 예약과 차감을, 상품은 {@code StockLevels}를,
 * 추천은 {@code StockAvailabilityFacts}와 {@code ExperimentStockChurn}을 쓴다. 엔티티와 리포지토리는
 * {@code internal}에 둔다.
 *
 * <p>{@code queue} 의존은 대기열의 매진 판정({@code QueueSoldOutGate}) 구현 때문이다.
 */
@org.springframework.modulith.ApplicationModule(
        allowedDependencies = { "shared", "queue" }
)
package com.beomsu.becommerce.inventory;
