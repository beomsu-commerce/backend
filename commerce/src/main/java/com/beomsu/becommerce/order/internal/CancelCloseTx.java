package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.point.PointService;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마치지 못한 고객 취소를 사람이 마감하는 트랜잭션(ADR-098, ADR-099). 정산과 같은 순서(주문, 취소 행)로 잠가 먼저 끝난 쪽만
 * 남는다. 포인트, 월렛, 적립, 재고는 움직이지 않는다. 정산이 실패하는 까닭이 그쪽에 있을 수 있다.
 */
@Component
class CancelCloseTx {

    private final OrderRepository orderRepository;
    private final CustomerCancelRepository customerCancels;
    private final StockCheckRepository stockChecks;
    private final OrderClosure closure;
    private final PointService pointService;
    private final CancelTx cancelTx;

    CancelCloseTx(OrderRepository orderRepository, CustomerCancelRepository customerCancels,
                  StockCheckRepository stockChecks, OrderClosure closure, PointService pointService,
                  CancelTx cancelTx) {
        this.orderRepository = orderRepository;
        this.customerCancels = customerCancels;
        this.stockChecks = stockChecks;
        this.closure = closure;
        this.pointService = pointService;
        this.cancelTx = cancelTx;
    }

    /** 주문 행의 잠금 읽기가 첫 읽기여야 뒤의 조회가 앞 트랜잭션의 커밋을 본다. */
    @Transactional
    public CustomerCancelAdminService.CustomerCancelView close(String orderNo, long cancelId, String admin,
                                                                String reason) {
        Order order = orderRepository.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));
        CustomerCancel row = customerCancels.findByIdForUpdate(cancelId)
                .orElseThrow(() -> CustomerCancelAdminService.notFound(cancelId));
        if (row.getStatus().unresolved()) {
            // 장부도 주문도 움직이지 않는다. 막고 있던 취소만 풀고 대사로 넘긴다(ADR-099)
            cancelTx.requireConfirmable(row, false);
            cancelTx.releaseClaimOf(order, row);
            row.close(admin, reason, null);
            customerCancels.saveAndFlush(row);
            return CustomerCancelAdminService.CustomerCancelView.of(row);
        }
        if (row.getStatus() != CustomerCancelStatus.SETTLING) {
            throw new OrderException("CUSTOMER_CANCEL_ALREADY_FINISHED", "이미 끝난 취소입니다: " + row.getStatus());
        }
        order.markCancelAttempted();
        if (row.getOrderItemId() != null) {
            order.releaseLineCancel();
        }
        long unrecovered;
        if (order.getStatus() == OrderStatus.CANCELED) {
            unrecovered = pointService.unreversedEarn(orderNo);
        } else if (order.getStatus() == OrderStatus.PAID && closure.nothingLeft(orderNo)) {
            // 취소할 금액이 없는 주문을 PAID 로 두면 고객이 닫을 길이 없다. 재고는 확인 목록에서 사람이 정한다
            order.cancel();
            if (stockChecks.findByOrderNo(orderNo).isEmpty()) {
                stockChecks.saveAndFlush(StockCheck.pending(orderNo));
            }
            unrecovered = pointService.unreversedEarn(orderNo);
        } else {
            // 이 취소의 카드 몫만큼은 걷지 못한다. 돌려주지 못한 월렛은 다시 취소할 때 함께 걷는다
            unrecovered = Math.min(row.getPlanCard() * CheckoutTx.EARN_RATE_PERCENT / 100,
                    pointService.unreversedEarn(orderNo));
        }
        orderRepository.saveAndFlush(order);
        row.close(admin, reason, unrecovered);
        customerCancels.saveAndFlush(row);
        return CustomerCancelAdminService.CustomerCancelView.of(row);
    }
}
