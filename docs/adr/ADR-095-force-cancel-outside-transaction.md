# ADR-095. 강제 취소는 승인을 먼저 커밋하고 PG에 한 번만 보낸다. 결과를 모르면 조회로만 확정한다

- 상태: 채택
- 날짜: 2026-12-30
- 관련: 이슈 #578, #577(서킷 거절), #572, [ADR-007](ADR-007-checkout-transaction-boundary.md), [ADR-086](ADR-086-net-cancel-retry-window-over-auth-capture-split.md), `ForceCancelService`, `PaymentCancelTx`, `PaymentRecoveryScheduler`

## 맥락

지금 `ForceCancelService.approve`는 트랜잭션 하나에서 승인 기록, PG 취소, 장부 반영을 모두 함

| 문제 | 결과 |
|---|---|
| PG 응답을 기다리는 동안 DB 커넥션을 잡음(읽기 타임아웃 60초) | 커넥션 풀 고갈 위험 |
| PG 취소 뒤 커밋이 실패하거나 프로세스가 죽음 | PG는 취소, 요청은 `REQUESTED`. 취소를 보냈다는 기록이 없음 |
| 타임아웃, 5xx, 연결 실패, 취소 불가를 번역하지 않음 | 모두 500. 돈이 나갔는지 운영자가 알 수 없음 |
| 고객 취소와 순번(`cancelCount + 1`)을 함께 씀 | 결과를 모르는 고객 취소가 있을 때 강제 취소가 순번을 올리면, 고객의 재시도가 새 멱등키로 나감 |

### PG 쪽 사실(토스 문서, 2026-12-30 확인)
- 멱등키는 처음 쓴 날부터 15일 유효. 같은 키의 재요청에는 첫 응답을 그대로 돌려줌
- 오류 뒤에 키만 바꿔 다시 보내는 것은 위험하다고 안내함
- 첫 요청이 처리 중이면 409 `IDEMPOTENT_REQUEST_PROCESSING`
- 멱등키를 비교할 때 본문은 보지 않음. 같은 키에 다른 금액을 보내도 첫 응답이 옴
- 요청의 `refundableAmount`(잔액이 다르면 취소하지 않음)는 지원 종료 예정(DEPRECATED)이라 쓰지 않음
- 결제 조회에 남은 금액 `balanceAmount`가 있고, `cancels[]`에 취소마다 `cancelReason`(최대 200자), `cancelAmount`, `transactionKey`가 있음

오류 응답도 되풀이한다는 명시적 문장은 없음. 그렇다면(추정) 같은 키로 다시 보내도 같은 오류만 받음 → 재전송은 중복을 막아 주지만 결과를 확정하는 수단으로는 부족. 문서는 타임아웃 때 같은 키로 다시 보내는 방법을 권하지만 이 이유로 쓰지 않음

## 선택지

| 선택지 | 장점 | 단점 |
|---|---|---|
| A. 승인 커밋 → PG 1회 → 결과 커밋, 모르면 같은 키로 재전송 | 보상 태스크와 같은 방식 | 오류가 되풀이되면 끝나지 않음. 15일 뒤 같은 키는 새 취소 |
| B. 승인 커밋 → PG 1회 → 결과 커밋, 모르면 **조회로만** 확정(채택) | 자동 처리가 돈을 움직이지 않음 | 호출 직전에 죽으면 유예 뒤 실패로 닫히고 운영자가 새로 요청해야 함 |
| C. 보상 태스크에 넣고 비동기로 처리 | 새 상태가 적음 | 보상은 주문 단위 전액 망취소. 부분 금액과 승인자를 담지 못하고 order 모듈에 의존 |

## 결정

### 1. 상태 전이

```mermaid
stateDiagram-v2
    [*] --> REQUESTED: 요청
    REQUESTED --> REJECTED: 거부
    REQUESTED --> EXECUTING: 승인 커밋
    EXECUTING --> EXECUTED: PG 성공
    EXECUTING --> REQUESTED: 보내지 않음이 확실
    EXECUTING --> FAILED: PG가 취소 불가로 확정
    EXECUTING --> OUTCOME_UNKNOWN: 결과 모름, 또는 임대 만료
    OUTCOME_UNKNOWN --> EXECUTED: 조회, 늦은 PG 성공, 수동 확정
    OUTCOME_UNKNOWN --> FAILED: 유예 뒤에도 PG에 없음, 또는 수동 확정
    FAILED --> EXECUTED: 늦게 도착한 PG 성공
```

- 실패한 취소를 다시 하려면 새로 요청(새 멱등키)
- 승인, 거부, 결과, 수동 확정은 모두 요청 행을 `FOR UPDATE`로 읽음. 방어로 `@Version`도 둠

### 2. 세 단계

| 단계 | 트랜잭션 | 하는 일 |
|---|---|---|
| 승인 | 짧은 tx | 요청 행 잠금 → 요청자≠승인자 → 결제 행 잠금 → 취소 가능 상태와 금액 → `payments.active_force_cancel_id`가 비었는지 → 이 요청으로 채움, `EXECUTING`, 실행 번호 증가, 임대 만료 시각 |
| PG | 없음 | 조회로 PG의 남은 금액이 장부 잔액과 같은지 확인 → 임대가 남았으면 취소를 한 번 보냄 |
| 결과 | 짧은 tx | 요청 행과 결제 행을 잠그고 장부 반영, 취소 이벤트, `EXECUTED`를 함께 커밋 |

- `approve`는 활성 트랜잭션 안에서 부르면 실패(`Propagation.NEVER`)
- 잠금 순서는 항상 요청 → 결제. 각 tx의 첫 읽기는 잠금 읽기(REPEATABLE READ의 낡은 스냅샷을 피함)
- 비교하는 장부 잔액은 승인 tx에서 읽은 값
- 임대는 3분. 남은 임대가 취소 타임아웃(연결 2초 + 읽기 60초)과 여유 10초보다 길 때만 보냄. 조회 재시도가 길어져 모자라면 보내지 않고 `REQUESTED`로 되돌림
- `EXECUTING`, `OUTCOME_UNKNOWN`을 벗어나는 모든 전이는 같은 tx에서 `active_force_cancel_id`를 비움. 값이 자기 요청 번호일 때만 비워, 늦은 응답이 다음 요청의 표시를 지우지 않게 함
- 남은 금액 확인이 막는 것: 고객 취소가 PG에서는 끝났는데 우리만 모르는 상태에서 강제 취소를 새 키로 보내는 이중 환불

### 3. 취소의 신원

- 멱등키 `cancel:{paymentKey}:force:{요청 번호}`. 다른 취소가 끼어들어도 바뀌지 않음
- `cancelReason` 끝에 표식 `[FC-{요청 번호}-{임의 값}]`을 붙임. 임의 값은 승인 tx에서 비어 있을 때 만들어 저장하고 계속 씀(배포 전에 만든 요청도 같은 규칙)
  - 사유를 `200 - 표식 길이`로 먼저 자르고 표식을 붙임
  - 끝 일치로 비교. 고객이 사유에 비슷한 글자를 적어도 임의 값이 달라 속지 않음
- 결제에 `force_cancel_count`를 두고 순번을 둘로 나눔

| 순번 | 식 | 쓰는 곳 |
|---|---|---|
| 고객 취소 순번 | `cancelCount - forceCancelCount + 1` | 고객 취소의 멱등키 |
| 고객 취소가 이미 반영됐는지 | `cancelCount - forceCancelCount >= 고객 순번` | `PaymentCancelTx.apply` |
| 결제 전체 순번 | 반영 뒤의 `cancelCount` | 이벤트 `cancelSeq`(원장, 정산, 대사의 중복 방지) |

- 강제 취소가 끼어도 고객 재시도는 같은 멱등키를 유지. 기존 결제는 0에서 시작해 지금 순번을 이음
- 고객 `apply`도 결제를 `FOR UPDATE`로 읽음. 강제 취소와 겹칠 때 PG 성공 뒤 낙관적 락 충돌로 기록을 잃지 않게 함

### 4. PG 응답의 분류

고객 취소와 강제 취소가 분류 함수 하나를 함께 씀

| PG 응답 | 강제 취소 요청 | 오류 코드 | HTTP |
|---|---|---|---:|
| 성공 | `EXECUTED` | - | 200 |
| 서킷 거절 | `REQUESTED` | `CANCEL_CIRCUIT_OPEN` | 503 |
| 연결 실패, 보낼 경로 없음, 취소 미지원 PG, 보내기 전 조회 실패, 남은 임대 부족 | `REQUESTED` | `CANCEL_CONNECT_FAILED` | 503 |
| 보내기 전 조회에서 남은 금액이 장부와 다름 | `REQUESTED` | `CANCEL_STATE_MISMATCH` | 409 |
| 취소 불가 확정, 다른 취소로 이미 전액 취소됨 | `FAILED` | `CANCEL_NOT_RETRYABLE` | 409 |
| 타임아웃(연결 타임아웃 포함), 5xx, 모르는 코드, 그 밖의 예외, PG 성공 뒤 결과 커밋 실패 | `OUTCOME_UNKNOWN`(커밋 실패면 `EXECUTING`) | `CANCEL_OUTCOME_UNKNOWN` | 504 |
| (승인 단계) 미확정 결제 | `REQUESTED` | `PAYMENT_UNRESOLVED` | 409 |
| (승인 단계) 이미 전액 취소된 결제 | `REQUESTED` | `PAYMENT_ALREADY_SETTLED` | 409 |
| (승인 단계) 같은 결제의 강제 취소가 진행 중 | `REQUESTED` | `CANCEL_IN_PROGRESS` | 409 |

- 고객 취소의 HTTP 상태도 함께 바뀜. 지금은 `CANCEL_CONNECT_FAILED`, `CANCEL_OUTCOME_UNKNOWN`, `CANCEL_NOT_RETRYABLE`, `PAYMENT_UNRESOLVED`가 400이고 4xx 일시 오류는 500
- 504는 「취소가 됐을 수 있음」. 운영자는 다시 승인하지 않고 목록에서 결과를 확인
- 어댑터는 「이미 취소됨」을 성공으로 돌려주므로 `PgCancelResult`에 구분을 둠. PG 잔액이 0이라는 뜻이므로 고객 취소는 **취소 금액이 장부 잔액 전부일 때만** 성공으로 반영
  - 판정 순서: 진행 중인 강제 취소가 있으면 반영하지 않고 `CANCEL_IN_PROGRESS` → 장부가 이미 `CANCELED`면 `PAYMENT_ALREADY_SETTLED` → 금액이 장부 잔액과 다르면 `CANCEL_STATE_MISMATCH`
  - `PAYMENT_ALREADY_SETTLED`는 보상 태스크가 이미 전액 취소된 결제를 만났을 때와 같은 답. 고객 취소는 409이고 성공으로 답하지 않음. 강제 취소가 끝난 뒤 새로 요청한 고객 취소는 PG에 보내기 전에 주문 쪽 금액 검사에서 거절(카드만 쓴 주문은 `CANCEL_AMOUNT_EXCEEDED`)
  - PG가 새로 취소에 성공했는데(「이미 취소됨」 아님) 장부가 `CANCELED`면 `CANCEL_STATE_MISMATCH`
  - 반영 단계는 예외 대신 결과값을 돌려주고 `PaymentService`가 예외로 바꿈. 보상 실행기의 바깥 트랜잭션에 롤백 표시를 남기지 않기 위함(#572)
- 취소를 지원하지 않는 PG는 다시 보내도 같으므로 메시지에 그렇게 적음
- 토스의 확정 거절 코드 중 분류표에 없는 것을 문서와 대조해 더함. 뜻이 모호한 `ALREADY_REFUNDING_PAYMENT`, `REFUND_REJECTED`는 결과 모름으로 둠

### 5. 늦게 도착한 응답

| 원 호출의 응답 | 받아들이는 조건 |
|---|---|
| 성공 | `EXECUTING`, `OUTCOME_UNKNOWN`, `FAILED` 모두 `EXECUTED`로 반영. `FAILED`였으면 오류 로그. `EXECUTED`면 아무것도 하지 않음 |
| 성공이 아님 | `EXECUTING`이고 실행 번호가 같을 때만 |

- PG는 성공했는데 장부에 반영할 수 없으면(잔액 부족) `OUTCOME_UNKNOWN`과 오류 로그로 남김. 반영한 것으로 치지 않음

### 6. 결과 모름의 복구

- 기존 결제 복구(`app.recovery.enabled`)와 같은 스위치를 쓰는 별도 주기. 결제 복구의 느린 조회에 밀리지 않음
- 대상: 임대가 지난 `EXECUTING`, 확인 시각이 된 `OUTCOME_UNKNOWN`. 조회는 트랜잭션 밖
- PG 조회는 전용 메서드로 하고 결과를 셋으로 나눔

| 조회 결과 | 조건 | 처리 |
|---|---|---|
| 찾음 | 표식이 끝 일치하고 `cancelStatus`가 `DONE` | 금액이 같으면 `EXECUTED`. 취소 시각과 거래키는 그 항목의 값. 금액이 다르면 유지하고 오류 로그 |
| 없음 | 결제 상태가 `DONE`, `PARTIAL_CANCELED`, `CANCELED`인 정상 응답인데 표식이 없고, PG의 남은 금액이 장부 잔액과 같음 | 유예 안이면 다시 조회, 유예가 지난 뒤 보낸 조회면 `FAILED` |
| 알 수 없음 | 404, 빈 응답, 예외, 서킷, 경로 없음, 조회 미지원, 그 밖의 상태, 표식은 없는데 남은 금액이 장부와 다름 | 유지. 유예가 지나도 실패로 닫지 않음 |

- 유예는 승인 커밋 + 임대부터 30분(`app.force-cancel.missing-grace`, 하한 5분)

### 7. 수동 확정

- 조회로 끝나지 않는 건을 운영자가 PG 화면을 보고 닫음: `POST /admin/force-cancels/{id}/resolve`
- 임대와 유예가 모두 지난 `EXECUTING`, `OUTCOME_UNKNOWN`에만 허용. 복구가 꺼진 환경에서도 닫을 수 있음. 승인한 사람은 확정할 수 없음. 근거를 필수로 받아 저장하고 감사 로그에 남김
- 「취소됨」이면 PG 거래키와 취소 시각을 받아 장부에 반영, 「취소 안 됨」이면 `FAILED`. 이미 이력에 있는 거래키는 거절
- 취소 시각이 이번 실행의 승인 시각(`approved_at`, 재승인마다 갱신)보다 1분 넘게 앞서면 `INVALID_RESOLUTION`. 1분은 PG와의 시계 차이 여유
- 거래키는 64자까지(토스 `cancels[].transactionKey`의 최대 길이, 2026-12-30 확인). 이력 사유 열 500자에 요청 사유(최대 300자), 구분 문구, 거래키가 들어감
- 운영 화면은 새 상태의 목록, 실패 사유, 확정 버튼을 보여 줌

### 8. 같은 결제의 다른 취소

- `active_force_cancel_id`가 차 있으면 고객 취소와 보상 태스크는 대상 확정 단계에서 `CANCEL_IN_PROGRESS`로 멈춤
- 보상 태스크는 이 코드를 보류로 다룸(재시도 횟수를 쓰지 않음)
- 확인과 전송 사이에 틈이 있어 완전한 배제는 아님. 틈에서 둘 다 나가 둘 다 성공 응답을 받으면 둘 다 장부에 반영

### 9. 관측

- 게이지 `force.cancel.unresolved.oldest.age`: 가장 오래된 `EXECUTING`, `OUTCOME_UNKNOWN`의 나이
- 알림: 1시간을 넘으면 발화

### 10. 구현하며 정한 것

- 보상 태스크가 `CANCEL_STATE_MISMATCH`를 받으면 바로 `FAILED`로 넘기고 마지막 결과는 `OUTCOME_UNKNOWN`. 다시 보내도 같은 답이고 PG는 이미 환불했을 수 있음
- 보상 태스크가 「이미 취소됨」을 받았는데 장부가 `CANCELED`면 `PAYMENT_ALREADY_SETTLED`로 `DONE`. 재시도 횟수를 쓰지 않고 `compensation.exhausted`도 늘지 않음. 잔액 0과의 금액 비교를 먼저 하면 끝난 태스크가 `FAILED`로 남아 거짓 경보가 됨
- 고객 취소의 PG 성공을 장부가 담을 수 없으면(잔액 부족, 취소할 수 없는 상태) `CANCEL_STATE_MISMATCH`
- `FAILED` 뒤에 온 성공을 반영하지 못하면 `OUTCOME_UNKNOWN`으로 되돌리고, 진행 표시가 비어 있을 때만 다시 채움
- 복구 주기는 전용 스케줄러 스레드. 기본 스케줄러가 스레드 하나라 `@Scheduled`로는 결제 복구에 밀림
- 결제 행 잠금은 조회한 엔티티를 `FOR UPDATE`로 다시 읽음(`PaymentLock`). 보상의 바깥 트랜잭션이 이미 읽어 둔 낡은 값을 버림
- 더한 토스 확정 거절 코드: `EXCEED_CANCEL_AMOUNT_DISCOUNT_AMOUNT`, `NOT_ALLOWED_PARTIAL_REFUND`, `NOT_CANCELABLE_PAYMENT_FOR_DORMANT_USER`, `INVALID_REFUND_ACCOUNT_INFO`, `INVALID_REFUND_ACCOUNT_NUMBER`, `INVALID_BANK`, `FORBIDDEN_BANK_REFUND_REQUEST`, `FAILED_CLOSED_ACCOUNT_REFUND`

## 배포

- 새 컬럼은 NULL을 허용하거나 기본값을 둬 옛 버전의 저장이 실패하지 않음
- 옛 버전은 `force_cancel_count`를 모름. 강제 취소가 한 번이라도 반영된 뒤 옛 버전이 고객 취소를 처리하면 멱등키가 겹치거나 갈릴 수 있음
  - 옛 인스턴스가 모두 내려갈 때까지 강제 취소를 승인하지 않음
  - 새 버전에서 강제 취소를 승인한 뒤에는 옛 버전으로 되돌리지 않음

## 검증

멱등키별 응답 재생, 남은 금액, `cancels[]`를 가진 PG 대역으로 「PG 환불 합계 = 장부 환불 합계」를 확인. 동시성, 잠금, 커밋은 실 MySQL

| 경우 | 기대 |
|---|---|
| PG 호출 중 | 활성 트랜잭션 없음 |
| 승인 커밋 뒤, 호출 직전에 죽음 | PG 취소 0. 유예 뒤 `FAILED`, 잔액 그대로 |
| PG 성공 뒤, 결과 커밋 전에 죽음 또는 커밋 실패 | 조회로 `EXECUTED`. PG 취소, 잔액, 이벤트 모두 1번 |
| 같은 요청의 동시 승인, 승인과 거부의 동시 실행 | 하나만 통과. PG 취소는 최대 1번 |
| 같은 결제의 두 요청을 동시에 승인 | 한 번에 하나만 진행 |
| 503 뒤 재승인 | 1번 성공 |
| 504 뒤 재승인 | 409, PG 취소 없음 |
| 실행 2 중에 실행 1의 늦은 실패, `FAILED` 뒤의 늦은 성공 | 5번 표대로 |
| 고객 부분 취소가 PG에서 성공하고 우리만 모를 때 강제 취소 | 409, PG 합계는 고객 취소 1번 |
| 고객의 PG 호출 중에 강제 취소가 반영됨 | 둘 다 반영, 이벤트 순번 1과 2 |
| 강제 전액 취소와 고객 취소(부분, 전액)가 겹쳐 「이미 취소됨」 | 409 `PAYMENT_ALREADY_SETTLED`, 장부는 강제 취소만 |
| 강제 전액 취소와 보상 태스크가 겹쳐 「이미 취소됨」 | `DONE`, 횟수 0, 경보 없음 |
| 수동 확정의 취소 시각이 승인 시각보다 1분 넘게 앞섬, 거래키 65자 | `INVALID_RESOLUTION` |
| 보상 태스크가 진행 중 강제 취소를 만남 | 보류로 커밋, 횟수 그대로 |
| 조회가 404, 빈 응답, 서킷, 미지원인 채 유예가 지남 | `OUTCOME_UNKNOWN` 유지, 수동 확정 가능 |
| 복구가 꺼진 채 `EXECUTING`이 남음 | 임대와 유예 뒤 수동 확정 가능 |
| 요청 2가 진행 중일 때 요청 1의 늦은 성공 | 요청 2의 진행 표시가 남음 |
| 표식은 없는데 PG 남은 금액이 장부와 다름 | `FAILED`로 닫지 않음 |
| 고객 부분 취소에 「이미 취소됨」 | 장부에 반영하지 않음 |
| 사유 300자, 고객 사유에 표식 모양 | 표식 보존, 오인 없음 |
| 자정을 넘긴 복구 | 이벤트의 취소 시각이 PG의 취소 시각 |
| HTTP 상태 | 4번 표 고정 |

## 남은 위험

- PG가 아직 처리 중인 고객 취소는 남은 금액에 나타나지 않아 강제 취소와 함께 나갈 수 있음. 합계가 결제 금액을 넘으면 PG가 거절. 고객 쪽이 타임아웃이었다면 고객이 재시도하거나 대사에서 잡힐 때까지 장부에 빠짐
- `CANCEL_STATE_MISMATCH`는 자동으로 풀리지 않음. 고객 취소를 재시도하고, 안 되면 대사로 확인해 장부를 정정한 뒤 다시 승인
- 토스가 조회의 `cancelReason`에 보낸 값을 그대로 돌려주는지는 실 연동으로 확인하지 않음. 다르면 남은 금액 비교에 걸려 수동 확정으로 넘어감. 실 PG를 연결하기 전에 확인이 필요
- 확정 실패한 고객 취소는 순번을 쓰지 않아 다음 시도도 같은 키. 토스가 오류를 되풀이하면 15일 동안 같은 오류를 받을 수 있음(지금도 있는 동작)
- 강제 부분 취소 뒤의 전액 보상 태스크는 잔액 부족으로 실패해 운영자에게 넘어감
- 강제 취소 때문에 줄 취소가 거절되면 줄 취소의 진행 표식이 최대 5분 남음

## 다시 볼 조건

- 고객 취소에도 보낸 기록이 필요해지면 두 경로를 하나의 취소 요청 테이블로 합침
- 조회를 지원하지 않는 PG로 실제 취소를 보내게 되면 6번의 확정 방법을 다시 정함
