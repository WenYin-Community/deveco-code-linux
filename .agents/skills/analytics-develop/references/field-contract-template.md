# 打点数据契约模板（阶段 2 产出物）

复制本文件为 worktree 根的 `<EventName>-data-format.md` 后填写。用户逐条确认这份文档后，才允许进入实现。完整、真实存在的事件样本见 [example-event.md](example-event.md)（`DevEcoCodeSession`）。

## 0. 一句话说明

> 新增 `<EventName>` 打点事件，____（采什么），按 ____ 归类/聚合，____（节奏）上报。

## 1. jsonc 示例

要求：
- 一条**完整**事件，键按发射顺序排列；不要只写字段片段。
- 既有事件优先使用真实抓包/实测值；全新事件在实现前可用明确标注的合成契约值，不得冒充实测，并须在阶段 6 用真实抓包替换。标识符脱敏，但不能破坏类型或格式。
- 每个键行尾中文注释：含义 + 单位。
- 可选字段标 `(可选)`，并写清“缺键表示什么”。

下面只演示注释格式，**不是完整事件，不可直接作为校验器样例**：

```jsonc
{
  "sourceType": "DevEco-Code-Cli",     // 由 createEnvironmentFields(version()) 生成
  "sourceVersion": "1.19.4",           // 客户端版本
  "pluginVersion": "",                 // IDE 插件版本，CLI 为空串
  "os_arch": "arm64",
  "os_name": "darwin",
  "os_version": "27.2.0",
  "sessionid": "ses_…",                // 会话标识
  "projectId": "…",                    // 项目标识
  "inputTokens": 166,                  // 非缓存输入 Token
  "cacheTokens": 18944                 // (可选) 缺键 = Provider 未上报，不等于 0
}
```

填写完整契约时，以 `example-event.md` 的完整度为基准，并补上本事件全部字段。

## 2. 字段表

| 键 | 类型 | 单位 | 必选 | 缺键语义 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `sessionid` | string | — | 是 | — | |
| `inputTokens` | integer ≥ 0 | Token | 是 | — | 非缓存输入 |
| `cacheTokens` | integer ≥ 0 | Token | 否 | Provider 未上报 | 实测 0 才写 0 |

## 3. 上报侧（classic 示例）

```http
POST /codeGenie/cli/trace/upload HTTP/1.1
Content-Type: application/json
sender: deveco-code             # 登录与匿名均使用；匿名时省略 authorization
authorization: <token>          # 仅取得 token 时带，token 原文无 Bearer 前缀
deviceid: <32 位小写 hex>
```

body 是数组，每个元素的结构如下。Magpie 使用自己的上传器和明细契约，不要复制本节的 classic 请求头与隐私规则：

```jsonc
[
  {
    "action": "<EventName>",
    "detail": "<事件 JSON 字符串>",
    "timestamp": 1795503643694,
    "countryCode": "CN" // 上传时从 country.region.xml 读取；未知时默认 CN
  }
]
```

`countryCode` 是 payload 顶层必选键，不进入事件 `detail`；读不到合法两位国家码时默认 `CN`。

classic 的 `toHuaweiTracePayload()` 会把事件里的 JSON `null` 递归转换为字符串 `"null"` 后再写入 `detail`；wire sample 必须反映这一实际上传形状。

云端业务失败也可能返回 HTTP 200，必须结合业务码：

```jsonc
{"code":200,"message":"success"}                                    // 已接收
{"code":500,"message":"Upload count exceeds the limit!"}            // 配额拒绝
{"errorCode":5002,"errorMsg":"... authorization is null."}          // 缺鉴权
```

## 4. 确认清单

- [ ] action 名与拼写
- [ ] 每个键名（跨平台中性；不与既有同名字段冲突）
- [ ] 单位与精度
- [ ] 必选/可选，缺键语义
- [ ] 键序
- [ ] 隐私（classic）：无本机完整路径、提示词、模型回答、代码内容、硬件指纹或 token
- [ ] 隐私（Magpie）：`query/answer` 遵循独立 Improvement 契约；核对 collector 初次路径脱敏、uploader 授权与入队前二次脱敏、失败上下文裁剪及实际上传 payload，不得套用 classic 的内容禁令删除必填字段

## 5. 兼容性声明（写进 PR 说明）

- 旧版本客户端读到本事件的表现：____（通常：丢弃）
- 是否需要 bump schema 版本：**否**（bump 会清空 pending 队列；确有需要必须写明数据丢失可接受）
- 旧形状是否仍需可读：____（全新事件可写 N/A；既有事件必须给旧形状用例，Magpie 还需验证实际上传与 ack）
