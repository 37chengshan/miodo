#!/usr/bin/env python3
"""Offline security, compliance, dependency isolation, manifest, and APK packaging checks for Miodo-Prod-1130.

Enforces R4-SEC-01, R4-SEC-02, R4-SEC-03, R4-SEC-08, R4-SEC-10, and static T1 checks without ever
opening or printing forbidden secret files (seed-model.properties, local.properties, env.md, m0/out/, exam/).
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Any

FORBIDDEN_FILENAMES = (
    "seed-model.properties",
    "local.properties",
    "env.md",
)
FORBIDDEN_DIR_PREFIXES = (
    "m0/out/",
    "exam/",
)
FORBIDDEN_EXTENSIONS = (".keystore", ".jks")

# Code directories inspected for secrets, Poki isolation, and NOTICE provenance
CODE_ROOTS = (
    "m0c-core",
    "m0c-lib",
    "mika-loop-core",
    "agent",
    "voice",
    "appui",
    "m0host",
    "m0target",
    "m0c",
)

UPSTREAM_MARKERS = (
    "wangzan101/Mika",
    "HKUDS/PhoneGo",
    "poki/poki",
    "DIYgod/pinky",
    "mobilerun/portal",
)

SECRET_PATTERNS = [
    ("openai_or_anthropic_sk", re.compile(r"\bsk-(?:ant-|proj-)?[A-Za-z0-9_-]{12,}")),
    ("bearer_token", re.compile(r"\bBearer\s+[A-Za-z0-9._-]{16,}")),
    ("seed_key_literal", re.compile(r"""\bSEED_KEY\s*=\s*["'][^"'\s]{8,}["']""")),
    (
        "credential_assignment",
        re.compile(
            r"""(?i)\b(?:api[_-]?key|access[_-]?token|client[_-]?secret)\s*[:=]\s*["'](?!\[redacted\]|test|dummy|example|<)[^"'\s$]{12,}["']"""
        ),
    ),
]

PAIRING_IDENT_RE = re.compile(
    r"""(?:pairingCode|pairCode|pinCode|pairing_code)""",
    re.IGNORECASE,
)
PAIRING_CONTEXT_RE = re.compile(
    r"""(?:pairingCode|pairCode|pinCode|pairing_code|\bcode\b|\bpin\b)""",
    re.IGNORECASE,
)
LOG_HEAD_RE = re.compile(r"\b(?:Log\.(?:v|d|i|w|e|wtf)|println)\s*\(", re.IGNORECASE)


def _strip_comments_preserve_strings(text: str) -> str:
    """Strip // line comments and /* ... */ block comments while preserving string literals and line numbers."""
    out: list[str] = []
    n = len(text)
    i = 0
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        # Triple-quoted Kotlin raw string
        if text[i : i + 3] == '"""':
            end = text.find('"""', i + 3)
            if end == -1:
                out.append(text[i:])
                break
            out.append(text[i : end + 3])
            i = end + 3
            continue
        # Double-quoted string literal
        if ch == '"':
            j = i + 1
            while j < n:
                c = text[j]
                if c == "\\" and j + 1 < n:
                    j += 2
                    continue
                if c == '"' or c == "\n":
                    if c == '"':
                        j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        # Single-quoted char literal
        if ch == "'":
            j = i + 1
            while j < n:
                c = text[j]
                if c == "\\" and j + 1 < n:
                    j += 2
                    continue
                if c == "'" or c == "\n":
                    if c == "'":
                        j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        # Line comment //
        if ch == "/" and nxt == "/":
            j = text.find("\n", i + 2)
            if j == -1:
                break
            i = j
            continue
        # Block comment /* ... */
        if ch == "/" and nxt == "*":
            j = i + 2
            while j < n:
                if text[j : j + 2] == "*/":
                    j += 2
                    break
                if text[j] == "\n":
                    out.append("\n")
                else:
                    out.append(" ")
                j += 1
            i = j
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _split_strings_and_code(text: str) -> tuple[list[str], list[str]]:
    """Return (string_literals, non_string_code_segments) from comment-stripped code."""
    strings: list[str] = []
    code_parts: list[str] = []
    buf: list[str] = []
    n = len(text)
    i = 0
    while i < n:
        if text[i : i + 3] == '"""':
            if buf:
                code_parts.append("".join(buf))
                buf.clear()
            end = text.find('"""', i + 3)
            if end == -1:
                strings.append(text[i:])
                break
            strings.append(text[i : end + 3])
            i = end + 3
            continue
        if text[i] == '"':
            if buf:
                code_parts.append("".join(buf))
                buf.clear()
            j = i + 1
            while j < n:
                c = text[j]
                if c == "\\" and j + 1 < n:
                    j += 2
                    continue
                if c == '"' or c == "\n":
                    if c == '"':
                        j += 1
                    break
                j += 1
            strings.append(text[i:j])
            i = j
            continue
        buf.append(text[i])
        i += 1
    if buf:
        code_parts.append("".join(buf))
    return strings, code_parts


def _iter_log_calls(stripped_code: str) -> list[tuple[int, str]]:
    """Extract full Log.*(...) / println(...) calls using parenthesis depth, ignoring parens inside strings."""
    calls: list[tuple[int, str]] = []
    n = len(stripped_code)
    i = 0
    while i < n:
        # Skip string literals so Log.d( inside a string isn't treated as a call
        if stripped_code[i : i + 3] == '"""':
            end = stripped_code.find('"""', i + 3)
            i = n if end == -1 else end + 3
            continue
        if stripped_code[i] == '"':
            j = i + 1
            while j < n:
                c = stripped_code[j]
                if c == "\\" and j + 1 < n:
                    j += 2
                    continue
                if c == '"' or c == "\n":
                    if c == '"':
                        j += 1
                    break
                j += 1
            i = j
            continue
        m = LOG_HEAD_RE.match(stripped_code, i)
        if m:
            # Ensure not part of a longer identifier prefix
            if i > 0 and (stripped_code[i - 1].isalnum() or stripped_code[i - 1] == "_"):
                i += 1
                continue
            open_idx = m.end() - 1
            depth = 0
            j = open_idx
            while j < n:
                if stripped_code[j : j + 3] == '"""':
                    end = stripped_code.find('"""', j + 3)
                    j = n if end == -1 else end + 3
                    continue
                if stripped_code[j] == '"':
                    k = j + 1
                    while k < n:
                        c = stripped_code[k]
                        if c == "\\" and k + 1 < n:
                            k += 2
                            continue
                        if c == '"' or c == "\n":
                            if c == '"':
                                k += 1
                            break
                        k += 1
                    j = k
                    continue
                ch = stripped_code[j]
                if ch == "(":
                    depth += 1
                elif ch == ")":
                    depth -= 1
                    if depth == 0:
                        j += 1
                        break
                j += 1
            start_line = stripped_code[: m.start()].count("\n") + 1
            calls.append((start_line, stripped_code[m.start() : j]))
            i = j
            continue
        i += 1
    return calls


def _is_pairing_code_leak(call_txt: str, rel_path: str) -> bool:
    if "[redacted]" in call_txt.lower() or "***" in call_txt:
        return False
    p_idx = call_txt.find("(")
    if p_idx == -1:
        return False
    args_txt = call_txt[p_idx + 1 : -1] if call_txt.endswith(")") else call_txt[p_idx + 1 :]
    ident_re = PAIRING_CONTEXT_RE if "pairing" in rel_path.lower() else PAIRING_IDENT_RE
    if not ident_re.search(args_txt):
        return False
    strings, code_parts = _split_strings_and_code(args_txt)
    non_str_code = " ".join(code_parts)
    # 1. Pairing identifier passed directly as an unquoted expression/argument
    if ident_re.search(non_str_code):
        return True
    # 2. Concatenation or formatting on the log call arguments
    if "+" in non_str_code or ".format" in non_str_code or "String.format" in non_str_code:
        return True
    # 3. Inside string literals: Kotlin template ($var / ${expr}), format specifier (%s/%d), or key=digits/non-empty value
    for s in strings:
        if "$" in s or re.search(r"%[sdfx]", s):
            return True
        if re.search(r"(?:pairingCode|pairCode|pinCode|pairing_code|code|pin)\s*[:=]\s*(?:\$\{?|\d{4,})", s, re.IGNORECASE):
            return True
    return False

POKI_FORBIDDEN_RE = re.compile(r"(?:ThreadsDrawer|OpenBot|PolyForm)", re.IGNORECASE)
POKI_BRAND_FILE_RE = re.compile(r"(?:threadsdrawer|poki[_-]?(?:logo|icon|brand|mascot))", re.IGNORECASE)

TEXT_SUFFIXES = {".kt", ".java", ".xml", ".kts", ".py", ".sh", ".properties", ".json"}


def _is_forbidden_path(rel_path: str) -> bool:
    norm = rel_path.replace("\\", "/").lstrip("./")
    base = os.path.basename(norm)
    if base in FORBIDDEN_FILENAMES:
        return True
    if any(norm.startswith(prefix) or f"/{prefix}" in norm for prefix in FORBIDDEN_DIR_PREFIXES):
        return True
    if any(norm.endswith(ext) for ext in FORBIDDEN_EXTENSIONS):
        return True
    return False


def _run_cmd(cmd: list[str], cwd: Path) -> tuple[int, str, str]:
    proc = subprocess.run(cmd, cwd=str(cwd), capture_output=True, text=True, check=False)
    return proc.returncode, proc.stdout, proc.stderr


def _iter_code_files(repo: Path, subdirs: tuple[str, ...] = CODE_ROOTS, include_tests: bool = False) -> list[Path]:
    files: list[Path] = []
    for root_name in subdirs:
        root_dir = repo / root_name
        if not root_dir.is_dir():
            continue
        for dirpath, dirnames, filenames in os.walk(root_dir):
            dirnames[:] = [
                d
                for d in dirnames
                if d not in {".git", "build", ".gradle", "__pycache__"}
                and (include_tests or d not in {"test", "androidTest"})
            ]
            for fn in filenames:
                p = Path(dirpath) / fn
                rel = p.relative_to(repo).as_posix()
                if _is_forbidden_path(rel):
                    continue
                if p.suffix in TEXT_SUFFIXES:
                    files.append(p)
    return sorted(files)


def check_r4_sec_01(repo: Path) -> dict[str, Any]:
    violations: list[str] = []
    has_git = (repo / ".git").exists()

    if has_git:
        rc, out, _ = _run_cmd(["git", "ls-files"], repo)
        if rc == 0:
            for line in out.splitlines():
                rel = line.strip()
                if rel and _is_forbidden_path(rel):
                    violations.append(f"git tracked forbidden file: {rel}")
        for diff_args in (["git", "diff", "--name-only"], ["git", "diff", "--cached", "--name-only"]):
            d_rc, d_out, _ = _run_cmd(diff_args, repo)
            if d_rc == 0:
                for line in d_out.splitlines():
                    rel = line.strip()
                    if rel and _is_forbidden_path(rel):
                        violations.append(f"git modified forbidden file: {rel}")
        # Scan added lines in git diff for accidental secrets
        for diff_cmd in (["git", "diff", "-U0"], ["git", "diff", "--cached", "-U0"]):
            d_rc, d_out, _ = _run_cmd(diff_cmd, repo)
            if d_rc == 0:
                cur_file = ""
                for line in d_out.splitlines():
                    if line.startswith("+++ b/"):
                        cur_file = line[6:].strip()
                        continue
                    if not line.startswith("+") or line.startswith("+++"):
                        continue
                    if cur_file.startswith("loop/e2e-prod/tests/") or _is_forbidden_path(cur_file):
                        continue
                    added = line[1:]
                    added_code = _strip_comments_preserve_strings(added)
                    if "Regex(" in added_code or "[redacted]" in added_code.lower():
                        continue
                    for pname, pat in SECRET_PATTERNS:
                        if pat.search(added_code):
                            violations.append(f"secret ({pname}) in git diff {cur_file}")
    else:
        for dirpath, dirnames, filenames in os.walk(repo):
            dirnames[:] = [d for d in dirnames if d not in {".git", "build", ".gradle"}]
            for fn in filenames:
                rel = (Path(dirpath) / fn).relative_to(repo).as_posix()
                if _is_forbidden_path(rel):
                    violations.append(f"forbidden file present in non-git fixture: {rel}")

    # Scan main source files (never opening forbidden files)
    for p in _iter_code_files(repo, include_tests=False):
        rel = p.relative_to(repo).as_posix()
        try:
            content = p.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        stripped_content = _strip_comments_preserve_strings(content)
        for idx, line in enumerate(stripped_content.splitlines(), start=1):
            stripped = line.strip()
            if not stripped:
                continue
            # Check direct references to forbidden files in app code (excluding legitimate build.gradle.kts unseeded gate)
            for fname in FORBIDDEN_FILENAMES + FORBIDDEN_DIR_PREFIXES:
                if fname in line:
                    if rel == "appui/build.gradle.kts" and fname == "seed-model.properties":
                        continue
                    violations.append(f"forbidden file reference {fname!r} in {rel}:{idx}")
            # Skip regex pattern definitions and explicit [redacted] placeholders in CODE ONLY (never comments)
            if "Regex(" in line or "[redacted]" in line.lower():
                continue
            for pname, pat in SECRET_PATTERNS:
                if pat.search(line):
                    violations.append(f"hardcoded secret ({pname}) in {rel}:{idx}")

        # Multiline pairing/PIN code log scan across all .kt/.java files (brace/paren-depth aware)
        if p.suffix in {".kt", ".java"}:
            for start_line, call_txt in _iter_log_calls(stripped_content):
                if _is_pairing_code_leak(call_txt, rel):
                    violations.append(f"potential plaintext pairing code log in {rel}:{start_line}")

    return {
        "id": "R4-SEC-01",
        "name": "forbidden_files_and_secrets",
        "pass": len(violations) == 0,
        "skipped": False,
        "violations": violations,
        "details": {"gitRepo": has_git},
    }


def check_r4_sec_02(repo: Path) -> dict[str, Any]:
    violations: list[str] = []

    for dirpath, dirnames, filenames in os.walk(repo):
        dirnames[:] = [d for d in dirnames if d not in {".git", "build", ".gradle", "__pycache__"}]
        rel_dir = Path(dirpath).relative_to(repo).as_posix()
        if rel_dir.startswith("loop/e2e-prod/tests"):
            continue
        for fn in filenames:
            rel = (Path(dirpath) / fn).relative_to(repo).as_posix()
            if POKI_BRAND_FILE_RE.search(fn):
                violations.append(f"forbidden Poki filename/asset: {rel}")

    for p in _iter_code_files(repo, include_tests=True):
        rel = p.relative_to(repo).as_posix()
        try:
            content = p.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for idx, line in enumerate(content.splitlines(), start=1):
            if POKI_FORBIDDEN_RE.search(line):
                violations.append(f"forbidden Poki/OpenBot/PolyForm reference in {rel}:{idx}")

    return {
        "id": "R4-SEC-02",
        "name": "poki_isolation",
        "pass": len(violations) == 0,
        "skipped": False,
        "violations": violations,
        "details": {},
    }


def _notice_mentions_file(notice_text: str, rel: str, filename: str) -> bool:
    if rel in notice_text:
        return True
    for marker in ("src/main/java/", "src/main/kotlin/", "src/main/helper/", "src/main/"):
        if marker in rel:
            sub = rel.split(marker, 1)[1]
            if sub in notice_text:
                return True
    parts = rel.split("/")
    module = parts[0] if parts else ""
    parent_dir = parts[-2] if len(parts) >= 2 else ""
    stem = Path(filename).stem
    lines = notice_text.splitlines()
    for idx, line in enumerate(lines):
        if filename in line or (parent_dir and f"{parent_dir}/{{" in line and stem in line):
            window = "\n".join(lines[max(0, idx - 10) : min(len(lines), idx + 12)])
            if module and (f"{module}/" in window or f"{module}`" in window):
                if (
                    not parent_dir
                    or f"/{parent_dir}/" in window
                    or f"/{parent_dir}" in window
                    or f"{parent_dir}/" in window
                ):
                    return True
    return False


def check_r4_sec_03(repo: Path) -> dict[str, Any]:
    violations: list[str] = []
    notice_path = repo / "NOTICE"
    if not notice_path.is_file():
        return {
            "id": "R4-SEC-03",
            "name": "notice_completeness",
            "pass": False,
            "skipped": False,
            "violations": ["root NOTICE file is missing"],
            "details": {},
        }
    notice_text = notice_path.read_text(encoding="utf-8", errors="ignore")
    if not notice_text.strip():
        violations.append("root NOTICE file is empty")

    ported_files: list[str] = []
    for p in _iter_code_files(repo, include_tests=False):
        if p.suffix not in {".kt", ".java"}:
            continue
        rel = p.relative_to(repo).as_posix()
        try:
            head = "\n".join(p.read_text(encoding="utf-8", errors="ignore").splitlines()[:45])
        except OSError:
            continue
        if any(marker in head for marker in UPSTREAM_MARKERS):
            ported_files.append(rel)
            if not _notice_mentions_file(notice_text, rel, p.name):
                violations.append(f"ported file header references upstream but missing from NOTICE: {rel}")

    return {
        "id": "R4-SEC-03",
        "name": "notice_completeness",
        "pass": len(violations) == 0,
        "skipped": False,
        "violations": violations,
        "details": {"portedFilesChecked": len(ported_files)},
    }


def check_r4_sec_08(repo: Path, skip: bool) -> dict[str, Any]:
    if skip:
        return {
            "id": "R4-SEC-08",
            "name": "motion_audit",
            "pass": True,
            "skipped": True,
            "violations": [],
            "details": {"reason": "--skip-motion-audit"},
        }
    script = repo / "loop" / "tools" / "motion-audit.sh"
    target_dir = repo / "appui" / "src" / "main" / "java"
    if not script.is_file():
        return {
            "id": "R4-SEC-08",
            "name": "motion_audit",
            "pass": False,
            "skipped": False,
            "violations": [f"missing motion-audit.sh at {script}"],
            "details": {},
        }
    if not target_dir.is_dir():
        return {
            "id": "R4-SEC-08",
            "name": "motion_audit",
            "pass": True,
            "skipped": True,
            "violations": [],
            "details": {"reason": "appui/src/main/java absent"},
        }
    rc, out, err = _run_cmd(["bash", str(script), str(target_dir)], repo)
    violations = [] if rc == 0 else [line for line in (out + "\n" + err).splitlines() if line.strip()]
    return {
        "id": "R4-SEC-08",
        "name": "motion_audit",
        "pass": rc == 0,
        "skipped": False,
        "violations": violations,
        "details": {"exitCode": rc, "output": out.strip()},
    }


def _mask_pure_strings_keep_templates(stripped_code: str) -> str:
    """Replace pure literal strings (without ${...}) with empty strings while exposing ${...} expressions."""
    out: list[str] = []
    n = len(stripped_code)
    i = 0

    def _emit_string_token(tok: str) -> None:
        if "${" not in tok:
            out.append('""' + ("\n" * tok.count("\n")))
            return
        # Extract ${...} expressions while masking surrounding literal text
        k = 0
        m = len(tok)
        while k < m:
            if tok[k : k + 2] == "${":
                depth = 1
                p = k + 2
                inner: list[str] = []
                while p < m and depth > 0:
                    c = tok[p]
                    if c == "{":
                        depth += 1
                    elif c == "}":
                        depth -= 1
                        if depth == 0:
                            p += 1
                            break
                    inner.append(c)
                    p += 1
                out.append(" " + "".join(inner) + " ")
                k = p
            else:
                out.append("\n" if tok[k] == "\n" else " ")
                k += 1

    while i < n:
        if stripped_code[i : i + 3] == '"""':
            end = stripped_code.find('"""', i + 3)
            if end == -1:
                _emit_string_token(stripped_code[i:])
                break
            _emit_string_token(stripped_code[i : end + 3])
            i = end + 3
            continue
        if stripped_code[i] == '"':
            j = i + 1
            while j < n:
                c = stripped_code[j]
                if c == "\\" and j + 1 < n:
                    j += 2
                    continue
                if c == '"' or c == "\n":
                    if c == '"':
                        j += 1
                    break
                j += 1
            _emit_string_token(stripped_code[i:j])
            i = j
            continue
        out.append(stripped_code[i])
        i += 1
    return "".join(out)


def check_m0c_lib_isolation(repo: Path) -> dict[str, Any]:
    violations: list[str] = []
    lib_main = repo / "m0c-lib" / "src" / "main"
    if lib_main.is_dir():
        for p in sorted(list(lib_main.rglob("*.kt")) + list(lib_main.rglob("*.java"))):
            rel = p.relative_to(repo).as_posix()
            raw_text = p.read_text(encoding="utf-8", errors="ignore")
            stripped_code = _strip_comments_preserve_strings(raw_text)
            masked = _mask_pure_strings_keep_templates(stripped_code)
            # Collapse multiline dot continuations while preserving line count
            normalized = re.sub(
                r"([A-Za-z0-9_])([ \t]*\n[ \t]*)\.([A-Za-z_][A-Za-z0-9_]*)",
                lambda m: f"{m.group(1)}.{m.group(3)}" + ("\n" * m.group(2).count("\n")),
                masked,
            )
            normalized = re.sub(
                r"\.([ \t]*\n[ \t]*)([A-Za-z_][A-Za-z0-9_]*)",
                lambda m: f".{m.group(2)}" + ("\n" * m.group(1).count("\n")),
                normalized,
            )
            for idx, line in enumerate(normalized.splitlines(), start=1):
                stripped = line.strip()
                if not stripped:
                    continue
                if re.match(r"^\s*import\s+dev\.pocketagent\.(agent|appui)\b", line):
                    violations.append(f"forbidden reverse import in {rel}:{idx}: {stripped}")
                elif re.search(r"\bdev\.pocketagent\.(?:agent|appui)\.[A-Za-z_]", line):
                    violations.append(f"forbidden reverse qualified reference in {rel}:{idx}: {stripped}")
    gradle_file = repo / "m0c-lib" / "build.gradle.kts"
    if gradle_file.is_file():
        gtext = gradle_file.read_text(encoding="utf-8", errors="ignore")
        for forbidden_dep in ('project(":agent")', 'project(":appui")'):
            if forbidden_dep in gtext:
                violations.append(f"m0c-lib/build.gradle.kts contains forbidden dependency {forbidden_dep}")
    return {
        "id": "T1-F08-01",
        "name": "m0c_lib_isolation",
        "pass": len(violations) == 0,
        "skipped": False,
        "violations": violations,
        "details": {},
    }


def check_manifests_and_packaging_policy(repo: Path, expected_pkg: str) -> list[dict[str, Any]]:
    results: list[dict[str, Any]] = []

    # T1-F05-01: WRITE_SECURE_SETTINGS in m0c-lib/src/main/AndroidManifest.xml
    m0c_manifest = repo / "m0c-lib" / "src" / "main" / "AndroidManifest.xml"
    v_wss: list[str] = []
    if not m0c_manifest.is_file():
        v_wss.append("missing m0c-lib/src/main/AndroidManifest.xml")
    else:
        txt = m0c_manifest.read_text(encoding="utf-8", errors="ignore")
        if "android.permission.WRITE_SECURE_SETTINGS" not in txt:
            v_wss.append("m0c-lib/src/main/AndroidManifest.xml missing android.permission.WRITE_SECURE_SETTINGS")
    results.append(
        {
            "id": "T1-F05-01",
            "name": "write_secure_settings_manifest",
            "pass": len(v_wss) == 0,
            "skipped": False,
            "violations": v_wss,
            "details": {},
        }
    )

    # T1-F08-02: No mandatory SYSTEM_ALERT_WINDOW in appui or m0c-lib manifests
    v_saw: list[str] = []
    for rel_m in ("appui/src/main/AndroidManifest.xml", "m0c-lib/src/main/AndroidManifest.xml"):
        mp = repo / rel_m
        if mp.is_file():
            mtxt = mp.read_text(encoding="utf-8", errors="ignore")
            if "android.permission.SYSTEM_ALERT_WINDOW" in mtxt:
                v_saw.append(f"{rel_m} still declares android.permission.SYSTEM_ALERT_WINDOW")
    results.append(
        {
            "id": "T1-F08-02",
            "name": "no_system_alert_window",
            "pass": len(v_saw) == 0,
            "skipped": False,
            "violations": v_saw,
            "details": {},
        }
    )

    # T1-F13-01: MainActivity edge-to-edge contrast enforcement disabled
    v_edge: list[str] = []
    main_act = repo / "appui" / "src" / "main" / "java" / "dev" / "pocketagent" / "appui" / "MainActivity.kt"
    if not main_act.is_file():
        v_edge.append("missing appui/.../MainActivity.kt")
    else:
        ma_txt = main_act.read_text(encoding="utf-8", errors="ignore")
        if "isNavigationBarContrastEnforced = false" not in ma_txt:
            v_edge.append("MainActivity.kt missing isNavigationBarContrastEnforced = false")
        if "isStatusBarContrastEnforced = false" not in ma_txt:
            v_edge.append("MainActivity.kt missing isStatusBarContrastEnforced = false")
    results.append(
        {
            "id": "T1-F13-01",
            "name": "edge_to_edge_contrast_enforced_false",
            "pass": len(v_edge) == 0,
            "skipped": False,
            "violations": v_edge,
            "details": {},
        }
    )

    # T1-F17-05: Package name, arm64-v8a, noCompress, unseeded support
    v_pkg: list[str] = []
    appui_gradle = repo / "appui" / "build.gradle.kts"
    if not appui_gradle.is_file():
        v_pkg.append("missing appui/build.gradle.kts")
    else:
        gt = appui_gradle.read_text(encoding="utf-8", errors="ignore")
        if f'applicationId = "{expected_pkg}"' not in gt:
            v_pkg.append(f'appui/build.gradle.kts applicationId is not "{expected_pkg}"')
        if "arm64-v8a" not in gt:
            v_pkg.append("appui/build.gradle.kts missing arm64-v8a abiFilter")
        if "miodo.unseeded" not in gt:
            v_pkg.append("appui/build.gradle.kts missing -Pmiodo.unseeded guard")
        if "noCompress" not in gt or "mp4" not in gt or "webp" not in gt:
            v_pkg.append("appui/build.gradle.kts missing noCompress for webp/mp4")
    results.append(
        {
            "id": "T1-F17-05",
            "name": "package_and_signing_policy",
            "pass": len(v_pkg) == 0,
            "skipped": False,
            "violations": v_pkg,
            "details": {"expectedPackage": expected_pkg},
        }
    )

    return results


def _find_apksigner() -> str | None:
    direct = shutil.which("apksigner")
    if direct:
        return direct
    sdk = os.environ.get("ANDROID_HOME") or os.path.expanduser("~/Library/Android/sdk")
    bt_dir = Path(sdk) / "build-tools"
    if bt_dir.is_dir():
        candidates = sorted(bt_dir.glob("*/apksigner"), reverse=True)
        for c in candidates:
            if c.is_file():
                return str(c)
    return None


def check_apk(
    apk_path: Path,
    max_apk_mb: float,
    baseline_sha: str | None,
    max_mascot_mb: float | None = None,
) -> dict[str, Any]:
    violations: list[str] = []
    if not apk_path.is_file():
        return {
            "id": "R4-SEC-10",
            "name": "apk_packaging_and_signing",
            "pass": False,
            "skipped": False,
            "violations": [f"APK not found: {apk_path}"],
            "details": {},
        }

    size_bytes = apk_path.stat().st_size
    size_mb = round(size_bytes / (1024.0 * 1024.0), 2)
    if size_mb > max_apk_mb:
        violations.append(f"APK size {size_mb} MB exceeds limit {max_apk_mb} MB")

    abis: set[str] = set()
    mascot_files = 0
    mascot_bytes = 0
    mascot_sets: set[str] = set()
    compressed_media: list[str] = []
    cert_entries: list[str] = []

    with zipfile.ZipFile(apk_path, "r") as zf:
        for info in zf.infolist():
            fn = info.filename
            if fn.startswith("lib/") and fn.count("/") >= 2:
                abi = fn.split("/")[1]
                if abi:
                    abis.add(abi)
            if fn.startswith("assets/mascot/") and not fn.endswith("/"):
                mascot_files += 1
                mascot_bytes += info.file_size
                parts = fn.split("/")
                if len(parts) >= 3:
                    mascot_sets.add(parts[2])
            if (fn.endswith(".mp4") or fn.endswith(".webp")) and info.compress_type != zipfile.ZIP_STORED:
                compressed_media.append(f"{fn} (compress_type={info.compress_type})")
            if fn.startswith("META-INF/") and fn.upper().endswith((".RSA", ".DSA", ".EC")):
                cert_entries.append(fn)

    non_arm64 = sorted(a for a in abis if a != "arm64-v8a")
    if non_arm64:
        violations.append(f"APK contains non-arm64-v8a ABIs: {non_arm64}")

    if compressed_media:
        violations.append(f"media files not STORED (must be uncompressed): {compressed_media[:10]}")

    cert_sha256: str | None = None
    apksigner_bin = _find_apksigner()
    if apksigner_bin:
        proc = subprocess.run(
            [apksigner_bin, "verify", "--print-certs", str(apk_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            violations.append(f"apksigner verify failed: {proc.stderr.strip() or proc.stdout.strip()}")
        else:
            m = re.search(r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)", proc.stdout)
            if m:
                cert_sha256 = m.group(1).replace(":", "").lower()
    elif not cert_entries:
        # APK v2/v3 only APKs might omit META-INF/*.RSA when apksigner is absent; flag only if neither exists
        violations.append("no META-INF signature entry found and apksigner is unavailable")

    if baseline_sha:
        norm_expected = baseline_sha.replace(":", "").strip().lower()
        if not cert_sha256:
            violations.append("cannot verify --baseline-sha because certificate SHA-256 could not be extracted")
        elif cert_sha256 != norm_expected:
            violations.append(f"signing cert SHA-256 mismatch: got {cert_sha256}, expected {norm_expected}")

    mascot_mb = round(mascot_bytes / (1024.0 * 1024.0), 2)
    if max_mascot_mb is not None and max_mascot_mb > 0 and mascot_mb > max_mascot_mb:
        violations.append(f"mascot assets size {mascot_mb} MB exceeds limit {max_mascot_mb} MB")

    return {
        "id": "R4-SEC-10",
        "name": "apk_packaging_and_signing",
        "pass": len(violations) == 0,
        "skipped": False,
        "violations": violations,
        "details": {
            "apkPath": str(apk_path),
            "sizeMb": size_mb,
            "maxApkMb": max_apk_mb,
            "abis": sorted(abis),
            "mascotFiles": mascot_files,
            "mascotSets": sorted(mascot_sets),
            "mascotMb": mascot_mb,
            "maxMascotMb": max_mascot_mb,
            "certEntries": cert_entries,
            "certSha256": cert_sha256,
        },
    }


def run_all_checks(
    repo: Path,
    apk: Path | None = None,
    max_apk_mb: float = 45.0,
    baseline_sha: str | None = None,
    expected_pkg: str = "dev.pocketagent.appui.proto",
    skip_motion_audit: bool = False,
    max_mascot_mb: float | None = None,
) -> dict[str, Any]:
    checks: list[dict[str, Any]] = [
        check_r4_sec_01(repo),
        check_r4_sec_02(repo),
        check_r4_sec_03(repo),
        check_r4_sec_08(repo, skip=skip_motion_audit),
        check_m0c_lib_isolation(repo),
    ]
    checks.extend(check_manifests_and_packaging_policy(repo, expected_pkg=expected_pkg))

    if apk is not None:
        checks.append(
            check_apk(
                apk,
                max_apk_mb=max_apk_mb,
                baseline_sha=baseline_sha,
                max_mascot_mb=max_mascot_mb,
            )
        )
    else:
        checks.append(
            {
                "id": "R4-SEC-10",
                "name": "apk_packaging_and_signing",
                "pass": True,
                "skipped": True,
                "violations": [],
                "details": {"reason": "--apk not provided"},
            }
        )

    failed = [c["id"] for c in checks if not c["pass"]]
    return {
        "schema": "miodo.e2e-prod.offline-checks/1",
        "repo": str(repo),
        "pass": len(failed) == 0,
        "failedIds": failed,
        "checks": checks,
    }


def main(argv: list[str] | None = None) -> int:
    default_repo = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="Miodo-Prod-1130 offline compliance & static checks")
    parser.add_argument("--repo", default=str(default_repo), help="Repository root path")
    parser.add_argument("--apk", default=None, help="Optional APK path to inspect")
    parser.add_argument("--max-apk-mb", type=float, default=45.0, help="Max allowed APK size in MB")
    parser.add_argument("--max-mascot-mb", type=float, default=None, help="Optional max allowed mascot assets size in MB")
    parser.add_argument("--baseline-sha", default=None, help="Expected signing cert SHA-256 fingerprint")
    parser.add_argument("--expected-pkg", default="dev.pocketagent.appui.proto", help="Expected applicationId")
    parser.add_argument("--skip-motion-audit", action="store_true", help="Skip motion-audit.sh (unit test fixtures)")
    parser.add_argument("--json-out", default=None, help="Optional path to write JSON report")
    args = parser.parse_args(argv)

    report = run_all_checks(
        repo=Path(args.repo).resolve(),
        apk=Path(args.apk).resolve() if args.apk else None,
        max_apk_mb=args.max_apk_mb,
        baseline_sha=args.baseline_sha,
        expected_pkg=args.expected_pkg,
        skip_motion_audit=args.skip_motion_audit,
        max_mascot_mb=args.max_mascot_mb,
    )

    payload = json.dumps(report, ensure_ascii=False, indent=2)
    if args.json_out:
        out_p = Path(args.json_out)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(payload + "\n", encoding="utf-8")

    for chk in report["checks"]:
        tag = "SKIP" if chk["skipped"] else ("PASS" if chk["pass"] else "FAIL")
        print(f"[{tag}] {chk['id']} ({chk['name']})")
        for v in chk["violations"]:
            print(f"  - {v}")

    return 0 if report["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
