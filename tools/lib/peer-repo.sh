# shellcheck shell=bash
# 저장소를 나눈 뒤 beomsu-commerce/personalization 저장소의 파일이 필요한 측정 스크립트가 함께 쓰는 검사. source 해서 쓴다.

# require_peer 변수이름 저장소 파일...
#   변수가 가리키는 폴더에 파일이 모두 있는지 보고, 변수를 절대 경로로 바꾼다. 하나라도 없으면 알리고 종료한다.
#   상대 경로는 호출한 시점의 현재 폴더 기준이다. PEER_HINT 를 주면 안내에 한 줄 덧붙인다.
require_peer() {
  local var=$1 repo=$2 dir reason="" missing="" f
  shift 2
  dir=${!var:-}
  if [ -z "$dir" ]; then
    reason="$var 가 비어 있다"
  elif [ ! -d "$dir" ]; then
    reason="$var 폴더가 없다: $dir"
  else
    dir=$(CDPATH= cd -- "$dir" && pwd)
    for f in "$@"; do
      [ -e "$dir/$f" ] || missing="$missing $f"
    done
    [ -z "$missing" ] || reason="$var=$dir 에 없는 파일:$missing"
  fi
  if [ -n "$reason" ]; then
    {
      echo "$reason"
      echo "필요: $var = $repo 저장소를 clone 한 폴더 (필요한 파일: $*)"
      echo "예: $var=/path/to/personalization bash tools/$(basename "$0")"
      case "$missing" in *.jar*) echo "jar 는 $repo 폴더에서 ./gradlew -p commerce bootJar 로 만든다" ;; esac
      [ -z "${PEER_HINT:-}" ] || echo "$PEER_HINT"
    } >&2
    exit 1
  fi
  printf -v "$var" '%s' "$dir"
}
