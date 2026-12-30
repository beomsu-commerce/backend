package com.beomsu.becommerce.order.internal;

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

public interface CustomerCancelRepository extends JpaRepository<CustomerCancel, Long> {

    Optional<CustomerCancel> findByOrderNoAndRequestKey(String orderNo, String requestKey);

    /** id 만 읽는다. 엔티티를 먼저 읽어 두면 뒤의 잠금 읽기가 옛 상태를 그대로 돌려준다. */
    @Query("select c.id from CustomerCancel c where c.orderNo = :orderNo and c.requestKey = :requestKey")
    Optional<Long> findIdByRequest(@Param("orderNo") String orderNo, @Param("requestKey") String requestKey);

    @Query("select min(c.id) from CustomerCancel c where c.orderNo = :orderNo"
            + " and c.status = com.beomsu.becommerce.order.internal.CustomerCancelStatus.SETTLING")
    Optional<Long> findSettlingId(@Param("orderNo") String orderNo);

    long countByOrderNo(String orderNo);

    /** 주문 행을 먼저 잠근 뒤에 부른다. 실패 기록만 이 행을 혼자 잠근다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from CustomerCancel c where c.id = :id")
    Optional<CustomerCancel> findByIdForUpdate(@Param("id") long id);

    List<CustomerCancel> findByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(
            CustomerCancelStatus status, Instant now, Pageable page);

    Page<CustomerCancel> findByStatus(CustomerCancelStatus status, Pageable pageable);
}
