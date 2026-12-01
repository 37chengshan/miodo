# 12-01 三任务基线（生产可用目标）

证据目录（不入 git）：vivo = `loop/evidence/capture-vivo-tasks/`（12-01 12:19–12:25，release 0.0.1-t10）；模拟器 = `loop/evidence/emu-1130/`（win-gpu miodo_pixel7，API 36，debug，虚拟屏）。

## 任务结果

| 任务 | 设备 | 结果 | 卡在哪 | 耗时 | 步数 | 证据 |
|---|---|---|---|---|---|---|
| 微信给爸发消息 | vivo | ❌ 失败 | 打开微信后 8 s，loop 崩：`NoSuchFieldException: No field files in class os1`（release 包 R8 去掉了反射要读的字段），卡片显示"手机不肯执行这一步" | 39 s | 1 | tasks/wechat/（recording.mp4、logcat-raw.txt、contact-sheet.jpg） |
| 拼多多订单查询 | vivo | ❌ 失败 | 抓取时进了语音通话页，一直"在听"；planner 三次，最后 `plan-failed kind=PARSE planner sent invalid JSON: not an object` | 117 s | 0 | tasks/pdd/ |
| 京东 Mac mini 比价 | vivo | ⚠️ 无效 | 录屏 24 s 就停了；画面停在抽屉打开、首页，没发出任务；只有一次 plan-ok | — | 0 | tasks/jd/（seg-1.mp4、shots/） |
| 设置：查看字体大小（lz5） | 模拟器 | ❌ 失败 | phone_describe（看图）3 次都 ~20 s 超时 → 模型说"视觉模型不可用"，反复 query/extract/截图/run_command | 9.6 min 未结束 | 14 | emu-1130/lz5/ |
| 京东 Mac mini 比价 | 模拟器 | ⛔ 跑不了 | 京东 16.2.0（应用宝渠道，包名 com.jingdong.app.mall，签名 CN=jingdong，SHA-256 证书 a5fdbfa8…217d）只带 armeabi-v7a；AVD 只支持 x86_64,arm64-v8a → INSTALL_FAILED_NO_MATCHING_ABIS。京东官网下载链接 storage.360buyimg.com/jdmobile/JDMALL-PC2.apk 返回 403 | — | — | — |

## 问题清单（P0 先修）

### P0 功能 / 后端（agy worker 负责，这里只记证据）
- B1 微信 release 包 loop 崩（R8 + 反射 `files` 字段）— vivo wechat logcat 12:20:21。
- B2 planner 返回非 JSON 对象（拼多多）— vivo pdd 12:22:15。
- B3 phone_describe 约 20 s 超时、模型因此认定看图不可用 — 模拟器 lz5 step 7/11/12。
- B4 模型反复调 run_command（沙箱不可用）浪费轮数 — lz5 step 6/9。
- B5 MODEL_UNREACHABLE（连不上模型服务）— 模拟器 lz4 11:11。

### P1 界面 / 交互
- U16 同一条"模型密钥无效，请重新保存。"提示叠两条，整个任务期间一直在（vivo wechat 全程）；而任务本身能规划，说明提示和真实状态不一致。
- U17 失败后卡片里"我停下来了：手机不肯执行这一步"+"暂时没法把「微信」静音，它可能会出声"两条提示叠在卡片下（vivo wechat 结尾）；"手机不肯执行"不是真实原因（真实是 app 崩）。
- U12 头像错误角标（红色 "!" 小球）压在卡片/页面右上，失败后一直挂着，连首页和语音页都在（vivo wechat 结尾、pdd 全程、jd）。
- U18 实时小窗出现后在卡片上叠出一个空白的浅色框（vivo wechat 0:08–0:16 帧），画面没出来。
- U19 失败卡片里的缩略图是空白灰块（vivo wechat 结尾"在我手机上打开微信"）。
- U11 首页自动弹键盘 / 分享草稿追加 / 语音键和发送键同位（11-30 记录，仍未修）。
- U14 未确认发送"核对"死路（11-30 记录，仍未修）。
- U5r 小窗让位已按 tt 12-01 撤销（8a7500a7），小窗在最上层。

### P2
- U13 运行中旁白"一直挂着"待复看。
- 模型设置页"看图：关闭"（vivo wechat 第一帧）——vivo 上看图没开，和模拟器不同，验收前要确认。
