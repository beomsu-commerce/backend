package com.beomsu.becommerce.order.internal;

import com.beomsu.becommerce.order.catalog.StockDeductionService;
import com.beomsu.becommerce.shared.AppClock;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 재고 확인 목록의 조회와 결정(ADR-097). 재고 수량은 {@code RESTORED} 결정만 올리고, 한 번만 올린다.
 */
@Service
public class StockCheckService {

    public record StockCheckView(long id, String orderNo, StockCheckStatus status, Instant createdAt,
                                 String decidedBy, Instant decidedAt) {
        static StockCheckView of(StockCheck c) {
            return new StockCheckView(c.getId(), c.getOrderNo(), c.getStatus(), c.getCreatedAt(),
                    c.getDecidedBy(), c.getDecidedAt());
        }
    }

    public record RestoredStock(long productId, int quantity) {
    }

    /** {@code restored} 는 이번 결정이 상품별로 올린 수량이다. 비어 있으면 재고를 바꾸지 않았다. */
    public record DecisionResult(long id, String orderNo, StockCheckStatus status, String decidedBy,
                                 Instant decidedAt, boolean stockChanged, List<RestoredStock> restored,
                                 String message) {
    }

    private final StockCheckRepository stockChecks;
    private final OrderRepository orderRepository;
    private final StockDeductionService stockDeductionService;

    StockCheckService(StockCheckRepository stockChecks, OrderRepository orderRepository,
                      StockDeductionService stockDeductionService) {
        this.stockChecks = stockChecks;
        this.orderRepository = orderRepository;
        this.stockDeductionService = stockDeductionService;
    }

    @Transactional(readOnly = true)
    public Page<StockCheckView> list(StockCheckStatus status, Pageable pageable) {
        return stockChecks.findByStatus(status, pageable).map(StockCheckView::of);
    }

    @Transactional
    public DecisionResult decide(long id, String decision, String admin) {
        StockCheckStatus to = parse(decision);
        StockCheck check = stockChecks.findByIdForUpdate(id)
                .orElseThrow(() -> new OrderException("STOCK_CHECK_NOT_FOUND", "재고 확인 항목이 없습니다: " + id));
        check.decide(to, admin);
        // 재고 UPDATE 가 영속성 컨텍스트를 비우므로 결정을 먼저 내보낸다. 복원이 실패하면 함께 롤백된다
        stockChecks.saveAndFlush(check);
        List<RestoredStock> restored = to == StockCheckStatus.RESTORED ? restock(check.getOrderNo()) : List.of();
        String message = restored.isEmpty()
                ? "재고 수량은 바꾸지 않았습니다. 조정이 필요하면 재고를 따로 고치세요."
                : "재고 수량을 올렸습니다.";
        return new DecisionResult(check.getId(), check.getOrderNo(), check.getStatus(), check.getDecidedBy(),
                check.getDecidedAt(), !restored.isEmpty(), restored, message);
    }

    private List<RestoredStock> restock(String orderNo) {
        Order order = orderRepository.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> OrderException.orderNotFound(orderNo));
        // 줄 취소가 카드 환불과 정산 사이에 있으면 그 줄은 곧 정산이 되돌린다. 여기서도 올리면 두 번 오른다
        Instant claimed = order.getLineCancelStartedAt();
        if (claimed != null && claimed.plus(CancelTx.LINE_CANCEL_LEASE).isAfter(AppClock.now())) {
            throw new OrderException("CANCEL_IN_PROGRESS", "같은 주문의 줄 취소가 진행 중입니다. 잠시 뒤 다시 시도해 주세요.");
        }
        // 상품 id 순으로 올려 재고 행의 잠금 순서를 고정한다
        Map<Long, Integer> quantities = order.getItems().stream()
                .filter(item -> !item.isCanceled())
                .collect(Collectors.toMap(OrderItem::getProductId, OrderItem::getQuantity, Integer::sum, TreeMap::new));
        quantities.forEach(stockDeductionService::restoreExisting);
        return quantities.entrySet().stream()
                .map(e -> new RestoredStock(e.getKey(), e.getValue()))
                .toList();
    }

    private static StockCheckStatus parse(String decision) {
        if ("RESTORED".equals(decision)) {
            return StockCheckStatus.RESTORED;
        }
        if ("NOT_RETURNED".equals(decision)) {
            return StockCheckStatus.NOT_RETURNED;
        }
        throw new OrderException("INVALID_REQUEST", "decision 은 RESTORED 또는 NOT_RETURNED 입니다: " + decision);
    }
}
