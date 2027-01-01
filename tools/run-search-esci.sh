#!/usr/bin/env bash
# 사람이 매긴 정답(Amazon ESCI, Apache-2.0)으로 검색 품질과 규모를 잰다(#631, ADR-101).
#
#   bash tools/run-search-esci.sh [data] [baseline] [select] [test] [scale]     # 기본: 전부
#
# 전제: ./gradlew -p commerce bootJar, pip install pyarrow. DB·Docker 는 쓰지 않는다.
# 지금 구성의 순위와 지연은 앱 jar 의 LuceneScaleBenchmark 로, 브랜드 구성의 순위는 시험 소스의 BrandRankHarness 로 낸다
# (브랜드는 앱에 넣지 않았다, ADR-101). 원본(약 1.2GB)은 ESCI_DIR 에 없으면 받고 SHA-256 을 확인한다. 원본 행과 중간 파일은 저장소 밖에 둔다.
# 시험 분할은 tools/search/esci-chosen.json(학습 분할에서 고른 값)으로 잰다.
set -euo pipefail

PARTS=("$@"); [ $# -eq 0 ] && PARTS=(data baseline select test scale)
ESCI_DIR=${ESCI_DIR:-$HOME/.cache/esci}
DATA=${DATA:-$ESCI_DIR/work}
OUT=${OUT:-docs/performance/runs/$(date +%Y%m%d)-search-esci}
PYTHON=${PYTHON:-python3}
JAR=${JAR:-commerce/build/libs/be-commerce-0.0.1-SNAPSHOT.jar}
JAVA=${JAVA:-$(/usr/libexec/java_home -v 21 2>/dev/null)/bin/java}
HEAP=${HEAP:-10g}
THREADS=${THREADS:-6}
ROUNDS=${ROUNDS:-5}
MAX_LOAD=${MAX_LOAD:-4}
CHOSEN=tools/search/esci-chosen.json
SOURCE=https://media.githubusercontent.com/media/amazon-science/esci-data/main/shopping_queries_dataset
mkdir -p "$ESCI_DIR" "$OUT"

bench() {   # 모드 카탈로그 질의 출력
  "$JAVA" -Xmx"$HEAP" -Drank.threads="$THREADS" \
    -Dloader.main=com.beomsu.becommerce.catalog.search.LuceneScaleBenchmark \
    -cp "$JAR" org.springframework.boot.loader.launch.PropertiesLauncher "$@"
}
TEST_CP=${TEST_CP:-}
brand() {   # 카탈로그 질의 출력 grid
  [ -n "$TEST_CP" ] || TEST_CP=$(./gradlew -q -p commerce printTestRuntimeClasspath)
  "$JAVA" -Xmx"$HEAP" -Drank.threads="$THREADS" -cp "$TEST_CP" \
    com.beomsu.becommerce.catalog.search.BrandRankHarness "$@"
}
esci() { "$PYTHON" tools/search/esci_eval.py "$@"; }
load() { uptime | sed 's/.*load average[s]*: //' | tr -d ,; }

quiet() {   # 1분 부하가 MAX_LOAD 아래로 올 때까지 최대 30분 기다린다. 못 내려오면 그대로 재고 기록에 남긴다
  for _ in $(seq 1 180); do
    load | awk -v max="$MAX_LOAD" '{exit !($1 < max)}' && return 0
    sleep 10
  done
}

scale_run() {   # 이름 회차 카탈로그
  quiet
  local before; before=$(load)
  bench scale "$DATA/$3.tsv" "$DATA/queries-scale.json" "$OUT/scale-$1-$2.json"
  echo "$(date +%H:%M:%S) $1 $2 before=$before after=$(load)" | tee -a "$OUT/load.txt"
}

for P in "${PARTS[@]}"; do
  case "$P" in
    data)
      for F in shopping_queries_dataset_products.parquet shopping_queries_dataset_examples.parquet; do
        [ -f "$ESCI_DIR/$F" ] || curl -fL -o "$ESCI_DIR/$F" "$SOURCE/$F"
      done
      "$PYTHON" tools/search/esci_prepare.py "$ESCI_DIR" "$DATA"
      ;;
    baseline)   # 지금 구성을 두 번. 주 색인(시험 분할 전체의 상품)과 참고 색인(small 의 상품)
      for C in test_all test_small; do
        for N in 1 2; do bench rank "$DATA/$C.tsv" "$DATA/queries-test.json" "$OUT/base-$C-$N.json"; done
        echo "$C $(esci same "$OUT/base-$C-1.json" "$OUT/base-$C-2.json")" | tee -a "$OUT/same.txt"
      done
      ;;
    select)
      brand "$DATA/train_small.tsv" "$DATA/queries-train.json" "$OUT/train.json" tools/search/esci-grid.json
      esci select "$OUT/train.json" "$DATA" "$OUT/chosen.json"
      [ -f "$CHOSEN" ] || cp "$OUT/chosen.json" "$CHOSEN"
      ;;
    test)
      esci grid "$CHOSEN" "$OUT/test-grid.json"
      for C in test_all test_small; do
        for N in 1 2; do
          brand "$DATA/$C.tsv" "$DATA/queries-test.json" "$OUT/test-$C-$N.json" "$OUT/test-grid.json"
          esci report "$OUT/test-$C-$N.json" "$DATA" "$CHOSEN" > "$OUT/report-$C-$N.md"
        done
        echo "$C brand $(esci same "$OUT/test-$C-1.json" "$OUT/test-$C-2.json")" | tee -a "$OUT/same.txt"
      done
      cat "$OUT/report-test_all-1.md"
      ;;
    scale)      # 미국 상품 전체와 같은 행 수의 복제본을 번갈아 잰다
      for N in $(seq 1 "$ROUNDS"); do
        scale_run full "$N" full
        scale_run replica "$N" replica
      done
      esci scale "$OUT" | tee "$OUT/report-scale.md"
      ;;
    *) echo "모르는 단계: $P"; exit 1 ;;
  esac
done
