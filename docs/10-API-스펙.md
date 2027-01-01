# 10. API 스펙: 엔드포인트 설계와 에러 시맨틱

> 토스페이먼츠 API 디자인(멱등키, 에러 코드 체계)을 우리 서버에도 동일하게 적용한다. "PG를 만드는 사람"의 관점으로 쓴다.
> Base URL: `/api/v1` / 인증: Spring Security(ROLE_USER), 웹훅은 HMAC 서명 / 모든 응답은 JSON

## 0. 공통 규약

### 요청 헤더

| 헤더 | 필수 | 설명 |
|---|---|---|
| `Idempotency-Key` | 쓰기 API 필수 | UUID, 최대 300자. (키 + 경로 + 메서드) 조합으로 중복 판별 |
| `X-Request-Id` | 선택 | 없으면 서버 생성. 모든 로그와 응답에 traceId로 에코 |

### 공통 에러 응답 형식

```json
{
  "code": "AMOUNT_MISMATCH",
  "message": "결제 요청 금액이 주문 금액과 일치하지 않습니다.",
  "traceId": "01J9XYZ..."
}
```

### 공통 에러 코드

| HTTP | code | 상황 |
|---|---|---|
| 400 | `INVALID_REQUEST` | 필드 검증 실패 |
| 400 | `INVALID_IDEMPOTENCY_KEY` | 멱등키 형식 오류(누락, 300자 초과) |
| 400 | `INVALID_INSTALLMENT` | 할부 개월이 범위 밖(0 또는 1~12)이거나 카드 몫이 5만원 미만인데 할부를 요청 |
| 409 | `BILLING_KEY_REVOKED` | 폐기된 빌링키로 구독 생성 시도. 카드가 죽었거나 이미 해지된 결제 수단 |
| 404 | `PAYMENT_NOT_FOUND` / `ORDER_NOT_FOUND` | 대상 없음 |
| 404 | `COMPENSATION_NOT_FOUND` | 수동 재시도할 보상 태스크 없음 |
| 409 | `IDEMPOTENT_REQUEST_PROCESSING` | 같은 멱등키의 이전 요청이 아직 처리 중. 클라이언트는 잠시 후 같은 키로 재시도. 이전 요청이 도중에 죽었으면 처리권 만료(기본 3분) 뒤 같은 키 재요청 하나가 넘겨받아 다시 실행(#369) |
| 409 | `INVALID_STATE_TRANSITION` | 상태머신 위반(예: CANCELED 건 승인 시도) |
| 409 | `ORDER_ALREADY_PAID` | 앞선 시도가 실제로는 승인돼 있었음. 재시도 없이 주문 내역 확인 |
| 409 | `PAYMENT_RESULT_PENDING` | 앞선 결제의 결과를 아직 모름. 잠시 후 재시도. 여기서 새 승인을 내보내면 이중결제 |
| 409 | `STOCK_CONCURRENCY` / `WALLET_CONCURRENCY` | 재고·잔액 경합(조건부 UPDATE 실패). 재시도 안내 |
| 409 | `DUPLICATE_REQUEST` | 같은 요청이 동시에 들어와 유니크 제약에 부딪힘(예: 찜 동시 추가). 결과는 이미 의도한 대로이므로 다시 조회 |
| 409 | `CANCEL_IN_PROGRESS` | 같은 주문의 다른 줄 취소(진행 표식 임대 5분)나 같은 결제의 강제 취소가 진행 중이거나, 같은 결제의 다른 고객 취소가 먼저 끝남. 잠시 후 주문을 다시 조회 |
| 202 | `CANCEL_SETTLEMENT_PENDING` | 카드는 환불됐고 주문 정산이 남음. 서버가 마침. 끝난 결과는 같은 멱등키로 다시 요청해 받음(ADR-098) |
| 409 | `CANCEL_CLOSED_BY_OPERATOR` | 정산을 사람이 마감한 취소를 같은 멱등키로 다시 요청. 고객센터 안내 |
| 404 | `CUSTOMER_CANCEL_NOT_FOUND` | 정산이 남은 취소 항목 없음 |
| 409 | `CUSTOMER_CANCEL_ALREADY_FINISHED` | 이미 정산됐거나 마감한 취소의 마감 |
| 409 | `CANCEL_STATE_MISMATCH` | 취소를 계획한 뒤 결제 잔액이나 환불액이 바뀜. PG에 남은 금액이나 "이미 취소됨" 응답이 장부와 다른 경우 포함. 주문을 다시 조회하고 판단 |
| 404 | `STOCK_CHECK_NOT_FOUND` | 재고 확인 항목 없음 |
| 409 | `STOCK_CHECK_ALREADY_DECIDED` | 이미 끝난 재고 확인. 수량은 바뀌지 않음 |
| 409 | `STOCK_CHECK_RESTORE_FAILED` | 재고 행이 없는 상품이 있어 되돌리지 못함. 결정은 남지 않음 |
| 409 | `PREVIOUS_CANCEL_UNRESOLVED` | 결과를 모르는 앞 취소의 응답이 돌아와 이번 취소는 반영하지 않음. 주문의 고객 취소에서는 나가지 않고 504 `CANCEL_OUTCOME_UNKNOWN`으로 답함(ADR-099) |
| 409 | `CANCEL_NOT_PERFORMED` | 결과를 몰랐던 취소가 환불되지 않은 것으로 확정됨. 같은 멱등키의 재요청에 나감. 새 키로 다시 취소(ADR-099) |
| 409 | `CANCEL_RESOLUTION_REJECTED` | 관리자의 확정이 PG 조회 결과와 맞지 않음 |
| 409 | `CANCEL_BALANCE_CONFIRM_REQUIRED` | 「환불되지 않음」 확정인데 PG의 남은 금액이 장부와 다름. 확인한 금액을 `confirmedPgBalance`로 다시 보냄 |
| 503 | `CANCEL_LOOKUP_UNAVAILABLE` | 확정하려는데 PG 조회를 할 수 없음 |
| 409 | `PAYMENT_ALREADY_SETTLED` | 이미 전액 취소된 결제의 취소 |
| 409 | `CANCEL_NOT_RETRYABLE` | PG가 취소를 거절하기로 확정. 다시 보내도 결과가 같음 |
| 503 | `CANCEL_CIRCUIT_OPEN` | PG 취소 서킷이 열려 보내지 않음. 잠시 후 다시 요청 |
| 503 | `CANCEL_CONNECT_FAILED` | PG에 요청을 보내지 못함(연결 실패, 경로 없음, 취소 미지원) |
| 504 | `CANCEL_OUTCOME_UNKNOWN` | 환불됐는지 확인 중(타임아웃, 5xx, 모르는 오류 코드, 취소 금액이 없는 응답, 앞 취소의 응답, 장부 반영 거절). 환불됐을 수도 아닐 수도 있음. 서버가 PG 조회로 확정(ADR-099) |
| 409 | `LINE_ALREADY_CANCELED` | 이미 취소된 줄 |
| 409 | `COUPON_REFUND_NEGATIVE` | 할인 회수 정책에서 이 줄을 취소하면 환불이 음수. 전액 취소로만 끝낼 수 있음 |
| 404 | `COUPON_NOT_FOUND` | 쿠폰 코드 없음 |
| 400 | `COUPON_MIN_ORDER_NOT_MET` / `COUPON_EXCEEDS_ORDER` | 쿠폰 최소 주문 금액 미달 / 쿠폰액이 주문 금액보다 큼 |
| 400 | `SELLER_MIXED` | 쿠폰 주문에 판매자가 섞임 |
| 400 | `LINE_CANCEL_ONLY` | 쿠폰 주문의 금액 단위 부분 취소. 줄 취소를 쓰거나 전액 취소 |
| 422 | `IDEMPOTENCY_KEY_REUSED` | 같은 멱등키에 다른 요청 본문(토스페이먼츠와 동일 시맨틱) |

> 결제 승인의 PG 오류는 별도 HTTP 코드로 나가지 않는다.
> PG가 실패하거나 응답이 없으면 결제를 `UNKNOWN`으로 보존하고, 복구 배치가 조회로 확정한다(ADR·04 문서).
> 클라이언트가 받는 것은 승인 응답의 상태값이다(승인에는 502/504 없음). 취소의 503, 504는 위 표를 따른다.
> PG 쪽 코드(`PROVIDER_ERROR`, `UNKNOWN_PAYMENT_ERROR` 등)는 내부 판정에만 쓰고 노출하지 않는다.
> 외부 사업자의 코드 체계에 우리 API가 묶이면 안 된다.

<sub>이 표는 `ApiSpecErrorCodesTest`가 코드와 대조한다.
실제로 나가지 않는 코드를 적어두면 클라이언트가 오지 않을 분기를 만든다.
한때 `CONCURRENT_MODIFICATION`, `PG_ERROR`, `PG_TIMEOUT` 세 개가 그런 상태였다.</sub>

---

## 1. 주문

### `POST /api/v1/orders`: 주문 생성

```json
// Request
{
  "items": [ { "productId": 1, "quantity": 2 } ],
  "couponCode": "PLATFORM3000"      // 생략 가능. 포인트 · 월렛 금액은 승인 요청에서 받는다
}

// Response 201
{
  "orderNo": "01J9XYZABC...",        // ULID — PG 결제창의 orderId로 그대로 사용
  "totalAmount": 20000,
  "status": "PENDING_PAYMENT",
  "expiresAt": "2026-07-05T12:30:00Z"   // 30분 (PG EXPIRED 정책과 동기화)
}
```

- 이 시점에 서버가 `totalAmount`를 확정 저장한다.
  → 이후 금액 위변조 검증의 기준값
- 쿠폰을 쓰면 쿠폰 조건(할인액, 최소 주문 금액, 플랫폼 부담 비율)을 주문에 복사한다(ADR-089).
  → 할인은 최대 나머지 방식으로 줄마다 나누고 그중 플랫폼 몫도 줄에 적는다
  → 취소와 정산은 이 기록만 읽고 지금의 쿠폰 설정을 다시 읽지 않는다
- 재고는 여기서 차감하지 않는다.
  → 승인 시점 차감. 선점 방식과의 트레이드오프는 ADR 참조
  → 기본 재고 방식(`CHECK`)은 재고가 모자라면 주문을 만들지 않고 `OUT_OF_STOCK`으로 거절한다. 같은 상품의 여러 줄은 수량을 합쳐 본다

### `POST /api/v1/orders/{orderNo}/cancel`: 주문 취소 (전액/부분)

```json
// Request (헤더 Idempotency-Key 필수)
{ "cancelAmount": 5000, "reason": "고객 요청" }

// Response 200
{ "orderNo": "01J9...", "orderStatus": "PAID", "refundedPoint": 0, "refundedWallet": 0, "refundedCard": 5000, "fullyCanceled": false }
```

- 환불 순서는 포인트 → 월렛 → 카드(ADR-087).
- 쿠폰 주문은 금액 단위 부분 취소를 받지 않는다(`LINE_CANCEL_ONLY`). 전액 취소는 받는다.
- 카드 몫은 PG가 실제로 취소한 금액이 요청과 같을 때만 반영한다. 거절된 요청은 포인트와 월렛도 돌려주지 않는다(ADR-096).

- 같은 주문의 다른 취소와 겹치면 요청보다 적게 환불하고 200으로 답할 수 있다. 응답의 포인트, 월렛, 카드 환불액이 실제 금액이다

#### 취소의 202와 멱등키 (ADR-098). 줄 취소도 같다

| 답 | 뜻 | 클라이언트가 할 일 |
|---|---|---|
| 200 | 취소가 끝남 | 결과를 보임 |
| 202 `CANCEL_SETTLEMENT_PENDING` | 카드는 환불됨. 포인트, 재고, 주문 상태 정리가 남음 | 완료로 보이지 않음. 같은 멱등키로 다시 요청해 결과를 받음 |
| 504 `CANCEL_OUTCOME_UNKNOWN` | 환불됐는지 확인 중. 아직 환불된 것이 아닐 수 있음 | 환불됐다고 보이지 않음. 새로 취소하지 않고, 같은 멱등키로 다시 요청하거나 주문 조회의 `lastCancel`을 봄 |
| 409 `CANCEL_NOT_PERFORMED` | 환불되지 않은 것으로 확정 | 새 멱등키로 다시 취소 |
| 409 `CANCEL_IN_PROGRESS` | 같은 주문의 앞 취소를 마무리하거나 확인하는 중. 이번 요청은 처리하지 않음 | 주문을 다시 조회 |
| 422 `IDEMPOTENCY_KEY_REUSED` | 같은 키를 다른 금액, 주문, 사용자에 씀 | 주문을 다시 조회 |

- 200이나 409 `CANCEL_NOT_PERFORMED`를 받을 때까지 같은 취소는 같은 멱등키로 보낸다. 네트워크 오류와 5xx 뒤에도 같다
- 202, 409, 422를 받았다고 새 키로 자동으로 다시 보내지 않는다. 새 취소가 되어 두 번 환불될 수 있다
- 같은 키의 재요청은 새 환불 없이 처음 취소의 결과를 받는다. 멱등 기록이 지워진 뒤에도 같다
- 정산이 남았거나 환불 여부를 확인 중인 주문의 새 취소는 409다
- 같은 키의 재요청은 PG에 취소를 다시 보내지 않는다. 결과를 모르면 PG 조회만 한다. 첫 재요청은 바로 조회하고 그 뒤는 다음 조회 시각이 지나야 조회한다

### `POST /api/v1/orders/{orderNo}/items/{orderItemId}/cancel`: 줄 취소

```json
// Request (헤더 Idempotency-Key 필수). 금액은 받지 않는다
{ "reason": "변심" }

// Response 200: 위 주문 취소와 같은 형식
```

- 환불액은 서버가 정한다: 그 줄 금액 − 줄에 나눠진 쿠폰 할인.
- 남은 주문이 쿠폰 최소 주문 금액 아래로 내려가면 `app.coupon.below-minimum-on-line-cancel`을 따른다.
  → `keep`(기본): 할인 유지
  → `clawback`: 남은 할인을 환불에서 뺀다. 환불이 음수가 되면 `COUPON_REFUND_NEGATIVE`
- 같은 주문의 줄 취소는 카드 취소 전에 진행 표식을 세워 한 번에 하나만 진행한다(`CANCEL_IN_PROGRESS`).
- 마지막 줄을 취소하면 주문이 `CANCELED`가 된다.
- 플랫폼 부담분이 바뀌면 `OrderCouponSubsidyChangedEvent`로 정산에 알린다.

### `GET /api/v1/orders/{orderNo}`: 주문 조회 (결제 상태 포함)

```json
// Response 200
{
  "orderNo": "01J9XYZABC...",
  "status": "PAID",
  "totalAmount": 20000,
  "items": [
    { "productId": 1, "productName": "상품A", "unitPrice": 10000, "quantity": 2 }
  ],
  "paymentStatus": "DONE",           // 대표(최신) 결제 상태. 결제 시도가 없으면 null
  "expiresAt": "2026-07-05T12:30:00Z",
  "createdAt": "2026-07-05T12:00:00Z",
  "lastCancel": {                    // 마지막 취소. 취소한 적이 없으면 null
    "status": "CHECKING",
    "cardAmount": 3000,
    "orderItemId": null,             // 줄 취소면 그 줄
    "requestedAt": "2026-07-05T12:10:00Z"
  }
}
```

- `paymentStatus`는 이 주문의 최신 결제 시도 상태를 대표로 싣는다.
  → 승인이 `202 UNKNOWN`이었다면 이 값이 `UNKNOWN`으로 보이고, 복구 배치가 확정하면 `DONE`으로 바뀐다.
  → 주문 단위 폴링으로도 확정을 확인할 수 있다.
- 소유권 검증: principal의 userId로 주문 소유자만 조회(IDOR 방지).
  → 남의 주문은 403 `ORDER_FORBIDDEN`
- `lastCancel.status`(ADR-099). 고객이 다시 요청하지 않아도 결과를 알 수 있다. 알림은 보내지 않는다

| `status` | 뜻 |
|---|---|
| `CHECKING` | 환불됐는지 확인 중 |
| `NOT_REFUNDED` | 환불되지 않음. 새로 취소 |
| `PROCESSING` | 카드는 환불됐고 나머지를 처리 중 |
| `COMPLETED` | 취소가 끝남 |
| `CONTACT_SUPPORT` | 담당자가 마감. 고객센터 안내 |

---

## 2. 결제: 핵심 API

### `POST /api/v1/payments/confirm`: 결제 승인

프론트가 successUrl로 받은 파라미터를 그대로 전달하면, 서버가 검증 후 PG 승인을 호출한다.

```json
// Request  (Idempotency-Key 필수)
{
  "paymentKey": "tosspayments가 발급한 키",
  "orderNo": "01J9XYZABC...",
  "amount": 20000
}
```

서버 내부 처리 순서(각 단계가 곧 방어선):
```
1. 멱등키 INSERT 시도 → 중복이면 저장된 첫 응답 반환 / 처리중이면 409
2. 금액 검증: amount == orders.total_amount → 불일치 시 403 AMOUNT_MISMATCH + 경고 로그
3. 주문 상태 조건부 전이: PENDING_PAYMENT → PAYMENT_IN_PROGRESS (영향 행 0이면 409 — 이중 지불 차단)
4. PG 승인 API 호출 (타임아웃 10s, PG에도 멱등키 전달)
   ├─ 성공     → payment DONE, 주문 PAID, 원장 분개 + outbox 이벤트 (같은 트랜잭션)
   ├─ 명시 실패 → payment ABORTED, 주문 PENDING_PAYMENT 복귀, 실패 사유 반환
   └─ 타임아웃  → payment UNKNOWN + compensation_task(망취소, +1분) 등록 → 202 반환
5. 멱등키 레코드에 최종 응답 저장
```

```json
// Response 200 — 승인 완료
{
  "paymentId": 123,
  "orderNo": "01J9XYZABC...",
  "status": "DONE",
  "amount": 20000,
  "method": "CARD",
  "approvedAt": "2026-07-05T12:01:23Z",
  "receiptUrl": "https://..."
}

// Response 202 — 승인 미확정 (UNKNOWN) ★ 미확정을 성공/실패로 단정하지 않는다
{
  "paymentId": 123,
  "status": "UNKNOWN",
  "message": "결제 결과를 확인하고 있습니다. 잠시 후 결제 내역에서 확인해 주세요.",
  "checkAfterSeconds": 60
}

// Response 400 — PG 비즈니스 거절 (재시도 무의미)
{
  "code": "PG_REJECTED",
  "pgCode": "REJECT_CARD_COMPANY",
  "message": "카드사에서 거절되었습니다. 다른 카드로 시도해 주세요.",
  "retryable": false          // ★ hard/soft decline 구분을 클라이언트에 노출
}
```

설계 결정:
- 타임아웃 응답 코드는 202(200, 500 사용 안 함).
  → 성공도 실패도 아닌 상태를 API 계약에 명시
  → 클라이언트는 폴링(`GET /payments/{id}`)으로 확정을 확인
- `retryable` 필드: 04·08 문서의 hard/soft decline 분류를 API 계약으로 노출

### `GET /api/v1/payments/{paymentId}`: 결제 조회

```json
// Response 200
{
  "paymentId": 123,
  "orderNo": "01J9XYZABC...",
  "status": "PARTIAL_CANCELED",
  "amount": 20000,
  "balanceAmount": 15000,
  "cancels": [
    { "cancelAmount": 5000, "cancelReason": "고객 요청", "transactionKey": "...", "canceledAt": "..." }
  ],
  "history": [
    { "from": "READY", "to": "IN_PROGRESS", "triggeredBy": "USER", "at": "..." },
    { "from": "IN_PROGRESS", "to": "DONE", "triggeredBy": "USER", "at": "..." },
    { "from": "DONE", "to": "PARTIAL_CANCELED", "triggeredBy": "USER", "at": "..." }
  ]
}
```

- 202 UNKNOWN 폴링의 확정 경로.
  → 승인이 `202 UNKNOWN`(checkAfterSeconds 후 재확인 안내)으로 응답되면, 클라이언트는 응답의 `paymentId`로 이 API를 폴링한다.
  → `status`가 `DONE`/`CANCELED`/`ABORTED`로 확정됐는지 확인.
  → UNKNOWN 3-상태 모델의 "나중에 확인하라"는 계약이 이 조회로 완성된다.
- `cancels`는 별도 취소 엔티티 없이 상태 이력에서 취소 전이(→ CANCELED/PARTIAL_CANCELED)를 투영한다.
- 소유권 검증: 결제가 속한 주문의 소유자만 조회(IDOR 방지).
  → 남의 결제는 403 `ORDER_FORBIDDEN`, 없는 결제는 404 `PAYMENT_NOT_FOUND`

### `POST /api/v1/payments/{paymentId}/cancel`: 취소 (전액/부분)

```json
// Request  (Idempotency-Key 필수)
{
  "cancelReason": "고객 변심",
  "cancelAmount": 5000          // 생략 시 전액취소 (토스페이먼츠와 동일 규약)
}
```

서버 내부 처리:
- 멱등키 → `cancelAmount ≤ balanceAmount` 검증(조건부 UPDATE) → PG 취소 호출
- payment_cancels 기록 + balance 차감 + 역분개 + outbox 이벤트
- 고객 취소의 PG 타임아웃은 `CANCEL_OUTCOME_UNKNOWN`(504). 장부는 바꾸지 않는다. 서버가 PG 조회로 확정한다(ADR-099)
- PG의 "이미 취소됨"은 요청 금액이 장부 잔액과 같을 때만 반영한다. 장부가 이미 전액 취소면 `PAYMENT_ALREADY_SETTLED`(409)이고 성공으로 답하지 않는다
- PG 응답의 취소 금액(`lastTransactionKey`와 거래키가 같은 `cancels[]` 항목)이 요청과 같을 때만 반영한다(ADR-096). 금액이 없거나 다르면 504이고 장부에 반영하지 않는다

| 에러 | code |
|---|---|
| 409 | `CANCEL_AMOUNT_EXCEEDED`: 취소 가능 잔액 초과 |
| 409 | `INVALID_STATE_TRANSITION`: DONE/PARTIAL_CANCELED 외 상태에서 취소 시도 |
| 409 | `CANCEL_IN_PROGRESS`: 같은 결제의 강제 취소가 진행 중이거나 다른 고객 취소가 먼저 끝남 |
| 409 | `PAYMENT_ALREADY_SETTLED`: 이미 전액 취소된 결제(PG에 보내는 동안 강제 취소가 끝난 경우 포함) |
| 409 | `CANCEL_NOT_RETRYABLE` / `CANCEL_STATE_MISMATCH`: PG의 확정 거절 / 장부와 PG 불일치 |
| 503 | `CANCEL_CIRCUIT_OPEN` / `CANCEL_CONNECT_FAILED`: PG에 보내지 않음. 잠시 후 다시 요청 |
| 504 | `CANCEL_OUTCOME_UNKNOWN`: PG 처리 여부나 취소 금액을 모름 |

---

## 3. 웹훅

### `POST /api/v1/webhooks/tosspayments`: PG 웹훅 수신

동기 구간은 3단계(10초 제한 대응):
```
1. (자체 Mock PG 사용 시) HMAC-SHA256 서명 검증 + timestamp tolerance 5분
2. external_event_id 멱등 INSERT — 중복이면 그대로 200 (재전송은 정상 동작)
3. raw_payload 저장 → 즉시 200
```

이후 비동기 워커: 조회 API로 실상태 재검증 → 상태머신 전이.
웹훅 페이로드는 신뢰하지 않는다.

- 응답: 항상 `200 {"received": true}`
  → 파싱 실패여도 200(저장은 됐으므로)
  → 5xx를 주면 PG가 최대 7회 재전송
- 검증 실패만 401(서명 위조 시도)

---

## 4. 어드민 (백오피스)

> 강제 취소의 요청자와 승인자는 로그인한 운영자 계정에서 읽고 감사 로그에 남긴다. 요청 본문이나 헤더로 받지 않는다.

| 메서드 | 경로 | 기능 |
|---|---|---|
| GET | `/admin/payments` | 복합 검색(orderNo, paymentKey, 기간, 상태, 금액, 커서 페이지네이션) |
| GET | `/admin/payments/{id}/timeline` | 결제 타임라인(history + 웹훅 + 대사 결과 통합) |
| POST | `/admin/payments/{id}/force-cancel` | 강제 취소 요청 `{"cancelAmount": 5000, "reason": "..."}`. 승인 대기(`REQUESTED`)로만 저장하고 PG를 부르지 않음. `reason`은 300자까지이고 넘으면 400 `INVALID_CANCEL_REASON` |
| GET | `/admin/force-cancels?status=REQUESTED` | 강제 취소 요청 목록. `status`를 생략하면 `REQUESTED`. 값은 아래 상태 표 |
| POST | `/admin/force-cancels/{requestId}/approve` | 승인을 커밋한 뒤 트랜잭션 밖에서 PG 취소 실행. 결과별 상태는 아래 표 |
| POST | `/admin/force-cancels/{requestId}/resolve` | 조회로 확정하지 못한 요청의 수동 확정. 아래 절 |
| POST | `/admin/force-cancels/{requestId}/reject` | 거부. PG를 부르지 않음 |
| POST | `/admin/payments/{id}/sync` | PG 조회 API 강제 동기화(웹훅 누락 대응) |
| GET | `/admin/reconciliations?result=PENDING` | 대사 불일치 큐 |
| POST | `/admin/reconciliations/{id}/resolve` | 수기 대사 확정 `{"resolution": "MATCHED_MANUALLY", "note": "..."}` |
| GET | `/admin/dlq` | DLQ 메시지 조회 |
| POST | `/admin/dlq/{id}/retry` | DLQ 재처리 |
| GET | `/admin/compensations?status=FAILED` | 보상 실패 수동 처리 큐. `status`는 `PENDING`, `DONE`, `FAILED`이고 생략하면 `FAILED` |
| POST | `/admin/compensations/{id}/retry` | `FAILED` 보상 태스크 수동 재시도. 응답 `{"id": 1, "retried": true}`의 `retried`는 보상이 끝난(`DONE`) 경우만 `true`. 서킷 거절, 연결 실패, 결과 모름, 결제 미확정은 `false`. 없는 id는 404 `COMPENSATION_NOT_FOUND`. `PENDING`(배치가 처리)과 `DONE`은 409 `INVALID_STATE_TRANSITION`. 동시에 요청하면 하나만 통과하고 나머지는 409. 앞선 요청을 기다리다 DB 락 대기 상한을 넘겨도 409 |
| GET | `/admin/orders/{orderNo}/narrative` | 이 주문에 무슨 일이 있었는지 한 문단으로. 읽기 전용, 못 만들면 204. 기본은 모델 없는 템플릿(18 문서) |
| POST | `/admin/orders/{orderNo}/narrative/compare` | 두 서술을 출처를 가린 채 제시(A/B, 순서 무작위). 비교할 게 없으면 204 |
| POST | `/admin/orders/narrative/compare/{id}` | 선택 `{"choice": "A"\|"B"\|"TIE"}`. 고른 뒤에야 출처 공개 |
| GET | `/admin/orders/narrative/compare/stats` | 집계. 이 표가 쌓인 다음에 기본값을 정한다 |

### 강제 취소 (ADR-095)

| status | 의미 |
|---|---|
| `REQUESTED` | 승인 대기. 보내지 않았음이 확실한 실패 뒤에도 여기로 돌아온다 |
| `EXECUTING` | 승인을 커밋했고 PG 호출 중. 임대 3분 |
| `OUTCOME_UNKNOWN` | PG 처리 여부를 모름. 조회로만 확정하고 다시 보내지 않는다 |
| `EXECUTED` | 취소됨. 장부 반영 완료 |
| `FAILED` | 취소되지 않음. 늦게 온 성공 응답은 `EXECUTED`로 반영한다 |
| `REJECTED` | 승인자가 거부 |

`approve`의 응답

| HTTP | code | 요청 상태 |
|---|---|---|
| 200 | 없음 | `EXECUTED` |
| 503 | `CANCEL_CIRCUIT_OPEN`, `CANCEL_CONNECT_FAILED` | `REQUESTED` |
| 409 | `CANCEL_STATE_MISMATCH` | `REQUESTED` |
| 409 | `CANCEL_NOT_RETRYABLE` | `FAILED` |
| 504 | `CANCEL_OUTCOME_UNKNOWN` | `OUTCOME_UNKNOWN`. 결과 커밋이 실패하면 `EXECUTING`. PG 응답의 취소 금액이 요청과 다르거나 없는 경우 포함(ADR-096) |
| 409 | `PAYMENT_UNRESOLVED`, `PAYMENT_ALREADY_SETTLED`, `CANCEL_IN_PROGRESS` | 승인 전 거절. `REQUESTED` |
| 409 | `INVALID_STATE_TRANSITION` | 이미 처리 중이거나 끝난 요청 |
| 403 | `MAKER_CHECKER_VIOLATION` | 요청자 본인 승인 |

수동 확정 `POST /admin/force-cancels/{requestId}/resolve`

```json
{ "canceled": true, "note": "PG 화면에서 확인", "pgTransactionKey": "...", "canceledAt": "2026-12-30T05:00:00Z" }
```

- `EXECUTING`, `OUTCOME_UNKNOWN`만 받는다. 승인 뒤 임대 3분과 유예(`app.force-cancel.missing-grace`, 기본 30분)가 지나야 한다
- 승인자는 확정할 수 없다(`MAKER_CHECKER_VIOLATION`). `note`는 필수
- `canceled=true`는 PG 거래키와 취소 시각이 필수이고 이력에 이미 있는 거래키는 거절한다(`DUPLICATE_REQUEST`). `false`면 `FAILED`
- `pgTransactionKey`는 64자까지다
- `canceledAt`은 지난 시각이어야 하고, 이번 승인 시각보다 1분(PG와의 시계 차이 여유) 넘게 앞설 수 없다
- 입력 오류는 `INVALID_RESOLUTION`(400), 감사 로그 `AUDIT`에 남긴다

### 4.1 재고 확인 (ADR-097)

강제 취소로 닫혀 재고를 되돌리지 않은 주문의 목록이다. ADMIN.

| 메서드 | 경로 | 기능 |
|---|---|---|
| GET | `/api/v1/admin/stock-checks?status=PENDING` | 목록. `status`는 `PENDING`(기본), `RESTORED`, `NOT_RETURNED`. 최신 순 20건 페이지 |
| POST | `/api/v1/admin/stock-checks/{id}/decide` | `{"decision": "RESTORED"}` 또는 `{"decision": "NOT_RETURNED"}` |

```json
{ "id": 1, "orderNo": "...", "status": "RESTORED", "decidedBy": "3", "decidedAt": "2026-12-31T05:00:00Z",
  "stockChanged": true, "restored": [{ "productId": 10, "quantity": 1 }], "message": "재고 수량을 올렸습니다." }
```

- `RESTORED`는 취소되지 않은 줄의 재고를 올린다. `NOT_RETURNED`는 기록만 남기고 `stockChanged`가 `false`, `restored`가 빈 목록이다
- 결정은 한 번만 남는다. 다시 보내면 409 `STOCK_CHECK_ALREADY_DECIDED`
- 같은 주문의 줄 취소가 정산 전이면 `RESTORED`는 409 `CANCEL_IN_PROGRESS`
- 결정한 관리자는 인증 정보에서 가져오고 감사 로그 `AUDIT`에 남긴다

### 마치지 못한 고객 취소 (ADR-098, ADR-099)

| 메서드 | 경로 | 내용 |
|---|---|---|
| GET | `/api/v1/admin/customer-cancels?status=SETTLING` | 목록. `status`는 `SETTLING`(기본), `SENDING`, `OUTCOME_UNKNOWN`, `NOT_CANCELED`, `SETTLED`, `CLOSED_BY_OPERATOR`. 오래된 순 20건 페이지 |
| POST | `/api/v1/admin/customer-cancels/{id}/resolve` | 결과를 모르는 취소의 확정. 아래 본문 |
| POST | `/api/v1/admin/customer-cancels/{id}/close` | `{"reason": "..."}`. 필수, 500자 이하. 더 시도하지 않고 닫음. 장부를 움직이지 않음 |

```json
{ "decision": "REFUNDED", "reason": "PG 화면에서 확인", "pgTransactionKey": "..." }
{ "decision": "NOT_REFUNDED", "reason": "PG에 취소가 없음", "confirmedPgBalance": 10000 }
```

| `decision` | 처리 | 거절(409 `CANCEL_RESOLUTION_REJECTED`) |
|---|---|---|
| `REFUNDED` | PG 조회에서 그 거래키를 찾아 장부에 반영하고 정산 | 거래가 없음, `DONE`이 아님, 금액이 카드 몫과 다름, 장부가 이미 씀, 강제 취소나 다른 고객 취소의 거래 |
| `NOT_REFUNDED` | `NOT_CANCELED`로 닫고 새 취소를 받음 | PG에 이 취소의 표식이나 거래키가 있음 |

- 임대 3분과 유예(기본 30분)가 모두 지난 뒤에만 확정하고 마감함. 그 전에는 409 `INVALID_STATE_TRANSITION`
- `REFUNDED`는 `SENDING`, `OUTCOME_UNKNOWN`, `NOT_CANCELED`에, `NOT_REFUNDED`와 결과를 모르는 행의 마감은 `SENDING`, `OUTCOME_UNKNOWN`에만 됨
- 금액과 환불 시각은 사람이 넣지 않고 PG 조회에서 가져옴
- 관리자는 인증 정보에서 가져오고 감사 로그에는 관리자, 번호, 결정만 남김
- 마감은 포인트, 월렛, 적립, 재고를 움직이지 않는다. 확인 절차는 [43번 문서](43-강제취소-주문-확인-절차.md)

---

## 5. 내부 배치

스케줄러이고 API는 아니다. 계약만 명시한다.

| 배치 | 주기 | 동작 |
|---|---|---|
| 복구 배치 | 1분 | `UNKNOWN`/`IN_PROGRESS` T분 초과 건 → PG 조회 → 확정/망취소 |
| 강제 취소 확정 | 1분 | 임대가 지난 `EXECUTING`과 `OUTCOME_UNKNOWN` → PG 취소 이력 조회 → `EXECUTED`/`FAILED`/유지. `app.recovery.enabled`가 켠다 |
| 고객 취소 확정 | 1분 | 임대가 지난 `SENDING`과 `OUTCOME_UNKNOWN` → PG 취소 이력 조회 → 정산/`NOT_CANCELED`/유지. 취소를 보내지 않음. `app.recovery.enabled`가 켠다(ADR-099) |
| 보상 배치 | 1분 | `compensation_tasks` PENDING + `next_retry_at` 도래 건 실행, 백오프 재시도 |
| Outbox 발행 | 5초 폴링 | PENDING → Kafka 발행 → PUBLISHED. 별도 배치: 5분 이상 미발행 감지 알림 + 재발행 |
| 주문 만료 | 1분 | PENDING_PAYMENT 30분 초과 → EXPIRED (가상계좌 확장 시 dueDate 스캔도 여기) |
| 정산 배치 | 일 1회 | 전일 `[00:00, 24:00)` DONE 건 집계 → settlements 생성(재실행 멱등) |
| 대사 배치 | 일 1회 (D+1) | PG 파일 적재 → transaction_key 매칭 → 4분류 → 예외 큐 |

모든 배치는 멱등이고 다중 인스턴스에서 안전하다(분산락 또는 조건부 UPDATE).
이 두 가지를 배치 계약의 일부로 명시한다.

---

## 6. 시퀀스: 정상 승인과 타임아웃

```mermaid
sequenceDiagram
    participant C as Client
    participant S as 우리 서버
    participant PG as 토스페이먼츠

    Note over C,PG: ── 정상 플로우 ──
    C->>S: POST /payments/confirm (Idempotency-Key)
    S->>S: 멱등키 INSERT → 금액 검증 → 주문 조건부 전이
    S->>PG: POST /v1/payments/confirm
    PG-->>S: 200 DONE
    S->>S: [단일 TX] payment DONE + 원장 분개 + outbox
    S-->>C: 200 DONE

    Note over C,PG: ── 타임아웃 플로우 ──
    C->>S: POST /payments/confirm
    S->>PG: POST /v1/payments/confirm
    PG--xS: (10s 타임아웃)
    S->>S: payment UNKNOWN + 망취소 task(+1분)
    S-->>C: 202 UNKNOWN (checkAfterSeconds: 60)
    Note over S,PG: 복구 배치(1분 후)
    S->>PG: GET /v1/payments/{paymentKey}
    alt PG에서 승인됨
        S->>S: DONE 전이 + 후속 처리 재개
    else 승인 안 됨 / 확인 불가
        S->>PG: 취소 API (cancelReason: 망취소)
    end
```

## 7. API 설계 원칙 요약

1. 모든 쓰기 API는 멱등이다. 멱등키 계약이 재시도 안전성의 근거다.
2. 미확정(UNKNOWN)을 API 계약에 노출한다. 202 + 폴링 안내로 응답하고, 거짓 성공과 거짓 실패는 응답하지 않는다.
3. 재시도 가능 여부(`retryable`)를 서버가 판단해 알려준다. 클라이언트가 카드사 거절을 재시도하는 낭비를 막는다.
4. 웹훅은 저장과 응답만 동기이고 해석은 비동기다. 신뢰 대상은 조회 API이고 페이로드가 아니다.
5. 어드민의 모든 쓰기는 사유 + 감사 로그를 남기고, 위험 행위는 2인 승인을 거친다.

---

## 8. 확장 표면: 회원, 월렛, 포인트, 구독, 분쟁

### 8.1 회원 (member)

| 메서드 | 경로 | 기능 |
|---|---|---|
| POST | `/api/v1/members/signup` | 회원 가입 `{"email","password"}` → 201 `{id,email,role}`. 이메일 유니크(중복 409), Argon2id 저장(ADR-009). 로그인 전 개방(permitAll)이므로 IP 기준 유입 제한 대상 |

- 로그인은 기존 `POST /api/v1/auth/login`을 그대로 쓴다.
- 회원은 이메일로 로그인한다.
  → 복합 `UserDetailsService`가 `UserDetails.username`을 숫자 회원 id로 반환
  → JWT subject가 숫자로 유지된다(소유권 계약 보존).
- 데모 계정(admin/1/2)은 InMemory 병행.

### 8.2 선불 월렛 (wallet) · 포인트 (point)

| 메서드 | 경로 | 기능 |
|---|---|---|
| POST | `/api/v1/wallet/charge` | 충전 `{"amount"}` → `{balance}`. 전금법 기명 한도 초과 시 409 `LIMIT_EXCEEDED` |
| GET | `/api/v1/wallet` | 잔액 + 최근 거래 이력 20건. 본인만 |
| GET | `/api/v1/points` | 포인트 잔액 + 최근 이력(EARN/USE/RESTORE/REFUND/EARN_REVERSAL). 본인만 |

- 월렛은 `POST /payments/confirm`의 `walletAmount`로 복합결제 수단이 된다(카드 + 포인트 + 월렛 = 주문총액).
- 포인트 적립(EARN)은 결제 완료 시 실결제액 기준으로 자동 처리한다.
- 취소 시 EARN_REVERSAL로 회수한다.

### 8.3 내 주문 목록 · 원장 감사

| 메서드 | 경로 | 기능 |
|---|---|---|
| GET | `/api/v1/orders` | 내 주문 목록(최신 50건 요약). userId는 principal에서 얻어 본인 것만 조회(IDOR) |
| GET | `/api/v1/admin/ledger` | 최근 원장 트랜잭션 50건 + 분개·차대변 균형(balanced). ADMIN |

### 8.4 구독 (subscription)

| 메서드 | 경로 | 기능 |
|---|---|---|
| POST | `/api/v1/subscriptions` | 구독 개시 `{"billingKey","planAmount"}` |
| GET | `/api/v1/subscriptions` | 내 구독 목록 |
| GET | `/api/v1/subscriptions/{id}` | 상세 + 청구 이력 |
| POST | `/api/v1/subscriptions/{id}/cancel` | 해지 |
| POST | `/api/v1/subscriptions/{id}/bill-now` | 즉시 청구(데모/운영) |

- 본인 구독만 접근(IDOR).
- 정기청구는 dunning 스케줄러가 주기 실행(soft/hard decline 재시도, 유예).

### 8.5 분쟁/차지백 (dispute)

| 메서드 | 경로 | 기능 |
|---|---|---|
| POST | `/api/v1/webhooks/chargeback` | 차지백 웹훅(HMAC 서명, `X-Signature: t=<ts>,v1=<hex>`) → 분쟁 개시. chargebackId 멱등, 원 결제 실존·금액 대조, amount≤0 거부. 빠른 200 |
| GET | `/api/v1/admin/disputes` | 분쟁 목록. ADMIN |
| GET | `/api/v1/admin/disputes/{id}` | 분쟁 상세 |
| POST | `/api/v1/admin/disputes/{id}/evidence` | 증빙 제출 `{"memo"}` (OPEN→EVIDENCE_SUBMITTED) |
| POST | `/api/v1/admin/disputes/{id}/resolve` | 승/패 확정 `{"outcome":"WON"|"LOST"}`. WON/LOST 외 400. LOST 시 원장 역분개 |

상태머신: `OPEN → EVIDENCE_SUBMITTED → WON | LOST`
- 최종 상태는 불가역.
- `@Version` 낙관적 락으로 동시 확정 레이스를 차단한다.

---

## 9. 카탈로그 (공개 읽기)

쇼핑몰 화면이 상품을 탐색하는 읽기 전용 표면이다.
- 인증이 필요 없다. 비로그인 탐색이 되어야 한다.
- 쓰기 표면은 두지 않는다. 상품 등록·수정 API 없이 마이그레이션의 시드와 앱 밖의 적재(personalization 저장소)로 채운다.
- 가격·재고의 권위는 여전히 주문·결제 경로가 쥔다.
  → 클라이언트는 가격을 보내지 않는다.
  → 서버가 주문 생성 시 `products`에서 가격을 확정한다.

| 메서드 | 경로 | 기능 |
|---|---|---|
| GET | `/api/v1/categories` | 카테고리 목록(노출 순서, 상품 수 포함). 기본은 대분류만 |
| GET | `/api/v1/products` | 상품 목록·검색 |
| GET | `/api/v1/products/facets` | 필터 패널용 패싯(색상·상품 종류의 값과 개수) |
| GET | `/api/v1/products/{productId}` | 상품 상세 |

목록 쿼리 파라미터:

| 이름 | 기본 | 설명 |
|---|---|---|
| `tree` | — | `/categories`에서 `true`면 중분류까지 펼침(부모 다음에 그 자식들 순서) |
| `category` | — | 카테고리 코드로 좁힘(예: `ladieswear`). 대분류·중분류를 모두 받음(예: `ladieswear.knitwear`) |
| `q` | — | 상품명·상품 종류·설명 검색(기본 Lucene, ADR-051). 나머지 필터와 함께 적용하고 `featured`만 무시 |
| `featured` | — | `true`면 추천 상품만. 다른 필터와 AND로 조합(`q`가 있으면 무시) |
| `colour` | — | 색상 코드로 좁힘(예: `black`). 값은 패싯 응답의 `colours[].code` |
| `productType` | — | 상품 종류로 좁힘(예: `Dress`). H&M 영어 원문이고, 패싯 응답의 `productTypes[].code` |
| `minPrice` | — | 최소 가격(원, 포함). 정수 |
| `maxPrice` | — | 최대 가격(원, 포함). 정수 |
| `inStock` | — | `true`면 재고 있는 상품만. 재고 행이 없는 상품은 품절이다 |
| `sort` | `q`가 있으면 `relevance`, 없으면 `newest` | `relevance`(`q`와 함께)·`newest`·`price_asc`·`price_desc`·`name`. 모르는 값은 `newest`로 처리(500을 내지 않음). `q`가 있고 `relevance`가 아니면 관련도 상위 500개 안에서 정렬 |
| `page` | `0` | 0부터 시작. `(page+1)×size`가 int 최댓값을 넘으면 `items`가 빈 목록 |
| `size` | `20` | 최대 60으로 상한 |

- `category`는 코드 하나로 해석한다.
  → 대분류·중분류 두 파라미터로 나누면 `?category=ladieswear&subcategory=menswear.knitwear` 같은 모순된 조합이 생긴다.
  → 모순을 검증할 에러 케이스도 늘어난다.
  → 코드 하나로 해석하면 상태가 하나다.
- `colour`·`productType`·`minPrice`·`maxPrice`·`inStock`은 서로 AND로 곱해진다(여러 필터를 함께 걸면 모두 만족해야 한다).

검색어 고치기(`app.catalog.search.rewrite.enabled`, 기본 꺼짐)를 켜면 색상 말뿐인 검색어는 색상 필터를 건 목록이 된다.
- 이때는 `featured`가 적용되고 기본 정렬은 `newest`다.

`q`와 `inStock`이 없는 목록은 필터 조합을 하나의 질의로 처리한다.
- 여섯 선택 필터에 추천까지 더하면 파생 메서드로는 2^7가지가 필요하다.
- 조합마다 이름을 지어 유지할 수 없다.
- `null`인 파라미터는 조건에서 스스로 빠지므로 질의 하나로 충분하다.

`minPrice > maxPrice`는 에러 없이 0건이다.
- 두 조건을 AND로 걸면 만족하는 행이 없어 빈 목록이 돌아온다(`totalElements: 0`).
- 범위를 검증해 400을 내지 않는 이유: 가격 입력 두 칸은 화면에서 자유롭게 편집되는 값이다.
  → 잠깐 뒤집힌 상태로 요청이 나가도 화면이 죽지 않고 "0개"를 보여주는 편이 낫다.

```json
// GET /api/v1/categories?tree=true → 200 (앞부분)
[
  { "code": "ladieswear", "name": "여성복", "sortOrder": 1, "productCount": 39737, "parentCode": null },
  { "code": "ladieswear.jersey-fancy", "name": "저지 팬시", "sortOrder": 1, "productCount": 6163,
    "parentCode": "ladieswear" },
  { "code": "ladieswear.accessories", "name": "액세서리", "sortOrder": 2, "productCount": 4999,
    "parentCode": "ladieswear" }
]
```

- `parentCode`가 `null`이면 대분류다.
  → 화면은 이 필드로 2단계 사이드바를 만든다.
- 대분류의 `productCount`는 중분류 합이다(중분류가 대분류를 빠짐없이 나눈다).
  → 중분류는 자기 상품 수다.
- 전체가 77행(대분류 5 + 중분류 72)이라 `?tree=true` 한 번으로 사이드바를 다 그린다.

```json
// GET /api/v1/products?category=ladieswear&sort=price_asc&size=2 → 200
{
  "items": [
    { "productId": 126589012, "name": "2p Claw", "price": 1000, "brand": "H&M",
      "categoryCode": "ladieswear", "categoryName": "여성복",
      "imageUrl": "/uploads/0126589012.jpg", "inStock": true }
  ],
  "page": 0, "size": 2, "totalElements": 39737, "totalPages": 19869
}
```

- `imageUrl`은 경로(`/uploads/{article_id}.jpg`)다.
  → 저장소를 옮길 때(S3·CDN) 설정만 바꾸면 되도록 URL 전체 대신 경로를 둔다.
  → 이미지가 없는 상품은 `null`이고 화면은 폴백을 그린다.
  → 이미지가 있는 상품은 카탈로그의 99.6%다(2026-09-22 실측, personalization 저장소의 `personalization/docs/runs/hm-images.md`).
- `inStock`은 품절을 화면이 알아채 장바구니를 막게 하려고 싣는다. 재고 행이 있고 수량이 0보다 클 때만 `true`다.
  → 기본 재고 방식(`CHECK`)은 주문 생성에서 재고가 모자라면 `OUT_OF_STOCK`으로 거절한다. 같은 상품의 여러 줄은 수량을 합쳐 본다.
  → 재고를 잡지는 않고 승인 시점에 차감한다. 그 사이에 팔리면 승인에서 실패한다.

### 패싯 (`/products/facets`)

목록 화면의 필터 패널이 쓰는 색상·상품 종류의 값과 개수를 돌려준다.
개수는 패널을 그리는 시점의 필터에 맞춰 센다.
값을 골라 좁힌 뒤에도 "다른 값을 고르면 몇 개인지"를 그대로 보여준다.

```json
// GET /api/v1/products/facets?category=ladieswear → 200
{
  "colours": [
    { "code": "black", "name": "블랙", "count": 8912 },
    { "code": "white", "name": "화이트", "count": 4021 },
    { "code": "blue",  "name": "블루",  "count": 3204 }
  ],
  "productTypes": [
    { "code": "Dress",  "name": "Dress",  "count": 4231 },
    { "code": "Top",    "name": "Top",    "count": 2103 },
    { "code": "Sweater","name": "Sweater","count": 1988 }
  ]
}
```

- 한 패싯의 자기 축은 자기 개수에 적용하지 않는다.
  → 색상 패싯은 색상 필터를 빼고 나머지(카테고리, 종류, 가격, 추천, 재고)만 적용해 센다.
  → 종류 패싯은 종류 필터를 빼고 나머지만 적용한다.
  → 그래야 `colour=black`을 고른 상태에서도 다른 색의 개수가 그대로 보인다(패싯의 통상 규칙).
  → 자기 축을 적용하면 선택한 값 하나만 남고 나머지는 0이 되어 필터를 바꿀 근거가 사라진다.
- 색상의 `code`는 슬러그(예: `black`), `name`은 한국어 이름(예: `블랙`)이다.
  → 종류는 `code`·`name`이 같다. H&M 영어 원문(예: `Dress`)을 그대로 쓴다(`docs/09-ERD-설계.md` §9).
- 정렬은 개수 내림차순이라 앞쪽 몇 개만 그려도 상위 값이 남는다.
- 받는 필터는 `/products`와 같다(`q`·`category`·`featured`·`colour`·`productType`·`minPrice`·`maxPrice`·`inStock`).
  → `q`가 있으면 검색 결과의 개수를 세고 `featured`는 무시한다.

| HTTP | code | 상황 |
|---|---|---|
| 404 | `PRODUCT_NOT_FOUND` | 상세 조회 대상 상품이 없다 |

---

## 10. 위시리스트 (회원 전용)

찜이다. 서버에 저장하고 로그인을 요구한다.
- 찜은 개인화 신호라 브라우저에만 두면 개인화 영역이 소비할 수 없다.
- 장바구니(`localStorage`, 결제 진입 시에만 로그인 강제)와 정책이 갈리는 지점이다.
- 그 판단과 대가는 `docs/09-ERD-설계.md` §12.8에 적었다.

| 메서드 | 경로 | 기능 |
|---|---|---|
| GET | `/api/v1/wishlist` | 내 찜 목록(최근 찜 먼저) |
| POST | `/api/v1/wishlist` | 찜 추가. 멱등 |
| DELETE | `/api/v1/wishlist/{productId}` | 찜 해제. 멱등 |

인증이 필요하다(`ROLE_USER`).
`userId`는 인증 principal에서만 얻는다(경로·본문 입력 없음).
남의 위시리스트를 가리킬 방법이 없으므로 구조상 IDOR가 성립하지 않는다.

멱등 계약:
- 추가는 이미 찜한 상품이어도 200이다.
  → 이때 `addedAt`은 처음 찜한 시각을 그대로 돌려준다(지금 시각으로 덮으면 거짓이 된다).
  → 201을 쓰지 않는다. "생성됨"과 "이미 있었다"를 구분하지 않는 것이 이 API의 계약이다.
- 해제는 찜하지 않은 상품이어도 204다.
  → 삭제의 목적은 "내 찜에 없게 만드는 것"이고 그 상태는 이미 참이다.
- 동시에 들어온 두 추가 요청은 사전 조회를 둘 다 통과할 수 있고, 늦은 쪽이 유니크 제약에 부딪힌다.
  → 이때 409 `DUPLICATE_REQUEST`로 알린다.
  → DB는 1건이고 클라이언트는 다시 조회하면 된다.

```json
// GET /api/v1/wishlist → 200
[
  { "productId": 126589012, "name": "2p Claw", "price": 1000, "brand": "H&M",
    "imageUrl": "/uploads/0126589012.jpg", "inStock": true, "available": true,
    "addedAt": "2026-09-20T15:02:11.482Z" }
]
```

- `available`이 `false`면 상품 행이 사라진 찜이다(카탈로그가 상품을 은퇴시킨 경우).
  → 이때 `name`·`price`는 `null`이고 화면은 "판매 종료"로 그린다.
  → 목록에서 조용히 지우면 사용자가 "내 찜이 왜 없어졌지"를 알 수 없으므로 지우지 않는다.
- `inStock`은 카탈로그 목록(§9)과 같은 뜻이다(`false`면 화면이 장바구니를 막는다).

```json
// POST /api/v1/wishlist  body: {"productId": 126589012} → 200 (멱등)
{ "productId": 126589012, "name": "2p Claw", "price": 1000, "brand": "H&M",
  "imageUrl": "/uploads/0126589012.jpg", "inStock": true, "available": true,
  "addedAt": "2026-09-20T15:02:11.482Z" }
```

비로그인은 로그인으로 유도한다.
- 화면은 하트 클릭 시 로그인 화면(`login.html?next=…`)으로 보낸다.
- 로컬 저장으로 흉내내지 않는다.
  → 그러면 이 신호가 서버에 남지 않아 찜을 서버에 둔 이유가 사라진다.

아직 하지 않은 것: 찜을 개인화 피처로 쓰는 일.
- 서버에 남기기로 한 이유가 그것이다.
- 파이프라인 연동은 별도 작업이다(`personalization/` 영역).

| HTTP | code | 상황 |
|---|---|---|
| 404 | `PRODUCT_NOT_FOUND` | 찜하려는 상품이 없다(카탈로그 §9와 같은 코드를 쓴다) |
| 409 | `DUPLICATE_REQUEST` | 동시 추가가 유니크 제약에 부딪혔다. 결과는 이미 1건 |

---

## 11. 개인화 (회원 전용 · 합성 생성기용)

온라인 컨텍스트의 근사선 갱신과 온라인 읽기다.
- M2(신선도 vs 지연) 실험의 표면이다.
- 추천 결과는 내지 않는다. 추천·홈 구성은 M7에서 붙는다.
- 여기서 재는 것은 "이벤트가 컨텍스트에 언제 도달하는가"다.

| 메서드 | 경로 | 기능 |
|---|---|---|
| POST | `/api/v1/personalization/activity` | 활동 한 건 기록(합성) |
| GET | `/api/v1/personalization/context` | 내 온라인 컨텍스트 + 신선도 |

인증이 필요하다(`ROLE_USER`).
userId는 인증 principal에서만 얻는다(경로·본문 입력 없음).
남의 컨텍스트를 읽거나 남의 활동으로 위조할 경로가 없다.

> 합성 데이터다.
> 이 표면은 부하 생성기가 부른다. 실제 화면은 부르지 않는다.
> 적재된 활동은 `user_activities.source = 'SYNTHETIC'`으로 표시된다.
> (personalization 저장소의 `personalization/docs/00-data.md` §5: 공개 데이터에 없는 impression·session은 만들되 명확히 표시한다)

### POST /api/v1/personalization/activity

```json
{ "itemId": 42, "type": "CLICK", "seq": 7 }
```

- `seq`는 클라이언트가 부여하는 사용자별 단조 증가 순번이다.
  → 서버가 만들지 않는 이유: 읽을 때 "내가 낸 이벤트가 반영됐는가"를 물으려면 호출자가 그 번호를 알아야 한다.
- `type`은 `CLICK`·`VIEW`만, `seq`는 1 이상. 어긋나면 400
- 같은 `(userId, seq)`를 다시 보내면 409.
  → 로그는 중복을 허용하지 않는다(순서 판정의 기준).
- 응답 `201`: `{ activityId, userId, itemId, type, seq, source, occurredAt }`

### GET /api/v1/personalization/context

쿼리: `expectSeq`(선택) · `waitMs`(선택)

- `expectSeq`를 주면 그 순번까지 `waitMs` 안에서 기다린다(폴링).
  → `waitMs`는 서버 상한(`app.personalization.context.max-wait-ms`, 기본 1000)으로 잘린다.
  → 무한 대기를 API로 열지 않는다.
- `expectSeq`가 없으면 즉시 한 번 읽는다.

```json
// 200
{ "userId": 1, "seq": 7, "reflected": true, "stalenessMs": 12, "waitedMs": 31,
  "itemCount": 1, "source": "CONTEXT",
  "items": [ { "itemId": 42, "activityType": "CLICK", "occurredAt": "2026-09-20T19:13:11.961Z" } ] }
```

- `reflected`가 "최신 반영률"의 원천이다.
  → 서버가 `seq >= expectSeq`로 판정한다.
  → 클라이언트가 시각을 비교하면 서버 간 시계 차이에 기대게 된다.
- `source`는 폴백을 숨기지 않는다.
  → `CONTEXT`는 저장소에서 읽었다는 뜻이다.
  → `EMPTY`는 저장소 장애이거나 아직 활동이 없다는 뜻이다(이때 `items`는 비고 `stalenessMs`는 `null`).
  → 화면의 "폴백이면 폴백이라고 보여준다" 규칙의 서버 쪽 짝이다.
- 컨텍스트가 얼마나 낡았는지는 `stalenessMs`(마지막 적용 이후 흐른 시간)로 드러난다.
- 컨텍스트는 Redis `ctx:{userId}`에 있고 TTL(기본 7일)로 만료된다.
  → 만료되면 `EMPTY`로 돌아간다.

전달 방식(`app.personalization.transport`)은 셋이다.
- `IN_PROCESS`(기본값): 커밋 후 리스너
- `KAFKA`: Outbox → 브로커 → 인앱 컨슈머
- `IN_REQUEST`: 같은 트랜잭션

적용 로직은 하나를 공유하고 누가 언제 적용하는지만 다르다.
셋을 비교한 것이 M2의 실험이고, 판단은 [ADR-034](adr/ADR-034-personalization-context-deployment-unit.md)에 있다.

> 정확성 축에서 셋이 같고, 그 위에서 지연·운영 비용이 낮은 쪽이 기본이다.
> 순서에 관대한 병합([ADR-035](adr/ADR-035-order-tolerant-context-merge.md)) 뒤 세 전달 방식이 같은 값을 만든다(order 조건 100%).
> `IN_PROCESS`는 브로커가 필요 없고 e2e p95가 15ms로 `KAFKA`(31ms)보다 빠르다.
> 대기 정책 없이도 반영률이 99.7%다(측정: [E2-e 리포트](https://github.com/beomsu-commerce/personalization/blob/main/personalization/docs/runs/20260921-e2e-m2-%EC%9E%94%EC%97%AC-%EC%9E%AC%EC%B8%A1%EC%A0%95/report.md)).
>
> `KAFKA`를 고르면 `kafka` 프로파일이 필요하다.
> 브로커가 없으면 발행도 소비도 없어 컨텍스트가 갱신되지 않는다(읽기는 `EMPTY`로 폴백).
> 프로세스 밖 소비자가 필요할 때 켠다. 그때는 보통 `transport=KAFKA`로 두는 것이 맞다.
> `IN_PROCESS`와 함께 쓰면 아무도 소비하지 않는 토픽이 자란다.

| HTTP | code | 상황 |
|---|---|---|
| 400 | `INVALID_REQUEST` | `seq < 1` 또는 허용되지 않은 `type` |
| 409 | `DUPLICATE_REQUEST` | 같은 `(userId, seq)` 재전송(유니크 제약) |
