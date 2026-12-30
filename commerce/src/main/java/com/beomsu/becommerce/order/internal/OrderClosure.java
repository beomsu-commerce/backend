package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.PaymentService;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.wallet.WalletService;
import org.springframework.stereotype.Component;

/**
 * 돌려줄 돈이 남지 않은 주문을 닫는 판정(ADR-097). 강제 취소 리스너와 고객 취소의 정산이 함께 쓴다.
 *
 * <p>주문 행을 첫 읽기로 잠근 트랜잭션에서만 부른다. 결제는 잠그지 않고 읽기만 한다. 주문 저장은 호출자가 한다.
 */
@Component
class OrderClosure {

    private final PaymentService paymentService;
    private final PointService pointService;
    private final WalletService walletService;
    private final StockCheckRepository stockChecks;

    OrderClosure(PaymentService paymentService, PointService pointService, WalletService walletService,
                 StockCheckRepository stockChecks) {
        this.paymentService = paymentService;
        this.pointService = pointService;
        this.walletService = walletService;
        this.stockChecks = stockChecks;
    }

    /**
     * {@code PAID} 이고 지금 카드 · 포인트 · 월렛 잔액의 합이 0이면 닫는다. 재고는 되돌리지 않고 확인 목록에 적는다.
     *
     * @return 이번에 닫았으면 true
     */
    boolean closeWithoutRestock(Order order) {
        if (order.getStatus() != OrderStatus.PAID || !nothingLeft(order.getOrderNo())) {
            return false;
        }
        order.cancel();
        reverseRemainingEarn(order);
        stockChecks.saveAndFlush(StockCheck.pending(order.getOrderNo()));
        return true;
    }

    /**
     * 닫힌 주문의 남은 재고가 이미 돌아왔는지. 고객의 전액 취소는 닫을 때 되돌리고, 확인 목록에 적힌 주문은
     * 운영자가 {@code RESTORED} 로 정했을 때만 되돌린다.
     */
    boolean alreadyRestocked(Order order) {
        return order.getStatus() == OrderStatus.CANCELED && stockChecks.findByOrderNo(order.getOrderNo())
                .map(check -> check.getStatus() == StockCheckStatus.RESTORED)
                .orElse(true);
    }

    /** 부분 취소를 나눠 회수하면 끝수가 남는다. 닫을 때 남은 적립을 모두 걷는다. */
    void reverseRemainingEarn(Order order) {
        pointService.reverseRemainingEarn(order.getUserId(), order.getOrderNo());
    }

    /** 지금 읽은 카드 · 포인트 · 월렛 잔액의 합이 0인지. */
    boolean nothingLeft(String orderNo) {
        return paymentService.cardBalance(orderNo)
                + pointService.refundableAmount(orderNo)
                + walletService.refundableAmount(orderNo) == 0;
    }
}
