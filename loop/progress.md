# Progress（只追加，不改旧行）
- 2026-11-16 08:50 loop v1 建立。M0-D 第 1 块的评测已完成（见 m0/findings.md）；W1 和 W2 第一版都是 27/27，主控重跑过，变异测试 9/9 抓到；oracle 扩到 v2（31 个 case）；pocket-agent 已登记进 Orca。
- 2026-11-16 08:52 tt 授权在本地 loop/* 分支 commit，大提交推公开仓库；会话是 bypass 权限。检查点 a1ffa7c（loop/m0d）。启动 /loop。
- 2026-11-16 08:57 T1 done：oracle v2 共 31 个 case，SDK 31/31（主控重跑）；OkHttp 挂 3 个（null-finish、tls、deadline），留给 T3。T5 按 advisor 意见拆成 A / P / B / UI 四块；T5-A 已派给 worker A（ctx_32e1d95c03ad），oracle 是 loop/specs/T5-scenarios.json（19 个场景 + 变异矩阵）。
- 2026-11-16 09:04 T2 done：APK 大小 OkHttp +258 KB、SDK +15.4 MB → 倾向手写 OkHttp（findings 已写）。发现 E1（OCX 拒绝 10.0.2.2，要用 adb reverse）、E2（eco 返回 402）。T3 派给 W1，T5-P 派给 W2。
- 2026-11-16 10:02 tt 合盖导致 W1(T3)、W2(T5-P)、A(T5-A) 都断流报错；tt 已手动让它们继续，三个都是 live。LOOP.md 补了故障处理规则。
- 2026-11-16 10:21 验收 T3（OkHttp 31/31）、T5-A（39/39）、T5-P（Q1–Q5）；commit 4639275。启动 Codex 审 T4（ctx_0b564e3236bb，回执确认 gpt-6.1-sol xhigh）。T5-B 派给 A。真机：m0host 被银行 App 要求删除（R18），已用 install-existing 恢复；F2 复发一次后受控复测没复现；tt 打开了后台耗电和自启动；D3 的截图等 tt 回来再抓。
- 2026-11-16 10:36 D3 支付宝小号评测完成（tt 同意外发；eco 返回 402，换 commandcode）；R18 扩成「银行检测无障碍类 App 和 USB 调试」，写进 PLAN。Codex 第 1 轮审完：P1 × 7，全部接受，oracle v3 共 55 个 case，合同 KDoc 收紧；W2 改 runner，W1 改 OkHttp，已回复 Codex 说明处理结果。
- 2026-11-16 10:41 D3 done：微信分身是 0 个元素，只能靠图，树+图 13/24，y 坐标系统性偏移（D6）→ 新建 T8 定位对照实验。真机还剩 D1、D2、D4，等 T5-B 好了一起叫 tt。
- 2026-11-16 10:53 W2 完成 runner v3（含变异测试：路径改错 → 测试挂了）；OkHttp 快照 54/55，只剩 cancel 竞态没过，已通知 W1。T8 转给 W2 做（像素坐标、全分辨率、两段式放大）。
