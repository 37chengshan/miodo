# Miodo-Prod-1130 自动化测试与门禁套件 (`loop/e2e-prod/`)

本目录实现 Phase 0–2 & R1–R4 的需求驱动 4-Tier E2E 测试基础设施与离线/真机自动化门禁。所有脚本均严格遵循**只读不改产品源码**与**R4 安全红线**。

## 目录结构

```text
loop/e2e-prod/
├── README.md                     # 本说明文档
├── cases/
│   └── tier1_4_catalog.json      # 198 条 4-Tier 完整机读规格目录 + 10 项 R4 安全门禁 + 阈值
├── vivo_cases.json               # Tier 4 (T4-01..T4-10) 与 T3-05 可执行真机场景参数
├── offline_checks.py             # R4-SEC-01/02/03/08/10 离线合规、依赖隔离、Manifest 与 APK 检查
├── gradle_gate.sh                # 离线 Gradle (--offline -Pmiodo.unseeded + heavy.sh) 封装
├── junit_xml_gate.py             # 六模块 JUnit XML 统计与必测单测覆盖断言器
├── timing_parser.py              # logcat + summary-*.json 双源分阶段耗时拆解与停滞超时检测
├── gfxinfo_gate.py               # dumpsys gfxinfo 120Hz 帧率与掉帧门禁 (Jank <0.5%, p95 <=12ms)
├── ui_pixel_gate.py              # 纯标准库 PNG 底部 63px / 顶部遮挡像素对比度门禁
├── vivo-record-driver.sh         # 零 UiAutomation 增强真机驱动（修复时序与 summary 差集隔离）
├── lossless_install_check.sh     # adb install -r 无损安装 + M0cService 重绑三阶段校验
├── vivo_e2e_suite.py             # 真机多用例安全编排器（输出 miodo.run-summary/1 与 suite-report.json）
└── tests/                        # 纯离线 Mock/合成夹具自测回归集
```

## 常用命令示例

### 1. 运行本套件自身回归测试（无需真机或 Gradle）
```bash
python3 -m unittest discover -s loop/e2e-prod/tests -v
bash loop/e2e-prod/tests/test_drivers_mock_adb.sh
```

### 2. 离线安全与合规门禁
```bash
python3 loop/e2e-prod/offline_checks.py --repo /Users/cc/code/miodo/.wt/int2 --json-out /tmp/offline-checks.json
# 若已打出 Release APK，可附加 APK 瘦身与签名校验：
python3 loop/e2e-prod/offline_checks.py --repo /Users/cc/code/miodo/.wt/int2 \
  --apk appui/build/outputs/apk/release/appui-release.apk --max-apk-mb 45
```

### 3. 离线 Gradle 单测与 Release 门禁
```bash
bash loop/e2e-prod/gradle_gate.sh --mode full --json-out /tmp/gradle-gate.json
# 参数预览（不触发真实编译）：
bash loop/e2e-prod/gradle_gate.sh --mode full --dry-run
```

### 4. 单项结果分析门禁
```bash
python3 loop/e2e-prod/timing_parser.py --logcat loop/evidence/.../logcat-raw.txt \
  --diagnostic loop/evidence/.../latest-diagnostic.json --out-dir loop/evidence/.../
python3 loop/e2e-prod/gfxinfo_gate.py --gfxinfo loop/evidence/.../gfxinfo.txt --out loop/evidence/.../gfx-verdict.json
python3 loop/e2e-prod/ui_pixel_gate.py --image loop/evidence/.../after.png --theme light --out loop/evidence/.../pixel-verdict.json
```

### 5. 真机无损安装与多用例验收（需连接已解锁 `10AF3N0RRS003MT`）
```bash
bash loop/e2e-prod/lossless_install_check.sh --serial 10AF3N0RRS003MT \
  --apk appui/build/outputs/apk/release/appui-release.apk
python3 loop/e2e-prod/vivo_e2e_suite.py --serial 10AF3N0RRS003MT \
  --cases loop/e2e-prod/vivo_cases.json --out-dir loop/evidence/vivo-prod
```

## 退出码约定

遵循 `loop/f7/run-summary.py` 与 `vivo-run.sh` 统一退出码：
- `0`：`PASS`（全部断言与门禁通过）
- `1`：`ERROR` / 通用检查失败（参数错误、输入缺失或静态检查违例）
- `2`：`FAIL`（量化指标不达标，如 Jank 过高、未报停滞超时、底部白条残留、单测失败）
- `3`：`BLOCKED`（设备离线、锁屏、安装冲突或安全护栏拦截违规用例）
- `4`：`UNVERIFIED`（证据不足，如 `gfxinfo` 帧数 `< 100`、缺失导出 `summary-*.json`）

## R4 安全红线（强制执行）
1. **严禁 `pm clear`**：任何安装与测试脚本均不得清除应用数据，确保无线调试密钥、模型配置与会话历史完整保留。
2. **严禁 `uiautomator dump` / `phonedriver snapshot`**：避免抢占 `UiAutomation` 导致 OriginOS 强制断开 `M0cService`。
3. **严禁真实联系人外发与真实拨号**：`vivo_e2e_suite.py` 在启动前静态扫描所有用例 `prompt` 与操作命令，命中危险外发模式立即拦截。
4. **严禁读取或提交受禁秘密文件**：`appui/seed-model.properties`、`local.properties`、`env.md`、`m0/out/`、`exam/`、API Key/Token、6 位无线配对码与 Poki `ThreadsDrawer.swift` / 品牌素材均受绝对隔离保护。
5. **构建隔离**：所有 Gradle 构建强制通过 `loop/tools/heavy.sh` 互斥锁并附加 `-Pmiodo.unseeded --offline`。
