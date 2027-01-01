#!/usr/bin/env python3
"""ci_modulith_scope.py 의 판단을 고정한다(#611). 임시 git 저장소를 만들어 스크립트를 CI 처럼 실행한다.

    python3 -m unittest discover -s tools -p 'test_*.py'
"""
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "ci_modulith_scope.py"
FULL = "-Dspring.modulith.test.skip-optimizations=true"

MAIN = "commerce/src/main/java/com/beomsu/becommerce/"
TEST = "commerce/src/test/java/com/beomsu/becommerce/"
MEDIA = "media/src/main/java/com/beomsu/becommerce/shorts/"

ORDER = MAIN + "order/internal/OrderService.java"
PAYMENT = MAIN + "payment/PaymentService.java"
MEDIA_CLASS = MEDIA + "ShortsService.java"
HELPER = TEST + "testsupport/SharedContainers.java"
EXISTING = (ORDER, PAYMENT, MEDIA_CLASS, HELPER)


class ScopeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        # 돌리는 사람의 git 설정(서명, 훅, diff.renames)에 결과가 흔들리지 않게 한다
        self.env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                        GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.com",
                        GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.com")
        self.git("init", "-q")
        for path in EXISTING:
            self.write(path)
        self.base = self.commit()

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, env=self.env, check=True,
                              capture_output=True, text=True).stdout.strip()

    def write(self, path, extra=""):
        file = self.repo / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(f"// {path}\n{extra}", encoding="utf-8")

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "c")
        return self.git("rev-parse", "HEAD")

    def scope(self, base=None):
        head = self.commit()
        return subprocess.run([sys.executable, str(SCRIPT), base or self.base, head], cwd=self.repo, env=self.env,
                              check=True, capture_output=True, text=True).stdout.strip()

    def module_only(self):
        return f"-Dspring.modulith.test.reference-commit={self.base}"

    def assert_full_with_module_change(self, path):
        """모듈 코드와 함께 바뀌어도 전부 돈다. 혼자 바뀔 때보다 이 경우가 Modulith 가 놓치는 경우다."""
        self.write(ORDER, "// changed\n")
        self.write(path, "// changed\n")
        self.assertEqual(FULL, self.scope())

    def test_media_main(self):
        self.assert_full_with_module_change(MEDIA_CLASS)

    def test_media_resource(self):
        self.assert_full_with_module_change("media/src/main/resources/media.yml")

    def test_media_build_file(self):
        self.assert_full_with_module_change("media/build.gradle")

    def test_root_build_gradle(self):
        self.assert_full_with_module_change("build.gradle")

    def test_settings_gradle(self):
        self.assert_full_with_module_change("settings.gradle")

    def test_gradle_properties(self):
        self.assert_full_with_module_change("gradle.properties")

    def test_gradle_directory(self):
        self.assert_full_with_module_change("gradle/wrapper/gradle-wrapper.properties")

    def test_root_package_class(self):
        self.assert_full_with_module_change(MAIN + "SecurityConfig.java")

    def test_global_exception_handler(self):
        self.assert_full_with_module_change(MAIN + "order/web/GlobalExceptionHandler.java")

    def test_request_filter(self):
        self.assert_full_with_module_change(MAIN + "ratelimit/RateLimitFilter.java")

    def test_authentication(self):
        self.assert_full_with_module_change(MAIN + "auth/internal/JwtConfig.java")

    def test_test_helper(self):
        self.assert_full_with_module_change(HELPER)

    def test_one_module(self):
        self.write(PAYMENT, "// changed\n")
        self.assertEqual(self.module_only(), self.scope())

    def test_new_class_in_module(self):
        self.write(MAIN + "payment/NewPolicy.java")
        self.assertEqual(self.module_only(), self.scope())

    def test_test_class_and_media_test(self):
        """테스트 클래스는 Modulith 가 고르고, media 의 테스트는 commerce 통합 테스트가 쓰지 않는다."""
        self.write(PAYMENT, "// changed\n")
        self.write(TEST + "payment/PaymentServiceTest.java")
        self.write("media/src/test/java/com/beomsu/becommerce/shorts/ShortsServiceTest.java")
        self.assertEqual(self.module_only(), self.scope())

    def test_deleted_module_class(self):
        self.git("rm", "-q", PAYMENT)
        self.assertEqual(FULL, self.scope())

    def test_renamed_module_class(self):
        self.git("mv", PAYMENT, MAIN + "payment/PaymentFacade.java")
        self.assertEqual(FULL, self.scope())

    def test_deleted_media_class(self):
        self.write(ORDER, "// changed\n")
        self.git("rm", "-q", MEDIA_CLASS)
        self.assertEqual(FULL, self.scope())

    def test_moved_out_of_media(self):
        """옮긴 뒤 경로만 보면 order 변경으로만 보인다."""
        self.git("mv", MEDIA_CLASS, MAIN + "order/internal/ShortsService.java")
        self.assertEqual(FULL, self.scope())

    def test_unreadable_base(self):
        self.write(PAYMENT, "// changed\n")
        self.assertEqual(FULL, self.scope(base="0" * 40))


if __name__ == "__main__":
    unittest.main()
