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

    /** 부분 취소를 나눠 회수하면 끝수가 남는다. 닫을 때 남은 적립을 모두 걷는다. */
    void reverseRemainingEarn(Order order) {
        pointService.reverseRemainingEarn(order.getUserId(), order.getOrderNo());
    }

    private boolean nothingLeft(String orderNo) {
        return paymentService.cardBalance(orderNo)
                + pointService.refundableAmount(orderNo)
                + walletService.refundableAmount(orderNo) == 0;
    }
}
