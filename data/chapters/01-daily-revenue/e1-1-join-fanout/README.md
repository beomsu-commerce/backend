# E1-1. 조인 한 번에 매출이 얼마나 부풀까?

## 질문과 가설

- 질문: `orders`에 `order_items`와 `payment_history`를 붙인 뒤 `SUM(orders.total_amount)`을 하면 정답과 얼마나 다른가
- 가설(실험 전에 적음): 주문당 상품 줄 수 × 상태 이력 수만큼 배수가 되며 4~6배 안
- 판정 기준(실험 전에 적음, [이슈 #607](https://github.com/beomsu-commerce/backend/issues/607))
  - 승인된 주문만 비교함. 정답은 `internal_records` seq 0의 합
  - 원인 확인: 부푼 합계가 「주문 금액 × 상품 줄 수 × 상태 이력 수」를 주문마다 더한 값과 1원까지 같음
  - 가설 확인: 부푼 배수가 4~6배 안이면 맞음, 밖이면 틀림으로 적음
  - 고친 쿼리: 미리 집계한 쿼리의 오차 0원. `SUM(DISTINCT 금액)`은 오차를 그대로 적음
  - 실행 시간은 데운 뒤 10회의 중앙값, 최솟값, 최댓값
- 근거 등급: `E2`([1장 README](../README.md))

## 환경

- 커밋: 측정 전
- 프로필: 기본(MySQL만)에 [compose.experiments.yaml](../../../compose/compose.experiments.yaml)을 덮어씀
- doctor.sh 출력: 측정 전
- 고정한 조건
  - MySQL 8.4(`data/compose`의 이미지와 설정), 버퍼 풀 268,435,456바이트
  - 가상 시계: 주문 200,000건, 2026-11-02(KST)부터 7일에 고르게, seed 42
  - 부하 생성기 기본값: 취소 확률 0.1, 취소의 절반은 하루에서 사흘 뒤, 결과 모름 0.02, 판매자 50, 상품 500
- 바꾼 조건: 쿼리([naive](naive.sql), [미리 집계](preaggregated.sql), [SUM DISTINCT](sum_distinct.sql))

## 재현

`data/` 폴더에서 시작. 원본이 빈 DB에서 한 번 돎.

```bash
python3 -m venv .venv && .venv/bin/pip install -r loadgen/requirements.txt
export COMPOSE_FILE=compose.yaml:compose.experiments.yaml
scripts/reset.sh
(cd compose && docker compose up -d --wait)
scripts/doctor.sh
.venv/bin/python chapters/01-daily-revenue/e1-1-join-fanout/run.py --expect-buffer-pool 268435456
```

- GitHub Actions: `data experiments` 워크플로(수동 실행, 또는 이 실험의 경로가 바뀐 PR). 결과는 job summary와 artifact `data-e1-1-join-fanout`
- 볼륨을 남긴 채 다시 돌릴 때는 `--reset`(원본 표를 비움)
- 종료 코드: 0 판정함(가설이 틀린 것 포함), 2 무효(조건 미달), 1 실행 오류
- 결과 파일: `results/<일시>/result.json`, `result.md`

## 결과

| 쿼리 | 합계(원) | 정답과의 차이(원) | 배수 | 실행 시간 중앙값(최소, 최대) ms |
|---|---|---|---|---|
| 조인 뒤 합산 | 측정 전 | 측정 전 | 측정 전 | 측정 전 |
| 미리 집계 | 측정 전 | 측정 전 | 측정 전 | 측정 전 |
| `SUM(DISTINCT)` | 측정 전 | 측정 전 | 측정 전 | 측정 전 |

원자료: 측정 전

## 장애가 실제로 주입됐다는 증거

- 판정 전에 스크립트가 세는 것: 승인, 취소, 결과 모름, 날짜를 넘긴 취소. 하나라도 0건이면 무효
- 주문별 계산은 스크립트가 표 다섯의 행을 따로 읽어 파이썬으로 더함. 부푸는 쿼리의 조인을 거치지 않음
- 측정 전

## 원인

- 측정 전

## 고친 방법과 비용

- 측정 전

## 범위와 한계

- GitHub Actions 표준 러너 한 대의 값. 노트북이나 운영 DB의 값으로 읽지 않음
- 부하 생성기가 흉내 낸 행이며 결제 앱이 쓴 행이 아님([원본 스키마의 출처](../../../docs/source-schema.md))
- 배수는 생성기의 상품 줄 수(1~3)와 상태 이력 수에서 나옴. 다른 분포에서는 다른 값
- 배수는 금액으로 가중한 값이라 주문당 행 수의 단순 평균과 다를 수 있음
