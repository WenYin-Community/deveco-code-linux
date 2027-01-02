# 红线与不可逆操作

## 1. schema 版本

- classic：`ANALYTICS_SCHEMA_VERSION = 13`（`packages/opencode/src/plugin/analytics/storage.ts:53`）

读取时存储版本不匹配会丢弃对应流的 pending 队列。所以：

- 加字段**不 bump**；
- 真需要 bump 时，在 PR 说明里写明“本地待传事件将丢失”，否则视为缺陷。

行号漂移时以常量名为准检索，并同步修订文档。

## 2. 五处同步

1. **类型**：classic 新事件继承 `AnalyticsEnvironmentFields`。
2. **发射点**：classic 的环境字段由 `createEnvironmentFields(version())` 生成。
3. **存储与校验**：classic 用 `hasExactKeys` + `Object.hasOwn`。
4. **测试**：classic 覆盖精确键集与 `preparePendingBatch`。
5. **文档**：数据格式文档与 wire sample，写清入队对象和实际上传形状。

漏 classic 第 3 处的后果：本地写成功，上传前被静默丢。

## 3. 缺键 ≠ 0

- 可选字段的缺键语义必须**逐字段定义**：`cacheTokens` 缺键是 Provider 未上报，`deviceId` 缺键是安装标识不可用，`isLoggedIn` 缺键是未观测，`buildCount` 缺键可能是旧队列未采集。
- 0、false、空串都是实测或明确值，不得拿来做“未知”的兜底。
- 写侧：没有数据就不写这个键，不要写 0。
- 累加器：遇到缺键的快照**跳过**该样本，不要把 `previous` 减掉（会造出负数或假 0）。
- 迁移函数：老字段改名时不要顺手补 `cacheTokens: 0` 之类——那会把“未采集”伪装成“实测 0”。

## 4. 旧形状与上传能力

### classic

- `preparePendingBatch` 会用当前校验器过滤，改变形状时要同时接受新旧形状（例：`isAiCodeAttributionEvent` 接受 5 键旧版与 13 键新版）。
- 字段迁移必须发生在精确键集校验之前（参考 `loginState → isLoggedIn`），否则旧事件会先被过滤，迁移永远执行不到。
- 测试还要走到 `toHuaweiTracePayload`，确认实际 detail 可生成。

队列兼容是单向的：旧版本读新事件可能无法上传，必须在 PR 说明里讲清。

## 5. 隐私与授权

### classic 标准事件

body 里禁止：

- 本机完整路径、项目目录名原文（需要维度时使用契约允许的聚合值或哈希）
- 提示词、模型回答、代码、文件内容、命令原文
- MAC 地址及任何硬件指纹（含其哈希）
- token、cookie、账号标识

`deviceId`（body）只能是安装级 id（安装器 `installer-install-id`，32 位小写 hex）；它与 `deviceid`（请求头）不是同一来源，不要混用。标准事件只受隐私开关控制；**D2A 是例外，仍保留账号门禁**。

新增“环境指纹类”采集（插件名、路径、进程名）属于不同同意层级：计数可随隐私开关，具名需走 Improvement 且先改同意文案。

## 6. 上传语义

- HTTP 200 ≠ 成功：读 body 的 `code` / `errorCode`；
- 业务拒绝与网络失败要分开处理（是否 ack 删除队列是产品决策，必须写进设计）；
- 重试要指数退避 + 冷却，避免即时重试风暴；
- 上传失败必须保留事件并写清“retained”还是“lost”；
- classic 已登录但 token 暂时不可用时不匿名降级：保留队列并等待后续认证路径，只有真正未登录才匿名上传。
