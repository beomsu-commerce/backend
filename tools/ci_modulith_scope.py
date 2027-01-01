#!/usr/bin/env python3
"""PR 통합 테스트에 줄 Spring Modulith 인자를 정한다(#278).

    python3 tools/ci_modulith_scope.py BASE HEAD    # → gradle 인자 한 줄

Modulith 는 바뀐 **제품** 클래스를 모듈에 대 보고 테스트를 고른다. 테스트 코드 변경은 모듈 변경으로 치지 않는다 —
바뀐 테스트 클래스 자신만 돌린다(1.3.12 `TestExecutionCondition`, #289 에서 확인). 그래서 **테스트 도우미**(이름이
`Test` 로 끝나지 않는 픽스처 · 지원 클래스)가 바뀌면, 모듈 안이든 밖이든 그 도우미를 쓰는 테스트가 하나도 안 돈 채
초록이 될 수 있다. 공용 컨테이너(SharedContainers)를 고친 PR 이 그렇게 될 뻔했다(#278, #290). 그런 파일이 바뀌면
최적화를 끈다. 판단할 수 없으면 끈다.

Modulith 가 보지 못하는 제품 코드도 있다(#611). 그런 파일이 바뀌어도 끈다. 까닭은 아래 ``reason`` 에 적는다.
"""
import subprocess
import sys

TEST_ROOT = "commerce/src/test/java/com/beomsu/becommerce/"
MAIN_SOURCES = "commerce/src/main/java/"
MAIN_ROOT = MAIN_SOURCES + "com/beomsu/becommerce/"
# commerce/build.gradle 은 여기 없다. Modulith 가 보고 스스로 전부 돌린다
BUILD_FILES = ("build.gradle", "settings.gradle", "gradle.properties", "media/build.gradle")
# 모든 모듈의 예외를 HTTP 상태로 바꾼다. order 에 기대지 않는 모듈의 테스트도 이 파일의 영향을 받는다
GLOBAL_HANDLER = MAIN_ROOT + "order/web/GlobalExceptionHandler.java"
# 여러 모듈의 요청이 지나가는 필터와 토큰 검증이 여기 있지만 이 모듈들에 기대는 모듈은 없다
REQUEST_PATH = (MAIN_ROOT + "ratelimit/", MAIN_ROOT + "auth/")


def reason(status, path):
    """전부 돌려야 하는 까닭. 모듈 기준으로 골라도 되면 None. status 는 git 의 변경 종류(A · M · D)다."""
    java = path.endswith(".java")
    # 테스트 클래스 자신은 Modulith 가 돌린다. 이름이 Test.java 로 끝나지 않는 것이 도우미다
    if java and path.startswith(TEST_ROOT) and not path.endswith("Test.java"):
        return "테스트 도우미"
    # Modulith 는 작업 폴더(commerce/) 밖의 변경을 버린다. media 의 테스트 코드는 commerce 가 쓰지 않는다
    if path.startswith("media/src/main/"):
        return "media 제품 코드"
    if path in BUILD_FILES or path.startswith("gradle/"):
        return "commerce 밖의 빌드 파일"
    # 패키지 바로 아래 클래스는 어느 모듈에도 들지 않아, 이것만 보면 모듈 테스트가 하나도 안 돈다
    if java and path.startswith(MAIN_ROOT) and "/" not in path[len(MAIN_ROOT):]:
        return "모듈에 들지 않는 클래스"
    if path == GLOBAL_HANDLER:
        return "전역 예외 처리"
    if java and path.startswith(REQUEST_PATH):
        return "여러 모듈의 요청이 지나가는 필터와 인증"
    # Modulith 는 지금 있는 타입만 모듈에 댄다. 지운 클래스(옮기거나 이름을 바꾼 옛 경로 포함)는 어느 모듈에도 안 잡힌다
    if java and status == "D" and path.startswith(MAIN_SOURCES):
        return "지운 제품 클래스"
    return None


def main():
    base, head = sys.argv[1], sys.argv[2]
    try:
        # --no-renames: 이름 바꿈을 묶으면 옮기기 전 경로가 빠져, media 에서 빼낸 파일을 못 본다
        out = subprocess.run(["git", "diff", "--name-status", "--no-renames", "-z", f"{base}...{head}"],
                             capture_output=True, check=True).stdout
    except subprocess.CalledProcessError as e:
        print(f"변경 목록을 못 읽었다 — 전부 돌린다: {e}", file=sys.stderr)
        print("-Dspring.modulith.test.skip-optimizations=true")
        return
    fields = out.decode("utf-8").split("\0")   # 상태, 경로, 상태, 경로, ...
    causes = [f"{why}: {path}" for status, path in zip(fields[::2], fields[1::2]) if (why := reason(status, path))]
    if causes:
        print(f"Modulith 가 보지 못하는 변경이 있다. 전부 돌린다: {causes[:5]}", file=sys.stderr)
        print("-Dspring.modulith.test.skip-optimizations=true")
    else:
        print(f"모듈 기준으로 고른다(base {base[:7]})", file=sys.stderr)
        print(f"-Dspring.modulith.test.reference-commit={base}")


if __name__ == "__main__":
    main()
