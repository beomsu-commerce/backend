# E1-3. 취소는 언제의 매출에서 빼야 할까?

## 질문과 가설

- 질문: 어제 승인되고 오늘 취소된 결제는 어느 날의 매출에서 빼며, 어제 숫자는 오늘 다시 뽑으면 바뀌는가
- 가설(실험 전에 적음): 이슈에 방향을 적지 않음. 정의마다 바뀐 날을 세어 나눔
- 판정 기준(실험 전에 적음, [이슈 #607](https://github.com/beomsu-commerce/backend/issues/607))
  - 승인일 기준, 취소일 기준, 현재 잔액 기준의 날짜별 값을 D+0과 D+1 시점에서 각각 구함
  - 다시 뽑았을 때 어제 값이 바뀐 날의 수를 정의마다 셈. 0이면 바뀌지 않는 정의, 1 이상이면 바뀌는 정의
  - 마지막 시점에서 세 정의의 전체 합이 같음. 다르면 정의나 데이터가 틀린 것으로 보고 원인을 찾음
- 근거 등급: `E2`([1장 README](../README.md))

## 환경

- 커밋: 측정 전
- 프로필: 기본(MySQL만)에 [compose.experiments.yaml](../../../compose/compose.experiments.yaml)을 덮어씀
- doctor.sh 출력: 측정 전
- 고정한 조건
  - MySQL 8.4(`data/compose`의 이미지와 설정), 버퍼 풀 268,435,456바이트
  - 가상 시계: 주문 200,000건, 2026-11-02(KST)부터 7일에 고르게, seed 42
  - 부하 생성기 기본값: 취소 확률 0.1, 취소의 절반은 하루에서 사흘 뒤, 결과 모름 0.02, 판매자 50, 상품 500
- 바꾼 조건: 매출 정의([승인일](by_approval_date.sql), [취소일](by_cancel_date.sql), [현재 잔액](by_balance.sql))와 묻는 시점(D+0, D+1)

## 재현

`data/` 폴더에서 시작. 원본이 빈 DB에서 한 번 돎.

```bash
python3 -m venv .venv && .venv/bin/pip install -r loadgen/requirements.txt
export COMPOSE_FILE=compose.yaml:compose.experiments.yaml
scripts/reset.sh
(cd compose && docker compose up -d --wait)
scripts/doctor.sh
.venv/bin/python chapters/01-daily-revenue/e1-3-cancel-date/run.py --expect-buffer-pool 268435456
```

- GitHub Actions: `data experiments` 워크플로(수동 실행, 또는 이 실험의 경로가 바뀐 PR). 결과는 job summary와 artifact `data-e1-3-cancel-date`
- 볼륨을 남긴 채 다시 돌릴 때는 `--reset`(원본 표를 비움)
- 종료 코드: 0 판정함(가설이 틀린 것 포함), 2 무효(조건 미달), 1 실행 오류
- 결과 파일: `results/<일시>/result.json`, `result.md`

## 결과

| 정의 | 값이 바뀐 날 / 전체 날 | 마지막 시점 전체 합(원) | 판정 |
|---|---|---|---|
| 승인일 기준 | 측정 전 | 측정 전 | 측정 전 |
| 취소일 기준 | 측정 전 | 측정 전 | 측정 전 |
| 현재 잔액 기준 | 측정 전 | 측정 전 | 측정 전 |

원자료: 측정 전

## 장애가 실제로 주입됐다는 증거

- 판정 전에 스크립트가 세는 것: 승인, 취소, 결과 모름, 날짜를 넘긴 취소. 하나라도 0건이면 무효
- D+0은 가상 시계가 영업일 D의 KST 24시에 왔을 때, D+1은 하루 뒤 KST 24시에 같은 DB에 질의한 값. 지난 시점을 나중에 되짚어 만들지 않음
- 측정 전

## 원인

- 측정 전

## 고친 방법과 비용

- 측정 전

## 범위와 한계

- GitHub Actions 표준 러너 한 대의 값. 노트북이나 운영 DB의 값으로 읽지 않음
- 부하 생성기가 흉내 낸 행이며 결제 앱이 쓴 행이 아님([원본 스키마의 출처](../../../docs/source-schema.md))
- 승인일 기준은 승인과 그 주문의 취소를 모두 승인일에 둔 `internal_records`의 합, 현재 잔액 기준은 `payments.balance_amount`의 승인일별 합. 생성기에서는 두 값이 만들어지는 방식상 같고, 읽는 표만 다름
- 생성기는 지난 날짜로 기록을 끼워 넣지 않음. 취소일 기준이 바뀌지 않는 것은 그 조건에서의 결과이며, 취소를 늦게 확정해 과거 영업일로 적는 운영에는 옮기지 않음
- 취소가 다음 날로 넘어가는 비율과 지연 분포는 정한 값. 바뀌는 금액의 크기는 그 값에 따름
