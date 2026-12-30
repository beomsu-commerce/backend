package com.beomsu.becommerce.order.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beomsu.becommerce.order.internal.OrderException;
import com.beomsu.becommerce.order.internal.StockCheckService;
import com.beomsu.becommerce.order.internal.StockCheckStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StockCheckAdminControllerTest {

    private final StockCheckService service = mock(StockCheckService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new StockCheckAdminController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    @DisplayName("결정한 관리자는 본문이 아니라 인증 정보에서 가져온다")
    void adminComesFromPrincipal() throws Exception {
        when(service.decide(7L, "RESTORED", "admin2")).thenReturn(new StockCheckService.DecisionResult(
                7L, "ORD-1", StockCheckStatus.RESTORED, "admin2", Instant.EPOCH, false, List.of(), "확인"));
        mvc.perform(post("/api/v1/admin/stock-checks/7/decide").principal(() -> "admin2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"RESTORED\",\"decidedBy\":\"someone-else\"}"))
                .andExpect(status().isOk());

        verify(service).decide(7L, "RESTORED", "admin2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"decision\":\"RESTORED\\n가짜 줄\"}", "{\"decision\":\"아무 말\"}", "{}"})
    @DisplayName("감사 로그에는 검사한 값만 남고 잘못된 값의 응답은 400")
    void onlyCheckedDecisionIsLogged(String body) throws Exception {
        when(service.decide(anyLong(), any(), anyString()))
                .thenThrow(new OrderException("INVALID_REQUEST", "결정은 RESTORED 또는 NOT_RETURNED 입니다."));
        Logger audit = (Logger) LoggerFactory.getLogger("AUDIT");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        audit.addAppender(appender);
        try {
            mvc.perform(post("/api/v1/admin/stock-checks/7/decide").principal(() -> "admin2")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        } finally {
            audit.detachAppender(appender);
        }

        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .hasSize(2)
                .noneMatch(line -> line.contains("\n") || line.contains("가짜 줄") || line.contains("아무 말"))
                .first().asString().endsWith("decision=INVALID");
    }

    @Test
    @DisplayName("이미 끝난 결정은 409")
    void alreadyDecidedIsConflict() throws Exception {
        when(service.decide(anyLong(), anyString(), anyString()))
                .thenThrow(new OrderException("STOCK_CHECK_ALREADY_DECIDED", "끝남"));

        mvc.perform(post("/api/v1/admin/stock-checks/7/decide").principal(() -> "admin2")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"RESTORED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STOCK_CHECK_ALREADY_DECIDED"));
    }
}
