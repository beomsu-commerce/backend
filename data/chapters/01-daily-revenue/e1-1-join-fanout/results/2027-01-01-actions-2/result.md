# E1-1. 조인으로 부푸는 매출

- 상태: 판정함

## 판정

| 항목 | 값 |
|---|---|
| 부푼 합계(쿼리) | 101988350500 |
| 부푼 합계(주문별 계산) | 101988350500 |
| 정답 | 20679890900 |
| 원인 확인(1원까지 일치) | 확인 |
| 원인 차이_원 | 0 |
| 부푼 배수 | 4.9318 |
| 가설(4~6배) | 맞음 |
| 미리 집계 오차_원 | 0 |
| 고친 쿼리(오차 0원) | 맞음 |
| SUM(DISTINCT) 오차_원 | -20037711600 |
| SUM(DISTINCT) 오차율 | -0.968947 |

## 실행 시간(데운 뒤 10회)

| 쿼리 | 중앙값 ms | 최솟값 ms | 최댓값 ms |
|---|---|---|---|
| naive | 2253.49 | 2200.02 | 2321.99 |
| preaggregated | 2268.76 | 2110.37 | 2334.24 |
| sum_distinct | 2364.61 | 2288.29 | 2460.95 |

## 주문당 행 수 분포

| 상품 줄 | 상태 이력 | 주문 |
|---|---|---|
| 1 | 2 | 59044 |
| 1 | 3 | 7419 |
| 1 | 4 | 80 |
| 2 | 2 | 58682 |
| 2 | 3 | 7236 |
| 2 | 4 | 84 |
| 3 | 2 | 58821 |
| 3 | 3 | 7334 |
| 3 | 4 | 97 |

## 실행 계획

naive

```
-> Aggregate: sum(o.total_amount)  (cost=77894 rows=1) (actual time=2610..2610 rows=1 loops=1)
    -> Nested loop inner join  (cost=68378 rows=95158) (actual time=0.0937..2556 rows=839577 loops=1)
        -> Nested loop inner join  (cost=47544 rows=45126) (actual time=0.0901..1787 rows=397303 loops=1)
            -> Nested loop inner join  (cost=37376 rows=22577) (actual time=0.087..1384 rows=198797 loops=1)
                -> Nested loop inner join  (cost=29667 rows=21780) (actual time=0.0801..870 rows=198797 loops=1)
                    -> Filter: (r.seq = 0)  (cost=22044 rows=21780) (actual time=0.0684..61.6 rows=198797 loops=1)
                        -> Covering index scan on r using uk_internal_record_order_seq  (cost=22044 rows=217795) (actual time=0.0648..43.3 rows=218590 loops=1)
                    -> Single-row index lookup on o using uk_orders_order_no (order_no=r.order_no)  (cost=0.25 rows=1) (actual time=0.00388..0.00391 rows=1 loops=198797)
                -> Covering index lookup on p using idx_payments_order (order_no=r.order_no)  (cost=0.25 rows=1.04) (actual time=0.00212..0.00243 rows=1 loops=198797)
            -> Covering index lookup on i using fk_order_items_order (order_id=o.id)  (cost=0.25 rows=2) (actual time=0.00148..0.00181 rows=2 loops=198797)
        -> Covering index lookup on h using idx_payment_history_payment (payment_id=p.id)  (cost=0.251 rows=2.11) (actual time=0.00142..0.00169 rows=2.11 loops=397303)

```

preaggregated

```
-> Aggregate: sum(o.total_amount)  (cost=180e+12 rows=1) (actual time=2515..2515 rows=1 loops=1)
    -> Nested loop inner join  (cost=90e+12 rows=900e+12) (actual time=436..2499 rows=198797 loops=1)
        -> Nested loop inner join  (cost=449e+6 rows=4.49e+9) (actual time=216..1939 rows=198797 loops=1)
            -> Nested loop inner join  (cost=37376 rows=22577) (actual time=0.1..1377 rows=198797 loops=1)
                -> Nested loop inner join  (cost=29667 rows=21780) (actual time=0.0939..862 rows=198797 loops=1)
                    -> Filter: (r.seq = 0)  (cost=22044 rows=21780) (actual time=0.082..61.3 rows=198797 loops=1)
                        -> Covering index scan on r using uk_internal_record_order_seq  (cost=22044 rows=217795) (actual time=0.0812..43.2 rows=218590 loops=1)
                    -> Single-row index lookup on o using uk_orders_order_no (order_no=r.order_no)  (cost=0.25 rows=1) (actual time=0.00384..0.00387 rows=1 loops=198797)
                -> Covering index lookup on p using idx_payments_order (order_no=r.order_no)  (cost=0.25 rows=1.04) (actual time=0.0021..0.00243 rows=1 loops=198797)
            -> Index lookup on i using <auto_key0> (order_id=o.id)  (cost=101162..101164 rows=10) (actual time=0.00251..0.00266 rows=1 loops=198797)
                -> Materialize  (cost=101162..101162 rows=198856) (actual time=216..216 rows=200000 loops=1)
                    -> Group aggregate: count(0)  (cost=81276 rows=198856) (actual time=0.481..74.5 rows=200000 loops=1)
                        -> Covering index scan on order_items using fk_order_items_order  (cost=41530 rows=397460) (actual time=0.479..47 rows=399700 loops=1)
        -> Index lookup on h using <auto_key0> (payment_id=p.id)  (cost=104945..104947 rows=10) (actual time=0.00247..0.00263 rows=1 loops=198797)
            -> Materialize  (cost=104945..104945 rows=200514) (actual time=220..220 rows=200000 loops=1)
                -> Group aggregate: count(0)  (cost=84894 rows=200514) (actual time=0.576..77.7 rows=200000 loops=1)
                    -> Covering index scan on payment_history using idx_payment_history_payment  (cost=42611 rows=422824) (actual time=0.574..50.8 rows=423714 loops=1)

```

## 환경

| 항목 | 값 |
|---|---|
| 장비 | GitHub Actions |
| OS | Linux-7.0.0-1024-azure-x86_64-with-glibc2.43 |
| CPU | AMD EPYC 7763 64-Core Processor |
| 논리 CPU | 4 |
| 메모리_GiB | 15.6 |
| MySQL | 8.4.11 |
| innodb_buffer_pool_size | 268435456 |
| 커밋 | 0492c233adb7cef390305b75df001692510d8d71 |
| 실행 시각(UTC) | 2027-01-01T15:41:53Z |

## 조건 확인

| 항목 | 값 |
|---|---|
| 승인 | 198797 |
| 취소 | 19793 |
| 결과 모름 | 3921 |
| 날짜를 넘긴 취소 | 11153 |

## 데이터 크기

| 항목 | 값 |
|---|---|
| 데이터와 색인 바이트 | 320258048 |
| 주문 행 | 200000 |

## 적재

| 항목 | 값 |
|---|---|
| seconds | 528.9 |
| orders | 200000 |
| unknown | 3921 |
| resolved | 3921 |
| cancels | 19793 |
| confirmed | 198476 |
