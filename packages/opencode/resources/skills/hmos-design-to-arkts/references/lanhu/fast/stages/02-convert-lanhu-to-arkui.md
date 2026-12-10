# 02 设计并实现 ArkUI 页面

## 阶段入口

读取本次成功 stage-start 返回的 todoPayloadPath，原样把 .todos 调用一次 todowrite。同步成功后才执行以下工作。正常完成后 stage-complete --stage 2 --result passed；失败使用现有稳定 reason code blocked，并保存具体原因。

加载能力 hmos-d2a-lanhu-to-arkui（references/capabilities/hmos-d2a-lanhu-to-arkui/INSTRUCTIONS.md）全文，完整执行，传递 orchestrator、workflowStage=2、confirmationPolicy=auto-accept、runStatePath、runDir 和锁定 projectRoot。

执行前在 capability-invocation-ledger.json 记录该能力 invoked，成功后更新 completed。能力必须完成识别、方案、资源安装、页面与 Index 注册、初次构建；不要求人工确认，不得只生成代码就结束。

## 多设备适配（按需）

仅当 deviceScope 启用多设备适配时，在蓝湖 默认响应式基线证据后、Solution Design 前加载 `hmos-d2a-multidevice-adaptation`，传 `device_scope_path` 与 `adaptation_matrix_path=adaptation-matrix.json`；响应式基线不调度、不读外部包、不生成矩阵。与 hmos-d2a-responsive-layout-generator 同调度序列，仅在多设备适配已启用时在 `<designToArktsFastRunDir>/capability-invocation-ledger.json` 复用本 run 当前设计阶段的唯一 `invocationId`（阶段 2；Pixso 为阶段 5），先记录 `hmos-d2a-multidevice-adaptation` 的 `invoked`，矩阵及实际降级/openQuestions 校验完成后用同一 ID 更新为 `completed`；不得为两次状态生成不同 ID，未启用多设备适配 的路径不得写该记录。核心缺失不生成矩阵，条件缺失保留核心并可见降级。Full 仅在多设备适配已启用时把矩阵加入八文件快照成为九文件，Fast 纳入 auto-accepted 记录，不新增人工确认；确认后修改矩阵必须 revision；实现只读矩阵，不继承 Figma semantic-jsx。
