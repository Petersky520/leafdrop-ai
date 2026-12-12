"""工作区内的测试临时目录及共享演示案例。"""

from pathlib import Path
import shutil
from uuid import uuid4

import pytest

from core.formulation_db import load_builtin_dataset


@pytest.fixture
def workspace_tmp():
    """在工作区创建独立临时目录，测试结束后自动清理。"""
    workspace = Path(__file__).resolve().parents[1]
    root = (workspace / "build" / "test-tmp").resolve()
    if not root.is_relative_to(workspace):
        raise RuntimeError("测试临时目录必须位于工作区内。")
    root.mkdir(parents=True, exist_ok=True)
    # The default mkdir mode inherits the workspace ACL on Windows.
    directory = root / f"leafdrop-{uuid4().hex}"
    directory.mkdir()
    try:
        yield directory
    finally:
        if directory.resolve().parent != root:
            raise RuntimeError("测试临时目录已移出工作区，无法自动清理。")
        shutil.rmtree(directory)


@pytest.fixture
def wheat_dataset():
    """为每个测试提供一份独立的小麦配方表和元数据。"""
    return load_builtin_dataset("wheat_wax_nanoemulsion")
