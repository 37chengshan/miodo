# VD-MB-S12 报告：S1/S2 设备层（虚拟屏）

分支 `vd/s12`（基于 `t10/integrate` `5697b70`）。工作区 `/tmp/w-s12`。
模拟器：`emulator-5556`（`pa-t5a-clean`，API 34），租约 `sh loop/tools/emu.sh lease 5556 s12`。

## Commit 列表

| Commit | 内容 |
|---|---|
| `4dc899a` | helper 行协议 + lease 生命周期（纯逻辑 + 测试） |
| `d779c42` | `LeaseVirtualDisplayDevice`：push/start/launch/close（fake shell 测试） |
| `b809979` | `AdbShellTransport`：基于配对 TLS 通道的真实 shell |
| `0035a8d` | `liveFrame` / `liveStream` 接线 + `LiveVideoChannel`（视频安全规则） |
| `526ed90` | `HostAdbInjection`：仅 debug 的 host adb 测试桥 |

S1 移植（pairing / AdbShell / MdnsAdbFinder / AdbPortScanner / LocalAdbEndpoints）与 helper
源码 + gradle dex 任务在更早的 `c89bd1f` / `ff3548f` / `f1453e7`（已在 integrate 历史里）。

## 测试

`ANDROID_HOME=~/Library/Android/sdk ./gradlew :agent:testDebugUnitTest :m0c-core:test --offline`

| 套件 | 数量 | 结果 |
|---|---:|---|
| `LocalAdbEndpointsTest`（S1 端点验证） | 8 | PASS |
| `HelperProtocolTest` | 8 | PASS |
| `LeaseLifecycleTest` | 9 | PASS |
| `LeaseVirtualDisplayDeviceTest` | 11 | PASS |
| `LiveVideoChannelTest` | 9 | PASS |
| `HostAdbInjectionTest` | 4 | PASS |
| **S12 合计** | **49** | **0 fail** |

全仓（`m0c-core` + `agent`）合计 **571** 测试，0 失败；`appui` debug 与 release 均构建成功。

## 变异（各自变红）

| 变异 | 变红的测试 |
|---|---|
| `LocalAdbEndpoints.trustManager` 信任任意证书（上游行为） | `aCertificateIsNotTrustedBeforeAnyPairingPinnedOne`、`thePinnedCertificateIsAcceptedAndAnyOtherIsRefused` |
| loopback 地址单独当作已认证（不再要求 pin） | `aLoopbackPeerStillNeedsAnAnchor` |
| `beginClose()` 不检查终态（close 不再幂等） | 4 个 lease 测试（exactly-once、stale、never-ready、failed-start） |
| `onHelperExit()` 不作废 lease | `aHelperExitInvalidatesTheLeaseImmediately`、`aCloseAfterTheHelperDiedDoesNotReleaseAgain` |
| `liveLease()` 只比 display id（丢掉 lease id） | `aStaleLeaseCannotCloseOrLaunchOnANewerDisplay` |
| `LiveVideoChannel` 忽略 `stopped`（offer 与 attach） | 2 个（含「结果卡之后的迟到帧」） |

## 模拟器证据

路径 `loop/specs/vd-s12/`：
- `vd-settings-frame.png`（148,947 B，1080x2400）— helper 从虚拟屏抓到的 Settings 静止帧。

实测流程（`/tmp/vd-live.py`，保持 helper stdin 打开，等价于 App 的长驻 shell）：

```
SENTINEL BEFORE: topResumedActivity=NexusLauncherActivity t280
CREATE:          OK display=4 size=1080x2400
LAUNCH:          am start --display 4 -n com.android.settings/.Settings → Starting
WINDOW:          ActivityRecord{... com.android.settings/.Settings t281}
FRAME:           FRAME /data/local/tmp/pa/live.png 1080x2400
SENTINEL AFTER:  topResumedActivity=NexusLauncherActivity t280   ← 主屏未被占用
STOP:            RELEASED
DISPLAYS AFTER:  mDisplayId=0                                    ← 虚拟屏已释放
```

**关屏行为（spec 要求记录）**：虚拟屏释放后，原本在 VD 上的 Settings 任务被系统放回主屏
（`topResumedActivity` 从 launcher 变成 Settings）。这属于 `VirtualOnly` 验收要覆盖的
「关屏时 App 是否会被自动放回主屏」——是的，会被放回。`LeaseVirtualDisplayDevice` 本身不
清理这个任务，交给调用方（S2 契约只到 lease）。

## 发现与偏离

1. **FIFO 不可用**：`mkfifo` 在 shell 用户的 SELinux 域下被拒（`Permission denied`），
   所以 helper 的 stdin/stdout 用一条长驻 `shell:` 流承载（`AdbShell.openShell`），而不是
   FIFO 重定向。`AdbShellTransport` 已按这个实现。
2. **helper 必须保持 stdin 打开**：stdin 关闭会让 helper 立刻 `RELEASED` 并释放 display
   （第一次验收脚本就是这么"失败"的）。这也是 App 端必须用长驻会话、不能用一次性 exec 的原因。
3. **无预编译 jar**：`buildHelperDex` 用 javac(`--release 8`) + d8(`--min-api 29`) 从
   `m0c-lib/src/main/helper` 生成 `assets/pa-helper.jar`（8,009 B），APK 内已验证存在。
4. **helper 的 launch 路径已删**：与 spike 一致，`am start --display` 由 App 侧发起，helper
   只负责建屏、出帧、出流。

## 未解决

- **60fps H.264 解码侧**：`LiveVideoChannel` 已实现并测试（无 surface 不解码、只喂最新 surface、
  detach 释放引用、stop 终态、fps 不超过编码器实际值），但**实际 MediaCodec 解码器绑定**与
  「≥50fps 持续 10 秒 / 切 30 后 ≤32」的设备实测不在本分支。
- **H.264 直播编码未在设备上验证**：helper 侧 `stream` 已实现（MediaCodec surface 输入、
  `KEY_FRAME_RATE`/`KEY_MAX_FPS_TO_ENCODER`/`KEY_LOW_LATENCY`、每帧 13 字节头），App 侧
  `LiveStream` 合同（`attach/detach/setFps`）已在 integrate，但**解码到 Surface 的实现不在本
  分支范围内**（UI 提供的 `LiveStream` 由 UI 分支持有）。因此「60fps ≥50 持续 10 秒 / 切 30
  ≤32」的验收门槛**未测**，只有协议与 fps 上限计算的单测。
- **真机（API 37 / vivo）未验**：与 v1 一致，等 tt 在场做 M-C。
- **`LocalAdbEndpoints` 的残余风险**（已在 KDoc 写明）：证明的是「对端持有哪个证书」，不是
  「哪个进程在服务」。另一个 App 复制证书后自建 loopback 监听仍可通过；要堵住需要平台提供
  loopback socket 的 owning uid，App 无 root 拿不到。不能接受这个残余风险的调用方应继续用
  host adb。
- **`moveTask` 未实现**：v1 把接管/迁移留给 S2 之上的显式 owner 动作，本层直接 `Refused`。
