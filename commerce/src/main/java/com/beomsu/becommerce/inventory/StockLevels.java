package com.beomsu.becommerce.inventory;

import com.beomsu.becommerce.inventory.internal.Stock;
import com.beomsu.becommerce.inventory.internal.StockRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 상품이 읽는 재고 수량(ADR-100).
 *
 * <p><b>재고 행이 없는 상품은 답에서 뺀다.</b> 행이 없을 때 상품 화면은 있음으로 보고 주문과 추천은 없음으로
 * 보므로(ADR-039), 여기서 0 이나 다른 값으로 채우지 않고 읽는 쪽이 정한다. 0 으로 채우면 화면이 오류 없이 품절로 바뀐다.
 */
@Service
public class StockLevels {

    private final StockRepository stockRepository;

    public StockLevels(StockRepository stockRepository) {
        this.stockRepository = stockRepository;
    }

    /** 여러 상품의 수량을 질의 한 번으로 읽는다. 행이 없는 id 는 맵에 없다. */
    public Map<Long, Integer> quantitiesOf(Collection<Long> productIds) {
        return stockRepository.findByProductIdIn(productIds).stream()
                .collect(Collectors.toMap(Stock::getProductId, Stock::getQuantity, (a, b) -> a));
    }

    /** 한 상품의 수량. 행이 없으면 빈 값이다. */
    public Optional<Integer> quantityOf(long productId) {
        return stockRepository.findById(productId).map(Stock::getQuantity);
    }

    /** 품절(quantity = 0)인 상품 id, id 순으로 {@code limit} 개까지. */
    public List<Long> soldOutIds(int limit) {
        return stockRepository.findSoldOutIds(PageRequest.of(0, limit));
    }
}
