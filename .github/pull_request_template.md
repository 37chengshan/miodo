## 改了什么 / What

## 为什么 / Why
<!-- 关联的规划项或用例，例如 FULL-PLAN F2、TEST-FLOW JD01 -->

## 测试证据 / Evidence
- [ ] CI 全绿（五个模块 + mika-loop-core + assembleDebug）
- [ ] 新测试做过变异验证（撤掉修复后变红）
- [ ] 证据目录：`loop/evidence/<任务号>/`

## 真机 / Device
- [ ] 不需要
- [ ] vivo 已验证：用例 ID、APK 提交号、结果

## 风险与回退 / Risk
- [ ] 不涉及密钥、日志里没有 key / Authorization
- [ ] 不涉及授权、发送、付款路径；如果涉及，写明 DispatchGate / Stop 的验证
