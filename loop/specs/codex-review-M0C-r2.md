# Codex 第 2 轮（orca msg_395720af552a，2026-11-16）
M0-C：FAIL；M0-D 选 OkHttp：PASS。
1. P0 没有文字的可点击控件、纯图标按钮 → 返回 NONE（SensitivityRules.kt:118/120/140）→ 应为 UNKNOWN，要审批。修复：T5-fix2（G31/E15）
2. P1 最终核对之后后端还要准备，canEnqueue 只检查 Stop → 修复：两阶段提交（G32/E16）
3. P1 IME 路径在任何 guard 之前就 ACTION_FOCUS/CLICK；EditorAction 对任何控件类型都接受 → 修复：G33/G34
4. P1 整个响应的 JSON 解析太宽松 → T4c，commit（60/60 + R8 回放 22/22）
5. P2 每次进程重启 generation 都从头算 → 修复：按 incarnation 区分（G35，E9 能 completed）
6. P2 UI 坐标发布有竞态、窗口透明边距拦触摸 → 主控 999bc91
