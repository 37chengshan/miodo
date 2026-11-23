# MASCOT-SIZE：4 个角色 × 16 个动作的包体积方案（只做实验和报告，不改 App 代码）

现状：角色动画是逐帧 webp（assets/mascot/<state>/NNN.webp，512×512 透明，24fps），1 个角色 8 个动作已经 21 MB（idle 240 帧 4.6 MB）。素材源在 /Users/cc/code/pocket-agent/art/mascot/v4/（512 透明 PNG，<state>_NNN.png）。接下来要 4 个角色 × 16 个动作、新视频 30fps，全部装在一个 APK 里（不能联网下载素材）。按现在的做法会到 ~85 MB+。

## 做什么（在 scratch 目录里做，别往仓库加大文件）
用 idle（240 帧）和 wave（96 帧）两个动作，比较这几种编码的**体积**和**画质**（并排截图/拼图给我看，路径写进报告）：
1. 现状 webp（512，当前质量）——基线。
2. webp 降到 384px、质量 70；再试 quality 60。
3. 动画 webp（一个文件一个动作，cwebp/img2webp）。
4. 「上下拼接 alpha 视频」：每帧上半 RGB、下半 alpha 灰度，H.264（以及 HEVC）编码成 MP4，用 ffmpeg 做；算体积。调研 Android 上播放这种视频的开源实现（比如 ExoPlayer/Media3 + 自定义 GL shader，或其他 Apache/MIT 库），列 repo、star、最近更新、license、接入难度。
5. 如果有更好的路线（比如 AVIF 序列、Lottie 不适用的理由等）也列上。

## 产出
loop/specs/MASCOT-SIZE-REPORT.md：每种方案的单动作体积、推算 4×16 总体积、画质观察（边缘、半透明发梢有没有脏边）、解码成本（逐帧 webp 是 CPU 解码；视频是硬解）、推荐方案和理由。不要改 appui 代码，不要提交大文件；只提交这一份报告（commit 在你自己的分支上即可）。
不读 m0/out/、m0/llm/results/、local.properties；不 push。