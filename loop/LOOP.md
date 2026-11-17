# pocket-agent 自动开发 loop 协议（v2，2026-11-17 晚；v1 是 2026-11-16）

每次被唤醒（`/loop` 定时醒来，或 Orca 的 worker 消息）都**从这里开始**：读本文件 → `backlog.md` → `progress.md` 末尾 → 先处理收件（`orca orchestration check --run <run>`）→ 推进 → 把状态写回文件 → 决定下一次什么时候醒。

## 角色
| 角色 | 谁 | 做什么 |
|---|---|---|
| 主控 | Claude（本会话） | 规划、写 spec 和 oracle（期望结果、测试用例）、**UI（Compose，按 `/ui-37-design` skill 的流程做）**、亲自验收、commit、维护 backlog |
| 执行 | omp worker，模型 `opencodex/commandcode/deepseek-deepseek-v4.1-flash` | 照 spec 写代码、跑测试。**最多 5 个持久会话（含 Codex）**，派活时加 `--keep-open`，之后用 `orchestration send` 复用，不新开 |
| 交叉审查 | OCR（open-code-review，`ocr review --audience agent --concurrency 2 --timeout 30 -b ...`；tt 2026-11-17 定，替代 Codex） | 主控每次按改动面和风险自己规划开几路并行审查（按模块/风险切片，各跑一路），结果写 `--output` 文件读全，再对源码核实 |
| 顾问 | `advisor()` 工具 | 技术上的疑问和判断都问它，**不问 tt，也不开子代理** |
| 人 | tt | **只在这些时候叫**：需要真机、对外动作（push、发布、花钱）、真实账号或不可逆操作（Safety Go 之前一律不做）、隐私数据外发 |

## 每个任务的流程
1. 主控写 spec。能定 oracle 的就先定，**oracle 由主控持有，worker 只读**。
2. 派给 omp worker（复用空闲会话）。
3. worker 交付后，主控**亲自重跑**测试；必要时做变异测试，证明测试真能抓出毛病。
4. 到里程碑门槛时用 OCR 审：先定切片和路数，每路 `-b` 写清要什么、想达成什么、已知取舍、重点看哪里。
   - **路径白名单**：`m0/llm/jvm/**`、`cases.json`、`m0/llm/fixtures/**`、`**/NOTES.md`、`loop/**`、PLAN 摘要。
   - **禁读**：`m0/out/`（真机截图和界面树）、`m0/llm/results/`、`local.properties`。
5. 客观问题交给同一个 worker 修，修完复审。判断类的分歧问 advisor。最多 5 轮，不收敛再上报 tt。
6. 验收通过：更新 backlog，在 progress 里记一行（证据、commit），然后接下一项。

## 环境（v2）
- **模拟器一律用硬件 GPU**：`loop/tools/emu.sh up <port> <avd>`，即 `-gpu host -no-snapshot` 冷启动，开机后自动用 PIN 1234 解锁并清掉 PIN。
  - 2026-11-17 实测：swiftshader 5 秒 28 帧、帧耗时中位数 350ms；host GPU 5 秒 293 帧、25ms。
  - `run_e2e.py` 也已经改成 host。swiftshader 下的旧计时结论一律作废。
- **租约**：碰模拟器之前先 `emu.sh lease <port> <who>`，用完 `release`；`emu.sh who` 查谁在用。端口分配：5560 归主控；5554、5556 归 worker 和 E2E。
- 模拟器 gfxinfo 只当**相对**回归预算（对比记录下来的基线），不能代替 120Hz 真机的结论。
- 模拟器非正常关机会让 e2e.jsonl 里出现 NUL 行，处理方法：`am force-stop dev.pocketagent.m0c` 后 `run-as … rm files/e2e.jsonl`。
- 判断构建是否成功**只看退出码**，不靠 grep 输出。

## UI 验收分层（v2）
| 层 | 内容 | 谁跑 | 要不要模拟器 |
|---|---|---|---|
| L0 | 编译 + 单测（core、agent、voice） | worker 自测，主控复跑 | 不要 |
| L1 | **语义门**（Robolectric + createComposeRule）：每屏遍历语义树，可点区域小于 48dp 就挂；回归测试锁住已知缺陷，比如抽屉点击、输入框边缘能否聚焦、快捷句不覆盖草稿 | worker 自测，主控复跑 | 不要 |
| L2 | **截图矩阵**：`--ez fake true --es step N --es page …` × 亮/暗 × 中/英 × 1 倍/2 倍字号，拼成一张联系表，主控逐张看 | 主控 | 要（5560） |
| L3 | 动效录屏（screenrecord 后用 ffmpeg 抽帧拼图）+ gfxinfo 和基线对比 | 主控 | 要（5560） |
| L4 | 真机清单（tt 在场时） | tt + 主控 | 真机 |
UI 改动 = L0 + L1 + L2 必过；动效改动再加 L3。小 UI 改动不做 OCR。
- L2 前后对比要在**同一套本地素材**下做：mascot 素材在 `appui/src/main/assets`（git 忽略），新 worktree 先从 pocket-agent-int 复制过来，否则头像会变空、误判回归。
- 有持续动画的状态（工作中流光、mesh、跑马灯）单张截图分不清「相位不同」和「外观变了」：前后各连拍 ≥6 张、裁同一区域并排看（2026-11-17 用这招抓到 AUDIT-E 的流光铺满回归）。
- 刚装的 debug 包首次冷启动可达 15 秒：拍矩阵前先 `cmd package compile -m speed -f`；shots.sh 已对白屏小图自动重拍；切主题后的第一张仍可能是过渡帧，异常格先单独重拍再下结论。

## 密钥卫生（v2）
- tt 给的 DeepSeek key 放在仓库外面。它的路径和内容**永远不进** spec、brief、OCR 的 `-b`、测试夹具或任何 commit。
- 只能在运行时通过设置页或 debug intent 送进模拟器，不能放进 BuildConfig。
- 每次用 key 做真实调用（ASR、真任务）都在 progress 里记一行。
- P0-push 的隐私扫描要加一条 `rg 'sk-[0-9a-f]{32}'`。

## 不停转规则
- 结束一轮之前，必须满足以下三者之一：有 worker 在跑；真机清单已经推送给 tt；backlog 空了。
- 没有在跑的事，就从 backlog 里挑一个依赖已满足、`needs_device=no` 的任务接着做。
- 新会话醒来先 `orca orchestration run-use --id run_b96916f5d8d4`（不然 worker-start 会报 consumer_fenced）。worker 的终端已经退出的话，用 `worker-start --task <id> --retry-of <dispatch> --agent omp --model … --keep-open` 重开；dispatch 还开着就用 `send --to dispatch:<id>` 发新活。
- 只剩真机任务时，把它们写成能照着做的一批清单，用 `PushNotification` 叫 tt **一次**，然后长间隔休眠。

## 故障处理
- worker 报 escalation，`stopReason=errored`，并且是 provider 断流（"stream stalled" / "provider failed"）：多半是 Mac 合盖睡眠或网络断了。先查 `worker-list` 的 liveness；还停着，就 `send` 一句「继续上次的任务，从断点接着做」，不算故障、不重派。同一个 worker 连续 3 次断流，再按 AGENTS.md 的 OCX 排障步骤诊断。

## 安全与隐私
- 只用模拟器；真机（`10AF3N0RRS003MT`）只在 tt 在场时操作。**每次用真机前先查**：`adb devices` 能看到手机、`dumpsys package dev.pocketagent.m0host` 里 User 0 是 installed=true、服务开关已开（银行 App 会逼 tt 关掉 USB 调试或删掉 m0host，见 R18）。
- `esp32-phone-agent/exam/` 永远不碰。worker 在 esp32 的工作区里只能通过绝对路径改 pocket-agent。
- 截图、界面树、账号昵称不外发，不进 commit（`m0/out/` 已经在 gitignore 里）。
- commit：在本地 `loop/*` 分支上做（tt 2026-11-16 已授权）。**大提交**（里程碑收尾，并且 OCR 审完）推到 GitHub 公开仓库 `37chengshan/pocket-agent`；第一次推之前建仓库。推之前必须扫一遍隐私：跑 `rg` 查昵称、联系人、Wi-Fi 名，确认 `m0/out` 没被跟踪，也没有 key；查 `git log --format=%ae`，作者邮箱必须是 GitHub 的 noreply 地址（目前已经是）。
- 不发布、不花钱、不改第三方资源。

## 会话登记（在这里续写，别新开）
见 `backlog.md` 顶部的 Sessions 表。
