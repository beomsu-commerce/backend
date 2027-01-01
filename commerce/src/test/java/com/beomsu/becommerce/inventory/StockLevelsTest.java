package com.beomsu.becommerce.inventory;

import com.beomsu.becommerce.inventory.internal.Stock;
import com.beomsu.becommerce.inventory.internal.StockRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 행이 없는 id 는 0 으로 채우지 않고 답에서 뺀다. 품절로 보는 것은 읽는 쪽의 규칙이다(ADR-100). */
class StockLevelsTest {

    private final StockRepository stockRepository = mock(StockRepository.class);
    private final StockLevels levels = new StockLevels(stockRepository);

    @Test
    @DisplayName("여러 상품: 재고 행이 없는 id 는 답에서 빠지고, 수량 0 은 0 으로 남는다")
    void quantitiesOfOmitsMissingRows() {
        when(stockRepository.findByProductIdIn(List.of(1L, 2L, 3L)))
                .thenReturn(List.of(Stock.of(1L, 5), Stock.of(2L, 0)));

        assertThat(levels.quantitiesOf(List.of(1L, 2L, 3L))).isEqualTo(Map.of(1L, 5, 2L, 0));
    }

    @Test
    @DisplayName("한 상품: 재고 행이 없으면 빈 값이다")
    void quantityOfMissingRowIsEmpty() {
        when(stockRepository.findById(3L)).thenReturn(Optional.empty());

        assertThat(levels.quantityOf(3L)).isEmpty();
    }

    @Test
    @DisplayName("품절 id: 첫 쪽에서 limit 개만 읽는다")
    void soldOutIdsReadsFirstPageOfLimit() {
        when(stockRepository.findSoldOutIds(PageRequest.of(0, 7))).thenReturn(List.of(2L, 9L));

        assertThat(levels.soldOutIds(7)).containsExactly(2L, 9L);

        verify(stockRepository).findSoldOutIds(PageRequest.of(0, 7));
    }
}
