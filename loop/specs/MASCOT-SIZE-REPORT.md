# MASCOT-SIZE：Android 播放「RGB+alpha 上下拼接 MP4」的开源实现

体积结论（H.264 拼合，约 1.5 KB/帧，视频路线）已由主控实测，本报告不再重复推导。
下面只回答一件事：**这个视频在 Android 上用什么播**。

所有 star / 最近 commit 用 GitHub API 于 2026-11-23 拉取；APK 增量在本机实测（见 §4）。

## 1. 结论

| | 推荐 | 理由 |
|---|---|---|
| 首选 | **Media3 1.11.1 + 自写 `GlEffect` 重组 shader** | Apache-2.0、维护活跃、`TextureView` 输出天然支持 Compose `AndroidView`；库体积实测 **+1.0 MB**；循环、一次性结束回调、多实例都是官方 API |
| 次选 | **alpha-movie（`AlphaMovieView`）**，用 `tech.bam.alpha-movie:alpha-movie:1.4.2` | 体积 **+49.7 KB**、开箱即用、自带 `TextureView` + 拼接 shader 骨架；**注意它的打包格式是左右拼接**（我们的素材要相应改打包方向或换 shader）；2021 年后停更、`MediaPlayer`（非 ExoPlayer） |
| 只抄代码 | **LucaL1fe/react-native-transparent-video-player 的 `TransparentVideoRenderer.kt`** | MIT，**和我们完全一样的上 RGB / 下 alpha、预乘 RGB** shader，且已处理 16 行对齐坑；但它是 RN 模块，不能直接当 Android 依赖 |
| 不用 | ByteDance AlphaPlayer | 已归档（2022-01），且素材布局是「左 alpha / 右 RGB」，与我们的上下拼接不一致，要改 shader |

## 2. 开源实现表

| repo | star | 最近 commit | License | 能否直接用 | 播放器 / 视图 | Compose | 循环 | 一次性播完回调 | 同屏多实例 | APK 增量 |
|---|---|---|---|---|---|---|---|---|---|---|
| [`androidx/media`](https://github.com/androidx/media)（Media3 1.11.1） | 3091 | 2026-09-08 | Apache-2.0 | **能**，需自写 `GlEffect` | `ExoPlayer` + `TextureView`/`SurfaceView`，`setVideoEffects(List<Effect>)`（`@UnstableApi`） | `AndroidView { TextureView(ctx) }`，`player.setVideoTextureView(v)`（`v.isOpaque=false`） | `REPEAT_MODE_ONE`；要按剪辑的循环窗口无缝循环就用 `ClippingMediaSource` 裁 `[start,end]` 再叠 `REPEAT_MODE_ONE` | `Player.Listener.onPlaybackStateChanged(STATE_ENDED)` → `pause()` 停在尾帧 | 每个实例一个 `ExoPlayer`（各占 1 个 MediaCodec 解码器）；4–6 个可接受，低端机要数解码器配额 | **实测 +1.01 MB**（R8 可达代码）；`-keep androidx.media3.**` 全保留时 +2.93 MB |
| [`YouNow/alpha-movie`](https://github.com/YouNow/alpha-movie)（`io.github.nopol10:alpha-movie:1.3.7`） | 0（fork；上游 `pavelsiamak/alpha-movie` 153） | 2021-05-31 | Apache-2.0 | **能**，改 shader 即可 | `MediaPlayer` + 自带 `GLTextureView`（`TextureView` 子类） | `AndroidView { AlphaMovieView(ctx, null) }` | `setLooping(true)` + **`setLoopStartMs/EndMs(long)`**（正好对上剪辑的循环窗口） | `setOnVideoEndedListener { }` | 每个实例一套 `MediaPlayer` + GL 线程；可行但重（无共享） | **实测 +49 KB**（全量 keep；`com.alphamovie.lib.**` 在 release dex 里有 37 处符号） |
| [`bamlab/alpha-movie`](https://github.com/bamlab/alpha-movie)（`tech.bam.alpha-movie:alpha-movie:1.4.2`） | 1 | 2021-07-05 | Apache-2.0 | **能**，是上面那个的维护分支 | 同上（包名仍 `com.alphamovie.lib`） | 同上 | 同上 | 同上 | 同上 | **+49 KB 量级**（AAR 42.9 KB vs 43.3 KB）；manifest 的 `allowBackup=false`，**不需要** `tools:replace` |
| [`LucaL1fe/react-native-transparent-video-player`](https://github.com/LucaL1fe/react-native-transparent-video-player) | 2 | 2026-07-19 | MIT | **不能直接依赖**（Expo 模块），但 `TransparentVideoRenderer.kt` 可整文件搬进本项目 | `ExoPlayer` + alpha-movie 的 `GLTextureView` | 非 Compose，需自己包 | `player.repeatMode = REPEAT_MODE_ONE` | `onVideoEnd` 事件 | 每实例一个 player + GL 线程 | 搬代码 ≈ 0（自己写的类）；但**传递依赖 alpha-movie 的 `GLTextureView`** |
| [`bytedance/AlphaPlayer`](https://github.com/bytedance/AlphaPlayer) | 2335 | 2022-01-27 | Apache-2.0 | **已归档**，不建议 | `PlayerController` + `GLSurfaceView`/`GLTextureView`，`MediaPlayer` 或自接 ExoPlayer | `AndroidView`，`attachAlphaView(viewGroup)` | `DataSource.setLooping(bool)` | `IPlayerAction.onEnd()` | 每实例一套 controller | `[INFERENCE]` 体积小（README 称 ~40 KB），未实测；JitPack 依赖，归档后无维护 |
| [`status-im/react-native-transparent-video`](https://github.com/status-im/react-native-transparent-video) | 27 | 2023-10-17 | MIT | 否（RN 模块） | 参考 | — | — | — | — | — |
| [`google/ExoPlayer`](https://github.com/google/ExoPlayer) | 21936 | 2025-12-23 | Apache-2.0 | 否，**已废弃** | 官方指向 Media3 | — | — | — | — | — |
| [`google/grafika`](https://github.com/google/grafika) | 6145 | 2020-01-17 | Apache-2.0 | 否，**已归档** | 仅 `SurfaceTexture`/GL 参考示例 | — | — | — | — | — |

版本事实：Media3 稳定版当前是 **1.11.1**（Google Maven，`lastUpdated` 2026-11-11）；
`media3-effect` 必须与 `media3-exoplayer` **同版本**，且 `media3-exoplayer` 不会自动带上 effect 模块
（官方 `setVideoEffects` 文档明写）。本项目当前**没有任何 media3 依赖**（`appui/build.gradle.kts` 已核）。

## 3. 每项的接入细节（照着做要改什么）

### 3.1 Media3 + 自写 effect（推荐）

```kotlin
// 依赖（两个都要，同版本）
implementation("androidx.media3:media3-exoplayer:1.11.1")
implementation("androidx.media3:media3-effect:1.11.1")
```

- **shader 写成 `GlEffect`**：`GlEffect.toGlShaderProgram(ctx, useHdr)` 返回自己的 `GlShaderProgram`；
  输入是 `samplerExternalOES`（`SurfaceTexture`），输出走 media3 的 GL 链，再接 `TextureView`。
  直接把 RN 库的 `VERTEX_SHADER` / `FRAGMENT_SHADER`（MIT）搬过来即可：顶点阶段在**内容空间**先切
  上半/下半，再乘 `uSTMatrix`；片元 `gl_FragColor = vec4(color.rgb, alpha)`（RGB 已是预乘）。
- **必须在 `prepare()` 之前**调用一次 `setVideoEffects`，之后再换可以；不调用则不建效果链（官方文档）。
- **输出透明**：`TextureView.isOpaque = false`；media3 的效果链 EGL 配置是 `RGBA_8888`
  （`DefaultVideoFrameProcessor` 源码 958 行），所以 alpha 能出来。
  `[INFERENCE]` 这条链路“能保留 alpha”没有官方文档承诺，属本次验证清单第一项（真机跑一遍看边缘）。
- **循环**：`repeatMode = REPEAT_MODE_ONE`。想让循环窗口与剪辑一致，用 `ClippingMediaSource`
  裁出 `[loopStart, loopEnd]` 再把 `REPEAT_MODE_ONE` 叠上去。
- **一次性动作**：`REPEAT_MODE_OFF` + `onPlaybackStateChanged(STATE_ENDED)` 里 `pause()`（不 seek），
  画面停在最后一帧。
- **Compose**：`AndroidView(factory = { TextureView(it) })`；`onRelease` 里 `player.setVideoTextureView(null)`
  再 `release()`。透明度靠 `TextureView` 自身 alpha 合成，不需要改 Compose 层。
- **同屏多实例**：一个实例一个 `ExoPlayer`；引擎默认不给共享解码器，所以要估解码器数量
  （低端机同时 4 个 512×1024 解码问题不大，但和相机预览抢解码器时要小心）。
- **包**：矩阵里不要开 `media3-*` 的全部子模块，只依赖 exoplayer + effect；R8 会自动裁掉其它。

### 3.2 alpha-movie（最省事、最小）

```kotlin
implementation("io.github.nopol10:alpha-movie:1.3.7")
```

- 视图是 `AlphaMovieView(context, attrs)`（**只有两参构造**，Kotlin 传 `null`），是 `GLTextureView`
  （`TextureView` 子类），Compose 里 `AndroidView` 包一层即可。
- 关键 API（`javap` 核过）：`setPacked(true)`、`setLooping(bool)`、`setLoopStartMs/EndMs(long)`、
  `setOnVideoEndedListener {}`、`setVideoFromAssets(path)`、`start()/pause()/release()`、
  `onResume()/onPause()`（必须从宿主生命周期转发）。
- **它的 `packed` 格式是「左颜色 / 右透明」**（README 的 ffmpeg 命令 `pad=iw*2:ih`；shader 取
  `vTextureCoord.x / 2.0` 和 `0.5 + x / 2.0`，`javap` 反编译确认 1.3.7 与 1.4.2 都一样）。我们的素材是
  **上下**拼接，所以默认 shader 不能直接用。三个选项：
  1. **改打包方向**（最省事）：颜色在左、alpha 在右，`960×480`；480 是 16 的倍数，硬解的 16 行对齐
     依旧满足；体积与上下拼接相同（像素数一样）。
  2. `custom:shader=` 换成上下拼接的 shader —— 但它只有 **XML 属性**入口（`AlphaMovieView_shader`），
     公开 setter 没有（`setCustomShader` 是包内可见）。在 Compose 里要先 inflate 一个 XML 布局再用
     `AndroidView`，或者 fork 这个库。
  3. 用 Media3 + 自己的 shader（见 3.1），完全不碰这个限制。
- **版本选择**：`io.github.nopol10:alpha-movie:1.3.7` 的 AAR manifest 带 `allowBackup="true"`，与本项目
  `allowBackup="false"` 冲突，`processReleaseMainManifest` 直接失败，必须加
  `tools:replace="android:allowBackup"`。**`tech.bam.alpha-movie:alpha-movie:1.4.2` 已经是
  `allowBackup="false"`，不需要这个 workaround**（本机 clean build 验证：去掉 tools:replace 仍能打包）。
  两者包名都是 `com.alphamovie.lib`，AAR 分别 43.3 KB / 42.9 KB。AAR 的 `minSdk 18 / targetSdk 30`
  对 `minSdk 34` 无碍。
- 播放器是 `MediaPlayer`（不是 ExoPlayer）：没有 `MediaCodec` 选择/重试策略，硬解失败时的恢复能力弱于
  Media3；2021 年后停更，Android 新版本上的行为无维护承诺。

### 3.3 只搬 RN 库的 renderer（MIT）

`TransparentVideoRenderer.kt` 是一个完整的 `TextureView` + `SurfaceTexture` + `samplerExternalOES`
实现，`ExoPlayer` 只负责把帧喂给 `Surface`。搬它 ≈ 250 行，自己控制一切；但它的
`GLTextureView` 类来自 alpha-movie（Apache-2.0），所以要么同时引入 alpha-movie，要么自己写 60 行
`TextureView` + `GLSurfaceView` 线程（grafika 的 `GLTextureView` 可参考，已归档）。

它已解决的两个关键坑，值得抄：

1. **16 行对齐**：解码器把帧缓冲按 16 行补齐（如 1800→1808），`uSTMatrix` 带裁剪缩放；
   切上下半必须在**乘 `uSTMatrix` 之前**做，否则 alpha 蒙版整体错位。我们的 512×1024 上半 512
   行是 16 的倍数，但代码仍应按内容空间切。
2. **预乘 RGB**：打包时 RGB 已乘 alpha，shader 里**不要再乘一次**，否则抗锯齿边变黑。

## 4. 包体积增量（本机实测，不是估算）

方法：在 `bdc5d7a` 的独立 worktree 上，按 release 配置（`isMinifyEnabled = true`）只加依赖 + 一段最小
真实调用代码，`./gradlew :appui:assembleRelease`，量 APK 字节差；测完把临时依赖/探针删掉，仓库无残留。

| 状态 | release APK | 增量 |
|---|---|---|
| 基线（当前仓库） | 51.40 MB | — |
| + `media3-exoplayer` + `media3-effect`，调用 `setVideoEffects`/`setVideoTextureView`/`MediaItem`/`Player.Listener` | 52.41 MB | **+1.01 MB** |
| + 同上，但 `-keep androidx.media3.**`（最坏情况） | 54.33 MB | +2.93 MB |
| + `io.github.nopol10:alpha-movie:1.3.7` + `AlphaMovieView`（打包/循环/结束回调都调到，`-keep com.alphamovie.lib.**`） | 51.45 MB | **+0.05 MB（49.7 KB）** |
| + `tech.bam.alpha-movie:alpha-movie:1.4.2`，同样调用面（**未加 manifest workaround**） | 51.45 MB | **+0.05 MB（49.7 KB）** |

说明：Media3 的真实增量取决于 R8 能裁多少——只走 `TextureView` + 单个 effect 的调用面是 **1 MB** 量级；
若以后要用 `Transformer`、`media3-ui`、DRM 等，会继续涨。alpha-movie 的 49 KB 是全部代码（它只有
`GLTextureView` + `MediaPlayer` 封装）。`[INFERENCE]` AlphaPlayer 未实测（JitPack、已归档）。

## 5. 建议

1. **先做 Media3 + 自写 `GlEffect`**，shader 直接照抄 RN 库（MIT）+ alpha-movie（Apache-2.0），
   commit 里注明来源。代价 +1 MB APK、一个新依赖；收益是硬解、重试策略、生命周期、Compile SDK 34
   全部有官方维护。
2. **想最快验证观感就先接 alpha-movie**（49.7 KB、20 行接入），把它当原型：确认拼接 shader 在我们
   的素材上干净、`setLoopStartMs/EndMs` 的循环无缝；验证完再迁到 Media3。它只认左右拼接，验证时
   要么先把素材按 `pad=iw*2:ih` 打包，要么临时 fork 一个上下拼接的 shader。
3. **必须改的 App 侧结构**（两个方案都一样）：现在的帧源是「按帧号取 `ImageBitmap`」
   （`appui/.../mascot/Mascot.kt:88` 的 `Clip`、`MascotFrameCache` 的 8 MiB LRU），视频路线要换成
   「每个动作一个播放器 / 一个 MediaItem，动作切换 = 换 source 并 seek 到 0」。一次性动作的收尾从
   「天然停在最后一帧」变成「ENDED 后 pause，不 seek」。
4. **真机验证清单**（本报告没有覆盖）：`TextureView.isOpaque=false` 后边缘是否干净、
   `GlEffect` 输出是否保 alpha、4 个实例同屏时的解码器/内存、低端机 512×1024@24fps 的功耗。
   这些只能在 5560 上跑。

## 附录 A：已测的体积/画质数据（前面实验的结论，供参考）

源素材 `art/mascot/v4/{idle,wave}_NNN.png`（512，24fps，idle 240 帧 / wave 96 帧）；线上 assets
实测 1176 帧 18.88 MB、320×320、平均 15.7 KB/帧。

| 方案 | 平均 KB/帧 | 7131 帧推算 | 边缘 MAE (idle/wave) | α 边缘 MAE | halo px |
|---|---|---|---|---|---|
| 线上逐帧 webp 320 q82 | 16.4 | 114.5 MB | 11.1 / 15.7 | 14.9 / 17.3 | 1153 / 1144 |
| 逐帧 webp 512 q82 | 29.1 | 207 MB | 3.5 / 3.9 | 0.2 / 0.1 | 0 / 0 |
| 动画 webp 384 q70 | 19.2 | 137 MB | 8.0 / 10.4 | 9.2 / 10.7 | 668 / 624 |
| 动画 AVIF 512 q70 | 8.1 | 57.5 MB | 3.5 / 4.3 | 1.2 / 1.3 | 0 / 1 |
| **H.264 拼合 512 crf23** | 3.5 | 25.0 MB | 7.4 / 8.5 | 4.5 / 5.0 | 212 / 231 |
| H.264 拼合 512 crf23，12fps | 1.8 | 12.9 MB | —（帧率减半） | — | — |
| VP9-alpha 512 crf30 | 5.2 | 36.8 MB | 9.3 / 9.9 | 2.4 / 2.6 | 47 / 59 |

- **384 的 halo 不是预乘问题**：只缩放（无编码）就已经有 680 halo px / 313 个可见脏边像素；
  预乘缩放只把可见脏边从 313 降到 279（webp 291→249，AVIF 305→203），alpha 误差几乎不变
  （9.23→9.31）。根因是分辨率，不是预乘：**素材要干净就留在 512**。
- 12fps 体积几乎正好减半；每显示帧运动量 1.5–1.8 倍。循环动作（占剪辑 35%）可接受，
  快动作一次性动画会明显顿。

（测量脚本与对照图在 scratch `/tmp/mascot-size/`，未提交；本仓库只提交本报告。）
