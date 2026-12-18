import pytest

tomllib = pytest.importorskip("tomllib")  # Python 3.11+
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def test_portable_requirements_match_pyproject():
    deps = tomllib.loads((ROOT / "pyproject.toml").read_text())["project"]["dependencies"]
    lines = (ROOT / "portable" / "requirements.txt").read_text().splitlines()
    reqs = [l.strip() for l in lines if l.strip() and not l.startswith("#")]
    assert reqs == deps
