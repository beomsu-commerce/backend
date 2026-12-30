package com.beomsu.becommerce.order.internal;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface StockCheckRepository extends JpaRepository<StockCheck, Long> {

    /** 결정은 이 잠금 읽기를 첫 읽기로 한다. 동시에 온 결정은 앞의 커밋을 본 뒤에 판단한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from StockCheck c where c.id = :id")
    Optional<StockCheck> findByIdForUpdate(@Param("id") long id);

    Optional<StockCheck> findByOrderNo(String orderNo);

    Page<StockCheck> findByStatus(StockCheckStatus status, Pageable pageable);
}
