package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.shared.AppClock;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 재고를 되돌리지 않고 닫은 주문의 확인 목록(ADR-097). 주문마다 한 행이고, 결정은 한 번만 남는다.
 */
@Entity
@Table(name = "stock_checks")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StockCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64, unique = true)
    private String orderNo;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private StockCheckStatus status;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(length = 100)
    private String decidedBy;

    private Instant decidedAt;

    private StockCheck(String orderNo) {
        this.orderNo = orderNo;
        this.status = StockCheckStatus.PENDING;
        this.createdAt = AppClock.now();
    }

    static StockCheck pending(String orderNo) {
        return new StockCheck(orderNo);
    }

    void decide(StockCheckStatus decision, String admin) {
        if (status != StockCheckStatus.PENDING) {
            throw new OrderException("STOCK_CHECK_ALREADY_DECIDED",
                    "이미 끝난 재고 확인입니다: %s (%s)".formatted(status, decidedBy));
        }
        this.status = decision;
        this.decidedBy = admin;
        this.decidedAt = AppClock.now();
    }
}
