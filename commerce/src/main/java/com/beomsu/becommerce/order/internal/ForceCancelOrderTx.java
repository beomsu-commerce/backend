package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.PaymentForceCanceledEvent;
import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.point.PointService;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 강제 취소를 주문에 반영하는 트랜잭션(ADR-097). 재시도가 매번 새 트랜잭션이 되도록 리스너와 빈을 나눴다.
 */
@Component
public class ForceCancelOrderTx {

    private final OrderRepository orderRepository;
    private final PaymentService paymentService;
    private final PointService pointService;
    private final OrderClosure closure;

    ForceCancelOrderTx(OrderRepository orderRepository, PaymentService paymentService, PointService pointService,
                       OrderClosure closure) {
        this.orderRepository = orderRepository;
        this.paymentService = paymentService;
        this.pointService = pointService;
        this.closure = closure;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void apply(PaymentForceCanceledEvent event) {
        // 첫 읽기가 주문의 잠금 읽기여야 기다린 뒤의 조회가 앞 트랜잭션의 커밋을 본다
        Order order = orderRepository.findByOrderNoForUpdate(event.orderNo()).orElse(null);
        if (order == null || !paymentService.isCurrentAttempt(event.orderNo(), event.paymentId())) {
            return;
        }
        if (order.getStatus() == OrderStatus.PAYMENT_IN_PROGRESS) {
            // 발행 기록에 미완료로 남겨 주문이 확정된 뒤 다시 처리한다
            throw new IllegalStateException("결제 진행 중인 주문이라 강제 취소 반영을 미룹니다: " + event.orderNo());
        }
        if (order.getStatus() != OrderStatus.PAID && order.getStatus() != OrderStatus.CANCELED) {
            return;
        }
        pointService.reverseEarnOnce(order.getUserId(),
                event.cancelAmount() * CheckoutTx.EARN_RATE_PERCENT / 100, order.getOrderNo(),
                "FORCE_CANCEL:" + event.requestId());
        if (closure.closeWithoutRestock(order)) {
            orderRepository.saveAndFlush(order);
        }
    }
}
