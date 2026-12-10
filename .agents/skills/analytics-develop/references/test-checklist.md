# 测试清单：8 项通用 + 4 项场景专项

每一条都对应真实事故或现有代码防线。**所有事件/字段变更先做 A 组；只有采样、窗口、跨次聚合事件才要求 B 组。**不要为了凑满 12 项，给“既有事件加一个可选字段”硬写无关的窗口测试。

## A. 所有事件与字段变更必测（8 项）

### 1. 完整新形状与精确发射次数

- 新事件的完整对象能通过校验器。
- 发射点用 `toHaveBeenCalledWith` 锁完整对象；一个工具/动作只执行一次时，断言精确次数，不能只断言“至少调用一次”。

### 2. 多键被拒

塞一个未知键 → 校验失败，防止 validator 只检查必要键。

### 3. 缺必选键被拒

逐个删必选键，每个都要被拒；不要只测一个。

### 4. 可选字段缺键 ≠ 0

缺键时事件仍合法，读取、迁移、聚合都不得把它变成 0、false 或空串。

### 5. 可选字段出现则类型严格

`deviceId` 必须是 32 位小写 hex、`isLoggedIn` 必须是 boolean；非法值必须被拒。其他可选数值也应校验安全整数与非负性（若契约如此定义）。

### 6. 旧形状可读，迁移先于校验

全新事件没有上一版形状时标记 **N/A**，不要虚构历史版本。既有事件按流分别验证：

- **classic**：从旧 JSON 文件走 `preparePendingBatch`，证明迁移先于精确键集校验，并继续通过 `toHuaweiTracePayload` 生成实际上传 detail。
- **Magpie**：`preparePendingBatch` 只校验/选择 envelope，返回旧事件不代表可上传。必须继续断言迁移后的 payload 通过 `isMagpieAnalyticsEvent`，并完成脱敏、`transformMagpieAnalyticsEvent`、实际请求与正确 ack。可临时绕过迁移做一次反证：只取到队列但不上传的测试不算通过。

### 7. 队列与上传外壳往返

`enqueue → 读文件 → preparePendingBatch → 上传 payload` 全链路：

- 请求 body 是数组；
- 数组元素的 `detail` 是 JSON 字符串，不是对象；
- 事件键序稳定；
- 本地队列 envelope 字段不进入上传 payload；
- classic nullable 字段在 detail 中按 `nullToLocalizedString()` 转成字符串 `"null"`，不能把入队对象直接当 wire sample；
- Magpie 额外断言路径脱敏/HMAC 后的实际 payload，而不是只检查脱敏前 collector 对象。

### 8. HTTP 与业务码分开判定

两条流共用 `trace-response.ts` 的响应解析，但要分别断言所改流的实际请求、队列保留与 ack：

- HTTP 200 + `code:200` → accepted；
- HTTP 200 + `code:500` 或非 200 `errorCode` → rejected，保留事件；
- HTTP 200 + body 读取失败/超时 → unreadable，保留事件；
- HTTP 500 → 保留事件，即使 body 看似成功也不能 ack；
- 空 body、非 JSON、无业务码时按当前 `trace-response.ts` 契约退回 HTTP 状态判定。

## B. 采样、窗口、跨次聚合事件追加（4 项）

### 9. 窗口边界

- 首点即发（baseline，若设计如此）；
- 攒满 N 点关窗；
- 超过时间上限先关窗；
- 进程退出尾报，并等待最后一次 POST 完成。

### 10. 失败降级

读表失败 → 按设计整点丢弃或逐项剔除；部分样本缺字段 → 不得补 0；探测超时 → 先 resolve 再 kill，不留悬挂。

### 11. 并发与多实例

两个项目/两个会话同时跑：归属不串、尾报不丢、迟到 tick 在 stop 之后直接 return。普通单点事件没有这些状态时，本项不适用。

### 12. 时钟、顺序与编码

时间跨度用单调钟；外部命令输出不要假设排序，去重用 `Map` / `Set`；外部命令产出 JSON 时固定 UTF-8 并剥 BOM。只有真的调用外部命令或维护时间窗口时才需要对应断言。

## 跑法

```sh
cd packages/opencode && bun test --isolate --timeout 60000 test/plugin/analytics
cd packages/opencode && bun run typecheck
cd packages/opencode && bunx oxlint src/plugin/analytics src/plugin/analytics-magpie
```

不写恒真断言（例如输入已经保证 `x` 为真，再 `expect(x).toBe(true)`）；评审要专门检查测试是否真的能在旧实现上失败。
