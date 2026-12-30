package com.beomsu.becommerce.order.compensation;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

interface CompensationTaskRepository extends JpaRepository<CompensationTask, Long> {

    /** 태스크 행을 잠그고 읽는다({@code FOR UPDATE}). 다른 트랜잭션이 쥐고 있으면 끝날 때까지 기다린다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from CompensationTask t where t.id = :id")
    Optional<CompensationTask> findByIdForUpdate(@Param("id") Long id);

    /**
     * 태스크 행을 잠그고 읽되, 다른 트랜잭션이 쥐고 있으면 기다리지 않고 비운다({@code FOR UPDATE SKIP LOCKED}).
     * 락 타임아웃 값 -2 는 Hibernate 의 SKIP LOCKED 다. 실행기가 PG 응답을 기다리는 동안 행을 쥐고 있어,
     * 기다리면 DB 락 대기 상한(MySQL 기본 50초)이 PG read timeout(60초)보다 먼저 끝날 수 있다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("select t from CompensationTask t where t.id = :id")
    Optional<CompensationTask> findByIdSkipLocked(@Param("id") Long id);

    /** 재시도 도래분 — 주어진 상태이면서 nextAttemptAt이 임계 시각 이전인 태스크. */
    List<CompensationTask> findByStatusAndNextAttemptAtBefore(CompensationStatus status, Instant threshold, Pageable page);

    /** 어드민 관측용 — 상태별 태스크 페이지(운영이 FAILED 소진 건을 조회). 전건 로딩 방지 위해 페이지 단위. */
    Page<CompensationTask> findByStatus(CompensationStatus status, Pageable pageable);

    /** 관측용 — 주어진 상태에서 가장 오래된 태스크의 생성 시각. 적체 나이 게이지의 소스. 없으면 empty. */
    @Query("select min(t.createdAt) from CompensationTask t where t.status = :status")
    Optional<Instant> findOldestCreatedAt(@Param("status") CompensationStatus status);
}
