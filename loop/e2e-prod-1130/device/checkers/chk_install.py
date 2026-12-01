#!/usr/bin/env python3
"""安装与 M0cService 无障碍绑定客观检查器 (chk_install.py)。

校验指定场景输出目录下的：
1. `install.log`（如存在，或启用 --require-install）：必须含 `Success` 且无失败关键字。
2. `a11y-rebind.log`（如存在）：记录重绑提示或警告。
3. `accessibility-dump.txt`（必须存在）：检查主用户（User state id=0）中：
   - `Enabled services` 含目标无障碍服务（`M0cService` / `dev.pocketagent.appui.proto`）
   - `Bound services` 非空且已绑定目标服务（匹配 `M0cService` / `dev.pocketagent.appui.proto` / `喵办` / `Miodo`）
   - `Crashed services:{}` 为空

退出码：0=PASS, 1=FAIL, 2=UNVERIFIED（缺少必要证据文件或参数错误）。
"""

import argparse
import json
import os
import re
import sys
from typing import Any, Dict, List, Optional


DEFAULT_PKG = "dev.pocketagent.appui.proto"
DEFAULT_SVC = "M0cService"


def _extract_primary_user_block(dump_text: str) -> Optional[str]:
    """提取 User state[... id=0 ...] 主用户块；若存在 User state[ 分块但缺失 id=0 则返回 None。"""
    if "User state[" not in dump_text:
        return dump_text
    blocks = re.split(r"(?=User state\[)", dump_text)
    for blk in blocks:
        if "User state[" not in blk:
            continue
        if re.search(r"attributes:\s*\{[^}]*\bid=0\b", blk):
            return blk
        head = "\n".join(blk.splitlines()[:4])
        if "attributes:" not in head and re.search(r"\bid=0\b", head):
            return blk
    return None


def _extract_braced_field(text: str, field_name: str) -> str:
    """提取形如 `Field name: {...}` 的字段值，支持嵌套与跨多行花括号配对。"""
    m = re.search(rf"^\s*{re.escape(field_name)}\s*:", text, re.M)
    if not m:
        return ""
    pos = m.end()
    n = len(text)
    while pos < n and text[pos] in " \t":
        pos += 1
    if pos >= n or text[pos] in ("\n", "\r"):
        look = pos
        while look < n and text[look] in " \t\r\n":
            look += 1
        if look < n and text[look] == "{":
            pos = look
        else:
            return ""
    if text[pos] != "{":
        end_line = text.find("\n", pos)
        return (text[pos:] if end_line == -1 else text[pos:end_line]).strip()
    depth = 0
    start = pos
    while pos < n:
        ch = text[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[start : pos + 1].strip()
        pos += 1
    return text[start:].strip()


def _matches_component_or_service(val: str, package: str, service: str) -> bool:
    """严格边界匹配 `<package>/[*.]<service>` 或独立 `<service>`，拒绝前后缀仿冒。"""
    if not val:
        return False
    comp_re = re.compile(
        rf"(?<![A-Za-z0-9_.$]){re.escape(package)}/(?:[A-Za-z0-9_.$]*\.)?{re.escape(service)}(?![A-Za-z0-9_.$])"
    )
    if comp_re.search(val):
        return True
    standalone_svc_re = re.compile(
        rf"(?<![A-Za-z0-9_.$/]){re.escape(service)}(?![A-Za-z0-9_.$])"
    )
    return bool(standalone_svc_re.search(val))


def _matches_bound_target(bound_val: str, package: str, service: str) -> bool:
    """严格边界匹配 Bound services 中的目标服务或 label=喵办 / Miodo。"""
    if _matches_component_or_service(bound_val, package, service):
        return True
    label_re = re.compile(
        r"(?:label\s*=|(?<![A-Za-z0-9_\u4e00-\u9fff]))(?:喵办|Miodo)(?=\s*[,\]\}\)]|\s*$)"
    )
    return bool(label_re.search(bound_val))


def check(
    run_dir: str,
    package: str = DEFAULT_PKG,
    service: str = DEFAULT_SVC,
    require_install: bool = False,
) -> Dict[str, Any]:
    reasons: List[str] = []
    warnings: List[str] = []
    metrics: Dict[str, Any] = {
        "installLogPresent": False,
        "installSuccess": None,
        "a11yDumpPresent": False,
        "enabledServicePresent": False,
        "boundServicePresent": False,
        "crashedServicesEmpty": False,
        "rebindWarning": False,
    }

    if not os.path.isdir(run_dir):
        return {
            "checker": "chk_install",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": [f"运行目录不存在: {run_dir}"],
            "warnings": warnings,
        }

    install_log_path = os.path.join(run_dir, "install.log")
    if os.path.isfile(install_log_path):
        metrics["installLogPresent"] = True
        with open(install_log_path, "r", encoding="utf-8", errors="ignore") as f:
            install_text = f.read()
        has_success = bool(re.search(r"\bSuccess\b", install_text))
        has_fail = bool(re.search(r"(INSTALL_FAILED|Failure\s*\[|adb: failed to install)", install_text, re.I))
        metrics["installSuccess"] = has_success and not has_fail
        if not metrics["installSuccess"]:
            reasons.append("install.log 未显示安装 Success 或包含安装失败错误")
    elif require_install:
        reasons.append("启用了 --require-install 但缺少 install.log")
        return {
            "checker": "chk_install",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": reasons,
            "warnings": warnings,
        }

    rebind_log_path = os.path.join(run_dir, "a11y-rebind.log")
    if os.path.isfile(rebind_log_path):
        with open(rebind_log_path, "r", encoding="utf-8", errors="ignore") as f:
            rebind_text = f.read()
        if "Failed to verify accessibility service rebind" in rebind_text:
            metrics["rebindWarning"] = True
            warnings.append("a11y-rebind.log 记录了重绑校验告警，将以 accessibility-dump.txt 为准")

    a11y_path = os.path.join(run_dir, "accessibility-dump.txt")
    if not os.path.isfile(a11y_path) or os.path.getsize(a11y_path) == 0:
        reasons.append("缺少或空的 accessibility-dump.txt，无法验证 M0cService 绑定状态")
        return {
            "checker": "chk_install",
            "status": "UNVERIFIED",
            "exitCode": 2,
            "metrics": metrics,
            "reasons": reasons,
            "warnings": warnings,
        }

    metrics["a11yDumpPresent"] = True
    with open(a11y_path, "r", encoding="utf-8", errors="ignore") as f:
        dump_text = f.read()

    primary_block = _extract_primary_user_block(dump_text)
    if primary_block is None:
        reasons.append("accessibility-dump.txt 包含 User state[...] 分块但缺失主用户 (id=0) 块")
        return {
            "checker": "chk_install",
            "status": "FAIL",
            "exitCode": 1,
            "metrics": metrics,
            "reasons": reasons,
            "warnings": warnings,
        }

    has_user_state = "User state[" in dump_text

    # 支持单行、嵌套及跨多行花括号配对提取 Bound services / Enabled services / Crashed services
    bound_val = _extract_braced_field(primary_block, "Bound services")
    enabled_val = _extract_braced_field(primary_block, "Enabled services")
    crashed_val = _extract_braced_field(primary_block, "Crashed services")

    metrics["boundServicesRaw"] = bound_val[:240]
    metrics["enabledServicesRaw"] = enabled_val[:240]
    metrics["crashedServicesRaw"] = crashed_val[:240]

    # 1) 检查 Enabled services（存在 User state[ 时强制要求字段存在且严格边界匹配；最小合成样本无 User state[ 时允许仅 Bound services）
    has_enabled_target = _matches_component_or_service(enabled_val, package, service)
    if enabled_val:
        metrics["enabledServicePresent"] = has_enabled_target
        if not has_enabled_target:
            reasons.append(f"Enabled services 未包含有效 {package}/...{service}: {enabled_val[:160]}")
    elif has_user_state:
        metrics["enabledServicePresent"] = False
        reasons.append("主用户 (id=0) 块缺少 Enabled services 字段")
    else:
        metrics["enabledServicePresent"] = _matches_component_or_service(bound_val, package, service)

    # 2) 检查 Bound services：绝不可为 {}，且严格边界匹配目标标识（拒绝仿冒前/后缀绕过）
    bound_non_empty = bool(bound_val) and re.sub(r"\s+", "", bound_val) != "{}"
    bound_matches_target = _matches_bound_target(bound_val, package, service)
    if not bound_val:
        reasons.append("accessibility-dump.txt 未找到 Bound services 字段")
    elif not bound_non_empty:
        reasons.append("Bound services 为空 ({})，M0cService 未成功绑定")
    elif not bound_matches_target:
        reasons.append(f"Bound services 未包含有效 {service} / {package} / 喵办: {bound_val[:120]}")
    else:
        metrics["boundServicePresent"] = True

    # 3) 检查 Crashed services:{} 必须为空
    crashed_compact = re.sub(r"\s+", "", crashed_val)
    if not crashed_val:
        reasons.append("accessibility-dump.txt 未找到 Crashed services 字段")
    elif crashed_compact != "{}":
        reasons.append(f"Crashed services 非空，存在无障碍服务崩溃: {crashed_val[:160]}")
    else:
        metrics["crashedServicesEmpty"] = True

    if reasons:
        return {
            "checker": "chk_install",
            "status": "FAIL",
            "exitCode": 1,
            "metrics": metrics,
            "reasons": reasons,
            "warnings": warnings,
        }

    return {
        "checker": "chk_install",
        "status": "PASS",
        "exitCode": 0,
        "metrics": metrics,
        "reasons": ["安装（如有）与 M0cService 无障碍绑定校验通过，Crashed services:{}"],
        "warnings": warnings,
    }


def main(argv: List[str] = None) -> int:
    parser = argparse.ArgumentParser(description="检查 install.log 与 accessibility-dump.txt 中 M0cService 绑定状态")
    parser.add_argument("run_dir", help="单场景产物目录路径")
    parser.add_argument("--package", default=DEFAULT_PKG, help=f"目标包名（默认 {DEFAULT_PKG}）")
    parser.add_argument("--service", default=DEFAULT_SVC, help=f"无障碍服务类名（默认 {DEFAULT_SVC}）")
    parser.add_argument("--require-install", action="store_true", help="强制要求存在并校验 install.log")
    parser.add_argument("--json", action="store_true", help="以 JSON 格式输出结果")
    args = parser.parse_args(argv)

    result = check(
        run_dir=args.run_dir,
        package=args.package,
        service=args.service,
        require_install=args.require_install,
    )
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print(f"[chk_install] {result['status']}: {'; '.join(result['reasons'])}")
        for w in result.get("warnings", []):
            print(f"  WARN: {w}")
    return int(result["exitCode"])


if __name__ == "__main__":
    sys.exit(main())
