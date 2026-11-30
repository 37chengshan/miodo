# 功能完整性迭代（2026-11-29）

当前直接指令：继续优化迭代完整功能。上一轮已完成，当前迭代不复用已结算的 Orca Task/Dispatch IDs。

目标：关闭已确认的代码缺口，补足端到端可用性；保留真实设备与发布验收的证据边界。

范围与约束：工作分支 37chengshan/backend-close；保留所有未知发送与历史证据；不读取凭据、不碰 exam/、不操作 vivo/5558、不安装额外 App；不修改另一个 owner 的 appui/src/main/java/dev/pocketagent/appui/ui/；仅沿用既有授权推送本分支，不合入/发布。自行完成，不派助手。

## Phase 1: 复核当前实现与设计最小补齐
Status: complete
- 核实跨 App 分段执行的引擎选择与 Mika 接口。
- 核实未知发送账本、恢复入口、用户核对能力与最小持久证据。
- 核实微信身份绑定：可靠资料、账号、候选消歧、标题变化；不发明无法由屏幕证明的微信内部 ID。
- 复核 cold session 与 Activity ledger 生命周期、日志分享调用入口。

## Phase 2: 修复代码并补针对性回归
Status: complete
- 跨 App 任务使用同一冻结引擎，发送结算接原审批/账本。
- 为进程重启提供完整、只读、不可自动重发的发送核对路径。
- 按主控最新指令仅交微信独立身份方案；采证由主控、实现由OMP，不在本轮改微信代码。
- 补齐 host 范围的 ledger 和诊断分享接线，保持现有 UI 架构。

## Phase 3: 集成验证与必要设备回归
Status: complete
- 每组修改先跑有区分力的回归。
- 最终运行五模块测试、voice 测试、模块边界与 unseeded assemble；完整输出检查 FAILED。
- 仅对新改动影响的场景使用 emulator-5560；不把不可执行真机项记录为通过。

## Phase 4: 独立自审与交付
Status: pending
- 逐条复核原阻塞能否关闭及仍需的真机证据。
- 更新报告，记录测试、提交和真实限制；提交并推送既有授权分支。

## Decisions
- 优先复用现有 SendLedger/SendRecoveryCard/MikaRun 接缝，避免新增执行或审批通道。
- 安全恢复需要明确区分本方发送记录与接收方已收信。

## 当前冻结与执行顺序
- 应用源码在full-5期间冻结，不继续添加假想优化；只修实际编译/测试/设备失败。
- full-5成功后提交剩余源代码/harness（普通记录回退兼容、结算来源、Voice测试同步等），记录真实counts/cache范围。
- 只安装同包unseeded APK到5560；先msg01、msg02各1次严格回归，再尝试真实Settings读版本→SMS填→发，检查实际是否进入分段Mika。
- 若可安全抓到一次新合成发送的Dispatching，进行一次进程终止/重启/本地主人核对测试；预期中断与F7失败不可冒充普通成功，独立验证不重发和持久证据。不得清未知账本或重复同一未知发送。
- 暂无微信原始profile/账号/会话身份资料，5560此前无微信；保持vivo归主控。所有当前代码/证据先具体交付，最后向主控请求真实微信资料/验收协作（不复用已结算Task/Dispatch IDs），不可声称全功能生产就绪。

## 当前追加派单（有效 IDs）
- task_a02f1b05cc16 / ctx_6bd462a8333c；terminal仍term_af1445ec-915d-4184-8f49-8fadc8f568fe。
- 修复release live thought中Title元数据泄漏；从thought产生处修，不做UI字符串过滤。截图已看；保留原完整功能目标作为活动任务。
- 用户再次确认5560归本轮；5558/release打包/集成由主控完成。完成最终源代码、测试、设备回归和报告后，用新IDs worker_done一次，不能复用旧task_b0213f498174。

整体生产目标未完成：main Messages输入区采集差异、微信独立身份和真实vivo/声学/长时恢复仍有阻塞。本轮代码、校验、失败证据和执行方案已完成整理，剩余由主控决定下一批，不能将phase complete解释为App生产达标。
