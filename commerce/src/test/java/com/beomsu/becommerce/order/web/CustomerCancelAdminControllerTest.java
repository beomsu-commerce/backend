package com.beomsu.becommerce.order.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beomsu.becommerce.order.internal.CustomerCancelAdminService;
import com.beomsu.becommerce.order.internal.CustomerCancelStatus;
import com.beomsu.becommerce.order.internal.OrderException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CustomerCancelAdminControllerTest {

    private final CustomerCancelAdminService service = mock(CustomerCancelAdminService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new CustomerCancelAdminController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    @DisplayName("마감한 관리자는 인증 정보에서 가져오고, 사유는 감사 로그에 남기지 않음")
    void reasonStaysOutOfAuditLog() throws Exception {
        when(service.close(7L, "첫 줄\n둘째 줄", "admin2")).thenReturn(new CustomerCancelAdminService.CustomerCancelView(
                7L, "ORD-1", null, 3_000L, 0, 0, 3_000, CustomerCancelStatus.CLOSED_BY_OPERATOR, 0, Instant.EPOCH,
                null, Instant.EPOCH, "admin2", "첫 줄\n둘째 줄", Instant.EPOCH, 30L,
                1L, 1, "[CC-x]", Instant.EPOCH, null, null, Instant.EPOCH, null, null, null));
        Logger audit = (Logger) LoggerFactory.getLogger("AUDIT");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        audit.addAppender(appender);
        try {
            mvc.perform(post("/api/v1/admin/customer-cancels/7/close").principal(() -> "admin2")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"첫 줄\\n둘째 줄\",\"closedBy\":\"someone-else\"}"))
                    .andExpect(status().isOk());
        } finally {
            audit.detachAppender(appender);
        }

        verify(service).close(7L, "첫 줄\n둘째 줄", "admin2");
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .hasSize(2).noneMatch(line -> line.contains("둘째 줄"));
    }

    @Test
    @DisplayName("이미 끝난 취소의 마감은 409")
    void alreadyFinishedIsConflict() throws Exception {
        when(service.close(7L, "확인", "admin2"))
                .thenThrow(new OrderException("CUSTOMER_CANCEL_ALREADY_FINISHED", "끝남"));

        mvc.perform(post("/api/v1/admin/customer-cancels/7/close").principal(() -> "admin2")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"확인\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CUSTOMER_CANCEL_ALREADY_FINISHED"));
    }
}
