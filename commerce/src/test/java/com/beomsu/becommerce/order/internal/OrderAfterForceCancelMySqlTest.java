package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.payment.forcecancel.ForceCancelService;
import com.beomsu.becommerce.point.PointService;
import com.beomsu.becommerce.reconciliation.integrity.Invariant;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 카드가 전액 환불된 뒤 주문 · 재고 · 포인트 · 에스크로가 어떻게 남는지 실 MySQL 로 본다.
 * 판정은 정합성 검사의 "주문은 PAID 인데 승인된 결제가 없다" 규칙으로 한다.
 */
@Tag("integration")
@SpringBootTest
class OrderAfterForceCancelMySqlTest extends StockReservationTestSupport {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "OrderAfterForceCancel");
    }

    @Autowired ForceCancelService forceCancelService;
    @Autowired CancelService cancelService;
    @Autowired PurchaseConfirmationService purchaseConfirmationService;
    @Autowired PointService pointService;

    private final long userId = user();

    @Test
    @DisplayName("대조군: 고객이 전액 취소하면 정합성 규칙을 어기지 않는다")
    void customerFullCancel() throws Exception {
        long productId = product(3);
        String orderNo = order(userId, productId);
        pay(orderNo, userId, "pk-" + UUID.randomUUID());
        report("승인 뒤", orderNo, productId);

        cancelService.cancel(orderNo, 10_000, "변심", userId);

        awaitEscrow(orderNo, "REFUNDED");
        report("고객 전액 취소 뒤", orderNo, productId);
        assertThat(paidWithoutPayment(orderNo)).isFalse();
        assertThat(orderStatus(orderNo)).isEqualTo("CANCELED");
    }

    @Test
    @DisplayName("카드만 쓴 주문을 전액 강제 취소해도 정합성 규칙을 어기지 않는다")
    void forceFullCancelOfCardOnlyOrder() throws Exception {
        long productId = product(3);
        String orderNo = order(userId, productId);
        pay(orderNo, userId, "pk-" + UUID.randomUUID());

        forceCancel(orderNo, 10_000);

        awaitEscrow(orderNo, "REFUNDED");
        report("강제 전액 취소 뒤", orderNo, productId);
        System.out.println("구매 확정 시도: " + codeOf(() -> purchaseConfirmationService.confirmPurchase(orderNo, userId)));
        System.out.println("고객 취소 시도: " + codeOf(() -> cancelService.cancel(orderNo, 10_000, "변심", userId)));
        assertThat(paidWithoutPayment(orderNo)).as("주문은 PAID 인데 승인된 결제가 없음").isFalse();
    }

    @Test
    @DisplayName("포인트를 함께 쓴 주문의 카드를 전액 강제 취소해도 정합성 규칙을 어기지 않는다")
    void forceFullCancelOfMixedOrder() throws Exception {
        long productId = product(3);
        pointService.earn(userId, 6_000, "seed-" + UUID.randomUUID());
        String orderNo = order(userId, productId);
        checkoutService.confirm(orderNo, "pk-" + UUID.randomUUID(), Money.krw(4_000), 6_000, 0, userId);
        report("승인 뒤", orderNo, productId);

        forceCancel(orderNo, 4_000);

        awaitEscrow(orderNo, "REFUNDED");
        report("카드 몫 강제 전액 취소 뒤", orderNo, productId);
        System.out.println("고객의 남은 포인트 몫 취소 시도: "
                + codeOf(() -> cancelService.cancel(orderNo, 6_000, "변심", userId)));
        report("남은 몫 취소 뒤", orderNo, productId);
        assertThat(paidWithoutPayment(orderNo)).as("주문은 PAID 인데 승인된 결제가 없음").isFalse();
    }

    private void forceCancel(String orderNo, long amount) {
        long paymentId = jdbc.queryForObject("select id from payments where order_no = ?", Long.class, orderNo);
        long id = forceCancelService.request(paymentId, amount, "분쟁 정정", "maker").id();
        assertThat(forceCancelService.approve(id, "checker").status()).isEqualTo("EXECUTED");
    }

    private boolean paidWithoutPayment(String orderNo) {
        return jdbc.queryForList("select ref from (" + Invariant.ORDER_PAID_PAYMENT_NOT_DONE.sql()
                        + ") v where ref = ?", String.class,
                java.sql.Timestamp.valueOf("2099-01-01 00:00:00"), orderNo).size() == 1;
    }

    /** 결제 취소 이벤트의 소비가 끝났는지를 에스크로 상태로 본다. */
    private void awaitEscrow(String orderNo, String expected) throws InterruptedException {
        String status = null;
        for (int i = 0; i < 100 && !expected.equals(status); i++) {
            status = jdbc.queryForList("select status from escrow_holds where order_no = ?", String.class, orderNo)
                    .stream().findFirst().orElse(null);
            Thread.sleep(100);
        }
        assertThat(status).as("에스크로").isEqualTo(expected);
    }

    private void report(String when, String orderNo, long productId) {
        System.out.printf("[%s] 주문=%s 결제=%s 재고=%d 포인트 잔액=%d 환불 가능한 포인트=%d%n", when,
                orderStatus(orderNo),
                jdbc.queryForObject("select status from payments where order_no = ?", String.class, orderNo),
                stock(productId), pointService.balance(userId), pointService.refundableAmount(orderNo));
    }

    private static String codeOf(Supplier<?> work) {
        try {
            return "성공 " + work.get();
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }
}
