# F2 变异验证记录

每条:把对应修复撤掉 → 跑指定测试 → 记录红的测试名 → 恢复。命令统一为
`ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew <target> --tests <class> -Pmiodo.unseeded --offline`。

| # | 撤回的修复 | 变异点 | 红的测试 |
|---|---|---|---|
| 1 | 无名字的可交互节点入表(Mika:79) | `because` 的第一个分支改回 `node.viewId != null \|\| node.editable` | `ElementCollectJdTest`: theUnnamedSearchInputIsInTheTableAndActionable / childrenComeBeforeTheirContainer / aRecordIsOnlyKeptWhenAskedFor / aBareViewIdWithNothingToDoIsDroppedRatherThanBecomingANoActionRow (4 红) |
| 2 | `named` 不再把 view id 当名字 | `val named = node.viewId != null \|\| ownText != null \|\| hint != null` | `ElementCollectJdTest`: aBareViewIdWithNothingToDoIsDroppedRatherThanBecomingANoActionRow |
| 3 | 聚合子节点时读 hint | 删掉 `?: child.hint?.takeIf { it.isNotBlank() }` | `ElementCollectJdTest`: aChildsHintIsEnoughToNameTheContainerAroundIt |
| 4 | 5MB 轮转 | `if (false && target.length() > 0L …)` | `ObserveTraceTest`: theFileRotatesAtFiveMegabytesAndKeepsOnePrevious |
| 5 | 送模行打 `[search field]` | `if (false && node.searchField) add(...)` | `ObserveAlignmentTest`: aSearchFieldSaysSoOnItsRow / aNotActionableRowThatIsASearchFieldStillSaysIt (2 红) |
| 6 | 有行无可执行目标时的降级决策 | `attempted == TREE` 分支直接 `ScreenFallbackDecision(TREE, null)` | `ScreenFallbackTest`: rowsWithNoTargetGoToOcrWhenItExists / rowsWithNoTargetGoStraightToVisionWhenOcrDoesNot / withNeitherMechanismTheReasonIsAllTheOwnerGets (3 红) |
| 7 | `VisionFallback` 的 lease 校验 | `if (false) return refuse(LEASE_MISMATCH)` | **存活**——见下,成为第 7 项的补丁 |
| 7b | 循环里 frame 必须绑定 observation 的 lease | `bindsTo` 的 lease 比较 `if (false) return false` | `ScreenFallbackTest`: aPictureOfThisDisplayWithAnotherLeaseIsNeverUsed |
| 8 | 循环里 frame 必须绑定 observation 的 stamp | `bindsTo` 的 stamp 比较 `if (false) return false` | **存活**——补了 aPictureOfAnEarlierMomentOfThisSameScreenIsNotUsed 后变红(见 8b) |
| 8b | 同上,加上"上一代"用例后重跑 | 同 8 | `ScreenFallbackTest`: aPictureOfAnEarlierMomentOfThisSameScreenIsNotUsed |
| 9 | 无标签的可点元素也给 ref | `DisplayAgentStep` 的 ref 规则加 `element.label != null` | **存活**——京东那三行都有标签,规则在这里无处发力;不算覆盖,见下 |
| 10 | 同上,补了"无标签可点"用例后重跑 | 同 9 | `JdSearchBarPromptTest`: anActionableRowWithNoLabelAtAllStillGetsARef |

## 两个存活变异说明了什么

**7**:`VisionFallback.locate` 的 lease 检查本身没有问题,但循环**在构造 vision-only view 之前**根本没检查 frame 的
display/lease/stamp——它只看了 `shareable`。一张别屏或过期截图因此可以变成模型读的"当前屏幕",而且因为从不走
`locate` 的上传路径,上传闸门也不会拒绝它。这是"送图数 0"之外的另一半漏洞:图没送出去,但它决定了模型看什么。
修法:把这条规则抽成 `BoundFrame.bindsTo(observation, displayId, expectedLease)`,循环和 `locate` 用同一条。
补上用例外(7b/8b)后两个变异都变红。

**8**:同上,同一处;补 `aPictureOfAnEarlierMomentOfThisSameScreenIsNotUsed`(同屏上一代,g eneration 不一致)
后变红。

## 没做的变异

- `ScreenFallbackTest` 的"受保护/敏感 frame → 上传 0 提交 0":撤掉 `VisionFallback` 的 `shareable` 检查会让
  `aSensitiveFrameIsRefusedBeforeTheProviderIsAsked` 变红(同理还有 secure capture)。这条没有单独跑一遍变异,
  因为它在 `VideoFallback` 里是既有代码,不是本次新增——本次新增的是循环侧那条绑定。

## 存活但无害的一条

**9**:`DisplayPlanningView.from` 里 `label != null` 这个额外条件在京东 fixture 上区分不出来——搜索输入区有
子节点的建议词作标签,搜索按钮有 desc。它仍然是一条真实的退化风险(空标签的可点元素会没有 ref),所以补了
`anActionableRowWithNoLabelAtAllStillGetsARef`(10)专门覆盖它,补上后变异变红。这条不是"修了一个 bug",而是
"给一条既有规则补上它自己的用例"。
