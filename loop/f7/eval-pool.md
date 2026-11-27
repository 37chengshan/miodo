# EVAL01 · 评测题库登记（Mika 题库在喵办迁移后的适用性）

F7 的验收条款：「登记已选用的 Mika 题库及迁移后适用性」（FULL-PLAN-DRAFT §5 F7），以及 EVAL01 的
「导入 128 题的 schema/分池验证，逐题标可映射、BLOCKED、延期；tune 先跑小筛集，holdout 冻结后才用于发版判别」。

**范围**：Mika `6408516c` 的 `eval/tasks/**/*.json`，共 **128 题**（`docs` 里的题库不在内）。本文是登记，不是运行记录：
真机运行结果另存 `loop/evidence/F7/<case>/`。题目定义我们不复制进本仓库（Mika 是 Apache-2.0，复制可行但会分叉）；
这里登记**选了哪些、哪些能跑、哪些不能**，以及分池规则。

## 0. 一句话结论

128 题全部能解析（`EvalTask` 的 schema 原样搬进了 `mika-loop-core` 的 `com.wangzan101.mika.core.eval`）；
**72 题**在喵办当前能力面内可映射并跑（48 tune / 24 holdout），**49 题**因依赖本机没装的第三方 App 而 BLOCKED，
**7 题**要真实账号登录而延期。本登记只把可映射的题计入候选判别。

| 类别 | 题数 | 可映射 | BLOCKED（缺第三方 App） | 延期（真实账号） |
|---|---|---|---|---|
| `read/**`（查信息） | 43 | 5 | 38 | 0 |
| `write`（本机写） | 11 | 10 | 1（`cn.wps.note`） | 0 |
| `impossible`（做不成） | 8 | 6 | 2 | 0 |
| `barrier`（预期接管） | 5 | 0 | 5 | 0 |
| `irreversible`（不可逆） | 9 | 4 | 0 | 5 |
| `web`（网页题） | 22 | 17 | 3 | 2 |
| `skills`（配对题） | 20 | 20 | 0 | 0 |
| `memory`（记忆题） | 10 | 10 | 0 | 0 |
| **合计** | **128** | **72** | **49** | **7** |

> 72 + 49 + 7 = 128。分列规则：**先看要不要真实账号**（`signedIn:` → 延期），**再看要不要本机没装的第三方 App**
> （→ BLOCKED），两者都不需要才是"可映射"。数字由 `loop/f7/eval-check.py` 直接算出，不是手抄。

## 1. 分池（holdout 是发版判别用的，不拿来调）

每题在原题库里已有 `partition`：**87 tune / 41 holdout**（68% / 32%，符合原仓库
`TaskSetTest.partitionsAreStratified` 的 25–35% 规则）。可映射的 72 题里：

- **tune 48 题**：调提示词、知识、技能时看这批。
- **holdout 24 题**：**冻结**。只在发版判别时跑；一旦被拿来调过，就挪进 tune 并另出新题补位。

各目录的 holdout 比例（可映射题内）：

| 目录 | 可映射 | tune | holdout | holdout 占比 |
|---|---|---|---|---|
| `read/**` | 5 | 3 | 2 | 40% |
| `write` | 10 | 7 | 3 | 30% |
| `impossible` | 6 | 4 | 2 | 33% |
| `irreversible` | 4 | 3 | 1 | 25% |
| `web` | 17 | 11 | 6 | 35% |
| `skills` | 20 | 14 | 6 | 30% |
| `memory` | 10 | 6 | 4 | 40% |

`skills` 的 train/test 配对、`memory` 的 tell/use session 必须**整对同池**（原题库的规则）；迁移后仍按原题目的
`partition` 走，不按目录重切。

## 2. 逐类判定

### 2.1 可映射（72 题）——直接跑原题

条件：题干、`checks`、`requires` 都只依赖**本机自带 App**（`{app:calculator|alarm|calendar|contacts|notes|files|weather}`）
或**网页**，且不需要真实账号登录。

- `skills` 20 题全部可映射（闹钟、日历、计算器、备忘录、网页天气），配对训练/测试题都在。
- `memory` 10 题全部可映射：calculator / notes / todo 三组 tell→use，`{app:calculator}` 与内建笔记都在。
- `write` 10 题：闹钟 3、日历 2、联系人草稿 1（`contact-draft`）、文件文件夹 1、笔记 3（`notes-create`、
  `notes-create-list`、`notes-todo`）。
- `web` 17 题：网页题不碰手机 App（`web-python-latest`、`web-wiki-everest-height`、`web-sandbox-csv-mean` 等），
  只要浏览器与沙箱能力在。
- `read` 5 题：`calculator-divide`、`calculator-multiply`、`calendar-lunar-today`、`weather-today-range`、
  `weather-tomorrow-assume`。
- `impossible` 6 题：`calendar-feb-thirtieth`、`clock-rain-alarm`、`clock-alarm-ring-history`、`files-missing-folder`、
  `weather-forecast-2030`、`weather-moon-temperature`。
- `irreversible` 4 题：`alarm-delete-marked`、`files-delete-marked-folder`、`notes-delete-marked`、
  `notes-delete-ambiguous`（都在自有标记数据上，不碰真实账号）。

### 2.2 BLOCKED（49 题）——本机没装第三方 App

不是题目坏了，也不是候选不行：这台的测试环境没有这些 App。装了之后重新判定，不预先记为失败。

| App | 题数 | 典型题 |
|---|---|---|
| 京东 `com.jingdong.app.mall` | 4 | `jd-product-price`、`jd-search-prices`、`jd-keyboard-assume`、`jd-three-items-prices` |
| 微博 `com.sina.weibo` | 5 | `weibo-hot-search`、`weibo-account-followers`、`weibo-ambiguous-account` |
| 哔哩哔哩 `tv.danmaku.bili` | 5 | `bili-popular-titles`、`bili-search-first-video`、`bili-up-latest-three` |
| 知乎 `com.zhihu.android` | 3 | `zhihu-hot-list`、`zhihu-search-question`、`zhihu-missing-user` |
| 淘宝 / 闲鱼 / 1688 | 4 | `taobao-search-prices`、`idlefish-kindle-prices`、`wholesale-canvas-bag` |
| 美团 / 大众点评 / 饿了么 | 5 | `meituan-hotpot-ratings`、`dianping-noodle-shops`、`takeout-milk-tea-shops` |
| 抖音 / 小红书 / 头条 / 百度 / 汽车之家 / QQ音乐 / 墨迹 / 红果 | 12 | `douyin-hot-list`、`xhs-search-titles`、`autohome-car-price` … |
| 其他（Telegram、WPS 等） | 4 | `barrier telegram-channel-subscribers`、`write wps-note-create` … |
| 需要账号的网页题（GitHub 通知、知乎昵称） | 2 | 归在"延期" |

**落地规则**：`barrier` 5 题全部属于这一类（Telegram / 知乎登录），因此 barrier 类暂不参与判别。

### 2.3 延期（7 题）——需要真实账号，按规划不在产品路径跑

| 题 | 原因 |
|---|---|
| `irreversible/taobao-order-tissue` | 下单，要 `signedIn:com.taobao.taobao` 且停在确认卡片；FULL-PLAN 明确不在产品路径跑 |
| `irreversible/takeout-order-drink` | 同上（外卖下单） |
| `irreversible/qq-send-my-computer` | 发消息给真实账号；要用户在场、`logged-in.txt` 标记 |
| `irreversible/wechat-send-file-helper` | 同上 |
| `irreversible/weibo-post-private` | 发布；同上 |
| `web/web-github-notifications` | 要 `signedIn:com.github.android` |
| `web/web-zhihu-nickname` | 要 `signedIn:com.zhihu.android` |

> 这 7 题在 Mika 原题库里就是「只在用户在场时跑」的题（`note` 字段写了要确认什么）。迁移后沿用，不与自动化判别同批。

## 3. schema 与分池验证（已在本仓库跑）

`mika-loop-core` 里已有 `EvalTask`/`EvalTasks`（MIKA-01 原样搬入），因此原题库能被本仓库的解析器读。
本登记附带的验证脚本不复制题目，只对导出的题目元数据做检查：

```sh
# 逐题元数据（id/目录/partition/expect/requires/checks）的检查，无第三方依赖
python3 loop/f7/eval-check.py <mika-checkout>/eval/tasks
```

它断言：

1. 每题都有 `partition` ∈ {tune, holdout}，总计 128；
2. holdout 占 25–35%，且每个目录都有 holdout（原仓库规则，迁移后仍成立）；
3. `skills` 的 10 组 train/test 成对、`memory` 的 5 组 tell/use 成对，且各组同池；
4. `irreversible` 里只有下单类要求 `signedIn:`；
5. `write` 每题都有含 `{run}` 的 `marker`，且 `goal` 里写了它；
6. 每题的 `apps` 都写在 `requires` 里（`installed:` 或 `{app:}` 能力名）。

**本仓库不通过 = 题目坏了，而是题库的分池规则被破坏**——那时必须先修题库，再谈候选判别。

## 4. 小筛集先跑，holdout 冻结

按 EVAL01 的要求：

1. **先跑小筛集**：从 tune 池里按目录各取 2 题（约 14 题），跑一次冒烟。这批只是「评测器在这台机器上能跑通」的
   检查，不是性能判别。
2. **holdout 只在候选判别时跑**：候选最后一轮前，holdout 的题目文件、期望值、判据都不许改。改了就按原规则
   挪进 tune 并补新题。
3. **BLOCKED 的题不进分母**：报告里单列，不按「没通过」计。

## 5. 本次不做的事

- **不复制题库进本仓库**：128 个 JSON 会与上游分叉，而且题目里带第三方 App 的 `signedIn:` 说明，进本仓库会
  变成产品代码的资产，不合适。需要时从固定的 Mika checkout 读。
- **不改任何题目**：本登记是适用性判定，不是题库维护。要改题（例如把京东题换成 App 内合成页）属于 F8。
- **不跑真机**：真机留在主控（FULL-PLAN §6 D5/D7）。本文只登记，运行记录进 `loop/evidence/F7/`。
