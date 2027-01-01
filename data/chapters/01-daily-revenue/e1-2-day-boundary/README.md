# E1-2. 어제는 몇 시부터 몇 시까지일까?

## 질문과 가설

- 질문: `DATE(recorded_at)`(UTC)로 자른 하루 매출과 `trade_date`(KST)로 자른 하루 매출은 얼마나 다른가
- 가설(실험 전에 적음): 차이가 KST 0시~9시 구간에 몰림
- 판정 기준(실험 전에 적음, [이슈 #607](https://github.com/beomsu-commerce/backend/issues/607))
  - UTC 날짜와 `trade_date`가 다른 행이 모두 KST 0시~9시에 있음. 그 밖에서 한 건이라도 나오면 가설은 틀림
  - 날짜별 건수와 금액의 차이를 적음. 주문이 하루에 고르게 들어온 조건임을 함께 적음
- 근거 등급: `E2`([1장 README](../README.md))

## 환경

- 커밋: `0850098377cbd526766defa20e0146e0958cc495`. 두 번째 실행은 `0492c233adb7cef390305b75df001692510d8d71`(실험 코드는 같음)
- 장비: GitHub Actions `ubuntu-latest`, Intel Xeon Platinum 8370C, 논리 CPU 4개, 메모리 15.6GiB, MySQL 8.4.11
- 프로필: 기본(MySQL만)에 [compose.experiments.yaml](../../../compose/compose.experiments.yaml)을 덮어씀
- doctor.sh 출력: [doctor.txt](results/2027-01-01-actions/doctor.txt)
- 고정한 조건
  - MySQL 8.4(`data/compose`의 이미지와 설정), 버퍼 풀 268,435,456바이트
  - 가상 시계: 주문 200,000건, 2026-11-02(KST)부터 7일에 고르게, seed 42
  - 부하 생성기 기본값: 취소 확률 0.1, 취소의 절반은 하루에서 사흘 뒤, 결과 모름 0.02, 판매자 50, 상품 500
- 바꾼 조건: 하루를 자르는 열([UTC 날짜](by_utc_date.sql), [trade_date](by_trade_date.sql))

## 재현

`data/` 폴더에서 시작. 원본이 빈 DB에서 한 번 돎.

```bash
python3 -m venv .venv && .venv/bin/pip install -r loadgen/requirements.txt
export COMPOSE_FILE=compose.yaml:compose.experiments.yaml
scripts/reset.sh
(cd compose && docker compose up -d --wait)
scripts/doctor.sh
.venv/bin/python chapters/01-daily-revenue/e1-2-day-boundary/run.py --expect-buffer-pool 268435456
```

- GitHub Actions: `data experiments` 워크플로(수동 실행, 또는 이 실험의 경로가 바뀐 PR). 결과는 job summary와 artifact `data-e1-2-day-boundary`
- 볼륨을 남긴 채 다시 돌릴 때는 `--reset`(원본 표를 비움)
- 종료 코드: 0 판정함(가설이 틀린 것 포함), 2 무효(조건 미달), 1 실행 오류
- 결과 파일: `results/<일시>/result.json`, `result.md`

## 결과

| 항목 | 값 |
|---|---|
| 날짜가 다른 행 | 218,590행 가운데 82,050행(37.5%) |
| KST 0시~9시 밖의 다른 행 | 0 |
| 날짜별 건수 차이(UTC - KST) | 첫 UTC 날짜 +11,000, 마지막 영업일 -11,009, 그 사이 여섯 날은 -32~+271, 취소만 있는 뒤쪽 사흘은 -256~-211 |
| 날짜별 금액 차이(UTC - KST) | 첫 UTC 날짜 +1,084,558,800원, 마지막 영업일 -1,084,569,600원, 그 사이 여섯 날은 -27,906,400~+9,254,000원, 취소만 있는 뒤쪽 사흘은 +13,203,400~+18,601,700원 |

- 판정: 가설 맞음. 날짜가 다른 행은 모두 KST 0시~9시에 있음
- 이 판정은 생성기가 규칙대로 적었는지를 확인한 것에 가까움. `trade_date`를 `recorded_at`에 9시간을 더해 만들므로 생성기에 결함이 없으면 가설은 틀릴 수 없음
- 두 번째 실행에서 판정과 시간이 아닌 값이 모두 같음(저장 공간 통계와 실행 계획의 추정치 제외)
- 날짜마다의 값은 원자료에 있음

원자료: [result.md](results/2027-01-01-actions/result.md), [result.json](results/2027-01-01-actions/result.json), [실행 기록](https://github.com/beomsu-commerce/backend/actions/runs/53157668736). 두 번째 실행은 [result.md](results/2027-01-01-actions-2/result.md), [result.json](results/2027-01-01-actions-2/result.json), [실행 기록](https://github.com/beomsu-commerce/backend/actions/runs/53159286563)

## 장애가 실제로 주입됐다는 증거

- 판정 전에 스크립트가 세는 것: 승인, 취소, 결과 모름, 날짜를 넘긴 취소. 하나라도 0건이면 무효
- 날짜가 다른 행이 0건이면 무효
- SQL의 시간대별 집계와, 행을 읽어 파이썬으로 센 값이 다르면 실행 오류
- 승인 198,797건, 취소 19,793건, 결과 모름 3,921건, 날짜를 넘긴 취소 11,153건. 넷 다 0보다 큼
- KST 0시~9시의 행 82,050개가 모두 날짜가 다르고, SQL과 파이썬이 센 값이 같음

## 원인

- KST는 UTC보다 9시간 빠름. KST 0시~9시의 기록은 UTC로 전날임
- 하루 24시간 가운데 9시간이라 고르게 들어온 데이터에서 37.5%가 됨
- 가운데 날짜의 합계 차이는 작음. 빠져나간 아침 9시간과 들어온 다음 날 아침 9시간의 양이 비슷해 서로 지워진 결과임
- 합계가 비슷해도 행의 3분의 1 넘게 다른 날에 들어 있음. 날짜별 합계만 견주면 이 차이를 놓침

## 고친 방법과 비용

- 하루 매출은 `trade_date`로 자름. 열이 이미 있어 표를 바꿀 것이 없음
- 날짜별 합계 차이는 다음 날 0시~9시의 양에서 그날 0시~9시의 양을 뺀 값임. 요일이나 행사로 아침의 양이 날마다 달라지면 커짐. 이 실험은 재지 않음

## 범위와 한계

- GitHub Actions 표준 러너에서 두 번 잰 값. 실행마다 CPU 모델이 다를 수 있음. 노트북이나 운영 DB의 값으로 읽지 않음
- 부하 생성기가 흉내 낸 행이며 결제 앱이 쓴 행이 아님([원본 스키마의 출처](../../../docs/source-schema.md))
- `trade_date`는 생성기가 `recorded_at`에 9시간을 더해 정함(결제 쪽 V21 규칙을 흉내 냄). 이 실험은 두 기준의 차이 크기를 보여 주며, 앱이 `trade_date`를 잘못 쓰는 경우는 찾지 못함
- 날짜별 값은 승인과 취소 기록 전부(건수는 행 수, 금액은 합)
- 첫 UTC 날짜와 마지막 날짜 뒤의 취소만 있는 날짜는 일부만 들어 있음
