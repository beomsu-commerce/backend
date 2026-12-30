package com.beomsu.becommerce.payment.forcecancel;

import com.beomsu.becommerce.order.web.GlobalExceptionHandler;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.payment.PaymentException;
import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.pg.PgClient;
import com.beomsu.becommerce.shared.Money;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ForceCancelServiceTest {

    private ForceCancelRequestRepository repository;
    private PaymentRepository paymentRepository;
    private PgClient pgClient;
    private ForceCancelService service;

    @BeforeEach
    void setUp() {
        repository = mock(ForceCancelRequestRepository.class);
        paymentRepository = mock(PaymentRepository.class);
        pgClient = mock(PgClient.class);
        service = new ForceCancelService(repository, paymentRepository, mock(ForceCancelTx.class), pgClient,
                Duration.ofSeconds(2), Duration.ofSeconds(60));
    }

    private Payment payment() {
        return Payment.initiate("ord-1", Money.krw(10_000));
    }

    private ForceCancelRequest requestedBy(String requester) {
        return ForceCancelRequest.request(10L, 5_000, "분쟁 정정", requester);
    }

    // ---- request ----

    @Test
    @DisplayName("request: 결제 존재·취소액>0면 REQUESTED로 저장하고 뷰 반환")
    void requestSavesRequested() {
        when(paymentRepository.findById(10L)).thenReturn(Optional.of(payment()));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ForceCancelView view = service.request(10L, 5_000, "분쟁 정정", "admin");

        ArgumentCaptor<ForceCancelRequest> captor = ArgumentCaptor.forClass(ForceCancelRequest.class);
        verify(repository).save(captor.capture());
        ForceCancelRequest saved = captor.getValue();
        assertThat(saved.getStatus()).isEqualTo(ForceCancelStatus.REQUESTED);
        assertThat(saved.getRequestedBy()).isEqualTo("admin");
        assertThat(view.status()).isEqualTo("REQUESTED");
        assertThat(view.paymentId()).isEqualTo(10L);
        // 요청 단계에서는 실제 취소가 일어나지 않는다.
        verifyNoInteractions(pgClient);
    }

    @Test
    @DisplayName("request: 없는 결제면 PAYMENT_NOT_FOUND, 저장 안 함")
    void requestUnknownPayment() {
        when(paymentRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.request(99L, 5_000, "x", "admin"))
                .isInstanceOf(PaymentException.class)
                .satisfies(e -> assertThat(((PaymentException) e).code()).isEqualTo("PAYMENT_NOT_FOUND"));

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("request: 취소액<=0이면 INVALID_CANCEL_AMOUNT")
    void requestNonPositiveAmount() {
        assertThatThrownBy(() -> service.request(10L, 0, "x", "admin"))
                .isInstanceOf(PaymentException.class)
                .satisfies(e -> assertThat(((PaymentException) e).code()).isEqualTo("INVALID_CANCEL_AMOUNT"));

        verify(paymentRepository, never()).findById(anyLong());
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("request: 사유는 문자 수 300까지(이모지는 1자)이고 301자는 400 INVALID_CANCEL_REASON, 저장 안 함")
    void requestReasonLimit() {
        when(paymentRepository.findById(10L)).thenReturn(Optional.of(payment()));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        String emoji = "\uD83D\uDE00".repeat(300);

        service.request(10L, 5_000, emoji, "admin");
        assertThatThrownBy(() -> service.request(10L, 5_000, emoji + "가", "admin"))
                .isInstanceOfSatisfying(PaymentException.class, e -> {
                    assertThat(e.code()).isEqualTo("INVALID_CANCEL_REASON");
                    assertThat(new GlobalExceptionHandler().handleDomain(e).getStatusCode().value())
                            .isEqualTo(400);
                });

        verify(repository, times(1)).save(any());
    }

    // ---- reject ----

    @Test
    @DisplayName("reject: REJECTED로 전이 + saveAndFlush, cancel 미호출")
    void rejectTransitions() {
        ForceCancelRequest req = requestedBy("admin");
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(req));

        ForceCancelView view = service.reject(1L, "admin2");

        assertThat(view.status()).isEqualTo("REJECTED");
        assertThat(view.approvedBy()).isEqualTo("admin2");
        verify(repository).saveAndFlush(req);
        verifyNoInteractions(pgClient);
    }

    @Test
    @DisplayName("reject: 이미 REJECTED 건이면 상태 가드 예외")
    void rejectAlreadyRejected() {
        ForceCancelRequest req = requestedBy("admin");
        req.reject("admin2");
        when(repository.findByIdForUpdate(1L)).thenReturn(Optional.of(req));

        assertThatThrownBy(() -> service.reject(1L, "admin3"))
                .isInstanceOf(PaymentException.class)
                .satisfies(e -> assertThat(((PaymentException) e).code()).isEqualTo("INVALID_STATE_TRANSITION"));
    }

    // ---- list ----

    @Test
    @DisplayName("list: 상태별 요청 페이지를 뷰로 매핑")
    void listMapsViews() {
        Pageable pageable = PageRequest.of(0, 20);
        when(repository.findByStatus(eq(ForceCancelStatus.REQUESTED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(requestedBy("admin")), pageable, 1));

        Page<ForceCancelView> views = service.list(ForceCancelStatus.REQUESTED, pageable);

        assertThat(views).hasSize(1);
        assertThat(views.getContent().get(0).status()).isEqualTo("REQUESTED");
    }
}
