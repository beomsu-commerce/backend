"""실험 스크립트를 파일 경로로 불러온다. 폴더 이름에 - 가 있어 import 문을 쓸 수 없다."""
import importlib.util
import sys
from pathlib import Path

DATA = Path(__file__).resolve().parents[1]
CHAPTER = DATA / "chapters" / "01-daily-revenue"
sys.path[:0] = [str(DATA / "loadgen"), str(CHAPTER), str(DATA / "tests")]


def experiment(folder):
    name = folder.split("-")[0] + "_" + folder.split("-")[1]
    spec = importlib.util.spec_from_file_location(name, CHAPTER / folder / "run.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module
