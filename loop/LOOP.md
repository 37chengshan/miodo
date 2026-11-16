# pocket-agent 自动开发 loop 协议（v1，2026-11-16）

每次被唤醒（`/loop` 定时醒来，或 Orca 的 worker 消息）都**从这里开始**：读本文件 → `backlog.md` → `progress.md` 末尾 → 先处理收件（`orca orchestration check --run <run>`）→ 推进 → 把状态写回文件 → 决定下一次什么时候醒。

## 角色
| 角色 | 谁 | 做什么 |
|---|---|---|
| 主控 | Claude（本会话） | 规划、写 spec 和 oracle（期望结果、测试用例）、**UI（Compose，按 `/ui-37-design` skill 的流程做）**、亲自验收、commit、维护 backlog |
| 执行 | omp worker，模型 `opencodex/commandcode/deepseek-deepseek-v4.1-flash` | 照 spec 写代码、跑测试。**最多 5 个持久会话（含 Codex）**，派活时加 `--keep-open`，之后用 `orchestration send` 复用，不新开 |
| 交叉审查 | Codex `gpt-6.1-sol` xhigh（Orca `--agent codex`，一个持久会话） | 只读审查，不改文件；按里程碑门槛审，不是每轮都审 |
| 顾问 | `advisor()` 工具 | 技术上的疑问和判断都问它，**不问 tt，也不开子代理** |
| 人 | tt | **只在这些时候叫**：需要真机、对外动作（push、发布、花钱）、真实账号或不可逆操作（Safety Go 之前一律不做）、隐私数据外发 |

## 每个任务的流程
1. 主控写 spec。能定 oracle 的就先定，**oracle 由主控持有，worker 只读**。
2. 派给 omp worker（复用空闲会话）。
3. worker 交付后，主控**亲自重跑**测试；必要时做变异测试，证明测试真能抓出毛病。
4. 到里程碑门槛时交给 Codex 审，brief 写四要素：要什么、想达成什么、已知取舍、重点看哪里。
   - **路径白名单**：`m0/llm/jvm/**`、`cases.json`、`m0/llm/fixtures/**`、`**/NOTES.md`、`loop/**`、PLAN 摘要。
   - **禁读**：`m0/out/`（真机截图和界面树）、`m0/llm/results/`、`local.properties`。
5. 客观问题交给同一个 worker 修，修完复审。判断类的分歧问 advisor。最多 5 轮，不收敛再上报 tt。
6. 验收通过：更新 backlog，在 progress 里记一行（证据、commit），然后接下一项。

## 不停转规则
- 结束一轮之前，必须满足以下三者之一：有 worker 在跑；真机清单已经推送给 tt；backlog 空了。
- 没有在跑的事，就从 backlog 里挑一个依赖已满足、`needs_device=no` 的任务接着做。
- 只剩真机任务时，把它们写成能照着做的一批清单，用 `PushNotification` 叫 tt **一次**，然后长间隔休眠。

## 故障处理
- worker 报 escalation，`stopReason=errored`，并且是 provider 断流（"stream stalled" / "provider failed"）：多半是 Mac 合盖睡眠或网络断了。先查 `worker-list` 的 liveness；还停着，就 `send` 一句「继续上次的任务，从断点接着做」，不算故障、不重派。同一个 worker 连续 3 次断流，再按 AGENTS.md 的 OCX 排障步骤诊断。

## 安全与隐私
- 只用模拟器；真机（`10AF3N0RRS003MT`）只在 tt 在场时操作。**每次用真机前先查**：`adb devices` 能看到手机、`dumpsys package dev.pocketagent.m0host` 里 User 0 是 installed=true、服务开关已开（银行 App 会逼 tt 关掉 USB 调试或删掉 m0host，见 R18）。
- `esp32-phone-agent/exam/` 永远不碰。worker 在 esp32 的工作区里只能通过绝对路径改 pocket-agent。
- 截图、界面树、账号昵称不外发，不进 commit（`m0/out/` 已经在 gitignore 里）。
- commit：在本地 `loop/*` 分支上做（tt 2026-11-16 已授权）。**大提交**（里程碑收尾，并且 Codex 审完）推到 GitHub 公开仓库 `37chengshan/pocket-agent`；第一次推之前建仓库。推之前必须扫一遍隐私：跑 `rg` 查昵称、联系人、Wi-Fi 名，确认 `m0/out` 没被跟踪，也没有 key；查 `git log --format=%ae`，作者邮箱必须是 GitHub 的 noreply 地址（目前已经是）。
- 不发布、不花钱、不改第三方资源。

## 会话登记（在这里续写，别新开）
见 `backlog.md` 顶部的 Sessions 表。
