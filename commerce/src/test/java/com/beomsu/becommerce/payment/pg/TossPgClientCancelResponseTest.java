package com.beomsu.becommerce.payment.pg;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 토스 취소 응답 JSON에서 이번 취소의 거래키와 금액을 고르는 규칙(ADR-096). */
class TossPgClientCancelResponseTest {

    private static PgCancelResult cancel(String body) {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.tosspayments.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.tosspayments.com/v1/payments/pk-1/cancel"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        return new TossPgClient(builder.build(), new ObjectMapper())
                .cancel(new PgCancelCommand("pk-1", 3_000, "고객 요청", 1));
    }

    @ParameterizedTest(name = "마지막 거래 {0}")
    @CsvSource({"t-a, 3000", "t-b, 4000"})
    @DisplayName("cancels[]가 여럿이고 순서가 어떻든 lastTransactionKey와 같은 항목의 금액을 쓴다")
    void picksByLastTransactionKeyNotByPosition(String last, long amount) {
        String a = "{\"transactionKey\":\"t-a\",\"cancelAmount\":3000,\"cancelStatus\":\"DONE\"}";
        String b = "{\"transactionKey\":\"t-b\",\"cancelAmount\":4000,\"cancelStatus\":\"DONE\"}";
        for (String cancels : new String[] {a + "," + b, b + "," + a}) {
            PgCancelResult result = cancel("{\"status\":\"PARTIAL_CANCELED\",\"lastTransactionKey\":\"" + last
                    + "\",\"cancels\":[" + cancels + "]}");

            assertThat(result).isEqualTo(new PgCancelResult(last, amount));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"status":"PARTIAL_CANCELED","cancels":[{"transactionKey":"t-a","cancelAmount":3000}]}
            {"status":"PARTIAL_CANCELED","lastTransactionKey":"t-z","cancels":[{"transactionKey":"t-a","cancelAmount":3000}]}
            {"status":"PARTIAL_CANCELED","lastTransactionKey":"t-a","cancels":[{"transactionKey":"t-a"}]}
            {"status":"PARTIAL_CANCELED","lastTransactionKey":"t-a","cancels":[{"transactionKey":"t-a","cancelAmount":3000,"cancelStatus":"IN_PROGRESS"}]}
            {"status":"PARTIAL_CANCELED","lastTransactionKey":"t-a"}
            {}
            """)
    @DisplayName("lastTransactionKey, 짝, 금액이 없거나 그 취소가 DONE이 아니면 금액을 비워 둔다")
    void leavesAmountEmptyWhenUndetermined(String body) {
        PgCancelResult result = cancel(body);

        assertThat(result.canceledAmount()).isNull();
        assertThat(result.alreadyCanceled()).isFalse();
    }

    @Test
    @DisplayName("본문이 빈 200 응답은 금액이 없다")
    void emptyBody() {
        assertThat(cancel("").canceledAmount()).isNull();
    }
}
