# 链路导览：事件从产生到落云

路径均为仓库相对路径，只列 develop 当前存在的模块。

## classic 标准事件时序

```mermaid
sequenceDiagram
    participant Emit as 发射点<br/>(analytics-plugin.ts / 工具 / 命令)
    participant Fact as events.ts<br/>createEnvironmentFields
    participant Coll as collector.ts<br/>(可选，跨次聚合)
    participant Up as uploader.ts
    participant Store as storage.ts<br/>pending 队列 + 精确校验
    participant Resp as trace-response.ts
    participant Cloud as trace 服务

    Emit->>Fact: createEnvironmentFields()（env 六字段）
    Fact-->>Emit: 环境字段
    Emit->>Coll: 需要聚合时 buildEvent() / 取得快照
    Coll-->>Emit: 完整事件对象
    Emit->>Up: upload({ action, event })
    Up->>Up: config.enabled + fresh isEnabled() 隐私门禁
    Up->>Store: enqueuePendingEvent()
    Note over Emit,Store: 标准事件必须经 upload()；storage 自身没有隐私门
    Up->>Store: flush 时 preparePendingBatch()（迁移、过滤非法事件并选批）
    Up->>Cloud: POST（数组元素为 {action, detail, timestamp}）
    Cloud-->>Resp: HTTP 状态 + body
    Resp-->>Up: accepted / rejected / unreadable
    Up->>Store: ackPendingEvents()（仅 accepted 且 HTTP 2xx）
```

classic 的 `toHuaweiTracePayload()` 会在序列化 detail 前递归把 null 转成字符串 `"null"`；数据契约要区分入队对象与实际上传形状。

D2A 有自己的账号门禁、fresh 隐私检查和交付协议，不走上述“标准事件可匿名”的假定；新增或修改 D2A 时必须单独画清并验证 `pushD2a()` 链路。

## 文件职责

| 文件 | 职责 | 改它的时机 |
| --- | --- | --- |
| `analytics/types.ts` | classic 事件接口（按 action 一接口） | 新增 classic 事件 / 字段 |
| `analytics/events.ts` | `createEnvironmentFields(version())` 等工厂 | classic 环境字段变化 |
| `analytics/analytics-plugin.ts` | classic 会话、斜杠命令、Attribution、D2A 等发射点 | 会话生命周期内发射；注意 D2A 账号门禁 |
| `analytics/collector.ts` | classic 跨次累加（会话级汇总） | classic 事件需要聚合 |
| `analytics/storage.ts` | classic pending 队列、schema、精确键集、旧形状迁移 | 每次 classic 加字段都必须动 |
| `analytics/uploader.ts` | classic 组包、退避重试、ack、null 转换 | classic 上报节奏/重试/线上形状 |
| `analytics/trace-response.ts` | 业务码判定、响应日志脱敏与退避辅助 | 响应协议变化时检查 rejected / unreadable / ack |
| `analytics/event-dump.ts` | 本地 JSONL 落盘 | 排障记录结构变化 |
| `analytics/enabled.ts` | classic 标准事件隐私开关读取 | classic 采集门禁变化 |
| `analytics/install-id.ts` | classic 安装级标识读取 | body 的 `deviceId` 来源变化 |

## 关键常量

| 常量 | 值 | 位置 |
| --- | --- | --- |
| `ANALYTICS_SCHEMA_VERSION` | 13 | `analytics/storage.ts:53`（存储版本不符会清空 pending 队列） |

行号只用于跳转，修改常量后必须同步本页与 `red-lines.md`；代码标识符才是稳定检索入口。

## 队列与观测

- 队列在本地数据目录 `<data>/analytics/` 下；classic 上传日志位于 `<data>/analytics/log/analytics.log`。
- `DEVECO_ANALYTICS_DUMP=1` 触发 `<data>/analytics/dump/events-YYYY-MM-DD.jsonl`。
- dump 首行可以是 `_meta`，后续记录按 `phase` 分为 `enqueue`、`enqueue-rejected`、`drop-on-read`、`upload`；**不是一行一条完整事件**。
- 统计发射次数时按 `phase="enqueue" + action + queueId` 筛选；核对实际上传形状时看 `phase="upload"` 的 payload。不能用文件行数判断发射次数。
- **没有日志不代表没触发**，也可能是门控从未通过；没有 upload 记录也不能直接认定入队失败，要结合 phase 排查。
