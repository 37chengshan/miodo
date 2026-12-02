# 12-01 四任务基线（生产可用目标）

验收 4 个任务（tt 12-01 item 4）：① 微信给爸发「我是37,现在正从miaodoapp操控手机测试信息发送」；② 拼多多订单查询；③ 京东 Mac mini M4/M6 多维度比价（快速查到不同型号和内存配置的价格 + 联网搜跑分和评测 + 汇总）；④ 12306 查车次（如"明天上海到沈阳的高铁"：车次、出发和到达时间、历时、各座位价格）。

## 输出格式 / 可读性验收（③④ 必查，①② 的最终回复也看）
- 最终答复是结构化的：③ 用对比表（型号 / 内存 / 价格 / 跑分 / 来源），④ 用车次表（车次 / 出发—到达 / 历时 / 各座位价格）。
- 写清结论：③ 给出购买建议和理由，④ 标出最快和最便宜的车次。
- 注明来源：价格标"京东 App 内"，性能标网页来源；不能把搜到的数字说成 App 里看到的。
- 数字和单位齐全，没有省略号截断，没有模型思考过程或英文残句混进答复。
- 在聊天气泡里能直接读：表格不被挤压、不横向溢出（tt 的 vivo 屏宽下看）。

证据目录（不入 git）：vivo = `loop/evidence/capture-vivo-tasks/`（12-01 12:19–12:25，release 0.0.1-t10）；模拟器 = `loop/evidence/emu-1130/`（win-gpu miodo_pixel7，API 36，debug，虚拟屏）。

## 任务结果

| 任务 | 设备 | 结果 | 卡在哪 | 耗时 | 步数 | 证据 |
|---|---|---|---|---|---|---|
| 微信给爸发消息 | vivo | ❌ 失败 | 打开微信后 8 s，loop 崩：`NoSuchFieldException: No field files in class os1`（release 包 R8 去掉了反射要读的字段），卡片显示"手机不肯执行这一步" | 39 s | 1 | tasks/wechat/（recording.mp4、logcat-raw.txt、contact-sheet.jpg） |
| 拼多多订单查询 | vivo | ❌ 失败 | 抓取时进了语音通话页，一直"在听"；planner 三次，最后 `plan-failed kind=PARSE planner sent invalid JSON: not an object` | 117 s | 0 | tasks/pdd/ |
| 京东 Mac mini 比价 | vivo | ⚠️ 无效 | 录屏 24 s 就停了；画面停在抽屉打开、首页，没发出任务；只有一次 plan-ok | — | 0 | tasks/jd/（seg-1.mp4、shots/） |
| 设置：查看字体大小（lz5） | 模拟器 | ❌ 失败 | phone_describe（看图）3 次都 ~20 s 超时 → 模型说"视觉模型不可用"，反复 query/extract/截图/run_command | 9.6 min 未结束 | 14 | emu-1130/lz5/ |
| 12306 查车次 | 模拟器 | ⛔ 跑不了 | 官方 dynamic.12306.cn 12306v5.9.4.5.apk（com.MobileTicket，签名 CN=12306/OU=rails/O=ztc，SHA-256 证书 53a2508d…1904）只带 arm64，能装上；同意隐私协议后加固库 libAPSE_8.0.0.so 在 ARM 转译层 SIGABRT（code_gen.cc:38 CHECK failed），2/2 次复现 → 留 vivo | — | — | — |
| 设置：查看字体大小（lz6 回归，合入 agy② 883cdca6 后） | 模拟器 | ✅ 成功 | 答对（滑块在左起第 2 档，没有修改）；卡片"做了 3 步"。phone_describe 仍等了 20.2 s（step 9）；仍调了一次 run_command（B4）；模型思考总计 147 s | 3 min 27 s（lz5 是 9.6 min 未完成） | 10 次工具调用（lz5 是 14 次） | emu-1130/lz6/ |
| 京东 Mac mini 比价 | 模拟器 | ⛔ 跑不了 | 京东 16.2.0（应用宝渠道，包名 com.jingdong.app.mall，签名 CN=jingdong，SHA-256 证书 a5fdbfa8…217d）只带 armeabi-v7a；AVD 只支持 x86_64,arm64-v8a → INSTALL_FAILED_NO_MATCHING_ABIS。京东官网下载链接 storage.360buyimg.com/jdmobile/JDMALL-PC2.apk 返回 403 | — | — | — |

## 问题清单（P0 先修）

### P0 功能 / 后端（agy worker 负责，这里只记证据）
- B1 微信 release 包 loop 崩（R8 + 反射 `files` 字段）— vivo wechat logcat 12:20:21。
- B2 planner 返回非 JSON 对象（拼多多）— vivo pdd 12:22:15。
- B3 phone_describe 约 20 s 超时、模型因此认定看图不可用 — 模拟器 lz5 step 7/11/12。直连复现：eco 带图请求约 18 s 后返回 choices=[]（2/2），复现脚本见 emu-1130/lz5/eco-vision-probe.py；tt 规定只用 eco，由 agy 查我们发图片请求的格式。
- B6 联网搜索能力（京东性能对比要用）和"App 内价格 + 网上性能"合并成结构化总结 — agy 确认/补齐。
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
- 模型设置页"看图：关闭"（vivo wechat 第一帧）——vivo 上看图没开，和模拟器不同，验收前要确认。12-01 seed 已让看图默认开、用 eco（模拟器全新安装已验证）。


## 12-02 回归（模拟器 miodo_pixel7，debug 48d5e39d = agy① lz7 提速 + agy② 手机版总结模板 + U20）

| 任务 | 结果 | 耗时 | 步数 | 说明 | 证据 |
|---|---|---|---|---|---|
| lz8 设置·字体大小 | ✅ done | 35.9 s（lz6 202.7 s → lz7 83.7 s → lz8 35.9 s） | 3 | 设置 0 步拉起；"第 2 档（共 7 档，最左侧为第 1 档）"，口径统一；run_command 0 次 | emu-1130/t4-lz8/ |
| ① 微信给爸发消息 | ⛔ 跳过（未安装） | 15.4 s | 3 | 模拟器无微信，登录要 tt 本人且有封号风险。agent 正确报"没装、没发"，end_not_done；但原因没显示在聊天里（U24） | emu-1130/t4-wechat-v2/ |
| ② 拼多多订单 | ⛔ 跳过（未安装） | 17.2 s | 2 | 正确说明没装、没查；结束状态是 done（和微信不一致，U24） | emu-1130/t4-pdd-v2/ |
| ③ 京东 Mac mini 比价 | ⛔ 跳过（ABI 不支持） | 16.3 s | 3 | 识别 NOT_INSTALLED 后 end_not_done，不再用联网搜索兜底（旧包 48d5e39d 之前：289.6 s，绕路后用 web_search 给了参考表）。原因同样没显示（U24） | emu-1130/t4-jd-v2/、t4-jd/ |
| ④ 12306 明天上海→沈阳 | ❌ 失败（App 在模拟器崩溃） | 约 4 分 50 秒（估算；mika-end 那一行日志截断了） | 35 | 反复重启 12306，35 步才放弃，应该更早停；结束时虚拟屏/无线调试断开 | emu-1130/t4-12306-v2/ |
| 看图：描述壁纸 | ✅ done | 64.3 s | 7 | 主模型用 phone_screenshot 直接看图，每轮约 5–6 s；描述正确 | emu-1130/t4-vision/ |
| 看图调用实测 | ✅ | — | — | 12306 第 22 步 phone_describe：`vision-call model=deepseek-v4.1-flash-eco ok=true ms=5041`（lz5 是 20 s 超时） | emu-1130/t4-12306-v2/ |
