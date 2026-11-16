# Progress（只追加，不改旧行）
- 2026-11-16 08:50 loop v1 建立。M0-D 第 1 块的评测已完成（见 m0/findings.md）；W1 和 W2 第一版都是 27/27，主控重跑过，变异测试 9/9 抓到；oracle 扩到 v2（31 个 case）；pocket-agent 已登记进 Orca。
- 2026-11-16 08:52 tt 授权在本地 loop/* 分支 commit，大提交推公开仓库；会话是 bypass 权限。检查点 a1ffa7c（loop/m0d）。启动 /loop。
- 2026-11-16 08:57 T1 done：oracle v2 共 31 个 case，SDK 31/31（主控重跑）；OkHttp 挂 3 个（null-finish、tls、deadline），留给 T3。T5 按 advisor 意见拆成 A / P / B / UI 四块；T5-A 已派给 worker A（ctx_32e1d95c03ad），oracle 是 loop/specs/T5-scenarios.json（19 个场景 + 变异矩阵）。
- 2026-11-16 09:04 T2 done：APK 大小 OkHttp +258 KB、SDK +15.4 MB → 倾向手写 OkHttp（findings 已写）。发现 E1（OCX 拒绝 10.0.2.2，要用 adb reverse）、E2（eco 返回 402）。T3 派给 W1，T5-P 派给 W2。
- 2026-11-16 10:02 tt 合盖导致 W1(T3)、W2(T5-P)、A(T5-A) 都断流报错；tt 已手动让它们继续，三个都是 live。LOOP.md 补了故障处理规则。
