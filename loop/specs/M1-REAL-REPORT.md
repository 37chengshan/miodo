# M1-REAL 报告（W2）

分支 `m1/real`（worktree `/tmp/pa-real`，从 `t10/integrate` 的 `8d94c11` 拉，**只读 integrate、不 push**）。
设备：emulator-5556（单开，宿主负载 ~10），**未 kill，已交还主控**（按你的要求省一次冷启动）。

---

## 0. 结论

1. **单 APK 真任务全流程跑通**：从喵办发 → 打开 M0 Inbox → 填写 → 审批 → 生物认证 → 发送。收件端 `sent.jsonl` 有记录。
2. **步骤不重复**（spec 第 3 项）：不靠肉眼，改由 `AgentLogic.stepListIsSane` 的**纯函数测试**锁住，且该函数原本是**恒真断言**（bug），已修。
3. **`auth_cancel` 与停止**：停止后 `topResumedActivity` 是 Inbox，**认证框不在了**（PASS）。
4. **后台进程状态**：任务进行中 `:inbox` 进程是 `*APP*` + `+47s`，主进程是 `Proc # 2: vis … (service)`——**没有被判 cached**，因此 spec 第 4 项不触发，无需 M1-fgs。
5. **结果通知没有出现**，并有确定原因（见 §4），交主控判断。

---

## 1. 环境与构建

```sh
cd /tmp/pa-real                       # worktree of t10/integrate @ 8d94c11
ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :appui:assembleDebug --offline
adb -s emulator-5556 install -r -t appui/build/outputs/apk/debug/appui-debug.apk
```

**只装一个 APK**：`pm list packages` 里 `dev.pocketagent.m0target` 与 `dev.pocketagent.m0c` 均为 `False`——
inbox 与 engine 都在 `:appui` 内部（A-fix3 的单 APK 合并生效）。

启动参数：`--ez skipWelcome true --ez fixedPlanner true`（`fake=false`，无网络）。

---

## 2. 真任务

```
capsule             True      (allowXY [819,1261] 由 e2e 事件给出，不靠猜坐标)
bio                 True      (BiometricPrompt 出现)
end                 True      (flow-end M1-send)
sent                [{'to': '测试收件人', 'body': 'Real-3', 'ts': 1795017209194, 'elapsedNanos': 1754812286752}]
```

journal 关键片段：

```json
{"stage":"intent","detail":{"kind":"tap","targetPkg":"dev.pocketagent.appui.proto","targetRef":"dev.pocketagent.appui.pr…
{"stage":"approval_requested","detail":{"approvalId":"ap-m1-e886e046-1","recipient":"测试收件人","body":"Real-One"…
{"stage":"completed","actionId":"M1-send-set-text-…","detail":{"reason":"non_sensitive"}}
```

截图：`/tmp/bcd/real-06-capsule.png`（审批卡：App/To/Message 都取用户设置，无写死文案）、
`/tmp/bcd/real-10-final.png`。

---

## 3. spec 四项逐条

| 项 | 结果 | 证据 |
|---|---|---|
| **① 后台结果通知** | **未出现** | `dumpsys notification --noredact` 里只有系统那条 `Serial console enabled`，没有我们包的通知。原因见 §4 |
| **② 喵办在 Inbox 前台时的进程状态** | **未被判 cached** | `:inbox` → `*APP* UID 10192 ProcessRecord{…:inbox}`（前台）；主进程 → `Proc # 2: vis F/ /BFGS …(service)`，**不是 cached** |
| **③ 任务卡步骤不重复** | **PASS（JVM 锁住）** | 见 §5：`stepListIsSane` 原本恒真，已修 + 5 个测试 |
| **④ 停止时认证框被取消** | **PASS** | 停止后 `topResumedActivity = inbox.InboxActivity`；`credential_gone: True`（无 Credential/ConfirmDevice 在前台） |

截图：`/tmp/bcd/real-07-bio.png`（认证期间）、`/tmp/bcd/real-11-notif.png`（通知栏为空）。

---

## 4. 结果通知：原因是 POST_NOTIFICATIONS 未授权（主控更正，已复验）

**主控的判断是对的，我原来的结论错了。** `dumpsys package` 显示：

```
android.permission.POST_NOTIFICATIONS: granted=false
```

Android 13+ 没有这个授权时，`nm.notify()` **不报错，通知直接消失**。我的脚本虽然有 `pm grant`，但它跑在
`pm clear` 之前，被随后的 clear 清掉了——所以每一次「成功用例」其实都在无授权状态下发通知。

授权后复验（integrate 尖端 `9e8ecb5`，单 APK）：

```sh
adb -s emulator-5556 shell pm grant dev.pocketagent.appui.proto android.permission.POST_NOTIFICATIONS
# granted=true
```

结果：

```
capsule:  True → bio: True → flow_end: True
sent:     [{'to': '测试收件人', 'body': 'Notif-Real', ...}]
top:      topResumedActivity = …inbox.InboxActivity      (MainActivity 已不可见)
notif:    NotificationRecord(pkg=dev.pocketagent.appui.proto id=3 … vis=PUBLIC)
          android.title=String (Done)
```

通知栏截图 `/tmp/bcd/real-12-notif-done.png`：**Miodo / Done / M0 Inbox**，与设计一致。

> 设计本身没错：`TaskNotifier.update()` 的 `if (!foreground)` 分支在 Inbox 前台、MainActivity 已 onStop 时
> 正确地走了「发结果」。`shownTask` 也确实在任务进行中被设上（否则 `notifyResult` 不会被调用）。

### 原（错误）结论留档

我先前写「全程前台所以不发」是错的：MainActivity 在 Inbox 起来时 `onStop`，`foreground` 已经是 false。
真正的闸门是权限。教训：**验证「通知没出现」时，第一步必须先看 `POST_NOTIFICATIONS` 与
`areNotificationsEnabled`，而不是先读业务分支**。

## 4.1 （旧）我曾写下的判断

`TaskNotifier.update()` 的发通知条件是 `if (!foreground) notifyResult(task)`。`foreground` 由
`MainActivity` 传给 `SessionHolder` 时决定（`SessionHolder.get` 用 `s.state.collect { n.update(it, foreground) }`）。
本次任务**全程在 App 前台**（Inbox 是 `*APP*`，主进程 `vis`），所以按当前设计**不会**发结果通知。

也就是说：这是一个**设计选择**（前台时不打扰），不是丢失。请主控确认是否要改成「任务结束时若 App 不可见才发」——
即把 `foreground` 换成真实可见性判断（`lifecycle.currentState.isAtLeast(STARTED)` 或 `ProcessLifecycleOwner`），
而不是调用方传的常量。**我没有改这个逻辑**（spec 明确说发现 cached 才提 M1-fgs，不许自己加）。

---

## 5. 顺带修掉的一个真 bug（JVM 可验证，已 commit）

`AgentLogic.stepListIsSane(steps, upcoming)` 的旧实现是：

```kotlin
steps.isNotEmpty() && steps.size + upcoming.size <= steps.size + upcoming.size &&  // ← 恒真
    steps.count { it.state == StepState.Current } <= 1
```

`a + b <= a + b` 永远成立，所以它对「6+5 重复」这个真实缺陷**完全无效**，且没有任何调用者或测试。

已改为：`steps` 与 `upcoming` 各自无重复、两者**无交集**、至多一个 `Current`。
新增 5 个测试（`AgentLogicTest`），其中一条就是设备上出现过的 6+5 场景。

变异验证：把实现退回恒等式 → `aStepInBothThePositionedListAndTheTailIsTheDuplicateTheDeviceShowed`
与 `aRepeatInsideOneListIsCaughtToo` 双双变红。

---

## 6. 踩到的坑（给后续跑 M1-REAL 的人）

1. **`uiautomator dump` 会关掉无障碍服务**（`accessibility_enabled` 变 0），而引擎正是靠这个服务驱动目标应用。
   任何一次 dump 都会让任务停在「引擎没有响应」。本报告的所有读取都改成读 `files/journal.jsonl` /
   `files/e2e.jsonl`（`run-as`），不碰 UiAutomation。
2. **`pm clear` 会清掉已保存的名字**，而首次启动的问题是「What should I call you?」，此时发出的**第一条消息会被当成名字**
   （AUDIT C8 的行为）。所以「清数据后直接发任务」必然失败——必须先把名字答掉。
3. **键盘弹出时发送按钮上移约 960px**（y 2253 → 1290），固定坐标会点到键盘。必须先 `keyevent 111` 收起。
4. **审批按钮坐标必须用 `ui-capsule` 事件里的 `allowXY`**（本次是 `[819,1261]`），猜坐标会得到 `auth_cancel`。
5. `assembleRelease` / `assembleDebug` 命中缓存时可能不重打资源（UI-SWEEP 也遇到过），必要时 `--rerun-tasks`。

---

## 7. 交还设备

5556 **未 kill**，按主控要求留给你做 UI 实测。当前状态：`appui-debug` 已装，无障碍服务可能处于关闭状态
（若要用，先 `settings put secure enabled_accessibility_services dev.pocketagent.appui.proto/dev.pocketagent.m0c.M0cService`
+ `accessibility_enabled 1`）。

脚本 `m0c/e2e/m1_real.py` 已随分支提交，但它上面 4 个坑里仍有 2 个未固化成自动重试（名字问答、服务重绑定），
需要时可以再收一轮。
