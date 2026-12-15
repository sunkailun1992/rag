"""CI 里连真实 Qdrant、Neo4j 的 pytest 汇总检查：没真跑就判失败。

这些用例没给连接变量时会跳过，pytest 照样返回 0；这里要求点名的每个模块至少有 1 个用例，
且全部用例的跳过、失败、错误都为 0。

用法：python scripts/check_live_pytest_report.py <junit.xml> <模块>...
模块名写报告里 testcase 的 classname，例如 tests.test_qdrant_live。
退出码 0 表示通过，1 表示不通过；计数打印一行，问题逐行写到 stderr。
"""

import sys
import xml.etree.ElementTree as ET


def main(arguments):
    path, modules = arguments[0], arguments[1:]
    try:
        cases = list(ET.parse(path).getroot().iter("testcase"))
    except (OSError, ET.ParseError) as error:
        print(f"{path}: 读不到 pytest 报告（{type(error).__name__}）", file=sys.stderr)
        return 1
    counts = {
        "tests": len(cases),
        "skipped": sum(case.find("skipped") is not None for case in cases),
        "failures": sum(case.find("failure") is not None for case in cases),
        "errors": sum(case.find("error") is not None for case in cases),
    }
    print("live pytest: " + " ".join(f"{key}={value}" for key, value in counts.items()))
    names = [case.get("classname", "") for case in cases]
    problems = [
        f"{module}: 报告里没有这个模块的用例"
        for module in modules
        if not any(name == module or name.startswith(module + ".") for name in names)
    ]
    if not modules:
        problems.append("没有点名要核对的模块")
    problems += [f"{key}={counts[key]}，要求为 0" for key in ("skipped", "failures", "errors") if counts[key]]
    for problem in problems:
        print(problem, file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
