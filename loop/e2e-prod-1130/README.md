# Miodo-Prod-1130 独立 E2E 测试套件（阶段 A / 阶段 B）

> **设计原则**：Opaque-Box, Requirement-Driven（需求驱动不透明盒验证），覆盖 `ORIGINAL_REQUEST.md`（R1–R4 & Acceptance Criteria）与 `PROJECT.md`（F1–F17 & Interface Contracts）的全部 **202 条** 4-Tier E2E 测试用例（199 条基线 + 3 条 Iteration 2 高价值补充用例），并封装 `vivo X200 Pro`（`10AF3N0RRS003MT`，`1260x2800` @ `120Hz`）零 `UiAutomation` 干扰真机回归套件。

---

## 一、权威索引文档路径

| 文档 | 作用 | 绝对路径 |
| :--- | :--- | :--- |
| **`TEST_INFRA.md`** | E2E 测试轨基础设施规范与两阶段门禁基线 | `/Users/cc/.gemini/antigravity/brain/97e4112f-2b7f-42b8-b662-26b7d3a25aeb/scratch/.agents/teamwork/TEST_INFRA.md` |
| **`specs_matrix.md`** | F1–F17 不透明盒规格与用例详表源 | `/Users/cc/.gemini/antigravity/brain/97e4112f-2b7f-42b8-b662-26b7d3a25aeb/scratch/.agents/teamwork/teamwork_spec_miner_e2e_reqs/specs_matrix.md` |
| **`analysis.md`** | 离线依赖矩阵与 `vivo-auto-record.sh` 调研报告 | `/Users/cc/.gemini/antigravity/brain/97e4112f-2b7f-42b8-b662-26b7d3a25aeb/scratch/.agents/teamwork/teamwork_explorer_e2e_infra/analysis.md` |
| **`ORIGINAL_REQUEST.md`** | 用户原始需求 R1–R4 与验收标准 | `/Users/cc/.gemini/antigravity/brain/97d244b0-35fb-4e3d-8548-923f5644599e/scratch/.agents/teamwork/ORIGINAL_REQUEST.md` |
| **`PROJECT.md`** | 六模块架构、里程碑拓扑与跨模块接口契约 | `/Users/cc/.gemini/antigravity/brain/97d244b0-35fb-4e3d-8548-923f5644599e/scratch/.agents/teamwork/PROJECT.md` |
| **`TEST_MATRIX.md`** | 本目录落盘的 F1–F17 契约与 202 条用例全量映射表 | `loop/e2e-prod-1130/TEST_MATRIX.md` |

---

## 二、E2E 独立测试目录架构

```text
/Users/cc/code/miodo/.wt/int2/loop/e2e-prod-1130/
├── README.md                                  # 本运行手册（目录架构、两阶段操作与安全红线）
├── TEST_MATRIX.md                             # F1–F17 不透明盒契约与 202 条用例全量映射表
├── activate-stage-b.sh                        # 阶段 B 激活/回滚脚本（--milestone / --upto / --all / --clean / --status / --dry-run）
├── stage-b-tests/                             # 阶段 A 编译隔离模板（.kt.pending 后缀，Gradle 不编译）
│   ├── m0c-core/dev/pocketagent/core/e2e/
│   │   └── M1CoreSecurityE2eTest.kt.pending             # JUnit 5 [M1]：F2/F3 安全闸门与国行短信契约（16 条）
│   ├── m0c-lib/dev/pocketagent/m0c/e2e/
│   │   └── M2DeviceAndCapsuleE2eTest.kt.pending         # JUnit 4 [M2]：F5–F8 自愈/OCR/虚拟屏/胶囊（38 条）
│   ├── agent/dev/pocketagent/agent/e2e/
│   │   ├── M1SendLedgerAndIdentityE2eTest.kt.pending    # JUnit 4 [M1]：F1 WeChatIdentityProof + F2 SendLedger（14 条）
│   │   ├── M1WeChatAndSmsE2eTest.kt.pending             # JUnit 4 + Robolectric [M1]：F4 微信/深色键盘视口 + 短信宿主 + Tier 3（14 条）
│   │   ├── M2PortScannerE2eTest.kt.pending              # JUnit 4 [M2]：F6 NIO 端口扫描器（T1-F06-04 / T2-F06-03，2 条）
│   │   ├── M3NetworkStallAndTimingE2eTest.kt.pending    # JUnit 4 + MockWebServer [M3]：F9/F10 + 无 steer 重连 + T3/T4-11（25 条）
│   │   └── M3MikaWiringAndGroundingE2eTest.kt.pending   # JUnit 4 + MockWebServer [M3]：F11 9端口/W3/Steer/Grounding + Tier 3（15 条）
│   ├── voice/dev/pocketagent/voice/e2e/
│   │   └── M4VoiceAcousticsAndAsrE2eTest.kt.pending     # JUnit 4 + MockWebServer [M4]：F12 通话 AEC/Focus/SCO/ASR（10 条）
│   └── appui/dev/pocketagent/appui/e2e/
│       └── M5M6UiAndSettingsE2eTest.kt.pending          # JUnit 4 + Robolectric + Compose [M6]：F13–F17 + R2 排版/外留白 + UI Tier 3（59 条）
└── device/                                    # 真机零干扰自动化回归套件（包装 ../tools/vivo-auto-record.sh）
    ├── vivo-e2e-suite.sh                      # 主控脚本：安全红线自检、S1–S6 分场景编排、无损重置
    ├── scenarios.json                         # S1–S6 场景配置（1260x2800 坐标、超时、Checker 绑定）
    ├── e2e-report.py                          # 聚合报告生成器（兼容 miodo.run-summary/1 四态裁决）
    ├── test-suite-offline.sh                  # 无真机离线自检套件（Mock 产物验证 Checkers 与聚合裁决）
    └── checkers/
        ├── chk_install.py                     # 校验 install.log 与 accessibility-dump.txt（M0cService Bound & Crashed={}）
        ├── chk_gfx.py                         # 校验 gfxinfo（totalFrames>=100, Janky < 0.5%, p95 <= 12ms）
        ├── chk_diag.py                        # 校验 latest-diagnostic.json、mika-start~end 耗时与 Grounding
        └── chk_logcat.py                      # 全量扫描 logcat-raw.txt（FATAL/ANR/SIGSEGV/6位配对码泄露零容忍）
```

### 离线依赖约束（`--offline` 兼容）

- `:m0c-core` 使用 **JUnit 5 (`org.junit.jupiter.api.Test`)** + `kotlin("test")`。
- `:m0c-lib` / `:agent` / `:voice` / `:appui` 使用 **JUnit 4 (`org.junit.Test`)**。
- HTTP/SSE 仿真使用 `MockWebServer:4.12.1`（`:agent` / `:voice` 已声明）或 OkHttp `Interceptor`（`:appui`）。
- 异步流断言使用 `runBlocking` + `CopyOnWriteArrayList`/`Channel` + 构造注入短超时参数，**严禁引入**未离线缓存的 `app.cash.turbine`、`io.mockk`、`org.mockito`、`com.google.truth`、`kotlinx-coroutines-test`（`:agent`/`:appui` 未声明）。

### 里程碑与模板统一映射（`PROJECT.md` M1–M6）

全仓 `.kt.pending` 文件名前缀、头部 `DEPENDS_ON_MILESTONE:`、`activate-stage-b.sh` 的 `CANONICAL_TEMPLATES` 以及文档已 **100% 统一为 `PROJECT.md` 实施泳道 `M1..M6`**（遵循“单标签 + 最高前置里程碑”原则：每份模板仅归属唯一一个精确 `M[1-6]`，跨泳道 UI 模板 `M5M6UiAndSettingsE2eTest.kt.pending` 仅在所有前置接口就位的 `M6` 激活）：

| 权威里程碑 (`PROJECT.md` & `DEPENDS_ON_MILESTONE`) | 实施泳道与依赖 (`PROJECT.md`) | 覆盖特性 (`PROJECT.md` / `specs_matrix.md`) | 模板文件（9 份 `.kt.pending`） |
| :--- | :--- | :--- | :--- |
| **`M1`** | Lane B2 (`none`) | `F01–F05` / `F1–F4`（安全闸门、国行短信、微信强身份） | `M1CoreSecurityE2eTest.kt.pending` (`:m0c-core`, 16)、`M1SendLedgerAndIdentityE2eTest.kt.pending` (`:agent`, 14)、`M1WeChatAndSmsE2eTest.kt.pending` (`:agent`, 14) |
| **`M2`** | Lane D1 (`M1`) | `F06–F09` / `F5–F8`（设备自愈、OCR、虚拟屏、胶囊、NIO 端口扫描） | `M2DeviceAndCapsuleE2eTest.kt.pending` (`:m0c-lib`, 38)、`M2PortScannerE2eTest.kt.pending` (`:agent`, 2) |
| **`M3`** | Lane B1 (`M1, M2`) | `F10–F13` / `F9–F11`（引擎单入口、SSE 防卡死、9 端口/W3） | `M3NetworkStallAndTimingE2eTest.kt.pending` (`:agent`, 25)、`M3MikaWiringAndGroundingE2eTest.kt.pending` (`:agent`, 15) |
| **`M4`** | Lane V1 (`M1`) | `F14–F15` / `F12`（通话 AEC、焦点/SCO、离线 ASR） | `M4VoiceAcousticsAndAsrE2eTest.kt.pending` (`:voice`, 10) |
| **`M5`** | Lane F1 (`M3`) | `F16–F19` / `F13–F15`（顶底去白条、浅色玻璃、Markdown、思考流） | 与 `M6` 统一收口于 `M6` 单标签模板 `M5M6UiAndSettingsE2eTest.kt.pending`（`--milestone M5` 兼容提示合并并返回 `exit 0`，避免 `--milestone M2/M5` 误拉起未就位接口或阻塞 CI 循环） |
| **`M6`** | Lane F2 (`M2..M5`) | `F20–F22` / `F13–F17`（UI 视觉/排版/交互、语音手势、新设置页、120Hz、瘦身/`NOTICE`） | `M5M6UiAndSettingsE2eTest.kt.pending` (`:appui`, 59) |

---

## 三、阶段 A 操作步骤（隔离期脚手架与离线自检）

阶段 A 在实现里程碑（M1..M6）尚未全部合入 `.wt/int2` 时执行，**严禁向 `src/test/` 释放引用未合入新符号的 `.kt` 文件，严禁修改生产源码、现有单测或任何 `build.gradle.kts`**。

1. **查看阶段 B 模板状态与路径映射（不改动工作区）**：
   ```bash
   bash loop/e2e-prod-1130/activate-stage-b.sh --status
   bash loop/e2e-prod-1130/activate-stage-b.sh --all --dry-run
   ```
2. **校验激活脚本语法与静态动效门禁**：
   ```bash
   bash -n loop/e2e-prod-1130/activate-stage-b.sh
   bash loop/tools/motion-audit.sh
   ```
3. **运行 `device/` 真机套件离线自检（无需连接手机）**：
   ```bash
   bash loop/e2e-prod-1130/device/test-suite-offline.sh
   ```
4. **验证现网基线单测不受污染**：
   ```bash
   ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew test --offline
   ```

---

## 四、阶段 B 操作步骤（激活、离线全量测试与真机回归）

当上游实现里程碑合入 `.wt/int2` 后，按增量或全量模式进入阶段 B。

### 4.1 激活并运行离线 E2E 单测

- **按单个或累计里程碑增量激活**（`--milestone Mk` 严格只激活 `Mk`；`--upto Mk` 累计激活 `M1..Mk`；注意 `--milestone M2` 会同步释放 `:m0c-lib` 的 `M2DeviceAndCapsuleE2eTest` 与 `:agent` 的 `M2PortScannerE2eTest`；`--milestone M5` 为兼容合并提示并返回 `exit 0`，M5+M6 统一在 `--milestone M6` 激活运行）：
  ```bash
  # 严格只激活 M1 (Lane B2) 的 3 份模板：
  bash loop/e2e-prod-1130/activate-stage-b.sh --milestone M1
  ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-core:test :agent:testDebugUnitTest --tests "*.e2e.*" --offline

  # 严格只激活 M2 (Lane D1) 的 2 份模板（:m0c-lib + :agent 的 M2PortScannerE2eTest）：
  bash loop/e2e-prod-1130/activate-stage-b.sh --milestone M2
  ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest --tests "*.e2e.*" --offline

  # M3 (Lane B1) 到位后，累计激活 M1..M3（7 份模板），或仅激活 M3（2 份模板）：
  bash loop/e2e-prod-1130/activate-stage-b.sh --upto M3
  ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest --tests "*.e2e.*" --offline

  # M5/M6 前端视觉与全量设置统一在 M6 激活运行（--milestone M5 输出合并提示并以 exit 0 兼容退出）：
  bash loop/e2e-prod-1130/activate-stage-b.sh --milestone M6
  ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:testDebugUnitTest --tests "*.e2e.*" --offline
  ```
- **全量激活全部 9 份模板并执行全量离线构建与单测**（`T4-01`）：
  ```bash
  bash loop/e2e-prod-1130/activate-stage-b.sh --all
  ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew test --tests "*.e2e.*" --offline
  ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew test assembleRelease -Pmiodo.unseeded --offline
  bash loop/tools/motion-audit.sh
  ```
- **如需安全回滚到阶段 A 隔离态**（与激活逻辑严格对称，仅删除本脚本释放到 `src/test/.../e2e/` 下的对应 `.kt` 文件，绝不误删同目录自定义 `.kt`）：
  ```bash
  bash loop/e2e-prod-1130/activate-stage-b.sh --clean --milestone M3
  bash loop/e2e-prod-1130/activate-stage-b.sh --clean --upto M3
  bash loop/e2e-prod-1130/activate-stage-b.sh --clean
  ```

### 4.2 连接 `vivo X200 Pro` 执行真机零干扰回归（`T4-02` ~ `T4-11`）

1. 确认真机连接且已解锁亮屏：
   ```bash
   adb -s 10AF3N0RRS003MT get-state
   ```
2. 执行 `vivo-e2e-suite.sh`（默认按 `scenarios.json` 依次执行 `S1`–`S6` 并输出至独立证据目录 `loop/evidence/e2e-prod-1130/<stamp>/`）：
   ```bash
   # 首轮带无损覆盖装包（S1 执行 adb install -r + rebind_a11y）
   bash loop/e2e-prod-1130/device/vivo-e2e-suite.sh \
     --serial 10AF3N0RRS003MT \
     --apk appui/build/outputs/apk/release/appui-release.apk
   ```
3. 核验聚合报告与抽帧图：
   - 查看 `loop/evidence/e2e-prod-1130/<stamp>/summary.json` 与 `summary.md`（兼容 `miodo.run-summary/1` 协议）。
   - 人工视觉核验 `S2-ui-visual-120hz/contact-sheet.jpg`（顶/底去白条、浅色玻璃对比度、`+` 菜单阴影）及 `S6-hotstart-deeplink/contact-sheet.jpg`（热启动切页）。

---

## 五、真机操作与安全合规红线（强制门禁）

1. **严禁 `pm clear`**：全流程仅使用 `adb install -r` 无损覆盖安装，完整保留无线调试配对、模型配置与历史会话；场景间仅通过 `KEYCODE_HOME` / `am start --ez skipWelcome true` 无损回首页。
2. **严禁真实外发消息或拨打电话**：所有真机任务仅允许只读浏览（系统设置、拼多多只读浏览）、本地安全取消（`VoiceHold` 左滑取消）或人工接管闭环，禁止向真实联系人发送微信/短信或外呼电话。
3. **任务运行期严禁调用 `uiautomator dump` 或 `phonedriver snapshot`**：避免抢占 `UiAutomation` 导致 OriginOS 强制杀死 `M0cService`。
4. **严禁触碰受禁文件与密钥**：严禁读取、打印或引用 `appui/seed-model.properties`、`local.properties`、`env.md`、`m0/out/`、`exam/` 或任何 API Key / Token；`chk_logcat.py` 对 6 位配对码/敏感凭据泄露执行零容忍扫描。
5. **`adb install -r` 后强制重绑无障碍**：装包后必须通过 `vivo-auto-record.sh` 的 `rebind_a11y` 重绑 `dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService` 并由 `chk_install.py` 校验 `Bound services` 与 `Crashed services:{}`。
6. **`vivo-auto-record.sh` 调用规范**：
   - `--tap-send` 严格传两参空格分隔（`--tap-send "$X" "$Y"`），禁止逗号拼写；
   - 单次录制严格 `<= 180s`，`S1`–`S6` 按独立子调用拆分；
   - 必须同时扫描 `logcat-raw.txt` 与 `logcat-filtered.txt`（避免纯 UI 场景 `logcat-filtered.txt` 为空漏报崩溃）。
7. **四态客观裁决**：`PASS` / `FAIL` / `BLOCKED` / `UNVERIFIED`。缺失 `contact-sheet.jpg`、未通过 `checkers/` 或需人工视觉确认未核验的场景绝不得标 `PASS`。
