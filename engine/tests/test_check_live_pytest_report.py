"""CI 汇总检查脚本：连真实 Qdrant、Neo4j 的用例没有实际跑完就判失败。"""

import pytest
from check_live_pytest_report import main

QDRANT = "tests.test_qdrant_live"
GRAPH = "tests.test_graph_neo4j_live"


def write_report(path, *cases):
    """写一份与 pytest --junitxml 同形状的报告；cases 是 (模块, 结果标签)，标签为空表示通过。"""
    body = "".join(
        f'<testcase classname="{module}" name="test_{index}" time="0.1">'
        + (f'<{outcome} message="synthetic" />' if outcome else "")
        + "</testcase>"
        for index, (module, outcome) in enumerate(cases)
    )
    path.write_text(
        '<?xml version="1.0" encoding="utf-8"?>'
        f'<testsuites><testsuite name="pytest">{body}</testsuite></testsuites>',
        encoding="utf-8",
    )
    return str(path)


def test_all_modules_present_and_clean_passes(tmp_path, capsys):
    report = write_report(tmp_path / "live.xml", (QDRANT, None), (GRAPH, None), (GRAPH, None))

    assert main([report, QDRANT, GRAPH]) == 0
    assert capsys.readouterr().out == "live pytest: tests=3 skipped=0 failures=0 errors=0\n"


def test_skipped_case_fails(tmp_path, capsys):
    report = write_report(tmp_path / "live.xml", (QDRANT, None), (GRAPH, None), (GRAPH, "skipped"))

    assert main([report, QDRANT, GRAPH]) == 1
    assert "skipped=1" in capsys.readouterr().out


def test_missing_module_fails(tmp_path, capsys):
    # 名字只是前缀相同的另一个模块不能顶替。
    report = write_report(tmp_path / "live.xml", (QDRANT, None), (GRAPH + "_other", None))

    assert main([report, QDRANT, GRAPH]) == 1
    assert GRAPH in capsys.readouterr().err


@pytest.mark.parametrize(("outcome", "counter"), [("failure", "failures=1"), ("error", "errors=1")])
def test_failure_or_error_fails(tmp_path, capsys, outcome, counter):
    report = write_report(tmp_path / "live.xml", (QDRANT, None), (GRAPH, outcome))

    assert main([report, QDRANT, GRAPH]) == 1
    assert counter in capsys.readouterr().out


def test_missing_report_fails(tmp_path, capsys):
    assert main([str(tmp_path / "absent.xml"), QDRANT]) == 1
    assert "absent.xml" in capsys.readouterr().err
