# M12A 报告：猫猫帧缓存、实时画面 detach、测量钩子（非 UI）

工作区 `/tmp/pa-m12a`，分支 `wa/m12a-perf`。任务说明给的基线是 `3d52d37`（worktree 实际所在），spec 通用规则里写的
`5bfd51d` 是更早的 integrate；本分支没有切换/合并，按 worktree 的 `3d52d37` 为准。只做 spec 的非 UI 部分：没有改任何
Compose / 动画 / 帧率选项 / 素材，`Mascot.kt` 一行未动（见 §5 的接线行）。

## 1. 改了哪些文件

| 文件 | 改了什么 |
|---|---|
| `appui/src/main/java/dev/pocketagent/appui/mascot/MascotFrameCache.kt`（新，非 Compose） | `MascotFrameCache.get/prefetch/trim/clear`：按 `targetPx` 解码（bounds → 2 的幂 `inSampleSize` → 精确缩放）、8 MiB 默认字节上限（构造可调）、LRU、线程安全、计数；`MascotFrameSource` + `AssetMascotFrameSource`；`MascotDecoder`（非 Compose 适配）；`MascotFrames.of/trim/tierFor` |
| `m0c-lib/src/main/java/dev/pocketagent/m0c/display/LiveVideoChannel.kt` | 一个 latest-only pending 槽 + `pump()`；detach/stop 清空 pending、立即释放 codec 并记录延迟；`Stats(offered/decoded/dropped/pending/releaseDelayMs)`；注入单调时钟 |
| `m0c-lib/src/main/java/dev/pocketagent/m0c/display/LeaseVirtualDisplayDevice.kt` | `lastFramePollCount` / `totalFramePolls`；`frame-ok`/`frame-refused` 日志带上 `polls=` |
| `agent/src/test/java/dev/pocketagent/agent/display/LiveVideoChannelTest.kt` | 原有 9 条 + 3 条 M12a oracle（共 12）；FakeDecoder 记首个字节以分辨帧 |
| `appui/src/test/java/dev/pocketagent/appui/mascot/MascotFrameCacheTest.kt`（新，Robolectric） | 6 条：字节上限、同 key 只解一次、按目标尺寸解码、prefetch、trim 不 recycle 已显示帧、clear |

## 2. 帧缓存（MascotFrameCache）

- **按 targetPx 解码**：先 `inJustDecodeBounds`（不分配），再按“最长边 ≥ targetPx”的 2 的幂 `inSampleSize` 解码，最后精确缩放到
  `targetPx`（最长边）。**从不放大**：target 大于素材时返回素材尺寸，不为不存在的像素花内存。
- **key = assetPath + frameIndex + targetPx**；`MascotFrames.tierFor(px)` 把实测像素归到 64/128/256/512 四档，避免亚像素变化
  让 cache key 爆炸（key 里带 px，不稳的调用方会自己毁掉命中率）。
- **字节上限**：默认 8 MiB，构造参数可调；`bytes` 用 `Bitmap.allocationByteCount`（ARGB_8888 = w×h×4）累加；`LinkedHashMap(accessOrder=true)`
  按 LRU 淘汰，每次 put 后循环直到 ≤ 预算。
- **不 recycle 被淘汰的帧**：淘汰只从 map 移除，Bitmap 交给 GC——它可能还在 composable 里显示一到两帧。唯一会 `recycle` 的是
  “解码出来又被缩放替换”的中间 bitmap，它从未离开过缓存。
- **线程安全**：所有公开方法 `synchronized`（含解码），同一 key 的并发 get 只会解码一次；解码发生在调用方的后台线程。锁覆盖解码
  是刻意的：播放器一次只播一帧，串行化比“同帧解两次”便宜。
- **trim**：`ComponentCallbacks2` 的档位接线：UI hidden / complete → 清空；background → 1/4；running critical → 1/8；running low → 1/4；
  running moderate → 1/2。全部只丢缓存，不 recycle。
- **计数**：`stats()` 给 `gets/hits/decodes/bytesDecoded/evictions/currentBytes/entries` 和 `decodeRatio`；主控可做前后对比。

## 3. LiveVideoChannel（实时画面）

- **老行为保留**：有 surface、decoder 接受时，`offer` 仍然同步 fed；fps/attach/detach/stop 语义不变。
- **latest-only**：decoder 拒绝（输入缓冲已满）时，不再把这一帧丢掉，而是放进**唯一一个** pending 槽；下一次 `offer` 用新帧替换它
  （旧的计入 dropped），`pump()` 在 decoder 就绪后只重试最新这一帧。没有队列，因此不会回放旧画面。
- **detach**：`currentSurface` 置空、`configuredFor` 置空、**pending 清空**、立即释放 codec；之后 `offer` 直接丢帧，不会重新配置旧
  surface、不会保留旧帧。
- **stop**：terminal 不变；清 pending、立即释放 codec；记录 `releaseDelayMs`（释放调用耗时，≤2 s 预算；本实现为 0）。
- **计数**：`Stats(offered, decoded, dropped, pending, releaseDelayMs)`，原子计数；没有屏幕内容。
  - `offered`：交给 channel 的每一次 `offer` 调用（含空帧/无 surface/stopped 的调用）；
  - `decoded`：decoder 真正接收的 feed 次数（立即 feed 或 `pump()` 重试成功，一帧只算一次）；
  - `dropped`：既没解码也没留在 pending 的帧（空帧、无 surface、被新帧替换、detach/stop 清掉）；
  - `pending`：0 或 1；`releaseDelayMs` 是最后一次 detach/stop 的释放调用耗时。
- **时钟**：`nowMillis` 默认 `System.nanoTime()/1_000_000`（JVM 可测、Android 单调），测试可注入。

## 4. 测量钩子（主控做前后对比）

| 钩子 | 读什么 |
|---|---|
| `MascotFrames.of(ctx).stats()` / `MascotFrameCache.stats()` | 解码次数、`bytesDecoded`（原先 24 MiB/s 的来源）、命中、淘汰、当前字节/条目 |
| `LiveVideoChannel.stats()` | offered / decoded / dropped / pending / 释放延迟 |
| `LeaseVirtualDisplayDevice.lastFramePollCount`、`totalFramePolls` | 一次截帧等待的 `stat` 轮询数、累计数；`frame-ok`/`frame-refused` 日志也带 `polls=` |

都只有计数，不记屏幕内容、不新增 secret。

## 5. UI 该接哪一行（主控接线，非 Compose worker）

`Mascot.kt`（`appui/src/main/java/dev/pocketagent/appui/mascot/Mascot.kt`）：

- 第 45–46 行是现状的全尺寸解码 `ClipCache.decode(ctx, c, i)`（`BitmapFactory.decodeStream(...)`）。
- 第 72 行 `frame = withContext(Dispatchers.Default) { ClipCache.decode(ctx, c, 0) }` → 改为
  `MascotFrames.of(ctx).frame(c.dir, 0, MascotFrames.tierFor(targetPx))`。
- 第 85 行每帧同理：`MascotFrames.of(ctx).frame(c.dir, target, MascotFrames.tierFor(targetPx))`。
- `targetPx` 取这个 `Mascot` 实际占用的像素（全尺寸约 512，抽屉小头像约 128），再过 `tierFor` 归到固定档。
- 想按计划“给下一帧有限预解码”：显示第 i 帧后调 `MascotFrames.of(ctx).prefetch(c.dir, next, tier)`。
- `onTrimMemory` 接入：`MainActivity`（或 Application）当前没有 `onTrimMemory` override；加
  `override fun onTrimMemory(level: Int) { MascotFrames.trim(this, level); super.onTrimMemory(level) }`。
- 保留 `ClipCache` 的帧名/fps/loop 逻辑；只换 bitmap 的取法，视觉、帧率、减少动态效果都不变。

## 6. 测试与退出码

新增 oracle：

| 测试 | 覆盖 |
|---|---|
| `MascotFrameCacheTest.sameKeyDecodesOnce` | 两次同 key get 返回同一 `ImageBitmap`，`decodes=1`，第二次不 open 素材 |
| `MascotFrameCacheTest.decodesAtTargetSizeNotFullSize` | 512×512 素材按 128 解码，`bytesDecoded ≤ 128×128×4`（远小于全尺寸） |
| `MascotFrameCacheTest.cacheIsByteBoundedAcrossSceneChanges` | 3 场景 × 5 帧、预算 200 KB（每帧 64 KB），每次 get 后 `currentBytes ≤ 200 KB`、`entries ≤ 3`、最终有淘汰 |
| `LiveVideoChannelTest.detachedSurfaceHasNoFeed` | detach 后 offer 不 fed、pending=0；新 surface 只画自己的帧 |
| `LiveVideoChannelTest.stopReleasesDecoderWithinBudget` | stop 释放一次、`releaseDelayMs ∈ [0, 2000]`；stop 后 offer 不 fed；迟到的 detach 不重复释放 |
| `LiveVideoChannelTest.onlyLatestFrameIsKept` | decoder 不就绪时三帧只留一帧（pending=1、dropped=2），pump 只喂第 3 帧 |

定向（退出码）：

- `:appui:testDebugUnitTest --tests dev.pocketagent.appui.mascot.MascotFrameCacheTest` → **EXIT=0**（6 tests）
- `:agent:testDebugUnitTest --tests dev.pocketagent.agent.display.LiveVideoChannelTest` → **EXIT=0**（12 tests）
- `:agent:testDebugUnitTest --tests dev.pocketagent.agent.display.LeaseVirtualDisplayDeviceTest` → **EXIT=0**（13 tests）
- 模块全量：`:agent:testDebugUnitTest` → **EXIT=0**（**877 tests / 0 failures**）；`:appui:testDebugUnitTest` → **EXIT=0**
  （**382 tests / 0 failures**，含新增的 6 条）

### 6.1 变异

| 变异 | 红（退出码） | 改回后绿（退出码） |
|---|---|---|
| ① `MascotFrameCache.get` 里不再 `evictDownTo(maxBytes)` | `MascotFrameCacheTest` 6 tests, 1 failed（`cacheIsByteBoundedAcrossSceneChanges`），**EXIT=1** | **EXIT=0** |
| ② `LiveVideoChannel.detach` 不清 `currentSurface`（detach 后仍能 feed） | `LiveVideoChannelTest` 12 tests, 2 failed（`detachedSurfaceHasNoFeed` 和 `detachingTheLiveSurfaceStopsPaintingIntoIt`），**EXIT=1** | **EXIT=0** |

### 6.2 四模块全量

`bash loop/tools/heavy.sh M12A`，一条 Gradle 命令带四个 `--rerun-tasks`：

`:m0c-core:test :m0c-lib:testDebugUnitTest :agent:testDebugUnitTest :appui:testDebugUnitTest` →
**FOUR_EXIT=0**，**2060 tests / 0 failures / 0 errors**（m0c-core 609、m0c-lib 192、agent 877、appui 382）。

## 7. 没做完 / 不确定

1. **Mascot.kt 没有改**：解码在 `@Composable` 的 `LaunchedEffect` 内，按 spec 的兜底规则只给类 + `MascotDecoder`/`MascotFrames`
   适配，主控按 §5 接两行；本次没有接，所以真机上“解 70% 少、隐藏后 0 解码”的收益要接完才拿得到。
2. **LiveVideoChannel 在本快照里没有生产构造/喂帧路径**（只有测试和 `DeviceLiveStream` 适配）；latest-only/pump 是给将来的
   stream reader 的契约，`pump()` 需要被喂帧循环驱动，代码里目前没人调用它。oracle 证明的是契约本身。
3. **没有真机/模拟器**（spec 只要 L0/L1）：`inSampleSize` 解码和字节统计在 Robolectric 上验证，真机上的实际分配/帧率收益需要
   主控的 A/B（§4 的计数器）。
4. 截帧轮询计数是 `stat` 次数，不是等待次数；`lastFramePollCount` 每次 capture 覆盖，累计值在 `totalFramePolls`。
5. `MascotFrames` 是进程级单例；测试直接测 cache，不测单例的生命周期。
6. 未改：帧率选项、素材、动画、减少动态效果、任何 Compose UI。
