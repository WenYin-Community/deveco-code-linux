# 真实事故与代码防线：症状、真因、检查动作

设计前先扫一遍。以下案例均来自仓库已有事件或已发生过的修复；不再把未合入的 Runtime 采样分支当作 develop 现状。每条共同点都是：**代码看起来对，但真实数据行为不对**。

## 1. classic 发射点加了字段，上传时却被静默丢弃

- 症状：本地事件有字段，云端没有；测试如果只构造内存事件仍可能全绿。
- 真因：classic 的 `storage.ts` 使用精确键集，interface 和发射点加了键，但 `aiSessionEventKeys()` / 对应校验器没加，`preparePendingBatch` 在读队列时过滤掉。
- 检查动作：队列测试必须走 `enqueue → preparePendingBatch`，并同时断言“完整新形状可过、多一个未知键会被拒”。

## 2. classic 旧字段迁移写了，但旧事件仍在升级后消失

- 症状：新版本发布前构造的旧队列，升级后没有上传。
- 真因：精确键集校验先于迁移执行，带旧 `loginState` 的事件已经因多键/缺新键被过滤，后面的 `loginState → isLoggedIn` 迁移永远拿不到它。
- 检查动作：迁移必须发生在校验之前；用真实旧 JSON 文件跑完整读路径，不要直接调用迁移函数就算测过。当前防线见 `storage.ts` 的 `migrateLegacyLoginState` 注释与调用顺序。

## 3. “未采集”被写成实测 0

- 症状：缓存命中率或 Token 均值异常，缺数据与真实零值无法分开。
- 真因：Provider 没给缓存明细时补 `cacheTokens: 0`，或聚合时把缺键快照当 0 累加。`inputTokens` 只计非缓存输入，全量命中缓存时它本来就可以是 0。
- 检查动作：分别构造“缺键”“实测 0”“全量缓存命中”三种输入；断言缺键保持缺键，且 `inputTokens + cacheTokens` 才对应 `prompt_tokens`。当前 `collector.ts` 对 `cacheTokens` 使用条件展开。

## 4. classic HTTP 200 被当作业务成功

- 症状：日志显示上传成功，云端查不到数据。
- 真因：trace 接口业务失败也可能返回 HTTP 200，成败在 body（`code:200` 成功；`code:500` 配额拒绝；`errorCode:5002` 参数错误）。只看状态码会把拒绝批次 ack 并删队列。
- 检查动作：覆盖 `code` 与 `errorCode` 两种错误体；分别断言 HTTP 非 2xx、业务拒绝、body 不可读都保留队列。当前判定在 `trace-response.ts`。

## 5. classic 同一工具执行被记录两次

- 症状：工具调用次数约为真实值两倍，但事件形状完全合法，校验器不会发现。
- 真因：历史上拆分工具完成钩子并增加构建早返回分支时，把 `recordToolExecution` 复制到了两个分支；一次执行走了两次计数。
- 检查动作：对一次 builtin、custom、MCP、Skill 执行分别断言精确记录次数，不只断言“被调用过”；修复后每次执行只能记录一次。

## 6. 一条读不懂的 Magpie 事件堵住整批上传

- 症状：本地队列持续增长、上传请求为零，后续合法事件也发不出去。
- 真因：旧实现每轮取同一批并做完整 payload 转换，队首坏数据抛错会让整批失败；载入时直接过滤并回写还会让坏数据静默消失，无法排障。
- 检查动作：读盘先只校验信封，再让 `preparePendingBatch(limit, exclude)` 跳过本轮不可读项；不可读项不占批次名额、不被 ack，丢弃必须留下 dump/日志。当前实现见 magpie `storage.ts` 的 `isPendingEnvelope` 与 `uploader.ts` 的 `unreadable` 排除集合。
