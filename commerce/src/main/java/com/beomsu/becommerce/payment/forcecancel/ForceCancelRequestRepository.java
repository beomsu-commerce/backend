package com.beomsu.becommerce.payment.forcecancel;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

interface ForceCancelRequestRepository extends JpaRepository<ForceCancelRequest, Long> {

    /** 어드민 목록용 — 상태별 강제취소 요청 페이지. 전건 로딩 방지 위해 페이지 단위. */
    Page<ForceCancelRequest> findByStatus(ForceCancelStatus status, Pageable pageable);

    /** 승인 · 거부 · 결과 · 수동 확정은 모두 이 잠금 읽기로 시작한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ForceCancelRequest r where r.id = :id")
    Optional<ForceCancelRequest> findByIdForUpdate(@Param("id") long id);

    /** 복구 대상: 임대가 지난 EXECUTING, 확인 시각이 된 OUTCOME_UNKNOWN. */
    @Query("select r.id from ForceCancelRequest r where "
            + "(r.status = com.beomsu.becommerce.payment.forcecancel.ForceCancelStatus.EXECUTING and r.leaseUntil < :now) or "
            + "(r.status = com.beomsu.becommerce.payment.forcecancel.ForceCancelStatus.OUTCOME_UNKNOWN "
            + "and (r.nextCheckAt is null or r.nextCheckAt <= :now)) "
            + "order by coalesce(r.nextCheckAt, r.leaseUntil)")
    List<Long> findIdsDueForCheck(@Param("now") Instant now, Pageable page);

    /** 게이지용 — 가장 오래된 미확정 실행의 승인 시각. */
    @Query("select min(r.approvedAt) from ForceCancelRequest r where r.status in "
            + "(com.beomsu.becommerce.payment.forcecancel.ForceCancelStatus.EXECUTING, "
            + "com.beomsu.becommerce.payment.forcecancel.ForceCancelStatus.OUTCOME_UNKNOWN)")
    Optional<Instant> findOldestUnresolvedApprovedAt();

    boolean existsByPgTransactionKey(String pgTransactionKey);
}
