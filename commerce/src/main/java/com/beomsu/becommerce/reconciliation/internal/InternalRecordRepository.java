package com.beomsu.becommerce.reconciliation.internal;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

// 코퍼스 생성 하네스(테스트)가 참조한다. 모듈 밖 접근은 ModularityTests 가 막는다.
public interface InternalRecordRepository extends JpaRepository<InternalRecord, Long> {

    /** 취소 행 멱등 판정(ADR-013). 같은 주문의 같은 취소 순번이 이미 쌓였는지. */
    boolean existsByOrderNoAndSeq(String orderNo, int seq);

    /** 적재 멱등성: 같은 주문이 이미 내부 기록으로 쌓였는지 확인. */
    boolean existsByOrderNo(String orderNo);

    /**
     * 대사 범위: 그 거래일의 내부 기록만. 전체를 비교하면 지난 날짜가 전부 불일치로 쏟아진다.
     * id 커서로 이어 읽는다. {@code afterId} 는 앞에서 읽은 마지막 id, 처음은 0. {@code page} 는 크기로만 쓴다.
     */
    List<InternalRecord> findByTradeDateAndIdGreaterThanOrderByIdAsc(LocalDate tradeDate, long afterId, Pageable page);
}
