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

- 커밋: `0850098377cbd526766defa20e0146e0958cc495`. 두 번째 실행은 `0492c233adb7cef390305b75df001692510d8d71`(실험 코드는 같음)
- 장비: GitHub Actions `ubuntu-latest`, AMD EPYC 7763, 논리 CPU 4개, 메모리 15.6GiB, MySQL 8.4.11
- 프로필: 기본(MySQL만)에 [compose.experiments.yaml](../../../compose/compose.experiments.yaml)을 덮어씀
- doctor.sh 출력: [doctor.txt](results/2027-01-01-actions/doctor.txt)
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
| 승인일 기준 | 7 / 7 | 19,418,275,800 | 바뀌는 정의 |
| 취소일 기준 | 0 / 7 | 19,418,275,800 | 바뀌지 않는 정의 |
| 현재 잔액 기준 | 7 / 7 | 19,418,275,800 | 바뀌는 정의 |

- 승인일 기준과 현재 잔액 기준은 하루 뒤 1.1~1.2%(31,632,500~35,756,800원) 줄고, 마지막 시점까지 3.4~3.6% 줄어듦
- 두 번째 실행에서 판정과 시간이 아닌 값이 모두 같음(저장 공간 통계와 실행 계획의 추정치 제외)
- 세 정의의 전체 합은 같음. 날짜별 값은 원자료에 있음

원자료: [result.md](results/2027-01-01-actions/result.md), [result.json](results/2027-01-01-actions/result.json), [실행 기록](https://github.com/beomsu-commerce/backend/actions/runs/53157668736). 두 번째 실행은 [result.md](results/2027-01-01-actions-2/result.md), [result.json](results/2027-01-01-actions-2/result.json), [실행 기록](https://github.com/beomsu-commerce/backend/actions/runs/53159286563)

## 장애가 실제로 주입됐다는 증거

- 판정 전에 스크립트가 세는 것: 승인, 취소, 결과 모름, 날짜를 넘긴 취소. 하나라도 0건이면 무효
- D+0은 가상 시계가 영업일 D의 KST 24시에 왔을 때, D+1은 하루 뒤 KST 24시에 같은 DB에 질의한 값. 지난 시점을 나중에 되짚어 만들지 않음
- 승인 198,797건, 취소 19,793건, 결과 모름 3,921건, 날짜를 넘긴 취소 11,153건. 넷 다 0보다 큼
- 영업일 7일 모두 D+0과 D+1의 값을 그 시점의 DB에서 읽음

## 원인

- 승인일 기준과 현재 잔액 기준은 나중에 생긴 취소가 지난 날짜의 값을 줄임
- 취소일 기준은 취소를 취소한 날에 적으므로 지난 날짜에 새 행이 들어가지 않음
- 셋은 같은 취소를 다른 날에 둘 뿐이라 전체 합은 같음

## 고친 방법과 비용

- 마감한 숫자가 바뀌면 안 되는 보고서에는 취소일 기준이 맞음. 대신 그날 승인과 상관없는 취소가 섞임
- 그날 팔린 것이 결국 얼마 남았는지를 보려면 승인일 기준이 맞음. 대신 취소 기한이 지날 때까지 잠정치임
- 보고서에 정의와 뽑은 시점을 함께 적음. 잠정치와 확정치를 나누는 일은 2장에서 다룸

## 범위와 한계

- GitHub Actions 표준 러너에서 두 번 잰 값. 실행마다 CPU 모델이 다를 수 있음. 노트북이나 운영 DB의 값으로 읽지 않음
- 부하 생성기가 흉내 낸 행이며 결제 앱이 쓴 행이 아님([원본 스키마의 출처](../../../docs/source-schema.md))
- 승인일 기준은 승인과 그 주문의 취소를 모두 승인일에 둔 `internal_records`의 합, 현재 잔액 기준은 `payments.balance_amount`의 승인일별 합. 생성기에서는 두 값이 만들어지는 방식상 같고, 읽는 표만 다름
- 생성기는 지난 날짜로 기록을 끼워 넣지 않음. 취소일 기준이 바뀌지 않는 것은 그 조건에서의 결과이며, 취소를 늦게 확정해 과거 영업일로 적는 운영에는 옮기지 않음
- 취소가 다음 날로 넘어가는 비율과 지연 분포는 정한 값. 바뀌는 금액의 크기는 그 값에 따름
