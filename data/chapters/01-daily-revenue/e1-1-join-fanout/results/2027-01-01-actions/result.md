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
| naive | 2195.57 | 2178.41 | 2231.1 |
| preaggregated | 2080.57 | 2049.88 | 2102.43 |
| sum_distinct | 2306.84 | 2280.03 | 2343.3 |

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
-> Aggregate: sum(o.total_amount)  (cost=76222 rows=1) (actual time=2526..2526 rows=1 loops=1)
    -> Nested loop inner join  (cost=67073 rows=91491) (actual time=0.101..2474 rows=839577 loops=1)
        -> Nested loop inner join  (cost=47072 rows=43266) (actual time=0.0969..1727 rows=397303 loops=1)
            -> Nested loop inner join  (cost=37290 rows=21780) (actual time=0.0936..1333 rows=198797 loops=1)
                -> Nested loop inner join  (cost=29667 rows=21780) (actual time=0.0847..577 rows=198797 loops=1)
                    -> Filter: (r.seq = 0)  (cost=22044 rows=21780) (actual time=0.0759..60.9 rows=198797 loops=1)
                        -> Covering index scan on r using uk_internal_record_order_seq  (cost=22044 rows=217795) (actual time=0.072..42.7 rows=218590 loops=1)
                    -> Covering index lookup on p using idx_payments_order (order_no=r.order_no)  (cost=0.25 rows=1) (actual time=0.00212..0.00244 rows=1 loops=198797)
                -> Single-row index lookup on o using uk_orders_order_no (order_no=r.order_no)  (cost=0.25 rows=1) (actual time=0.00362..0.00365 rows=1 loops=198797)
            -> Covering index lookup on i using fk_order_items_order (order_id=o.id)  (cost=0.25 rows=1.99) (actual time=0.00142..0.00176 rows=2 loops=198797)
        -> Covering index lookup on h using idx_payment_history_payment (payment_id=p.id)  (cost=0.251 rows=2.11) (actual time=0.00136..0.00164 rows=2.11 loops=397303)

```

preaggregated

```
-> Aggregate: sum(o.total_amount)  (cost=174e+12 rows=1) (actual time=2419..2419 rows=1 loops=1)
    -> Nested loop inner join  (cost=87.1e+12 rows=871e+12) (actual time=427..2403 rows=198797 loops=1)
        -> Nested loop inner join  (cost=436e+6 rows=4.36e+9) (actual time=210..1869 rows=198797 loops=1)
            -> Nested loop inner join  (cost=37290 rows=21780) (actual time=0.116..1340 rows=198797 loops=1)
                -> Nested loop inner join  (cost=29667 rows=21780) (actual time=0.108..587 rows=198797 loops=1)
                    -> Filter: (r.seq = 0)  (cost=22044 rows=21780) (actual time=0.0988..61 rows=198797 loops=1)
                        -> Covering index scan on r using uk_internal_record_order_seq  (cost=22044 rows=217795) (actual time=0.098..42.3 rows=218590 loops=1)
                    -> Covering index lookup on p using idx_payments_order (order_no=r.order_no)  (cost=0.25 rows=1) (actual time=0.00215..0.00249 rows=1 loops=198797)
                -> Single-row index lookup on o using uk_orders_order_no (order_no=r.order_no)  (cost=0.25 rows=1) (actual time=0.0036..0.00363 rows=1 loops=198797)
            -> Index lookup on i using <auto_key0> (order_id=o.id)  (cost=101242..101244 rows=10) (actual time=0.00235..0.0025 rows=1 loops=198797)
                -> Materialize  (cost=101241..101241 rows=200075) (actual time=210..210 rows=200000 loops=1)
                    -> Group aggregate: count(0)  (cost=81234 rows=200075) (actual time=0.468..74.7 rows=200000 loops=1)
                        -> Covering index scan on order_items using fk_order_items_order  (cost=41488 rows=397460) (actual time=0.467..46.9 rows=399700 loops=1)
        -> Index lookup on h using <auto_key0> (payment_id=p.id)  (cost=104873..104875 rows=10) (actual time=0.00234..0.00249 rows=1 loops=198797)
            -> Materialize  (cost=104873..104873 rows=199924) (actual time=217..217 rows=200000 loops=1)
                -> Group aggregate: count(0)  (cost=84881 rows=199924) (actual time=0.551..77.7 rows=200000 loops=1)
                    -> Covering index scan on payment_history using idx_payment_history_payment  (cost=42605 rows=422759) (actual time=0.549..51 rows=423714 loops=1)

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
| 커밋 | 0850098377cbd526766defa20e0146e0958cc495 |
| 실행 시각(UTC) | 2027-01-01T15:28:16Z |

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
| 데이터와 색인 바이트 | 320356352 |
| 주문 행 | 200000 |

## 적재

| 항목 | 값 |
|---|---|
| seconds | 529.6 |
| orders | 200000 |
| unknown | 3921 |
| resolved | 3921 |
| cancels | 19793 |
| confirmed | 198476 |
