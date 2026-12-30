package com.beomsu.becommerce.order.compensation;

import com.beomsu.becommerce.payment.internal.Payment;
import com.beomsu.becommerce.payment.internal.PaymentRepository;
import com.beomsu.becommerce.shared.Money;
import com.beomsu.becommerce.testsupport.SharedContainers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 결제 쪽이 {@code PaymentException} 으로 답한 보상 시도가 실제 트랜잭션에서 커밋되는지 본다(#572).
 * 대상 확정 조회의 {@code @Transactional} 이 실행기의 시도 트랜잭션에 참여하므로, 그 예외가 트랜잭션을
 * rollback-only 로 만들면 실행기가 잡아서 적은 상태가 커밋에서 사라진다. 결제를 mock 으로 바꾼 단위 시험은
 * 이 경계를 지나지 않는다.
 */
@Tag("integration")
@SpringBootTest
class CompensationAttemptCommitMySqlTest {

    private static final long APPROVED = 10_000;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        SharedContainers.register(registry, "CompensationAttemptCommit");
    }

    @Autowired CompensationService compensationService;
    @Autowired CompensationAdminService adminService;
    @Autowired PaymentRepository paymentRepository;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("이미 전액 취소된 결제(PAYMENT_ALREADY_SETTLED)는 재시도 횟수를 쓰지 않고 DONE 으로 커밋된다")
    void alreadySettledCommitsDone() {
        String orderNo = payment("CANCELED");
        long taskId = task(orderNo, APPROVED);

        compensationService.processPending();

        assertTask(taskId, "DONE", 0, "SUCCEEDED");
        assertThat(row(taskId).get("last_error")).isNull();
    }

    @Test
    @DisplayName("승인 실패뿐인 결제(PAYMENT_APPROVAL_FAILED)는 사유를 남기고 DONE 으로 커밋된다")
    void approvalFailedCommitsDoneWithReason() {
        String orderNo = payment("ABORTED");
        long taskId = task(orderNo, APPROVED);

        compensationService.processPending();

        assertTask(taskId, "DONE", 0, "SUCCEEDED");
        assertThat((String) row(taskId).get("last_error")).contains("승인 실패");
    }

    @Test
    @DisplayName("미확정 결제(PAYMENT_UNRESOLVED)는 재시도 횟수를 쓰지 않고 보류로 커밋된다")
    void unresolvedCommitsHold() {
        String orderNo = payment("IN_PROGRESS");
        long taskId = task(orderNo, APPROVED);

        compensationService.processPending();

        assertTask(taskId, "PENDING", 0, "SKIPPED_UNRESOLVED");
        assertThat(jdbc.queryForObject(
                "select next_attempt_at > created_at from compensation_tasks where id = ?", Boolean.class, taskId))
                .isTrue();
    }

    @Test
    @DisplayName("결제가 없으면(PAYMENT_NOT_FOUND) 바로 FAILED 로 커밋된다")
    void notFoundCommitsFailed() {
        long taskId = task("cmp-missing-" + UUID.randomUUID(), APPROVED);

        compensationService.processPending();

        assertTask(taskId, "FAILED", 5, "FAILED_DEFINITE");
        assertThat((String) row(taskId).get("last_error")).contains("승인 기록과 대조 필요");
    }

    @Test
    @DisplayName("이미 취소된 결제의 FAILED 태스크를 수동 재시도하면 retried=true 이고 DONE 이다")
    void manualRetryOfSettledPaymentSucceeds() {
        String orderNo = payment("CANCELED");
        long taskId = task(orderNo, APPROVED);
        jdbc.update("update compensation_tasks set status = 'FAILED', retry_count = max_retries where id = ?", taskId);

        assertThat(adminService.retry(taskId)).isTrue();

        assertTask(taskId, "DONE", 0, "SUCCEEDED");
    }

    @Test
    @DisplayName("그 밖의 결제 예외는 시도를 롤백하고 실패로 센다")
    void otherPaymentExceptionStillRollsBack() {
        String orderNo = payment("DONE");
        long taskId = task(orderNo, APPROVED + 1);

        compensationService.processPending();

        assertTask(taskId, "PENDING", 1, null);
        assertThat((String) row(taskId).get("last_error")).contains("취소 가능 잔액을 초과");
        assertThat(jdbc.queryForObject("select balance_amount from payments where order_no = ?", Long.class, orderNo))
                .isEqualTo(APPROVED);
    }

    /** 원하는 상태의 결제 하나. 상태 전이 경로는 이 시험의 대상이 아니라 열을 바로 바꾼다. */
    private String payment(String status) {
        String orderNo = "cmp-" + UUID.randomUUID();
        Payment payment = Payment.initiate(orderNo, Money.krw(APPROVED));
        payment.startApproval("pk-" + orderNo);
        payment.approve("CARD");
        paymentRepository.saveAndFlush(payment);
        jdbc.update("update payments set status = ? where order_no = ?", status, orderNo);
        return orderNo;
    }

    private long task(String orderNo, long amount) {
        compensationService.enqueueNetworkCancel(orderNo, amount, "보상");
        return jdbc.queryForObject("select id from compensation_tasks where order_no = ?", Long.class, orderNo);
    }

    private Map<String, Object> row(long taskId) {
        return jdbc.queryForMap("select status, retry_count, last_outcome, last_error from compensation_tasks "
                + "where id = ?", taskId);
    }

    private void assertTask(long taskId, String status, int retryCount, String outcome) {
        Map<String, Object> row = row(taskId);
        assertThat(row.get("status")).as("last_error=%s", row.get("last_error")).isEqualTo(status);
        assertThat(((Number) row.get("retry_count")).intValue()).isEqualTo(retryCount);
        assertThat(row.get("last_outcome")).isEqualTo(outcome);
    }
}
