# 02 - MasterGo 设计转换 ArkUI（需人工确认）

首次进入时读取 Controller 返回的 todoPayloadPath，将 .todos 原样同步一次 todowrite；恢复已确认阶段时不重复同步。

读取并执行 `references/mastergo/convert.md`，当前 variant=full，designSource=mastergo。只执行当前阶段。

## 多设备适配接入（wrapper 映射）

仅当 deviceScope 启用多设备适配时，在来源 响应式基线策略后、Solution Design 前按 convert.md 调用 `hmos-d2a-multidevice-adaptation`，传 `device_scope_path` 与 `adaptation_matrix_path=adaptation-matrix.json`；wrapper 不复制路由。与 hmos-d2a-responsive-layout-generator 同调度序列，仅在多设备适配已启用时在 `<designToArktsRunDir>/capability-invocation-ledger.json` 复用本 run 当前设计阶段的唯一 `invocationId`（阶段 2；Pixso 为阶段 5），先记录 `hmos-d2a-multidevice-adaptation` 的 `invoked`，矩阵及实际降级/openQuestions 校验完成后用同一 ID 更新为 `completed`；不得为两次状态生成不同 ID，未启用多设备适配 的路径不得写该记录。响应式基线不调度、不读外部包、不生成矩阵。Full 仅在多设备适配已启用时把矩阵加入现有八文件快照成为九文件，Fast 纳入 auto-accepted 记录，不新增人工确认。核心缺失不生成矩阵，条件缺失保留核心并可见降级；确认后修改矩阵必须 revision；实现只读矩阵，不继承 Figma semantic-jsx。
