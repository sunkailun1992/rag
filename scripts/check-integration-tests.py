#!/usr/bin/env python3
"""容器集成测试的 CI 汇总检查：没真跑就判失败。

对仓库里每个 `<模块>/src/integrationTest/java/**/<类>IT.java`，要求有
`<模块>/build/test-results/integrationTest/TEST-<全限定类名>.xml`（嵌套类的
`TEST-<全限定类名>$*.xml` 一并计入），且用例数大于 0、跳过、失败、错误都为 0，
开始时间不早于本次检出（更早的是构建缓存放回来的旧报告，这次没有起容器）。
另外三种情况也判失败：`*IT.java` 留在 `src/test/java`（不进汇总，跳过了也发现不了）；
`src/integrationTest/java` 里有测试类不以 `IT` 结尾（同上）；整个仓库没有 IT 类。
名字以 `.` 开头的目录（如服务 CI 检出的 `.ci-utils/`）、`build`、`.gradle`、`node_modules` 不扫。

用法：python3 scripts/check-integration-tests.py [仓库根，默认当前目录]
退出码 0 表示通过，1 表示不通过；每个 IT 类打印一行计数与耗时（秒，共用容器的启动算在第一个用到它的类上），
问题逐行写到 stderr。
"""

import os
import sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

SKIPPED_DIRS = {"build", ".gradle", "node_modules"}
COUNTERS = ("tests", "skipped", "failures", "errors")
# 本脚本随仓库一起检出，它的修改时间就是本次检出的时刻。
CHECKED_OUT_AT = datetime.fromtimestamp(Path(__file__).stat().st_mtime, timezone.utc)


def find_sources(root: Path):
    """返回 (集成测试源码集里全部类的 [(模块目录, 全限定类名)], 放在测试源码集里的 `*IT.java` 的 [相对路径])。"""
    integration, misplaced = [], []
    for directory, subdirs, files in os.walk(root):
        subdirs[:] = sorted(d for d in subdirs if not d.startswith(".") and d not in SKIPPED_DIRS)
        for name in sorted(files):
            if not name.endswith(".java"):
                continue
            parts = (Path(directory) / name).relative_to(root).parts
            for index in range(len(parts) - 2):
                if parts[index] != "src" or parts[index + 2] != "java":
                    continue
                if parts[index + 1] == "integrationTest":
                    fqcn = ".".join(parts[index + 3:])[: -len(".java")]
                    integration.append((root.joinpath(*parts[:index]), fqcn))
                elif parts[index + 1] == "test" and name.endswith("IT.java"):
                    misplaced.append(Path(*parts))
                break
    return integration, misplaced


def read_counts(report_dir: Path, fqcn: str):
    """把一个类自己的报告和它嵌套类的报告加总（计数与耗时，开始时间取最早的）；一份报告都没有时返回 None。"""
    reports = [report_dir / f"TEST-{fqcn}.xml"] + sorted(report_dir.glob(f"TEST-{fqcn}$*.xml"))
    reports = [path for path in reports if path.is_file()]
    if not reports:
        return None
    totals = dict.fromkeys(COUNTERS, 0)
    totals["time"] = 0.0
    started = []
    for path in reports:
        suite = ET.parse(path).getroot()
        started.append(datetime.fromisoformat(suite.get("timestamp")))
        for key in COUNTERS:
            totals[key] += int(suite.get(key, "0"))
        totals["time"] += float(suite.get("time", "0"))
    totals["started"] = min(started)
    return totals


def main(root: Path) -> int:
    root = root.resolve()
    integration, misplaced = find_sources(root)
    problems = [f"{path}: 放错源码集，容器测试要放在 src/integrationTest/java" for path in misplaced]
    if not any(fqcn.endswith("IT") for _, fqcn in integration):
        problems.append(f"{root}: 没有 IT 类，没有可核对的容器测试")
    for module, fqcn in integration:
        counts = read_counts(module / "build" / "test-results" / "integrationTest", fqcn)
        if not fqcn.endswith("IT"):
            # 夹具与基类没有自己的报告；有报告就是测试类，名字对不上，跳过了也发现不了。
            if counts is not None:
                problems.append(f"{fqcn}: 名字不以 IT 结尾，不在核对范围里，改名后再跑")
            continue
        if counts is None:
            problems.append(f"{fqcn}: 缺少报告，integrationTest 没有跑这个类")
            continue
        simple_name = fqcn.rsplit(".", 1)[-1]
        print(f"{simple_name}: " + " ".join(f"{key}={counts[key]}" for key in COUNTERS) + f" time={counts['time']:.1f}s")
        if counts["started"] < CHECKED_OUT_AT:
            problems.append(f"{fqcn}: 旧报告（{counts['started']:%Y-%m-%d %H:%M:%S} UTC），早于本次检出，这次没有实际运行")
        if counts["tests"] == 0:
            problems.append(f"{fqcn}: 用例数为 0")
        if counts["skipped"]:
            problems.append(f"{fqcn}: 有跳过（{counts['skipped']} 个），CI 上容器测试必须实际运行")
        if counts["failures"] or counts["errors"]:
            problems.append(f"{fqcn}: 有失败或错误（失败 {counts['failures']}，错误 {counts['errors']}）")
    for problem in problems:
        print(problem, file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1]) if len(sys.argv) > 1 else Path.cwd()))
