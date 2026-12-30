# 上报协议（请求头 / 请求体 / 业务码）

本页描述 classic 标准 Analytics 流。Magpie 有独立上传器；日志回执与安装器也访问同一 trace 端点，但事件契约不同。修改共享协议时还要检查 `packages/opencode/src/cli/cmd/debug/log-export.ts`、`install` 与 `install.ps1`，不能只审 analytics 目录。

## 请求

```http
POST <trace 服务地址>/codeGenie/cli/trace/upload HTTP/1.1
Content-Type: application/json
sender: deveco-code
authorization: <access token 原文>  # 仅拿到 token 时带；没有 Bearer 前缀
deviceid: <32 位小写 hex>          # 请求头设备标识
```

body 是**数组**，每个元素恒为四键：

```jsonc
[
  {
    "action": "DevEcoCodeSession", // 事件 action，决定下游列映射
    "detail": "{...事件 JSON...}",  // 字符串化的完整事件，不是对象
    "timestamp": 1795503643694,     // 上传时刻（毫秒）
    "countryCode": "CN"             // 上传时从 country.region.xml 读取的国家码；未知时默认 CN
  }
]
```

`countryCode` 在 payload 顶层，不进入 `detail` 事件体。来源是本地共享文件
`~/.config/deveco/country.region.xml`（登录写入、启动回填），每次上传读一次；文件缺失或
内容非法时默认 `CN`（包括未登录/匿名场景）。未登录上传只要能读到实际国家码就带上实际值。

## 登录态与身份

| 场景 | sender | authorization / 上传行为 |
| --- | --- | --- |
| 已登录且取得 token | `deveco-code` | 带 token 原文，正常认证上传 |
| 真正未登录 | `deveco-code` | 省略整个请求头，匿名上传；不降级为 `deveco-cli` |
| 已登录但暂时取不到 token | 不发起请求 | 记录 `Authentication unavailable`，保留队列并进入退避；**不得匿名降级** |

门禁：classic 标准事件只受隐私开关控制；D2A 仍有账号门禁。Magpie 按账号与工具改进计划授权。

`deviceid` 请求头与 body 的可选 `deviceId` 不是同一来源：body 只使用安装级 install id，不得把硬件派生的请求头值复制进事件。

classic 的 `toHuaweiTracePayload()` 在生成 `detail` 前会递归执行 `nullToLocalizedString()`：事件里的 JSON `null` 到 wire 中会变成字符串 `"null"`，包括 `isFirstBuildSuccess`、`isFinalBuildSuccess`、`uiVerificationModel`、`firstBuildElapsed`、`finalBuildElapsed`。因此入队事件示例不能直接当作下游 wire 类型契约，wire sample 必须展示转换后的 detail。

## 响应判定

服务端业务失败也可能返回 HTTP 200，成败必须结合 HTTP 状态与 body：

```jsonc
{"code":200,"message":"success"}                         // 已接收（不代表已入分析表，下游异步）
{"code":500,"message":"Upload count exceeds the limit!"} // 配额拒绝
{"errorCode":5002,"errorMsg":"... authorization is null."}
{"errorCode":4016,"errorMsg":"invalid accessToken"}
```

当前实现（`uploader.ts` + `trace-response.ts`）：

1. 非 HTTP 2xx → 失败并保留批次，即使 body 里写了 `code:200` 也不能 ack。
2. body 读取失败或超时 → `unreadable`，失败并保留批次。
3. 可读 JSON 对象含 `code` 或 `errorCode` → 归一化为字符串后只有 `"200"` 算 accepted，其余都是 rejected。
4. 空 body、非 JSON、非对象 JSON 或没有业务码 → 不伪造业务结论，最终由 HTTP 2xx 决定是否 accepted。
5. 日志使用 `Upload succeeded: HTTP ...` 或 `Upload failed: HTTP ..., N event(s) retained`；业务码由 `describeTraceResponse` 输出。

配额维度由云端控制；客户端不得假设更换 `deviceId` 能绕过上传限制。

## 本地可观测性

- 事件落盘：`DEVECO_ANALYTICS_DUMP=1` → `<data>/analytics/dump/events-YYYY-MM-DD.jsonl`。
- classic 上传日志在 `<data>/analytics/log/analytics.log`。没有日志可能意味着门控从未通过，不能据此认定上传成功或失败。

## 设计要点

- 失败重试要指数退避 + 冷却窗口，避免即时重试风暴；
- 是否在业务失败时 ack 删除队列是产品决策，写进设计，不要顺手改；
- 事件体不得含本机路径、提示词、硬件指纹；`deviceId` 用安装级 install-id。
