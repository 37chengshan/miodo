# Codex 第 4 轮（orca msg_f7899e6e2014，2026-11-16）
M0-C：FAIL（不变式还有漏洞）；M0-D：PASS 不变；E17 的结果（intent→dispatched→needs_reconcile，0 次输入）被认定为合法的失败即关闭（fail-closed）→ 结案。

见 orca 消息原文。要点：1）generation 只是本地快照计数，不代表设备内容的版本，IME 和应用元素分两次读；2）owner epoch 的单调性检查放在 admission 外面，可能回退；3）admission 内做了多次同步的 SET_TEXT/FOCUS；4）Interfaces.kt:66-74 的合同允许 rebind 等待，和 admission 互相矛盾。另外：一个本地锁做不到对第三方 UI「读取 + 生效」的原子性 → 安全声明要重新划定范围。
