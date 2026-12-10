# 填好的契约样本：DevEcoCodeSession

本例对应 develop 已存在的 classic `DevEcoCodeSession`，不是待合入功能的假想事件。数值取自真实抓包样本；会话、消息、项目与安装标识均替换为脱敏示例值。字段形态与键序按当前 `collector.ts` 的 `buildEvent()` 补齐。

> `DevEcoCodeSession` 在一次 AI 交互结束时上报，聚合该交互的模型、文件变更、工具调用、构建结果与 Token 用量；不包含用户 query、模型 answer 或文件路径列表。

```jsonc
{
  // ---- 环境字段（由 createEnvironmentFields(version()) 生成，禁手写）----
  "sourceType": "DevEco-Code-Cli",        // CLI；IDE 插件为 DevEco-Code-Plugin
  "sourceVersion": "0.0.0",               // 客户端版本；开发构建可能为 0.0.0
  "pluginVersion": "",                    // IDE 插件版本；CLI 为空串
  "os_arch": "arm64",                     // CPU 架构
  "os_name": "darwin",                    // process.platform
  "os_version": "27.2.0",                 // os.release()

  // ---- 采集时刻观测（可选；缺键 = 未观测，不是默认值）----
  "deviceId": "3f2a1b4c5d6e4f708a9b0c1d2e3f4051", // 安装级 install id，32 位小写 hex
  "isLoggedIn": false,                    // 实测未登录；false 不等于缺键

  // ---- 会话上下文 ----
  "providerId": "deepseek",               // 当前模型 Provider
  "modelId": "deepseek-flash",            // 当前模型
  "sessionid": "ses_01JYC8A7M4E2N6P9Q3R5T7V8X0",
  "messageId": "msg_01JYC8A8B1C2D3E4F5G6H7J8K9",
  "agentName": "unknown",                 // 未解析到 Agent 时的实际值
  "taskType": "default",                  // default / A2H / D2C
  "projectId": "9979b846-c4d7-44fb-9661-fb80845fcba0", // 本地稳定工程 UUID
  "bundleName": "",                       // 非 HarmonyOS 工程为空串

  // ---- 文件与工具聚合（只上传计数，不上传路径列表）----
  "modifiedFileCount": 0,                 // 去重后的修改文件数
  "totalAdditions": 0,                    // 新增行数合计
  "totalDeletions": 0,                    // 删除行数合计
  "operations": {
    "builtinTools": [],                   // 内置工具调用统计
    "mcpTools": [],                       // MCP 工具调用统计
    "skillTools": [],                     // Skill 工具调用统计
    "customTools": [],                    // 自定义工具调用统计
    "devecoCliCommands": []               // devecocli 前两级命令归桶
  },
  "toolExecutions": [],                   // 工具级耗时与成功状态；本例未调用工具

  // ---- 耗时与构建 ----
  "totalElapsed": 1205,                   // 本次 AI 交互总耗时，ms
  "firstResultElapsed": 899,              // 提交到首个文本增量，ms
  "isFirstBuildSuccess": null,            // 无构建为 null
  "isFinalBuildSuccess": null,            // 无构建为 null
  "buildCount": 0,                        // 当前采集器总是写；校验器为旧队列允许缺键

  // ---- UI 校验与 Token ----
  "uiVerificationModel": null,            // 未执行 UI 校验
  "uiReconstructionScore": -1,            // -1 = 未执行还原评分，不参与平均值
  "inputTokens": 166,                     // 非缓存输入 Token
  "outputTokens": 2,                      // 输出 Token，不含推理 Token
  "cacheTokens": 18944,                   // 可选；缺键 = Provider 未上报缓存明细

  // ---- 构建耗时与工作流 ----
  "firstBuildElapsed": null,              // 无构建为 null
  "finalBuildElapsed": null,              // 无构建为 null
  "workflow": ""                          // 最后一次工作流信号；没有时为空串
}
```

这里展示的是**入队时**的完整事件对象，不是可直接交给下游的 wire 类型契约。上传时 `toHuaweiTracePayload()` 先递归执行 `nullToLocalizedString()`，再序列化为 `detail` 字符串，并把 `{action, detail, timestamp}` 作为请求数组的一个元素发送。因此本例的 `isFirstBuildSuccess`、`isFinalBuildSuccess`、`uiVerificationModel`、`firstBuildElapsed`、`finalBuildElapsed` 在实际 detail 中都是字符串 `"null"`，不再是 JSON `null`。制作 wire sample 时必须展示转换后的值。

## 这份样本示范了五条规则

1. **键序以发射点为准**：环境六字段之后是 `deviceId`、`isLoggedIn`，最后才是 `firstBuildElapsed`、`finalBuildElapsed`、`workflow`。接口声明顺序不等于运行时的对象键序。
2. **“当前会写”与“旧队列必须有”要分开**：当前 `buildEvent()` 会写 `buildCount`，但 `storage.ts` 仍把它列为条件键，因为旧版本已经入队的事件没有这个字段。
3. **缺键语义不能合并**：`cacheTokens` 缺键是 Provider 未上报；`isLoggedIn` 缺键是采集时未观测；`deviceId` 缺键是取不到安装标识。三者都不能用 0、false 或空串代替。
4. **Token 口径可核对**：本例 `inputTokens + cacheTokens = 166 + 18944 = 19110`，对应 Provider 的 `prompt_tokens`；`inputTokens=0` 也可能只是输入全部命中缓存。
5. **聚合结果不等于内容授权**：`modifiedFileCount`、增删行数和工具计数可以上报，不代表可以顺带上传文件路径、diff、query 或 answer。

## 对照源码

- 字段定义：`packages/opencode/src/plugin/analytics/types.ts` 的 `AiSessionEvent`
- 发射顺序：`packages/opencode/src/plugin/analytics/collector.ts` 的 `buildEvent()`
- 键集与旧形状兼容：`packages/opencode/src/plugin/analytics/storage.ts` 的 `aiSessionEventKeys()`、`isAiSessionEvent()`
- 上传外壳：`packages/opencode/src/plugin/analytics/uploader.ts` 的 `toHuaweiTracePayload()`
