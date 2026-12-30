package com.beomsu.becommerce.payment.pg;

import com.beomsu.becommerce.shared.AppClock;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 강제 취소의 PG 조회 · 멱등키 · 거절 분류(ADR-095). */
class PgCancelLookupTest {

    @Test
    @DisplayName("회복탄력 · 라우팅을 거쳐도 조회가 승인한 PG 로 간다(#543 과 같은 누락 방지)")
    void lookupKeepsProvider() {
        PgClient first = mock(PgClient.class);
        PgClient second = mock(PgClient.class);
        PgCancelInquiry found = PgCancelInquiry.found(5_000, List.of());
        when(second.lookupCancellation("pk", "second")).thenReturn(found);
        ResilientPgClient pg = new ResilientPgClient(new RoutingPgClient(List.of(
                RoutingPgClient.PgRoute.of("first", first, 10),
                RoutingPgClient.PgRoute.of("second", second, 5))));

        assertThat(pg.lookupCancellation("pk", "second")).isEqualTo(found);
        verify(second).lookupCancellation("pk", "second");
        verifyNoInteractions(first);
    }

    @Test
    @DisplayName("조회를 구현하지 않은 PG 와 경로에 없는 PG 는 \"알 수 없음\"")
    void unknownByDefault() {
        PgClient plain = new PgClient() {
            public PgApproveResult approve(PgApproveCommand command) {
                return null;
            }

            public PgCancelResult cancel(PgCancelCommand command) {
                return null;
            }

            public PgQueryResult query(String paymentKey) {
                return null;
            }
        };
        assertThat(plain.lookupCancellation("pk", null).kind()).isEqualTo(PgCancelInquiry.Kind.UNKNOWN);
        RoutingPgClient routing = new RoutingPgClient(List.of(RoutingPgClient.PgRoute.of("first", plain, 1)));
        assertThat(routing.lookupCancellation("pk", "gone").kind()).isEqualTo(PgCancelInquiry.Kind.UNKNOWN);
    }

    @Test
    @DisplayName("보낼 경로가 없으면 보내지 않았다는 예외(기존 IllegalStateException 의 하위 타입)이고 paymentKey 를 담지 않는다")
    void noRouteIsNotSent() {
        RoutingPgClient routing = new RoutingPgClient(List.of(
                RoutingPgClient.PgRoute.of("first", mock(PgClient.class), 1)));

        assertThatThrownBy(() -> routing.cancel(new PgCancelCommand("pk-secret", 1_000, "x", 1, "gone")))
                .isInstanceOf(IllegalStateException.class)
                .isInstanceOf(PgCancelNotSent.class)
                .hasMessageNotContaining("pk-secret");
    }

    @Test
    @DisplayName("강제 취소의 멱등키는 요청 번호이고 고객 취소의 키는 그대로")
    void idempotencyKeys() {
        assertThat(PgCancelCommand.forceCancel("pk", 1_000, "r", null, 7).idempotencyKey())
                .isEqualTo("cancel:pk:force:7");
        assertThat(new PgCancelCommand("pk", 1_000, "r", 2).idempotencyKey()).isEqualTo("cancel:pk:2");
    }

    @Test
    @DisplayName("가짜 PG 는 승인한 결제의 남은 금액과 취소 이력을 돌려주고, 모르는 결제는 알 수 없음")
    void fakePgSupportsLookup() {
        FakePgClient fake = new FakePgClient();
        fake.approve(new PgApproveCommand("pk", "ord", 10_000));
        PgCancelCommand command = PgCancelCommand.forceCancel("pk", 4_000, "r [FC-1-a]", null, 1);
        fake.cancel(command);
        fake.cancel(command);   // 같은 멱등키

        PgCancelInquiry inquiry = fake.lookupCancellation("pk", null);

        assertThat(inquiry.balanceAmount()).isEqualTo(6_000);
        assertThat(inquiry.cancels()).singleElement().satisfies(c -> {
            assertThat(c.reason()).isEqualTo("r [FC-1-a]");
            assertThat(c.status()).isEqualTo("DONE");
            assertThat(c.canceledAt()).isBeforeOrEqualTo(AppClock.now());
        });
        assertThat(fake.lookupCancellation("other", null).kind()).isEqualTo(PgCancelInquiry.Kind.UNKNOWN);
    }

    @Test
    @DisplayName("토스 조회 응답: 승인된 상태만 읽고 취소 시각은 오프셋까지 읽는다")
    void tossInquiryMapping() {
        var cancel = new TossPgClient.TossPayment.Cancel("t1", 3_000L, "사유", "DONE", "2026-12-30T23:59:59+09:00");
        PgCancelInquiry inquiry = TossPgClient.mapInquiry(new TossPgClient.TossPayment(
                "PARTIAL_CANCELED", "카드", 10_000L, 7_000L, List.of(cancel), null, null));

        assertThat(inquiry.balanceAmount()).isEqualTo(7_000);
        assertThat(inquiry.cancels().get(0).canceledAt().toString()).isEqualTo("2026-12-30T14:59:59Z");
        assertThat(TossPgClient.mapInquiry(null).kind()).isEqualTo(PgCancelInquiry.Kind.UNKNOWN);
        assertThat(TossPgClient.mapInquiry(new TossPgClient.TossPayment("ABORTED", null, 1L, 0L, null, null, null)).kind())
                .isEqualTo(PgCancelInquiry.Kind.UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXCEED_CANCEL_AMOUNT_DISCOUNT_AMOUNT", "NOT_ALLOWED_PARTIAL_REFUND",
            "NOT_CANCELABLE_PAYMENT_FOR_DORMANT_USER", "FAILED_CLOSED_ACCOUNT_REFUND"})
    @DisplayName("취소 거절이 확정인 코드")
    void definiteCancelRejections(String code) {
        assertThat(TossErrorCodes.isCancelRejected(code)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALREADY_REFUNDING_PAYMENT", "REFUND_REJECTED", "PROVIDER_ERROR",
            "EXCEED_CANCEL_LIMIT", "FORBIDDEN_CONSECUTIVE_REQUEST"})
    @DisplayName("뜻이 모호한 코드는 확정 거절로 보지 않는다")
    void ambiguousCodesStayUnknown(String code) {
        assertThat(TossErrorCodes.isCancelRejected(code)).isFalse();
        assertThat(TossErrorCodes.classify(code)).isEqualTo(TossErrorCodes.Kind.RETRYABLE);
    }
}
