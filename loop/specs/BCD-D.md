# BCD-D：动画 / 切屏（W2）
基于 t10/integrate（含 AUDIT-E），分支 audit/bcd-d，worktree /tmp/pa-d（已带本地 mascot 素材）。
条目（原文见 loop/specs/AUDIT-2026-11-17.md §D）：
- D1 欢迎页→首页：「开始使用」按钮变成黑色输入框再变白，过渡有毛刺
- D2 审批/交回卡出现时输入框瞬间被顶上去（卡片没做高度动画）
- D3 提醒条消失时内容先空白再收起；顶部间距跳变
- D4 菜单类（名字菜单、复制、加号、胶囊菜单、删除）没有退场动画；快捷句编辑器无退场
- D5 设置页甩动关闭没把速度交给退场；从设置点「重看欢迎页」三段动画叠在一起
- D6 首页↔对话来回切的固定 300ms 延迟会重复叠加
- D7 消息入场动画在滚出又滚回时会跳到终点
- D8 「回到底部」按钮退场时文字先变
- D9 从抽屉开着的状态关闭后，首页猫头像停在偏右位置（飞行起点在图层平移时被记录）
（D10 只在真机复现，不做。）
做法约束：动效先问该不该存在；曲线/时长从项目现有 token 或 /Users/cc/.claude/skills/ui-37-design/references/motion-recipes.md 取，不临场编；只动 transform/opacity；进出场 ease-out，不用 ease-in；可打断（新状态从当前值出发）；尊重系统「移除动画」。重复 ≥3 处的退场写成一个小组件复用。不改静态外观。
验收（LOOP v2 L0+L1+L3）：
- ./gradlew :appui:testDebugUnitTest --tests 'dev.pocketagent.appui.gate.*' 绿；能用 Robolectric 锁住的（如 D6 不叠加、D9 落点）写回归测试，并做至少 1 个变异变红。
- L3：在 5556（先 lease）对每条录 screenrecord，ffmpeg 抽帧拼成前后对比图（参照 = t10/integrate 同状态），放 /tmp/pa-d/loop/shots/，报告逐条给图路径和一句话结论；动画关（animator_duration_scale=0）时也不能卡住或残留。
- gfxinfo：首页/对话页不比 AUDIT-E 后变差（相对值）。
- 报告 loop/specs/BCD-D-REPORT.md；不 push；完成 worker_done。