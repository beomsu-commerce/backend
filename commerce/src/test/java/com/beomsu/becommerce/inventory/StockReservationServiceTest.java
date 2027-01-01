package com.beomsu.becommerce.inventory;

import com.beomsu.becommerce.inventory.StockReservationService.Line;
import com.beomsu.becommerce.inventory.internal.Stock;
import com.beomsu.becommerce.inventory.internal.StockRepository;
import com.beomsu.becommerce.inventory.internal.StockReservation;
import com.beomsu.becommerce.inventory.internal.StockReservationRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 같은 상품이 여러 줄인 주문은 합친 수량으로 확인하고 잡는다(#613). 예약 행은 주문 · 상품마다 하나다. */
class StockReservationServiceTest {

    private final StockReservationRepository reservations = mock(StockReservationRepository.class);
    private final StockRepository stockRepository = mock(StockRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final StockReservationService service = new StockReservationService(
            reservations, stockRepository, registry, StockReservationService.Strategy.CHECK);

    private void stock(Stock... rows) {
        when(stockRepository.findByProductIdIn(any())).thenReturn(List.of(rows));
    }

    private double outOfStock(String at) {
        return registry.counter("stock.reservation.out_of_stock", "at", at).count();
    }

    private static void assertOutOfStock(Throwable e, long productId) {
        assertThat(e).isInstanceOfSatisfying(InventoryException.class, ex -> {
            assertThat(ex.code()).isEqualTo("OUT_OF_STOCK");
            assertThat(ex.getMessage()).contains(String.valueOf(productId));
        });
    }

    @Test
    @DisplayName("확인: 재고 5에 3개와 3개는 거절하고 지표를 한 번 올린다")
    void checkSumsLinesOfSameProduct() {
        stock(Stock.of(1L, 5));

        assertThatThrownBy(() -> service.checkAvailable(List.of(new Line(1, 3), new Line(1, 3))))
                .satisfies(e -> assertOutOfStock(e, 1));
        assertThat(outOfStock("check")).isEqualTo(1);
    }

    @Test
    @DisplayName("확인: 합이 재고와 같으면 지난다")
    void checkPassesWhenSumFits() {
        stock(Stock.of(1L, 6));

        assertThatCode(() -> service.checkAvailable(List.of(new Line(1, 3), new Line(1, 3))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("확인: 합이 int 를 넘어도 음수로 뒤집히지 않고 거절한다")
    void checkDoesNotOverflow() {
        stock(Stock.of(1L, Integer.MAX_VALUE));

        assertThatThrownBy(() -> service.checkAvailable(
                List.of(new Line(1, Integer.MAX_VALUE), new Line(1, Integer.MAX_VALUE))))
                .satisfies(e -> assertOutOfStock(e, 1));
    }

    @Test
    @DisplayName("예약: 상품마다 합친 수량으로 한 번 빼고 한 행을 남기며, 잠금 순서는 상품 번호 오름차순이다")
    void reserveSumsLinesInProductOrder() {
        when(stockRepository.deductConditionally(anyLong(), anyInt())).thenReturn(1);

        service.reserve("o-1", List.of(new Line(2, 1), new Line(1, 3), new Line(2, 2), new Line(1, 3)), "order");

        InOrder order = inOrder(stockRepository);
        order.verify(stockRepository).deductConditionally(1L, 6);
        order.verify(stockRepository).deductConditionally(2L, 3);
        order.verifyNoMoreInteractions();
        ArgumentCaptor<StockReservation> saved = ArgumentCaptor.forClass(StockReservation.class);
        verify(reservations, times(2)).save(saved.capture());
        assertThat(saved.getAllValues())
                .extracting(StockReservation::getProductId, StockReservation::getQuantity)
                .containsExactly(Tuple.tuple(1L, 6), Tuple.tuple(2L, 3));
        assertThat(registry.counter("stock.reservation.reserved", "at", "order").count()).isEqualTo(1);
    }

    @Test
    @DisplayName("예약: 합이 int 를 넘으면 재고를 건드리지 않고 OUT_OF_STOCK 이다")
    void reserveRejectsOverflowingSum() {
        assertThatThrownBy(() -> service.reserve("o-1",
                List.of(new Line(1, Integer.MAX_VALUE), new Line(1, Integer.MAX_VALUE)), "payment"))
                .satisfies(e -> assertOutOfStock(e, 1));

        verify(stockRepository, never()).deductConditionally(anyLong(), anyInt());
        verify(reservations, never()).save(any());
        assertThat(outOfStock("payment")).isEqualTo(1);
    }
}
