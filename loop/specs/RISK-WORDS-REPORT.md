# RISK-WORDS 报告（W1）

工作区 `/tmp/pa-words`，分支 `audit/risk-words`，基线 `ce6273b`（`t10/integrate`）。**未 push**，不动 UI，不用模拟器。

## 0. 验收

| 命令（cwd `/tmp/pa-words`） | 结果 |
|---|---|
| `ANDROID_HOME=… ./gradlew :m0c-core:test --offline --rerun-tasks` | **BUILD SUCCESSFUL**，**117 个用例 0 失败**（`RiskWordsTest` 新增 13） |
| `./gradlew :agent:testDebugUnitTest :appui:testDebugUnitTest --offline` | **BUILD SUCCESSFUL**（回归，未改动这两个模块） |
| 变异 | 4 跑，**4 红**（§4） |

## 1. 许可与出处（先做，因为它是前提）

| 要求 | 落地 |
|---|---|
| 词表文件头写出处 + SPDX | `m0c-core/.../engine/RiskWords.kt` 文件头：项目 URL、**commit `288146226d4a47e57c3e24de3e1fbe9539edf6f5`**、取用的具体变量名、`SPDX-License-Identifier: Apache-2.0`、`third_party/pinky/LICENSE`。**SPDX 只在这一个数据文件上**：`RiskLabels.kt` 是我们自己写的逻辑，走仓库的 AGPL LICENSE |
| 仓库根 NOTICE 加一节 | `NOTICE`：「Portions derived from DIYgod/pinky (Apache-2.0)」，附 commit、文件、改动清单、licence 路径 |
| Apache-2.0 全文 | `third_party/pinky/LICENSE`（202 行原文，从上游 `LICENSE` 原样复制） |
| 只搬数据、逻辑自己重写 | 数据在 `RiskWords.kt`；规则在 `RiskLabels.kt`，是按我们自己的结构写的（**不含** Go 版的六词上限、首词动词状态机、affirmative / slide-to 分支） |
| 单测检查出处 | `theTablesSayWhereTheyCameFrom`、`theRepositorySaysWhereTheyCameFrom`、`everyTableIsActuallyCoveredByTheAttribution` |

上游在那个 commit **没有 NOTICE 文件**，所以归属信息按其 `LICENSE` 与模块元数据写；这一点在 NOTICE 末尾明说了，没有含糊。

## 2. 词表（`RiskWords.kt`）

按类别组织，11 种语言：

| 类别 | 表 | 语言覆盖 |
|---|---|---|
| commit 动词 / 短语 | `verbsLatin`（约 190 词）、`phrasesLatin`（55 短语）、`cjkHans`/`cjkHant`/`cjkJa`/`cjkKo` | EN ES FR DE PT IT RU / zh 简繁 / ja / ko |
| 安装 | `installVerbsLatin`、`cjkInstallPrefixes` | 同上 |
| 通话 | `callVerbsLatin`、`callPhrasesLatin`、`cjkCallPrefixes` | 同上 |
| 改设置 | `settingVerbsLatin` | EN |
| 地点词（否定） | `negativesLatin` | EN ES FR DE PT IT RU |
| 金额词（词内命中） | `cjkMoneyKeywords` | zh 简繁 / ja / ko |
| **出站链接** | `openUrlPhrasesLatin`、`cjkOpenUrlPrefixes` | **我们自己写的**，Pinky 没有这张表（它按 URL 分类），NOTICE 与文件里都标了 |

对上游数据的改动（都在文件头写明，不是悄悄改）：

1. Pinky 把多语言混在一张表里，我们按语言拆开（`RiskLanguage`）；
2. 它的中文表简繁混排，我们分成 `cjkHans` / `cjkHant`；
3. **没有**移植 `cjkNegatives`：Pinky 会因标签含地点词就直接否定，那会让「删除记录」不再算删除——这是漏报，而我们的 17 个旧词行为不许变。

## 3. 匹配规则（`RiskLabels.kt`，我们自己的）

| 规则 | 实现 |
|---|---|
| 规范化 | NFKC（全角→半角）→ lower → 非字母数字一律变空格并折叠 → trim。所以 `ＳＥＮＤ`、`Send!`、`立　即`、`发送 🚀` 都正常 |
| 拉丁/西里尔 | **整词**比较：`send` 命中 "Send"、"Send now"、"send money"，**不**命中 "Sender"、"Resend"、"Unsend" |
| 短语 | **只在词边界上从头匹配**：`place order` 命中 "Place order"，不命中 "Replace ordering" |
| CJK | **前缀**匹配（去空格后）：那些文字不用空格分词 |
| 否定 | 标签里出现一个地点词就不算 commit（Pinky 同款）。**两个例外**，都指向"宁多判"：①含破坏性动词（delete/erase/remove…）仍是动作——"Delete history" 真的会删；②首词是 **PAYMENT/SEND** 类动词时仍是动作，无论后面跟什么地点词——"Pay with saved payment methods"、"Send to contacts list"、"Transfer from account list" 这些页面里全是 methods/contacts/account/list，正是最会被地点词掩盖的付款。谓词表 `AMBIGUOUS_NOUN_VERBS`（order/purchase/book/reserve/trade/convert）不适用②：它们同时是页面标题（"Order history"），那里由地点词决定 |
| 金额词 | CJK 标签内任一处命中即算付款（"预约还款"） |
| 分类 | `RiskCategory` = SEND / PAYMENT / DELETE / CALL / INSTALL / SETTINGS / OPEN_URL / OTHER，按后果严重度取第一个 |

接入 `SensitivityRules.matchingTerm`：**先**匹配原有 17 个中文词（一模一样的 substring 规则），再走新表。所以旧行为零变化——这条有专门的回归测试锁着。

## 4. 测试与变异

`RiskWordsTest`（13 条）：

- **回归**：17 个旧词逐个仍命中、`立 即 购 买，` / `去结算!` 仍命中、`打开设置` 仍不命中、`terms.size == 17`
- **11 种语言**各有 ≥3 正例 + ≥2 反例，且每个语言至少一个正例带分类
- 整词不误伤子串、大小写/全角/标点/emoji 折叠、地点词、短语词边界、8 个分类、金额词
- **出处**：文件头、NOTICE、licence 三处都在，且 NOTICE 提到的上游变量与实际表一一对应

| # | 变异 | 结果 |
|---|---|---|
| 1 | 清空 `cjkKo`（韩语词表） | **红** `everyLanguageHasItsCases`（"보내기 must be sensitive"） |
| 1b | 清空 `cjkJa` | **红** `everyLanguageHasItsCases` + `everyLanguageReportsACategory` |
| 2 | 拉丁整词改成 substring | **红** `aLatinWordNeverMatchesInsideAnotherWord`（"Sender" 被误判） |
| 3 | NOTICE 删掉 commit 行 | **红** `theRepositorySaysWhereTheyCameFrom` |

## 5. 提交

`6e6d265`：`RiskWords.kt`（数据+出处）、`RiskLabels.kt`（规则）、`SensitivityRules` 接入、`RiskWordsTest`（13）、`NOTICE`、`third_party/pinky/LICENSE`。

## 6. 没做 / 说明

1. **没有**移植 Pinky 的 `codeWords`/`passwordWords`/`otpWords`（验证码与密码框）——那属于研究 §4 的 P0 安全项，是另一张卡，混进来会让本单的范围说不清。
2. **没有**引入 `maxCommitWords`（6 词上限）与 `affirmativeWords`：我们是分类一个屏幕上观测到的按钮标签，不是解析整屏文本；这两个状态机在这里只会增加漏报面。理由写在 `RiskLabels` 的 KDoc 里。
3. 未改动 UI、未改 `classify()` 的返回语义（只多接了一层词表），未做真实网络、未 push。
