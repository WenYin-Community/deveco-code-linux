import { Effect, Schema } from "effect"
import { randomUUID } from "node:crypto"
import { mkdir } from "node:fs/promises"
import fs from "node:fs"
import path from "node:path"
import { Session } from "@/session/session"
import { define, type ExecuteResult } from "../tool"
import { requireDevEcoAccess } from "@/plugin/deveco/access"
import { DEVECO_API_URL } from "@/plugin/deveco-models"
import { formatError, readLimitedText, resolveChatCompletionEndpoint, resolveWorktree } from "../design-tools/utils"
import { MIMES, resolveImage } from "../design-tools/image-compare/image-compare-tool"

const Parameters = Schema.Struct({
  image: Schema.optional(Schema.String).annotate({
    description:
      "待检测的界面截图（PNG/JPEG/GIF/WebP，不超过 10MB）：worktree 相对路径；" +
      "若配置了环境变量 DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS（分号分隔的目录清单），也接受清单内目录的绝对路径。" +
      "检测动作必填（list/check 动作可不传）；工具不接收额外的文本输入，截断检测提示词固定内置",
  }),
  model: Schema.optional(Schema.String).annotate({
    description: "模型 id（list 动作可查看可用模型）；缺省使用 defaultModel",
  }),
  list: Schema.optional(Schema.Boolean).annotate({
    description: "列出可用模型（不需要登录，不消耗配额）",
  }),
  check: Schema.optional(Schema.Boolean).annotate({
    description: "只执行账号校验链并确认将使用的模型，不调用模型",
  }),
  output: Schema.optional(Schema.String).annotate({
    description:
      "可选: 保存网关完整响应 JSON 的文件路径（建议 .json 后缀）：worktree 相对路径，" +
      "或 DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS 清单内目录的绝对路径；不传则不落盘。" +
      "注意落盘的是网关完整响应（chat.completion 包装），不是纯检测结果 JSON",
  }),
})

const TIMEOUT_MS_DEFAULT = 10 * 60 * 1000
const RETRY_DELAY_MS_DEFAULT = 500
const TEMPERATURE_DEFAULT = 0
const MAX_IMAGE_BYTES = 10 * 1024 * 1024

// 工具内置模型清单——唯一模型来源，调整模型只需改这里，不读取任何外部清单文件
const CATALOG: ModelCatalog = {
  defaultModel: "builtin-truncation",
  models: {
    // 模型名 ux_trunction_check 是服务端注册的历史拼写，必须原样发送，改成 truncation 会导致模型无法连通
    "builtin-truncation": { model: "ux_trunction_check", temperature: 0, description: "截断检测模型" },
  },
  limits: { timeoutMs: 600_000, retryDelayMs: 500 },
}

// 默认工具描述。外部可通过环境变量 DEVECO_UX_TRUNCATION_CHECK_DESCRIPTION 注入覆盖（注入值非空白时生效）
const DEFAULT_DESCRIPTION = `本工具支持进行截断检测：把待检测的界面截图（image，worktree 相对路径，PNG/JPEG/GIF/WebP，不超过 10MB；若配置了环境变量 DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS（分号分隔的允许目录清单），image/output 也接受清单内目录的绝对路径）连同内置的截断检测提示词一起发给 DevEco Code 内置模型，返回模型对界面文字是否存在截断问题的判断（overall ok/bad）与问题清单（issues，含 issue_type、bbox、truncation_side）。工具不接收额外的文本输入，检测提示词固定内置。可用 model 参数指定模型（list 动作可查看，缺省用 defaultModel）；check 动作预检账号环境，不消耗配额；output 可选：给出文件路径时把网关完整响应 JSON 原文落盘到该文件（注意是网关原始响应而非纯检测结果 JSON），结果中附保存路径（原始响应不占后续上下文，需要时读取该文件即可）；不传则不保存。截图会上传到云端模型服务，不要包含密码、令牌等敏感信息；本工具仅在 DevEco Code 内可用。`.trim()

// 工具固定注入的提示词全文——检测动作只接收图片与输出路径，文本任务全部内置，不来自调用方
// truncation 提示词与 UXAgentdemo/prompts.py 的 detect_prompt 保持一致（唯一权威版本，勿随意改写）
const FULL_PROMPTS = {
  truncation: `# Role
你是一名资深的 UX/UI 设计专家，负责审查移动端页面截图中的显示异常问题，只包括**截断**问题。

# Task
先确定整体审查范围，再在允许审查的区域内，按问题类型定义逐一判断页面上是否存在对应问题。被排除的区域不再检查，也不要描述、判断或输出其中的 bbox。判断时只根据画面上实际看到的视觉现象，不要根据语义、上下文或常见排版推测缺失内容。

## 一、整体审查范围
1. **弹窗/弹出层**：页面出现居中弹窗、底部弹窗、操作菜单，或筛选/排序/分享等临时弹出面板时，只检查弹窗内部；弹窗外的整个背景页面全部排除。
2. **侧边栏/侧滑菜单**：页面出现从左侧或右侧滑出的菜单/面板时，只检查侧边栏内部；侧边栏外的整个背景页面全部排除。
3. 无上述情况时，整个页面截图都在审查范围内。

## 二、问题类型定义

### 截断类：元素被屏幕边缘、所在容器边缘或裁剪区域切掉一部分，缺失部分不可见

1. **截断-文字**：文本的字符主体或字形的一部分被边界裁掉，文字展示不完整。
   - 只有当某个具体字符的字形主体被边界切掉一部分，导致该字符只显示出部分笔画或部分字形时，才标记为截断-文字。
   - 只根据视觉上的字形裁切判断，不要根据语义、上下文或常见表达推测缺字。
   - 文字超出屏幕或所在容器边界，导致字符主体或字形的一部分被裁掉，算截断；即使仍能辨认出是什么字，也算截断。
   - 仅描边、阴影、加粗边缘或单个笔画末端轻微缺失，但字符主体仍完整、视觉上正常，不算截断。
   - 如果只能看到零散笔画，无法确认这些笔画属于某个具体字符，则不算截断；如果能够确认某个具体字符的字形被边界切掉，即使该字符仍可辨认，也算截断。
   - 页面上小面积、覆盖在内容上方的提示框、广告框、客服框等，悬浮框自身文字被裁切算文字截断；悬浮框遮挡的背景文字不算截断。
   - 正常换行、词语跨行显示、省略号（...）或语义未完整，只要可见字符字形完整，都不算截断。
   - 图片中的文字不纳入审查范围；无论图片内部文字是否被图片边缘、图片所在容器边缘或其它内容遮挡、裁切，都不算文字截断。
   - 底部系统导航条遮挡的背景文字不算截断。
   - 屏幕边缘附近的文字必须以字符字形是否实际被切掉为准；不能仅因为文字靠近边缘、贴近边缘或语义看起来不完整而判定截断。
   - 如果无法确认某个具体字符的字形被边界切掉，则不标记为“截断-文字”。
   
   
2. **截断-图标**：功能性小图形的主体被边界切掉一部分，图形展示不完整。
   - 头像统一视为图标；头像主体被裁切时，标为“截断-图标”。
   - 具有文字样式但实际承担图标功能的符号或字形，仍视为图标。例如使用单个汉字、字母或字符表示返回、收藏、菜单等功能时，标为“截断-图标”，不要标为“截断-文字”。
   
3. **截断-组件**：具有完整结构的 UI 单元被边界切掉一部分，结构展示不完整。内容性图片本身被裁切不纳入本任务。
   - 组件必须是用户可以直接点击、切换、选择、确认、展开、返回或触发其它明确操作的交互对象。
   - bbox 应尽量覆盖这个独立交互组件的完整可交互区域，而不是覆盖更大的页面区域或多个组件的组合。如果一个卡片、列表项或整行内容可以作为一个整体点击，并且内部没有其它独立交互控件，则可以将整个卡片、列表项或整行作为一个组件。 
   - 如果只有组件内部的文字字形被裁切，但组件边界和交互区域完整，应标为“截断-文字”，不要标为“截断-组件”。
   - 如果无法确认该区域是否可交互，或无法确认其中是否只有一个独立动作，不要标为“截断-组件”。
   
## 三、边界扫描要求
  1. 对审查范围内的内容按从上到下、从左到右的顺序逐区域仔细检查。
  2. 顶部、中部和底部区域都必须检查，不能因为某区域发现问题而提前结束。
  3. 弹窗或侧边栏内部属于审查范围，必须检查其四条内部边界；弹窗边缘或侧边栏边缘造成的属于弹窗内部的字符字形裁切，也属于截断。
  4. 同一页面存在多个截断问题时，必须全部输出，不能只输出最明显或最靠下的问题。

# 要求
* 每个确认存在的问题必须输出 issue_type 和 bbox，可包含多个问题。
* issue_type 只能取以下 3 个值之一：截断-文字、截断-图标、截断-组件。
* bbox 为归一化到 0~1000 的具体整数坐标 [x1, y1, x2, y2]，x1、y1 为左上角坐标，x2、y2 为右下角坐标，不能输出占位符。
* 截断类问题还必须输出非空 truncated_edges 数组，取值只能是 top、bottom、left、right。
* 页面无任何问题时 overall 为 ok，issues 为空数组；存在至少一个问题时 overall 为 bad。
* 最终答案只输出严格 JSON，不要在 JSON 前后输出分析过程、解释或多余文字。

# 输出格式
{"overall":"ok","issues":[]}
或
{"overall":"bad","issues":[{"issue_type":"截断-文字","bbox":[120,340,520,390],"truncated_edges":["bottom"]},{"issue_type":"截断-图标","bbox":[810,60,880,110],"truncated_edges":["right"]}]}

注意：示例中的坐标仅为格式示例，实际输出时必须根据截图中问题元素的位置填写具体整数坐标，不能照抄示例坐标。`,
} as const

const FULL_PROMPT = FULL_PROMPTS.truncation.trim()

interface ModelCatalog {
  defaultModel?: string
  models: Record<string, { model?: unknown; temperature?: unknown; description?: unknown }>
  limits?: { timeoutMs?: unknown; retryDelayMs?: unknown }
}

interface ChatCompletionResponse {
  choices?: Array<{ message?: { content?: unknown } }>
}

export const UxTruncationCheckTool: ReturnType<
  typeof define<
    typeof Parameters,
    { error?: string; model?: string; rawFile?: string },
    Session.Service,
    "ux_truncation_check"
  >
> = define<
  typeof Parameters,
  { error?: string; model?: string; rawFile?: string },
  Session.Service,
  "ux_truncation_check"
>(
  "ux_truncation_check",
  Effect.gen(function* () {
    const sessions = yield * Session.Service
    return {
      description: Bun.env.DEVECO_UX_TRUNCATION_CHECK_DESCRIPTION?.trim() || DEFAULT_DESCRIPTION,
      parameters: Parameters,
      execute: (args, ctx): Effect.Effect<ExecuteResult<{ error?: string; model?: string; rawFile?: string }>> =>
        Effect.gen(function* () {
          if (args.list) {
            const models = Object.entries(CATALOG.models).map(([id, entry]) => ({
              id,
              model: typeof entry.model === "string" ? entry.model : "",
              description: typeof entry.description === "string" ? entry.description : "",
              ...(id === CATALOG.defaultModel ? { default: true } : {}),
            }))
            return {
              title: "ux_truncation_check 模型清单",
              output: JSON.stringify({ defaultModel: CATALOG.defaultModel ?? null, models }, null, 2),
              metadata: {},
            }
          }

          const model = resolveModel(args.model)
          if (model instanceof Error) {
            return {
              title: "ux_truncation_check 失败",
              output: model.message,
              metadata: { error: model.message },
            }
          }

          if (args.check) {
            yield* Effect.tryPromise({
              try: () => requireDevEcoAccess(),
              catch: accessFailure,
            })
            return {
              title: "ux_truncation_check 环境校验通过",
              output: `本地校验通过：已确认 DevEco Code 登录凭证、实名与产品协议有效。将使用模型 ${model.id}（${model.name}）。服务端校验将在实际调用模型时由网关完成。`,
              metadata: {},
            }
          }

          if (!args.image) {
            return {
              title: "ux_truncation_check 失败",
              output: "缺少待检测图片。请通过 image 参数提供界面截图（worktree 相对路径，PNG/JPEG/GIF/WebP，不超过 10MB）。",
              metadata: { error: "missing image" },
            }
          }

          // 图片为唯一任务输入（worktree 相对路径，经 resolveImage 校验并编码为 data URL）；
          // 配置了 DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS 允许目录时，image 也接受 allowlist 内的绝对路径
          // （截图产物目录在 worktree 之外的场景，如 model-tool 的 ux-detect-output）。
          // output 落盘路径同样限定 worktree 内 + allowlist
          const worktree = yield* Effect.promise(() => resolveWorktree(ctx, sessions))
          const image = yield* Effect.try({
            try: () => resolveImageWithAllowlist(args.image!, worktree),
            catch: (error) => new Error(`图片处理失败: ${formatError(error)}`),
          })
          const outputFile = args.output
            ? yield* Effect.try({
                try: () => resolveOutputFileWithAllowlist(args.output!, worktree),
                catch: (error) => new Error(formatError(error)),
              })
            : undefined

          yield* ctx.ask({
            permission: "ux_truncation_check",
            metadata: { externalUpload: true },
            patterns: [image.relativePath],
            always: ["*"],
          })

          const access = yield* Effect.tryPromise({
            try: () => requireDevEcoAccess(),
            catch: accessFailure,
          })

          const { content, raw } = yield* Effect.tryPromise({
            try: async () =>
              callModel({
                apiKey: access,
                endpoint: resolveChatCompletionEndpoint(`${DEVECO_API_URL}/no-stream`),
                modelName: model.name,
                temperature: model.temperature,
                image: await imageDataUrl(image),
                sessionID: ctx.sessionID,
                timeoutMs: numberOr(CATALOG.limits?.timeoutMs, TIMEOUT_MS_DEFAULT),
                retryDelayMs: numberOr(CATALOG.limits?.retryDelayMs, RETRY_DELAY_MS_DEFAULT),
              }),
            catch: (error) => new Error(formatError(error)),
          })

          // 指定 output 路径时把网关响应原文落盘，正文只附一行指针——原始响应不占后续上下文，需要时读取文件
          if (outputFile) {
            yield* Effect.tryPromise({
              try: async () => {
                await mkdir(path.dirname(outputFile.file), { recursive: true })
                await Bun.write(outputFile.file, raw)
              },
              catch: (error) => new Error(`保存原始响应失败: ${formatError(error)}`),
            })
          }

          return {
            title: `ux_truncation_check: ${model.name}`,
            output: outputFile ? `${content}\n\n完整响应已保存: ${outputFile.relativePath}` : content,
            metadata: {
              model: model.name,
              ...(outputFile ? { rawFile: outputFile.relativePath } : {}),
            },
          }
        }).pipe(
          Effect.catch((error) =>
            Effect.succeed({
              title: "ux_truncation_check 失败",
              output: formatError(error),
              metadata: { error: formatError(error) },
            }),
          ),
        ),
    }
  }),
)

function accessFailure(error: unknown): Error {
  return new Error(`ux_truncation_check 不可用: 未通过 DevEco Code 账号校验（未登录、凭证失效、未实名或协议未接受）。请在 DevEco Code 中登录华为账号后重试。原始原因: ${formatError(error)}`)
}

// resolveImage 已做 10MB stat 校验，读入后按 component-recognition 惯例复检
async function imageDataUrl(input: { file: string; mime: string; relativePath: string }): Promise<string> {
  const buffer = Buffer.from(await Bun.file(input.file).arrayBuffer())
  if (buffer.byteLength > MAX_IMAGE_BYTES) throw new Error(`图片超过 10MB 限制: ${input.relativePath}`)
  return `data:${input.mime};base64,${buffer.toString("base64")}`
}

// output 落盘路径限定 worktree 内（与 resolveImage 的逃逸检查同款约束）
function resolveOutputFile(output: string, worktree: string): { file: string; relativePath: string } {
  const file = path.resolve(worktree, output)
  const relativePath = path.relative(worktree, file)
  if (relativePath.startsWith("..") || path.isAbsolute(relativePath)) {
    throw new Error(`输出路径超出 worktree 范围: ${output}`)
  }
  return { file, relativePath }
}

// ---- worktree 外路径的显式 allowlist ----
// 背景：截图会上传云端模型服务，默认限定 worktree 内是外传安全边界（防止任意本地文件被上传）。
// 需要跨目录访问时（例如 ux_detect 的产物目录在工具工程下而非当前工程/worktree），可通过环境变量
// DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS 配置允许目录清单（分号分隔，支持子目录），此时 image/output
// 接受清单内绝对路径。外传确认（externalUpload 权限弹窗）不受 allowlist 影响，仍逐次走 ctx.ask。

/** 解析 DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS（分号分隔的目录清单），空/未配置返回 [] */
function extraAllowedDirs(): string[] {
  const raw = Bun.env.DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS?.trim()
  if (!raw) return []
  return raw
    .split(";")
    .map((dir) => dir.trim())
    .filter(Boolean)
}

/** realpath 尽力而为：目标不存在（如待写入的 output 文件）时，用已存在最近祖先的 realpath + 剩余路径 */
function realPathBestEffort(target: string): string {
  try {
    return fs.realpathSync(target)
  } catch {
    const parent = path.dirname(target)
    if (parent === target) return target
    return path.join(realPathBestEffort(parent), path.basename(target))
  }
}

/** 判断 candidate 是否位于 dir 内（含 dir 本身）；两边都按 realpath 归一，容忍 candidate 尚不存在 */
function isInsideDir(candidate: string, dir: string): boolean {
  try {
    const realDir = fs.realpathSync(dir)
    const rel = path.relative(realDir, realPathBestEffort(candidate))
    return rel !== ".." && !rel.startsWith(`..${path.sep}`) && !path.isAbsolute(rel)
  } catch {
    return false
  }
}

/** 先按 worktree 相对路径解析（默认路径）；失败时若为 allowlist 内绝对路径则放行，否则维持原错误 */
function resolveImageWithAllowlist(
  input: string,
  worktree: string,
): { file: string; relativePath: string; mime: string } {
  try {
    return resolveImage(input, worktree)
  } catch (error) {
    const dirs = extraAllowedDirs()
    // 未配置 allowlist，或输入不是绝对路径（相对路径逃逸仍按 worktree 约束处理）→ 维持原错误
    if (dirs.length === 0 || !path.isAbsolute(input)) throw error
    const candidate = path.resolve(input)
    if (!dirs.some((dir) => isInsideDir(candidate, dir))) {
      throw new Error(
        `Image file must be inside the worktree or the DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS allowlist: ${input}`,
      )
    }
    const mime = MIMES[path.extname(candidate).toLowerCase()]
    if (!mime) {
      throw new Error(`Unsupported image format: ${input}. Supported formats: PNG, JPEG, GIF, and WebP.`)
    }
    if (!fs.existsSync(candidate)) {
      throw new Error(`Image file does not exist: ${input}`)
    }
    const stat = fs.statSync(candidate)
    if (!stat.isFile()) {
      throw new Error(`Image file does not exist: ${input}`)
    }
    if (stat.size > MAX_IMAGE_BYTES) {
      throw new Error(`Image file exceeds the 10 MB limit: ${input} (${stat.size} bytes)`)
    }
    return { file: fs.realpathSync(candidate), relativePath: candidate.replaceAll("\\", "/"), mime }
  }
}

/** output 落盘路径的 allowlist 版本：worktree 相对路径优先，allowlist 内绝对路径放行 */
function resolveOutputFileWithAllowlist(output: string, worktree: string): { file: string; relativePath: string } {
  try {
    return resolveOutputFile(output, worktree)
  } catch (error) {
    const dirs = extraAllowedDirs()
    if (dirs.length === 0 || !path.isAbsolute(output)) throw error
    const file = path.resolve(output)
    if (!dirs.some((dir) => isInsideDir(file, dir))) {
      throw new Error(
        `输出路径超出 worktree 与 DEVECO_UX_TRUNCATION_CHECK_EXTRA_DIRS 允许范围: ${output}`,
      )
    }
    return { file, relativePath: file.replaceAll("\\", "/") }
  }
}

function resolveModel(
  requested: string | undefined,
): { id: string; name: string; temperature: number } | Error {
  const id = requested ?? CATALOG.defaultModel
  if (!id) return new Error(`ux_truncation_check 失败: 内置清单未定义 defaultModel，请通过 model 参数指定模型。`)
  const entry = CATALOG.models[id]
  if (!entry || typeof entry.model !== "string" || entry.model.length === 0) {
    const available = Object.keys(CATALOG.models).join(", ") || "（无）"
    return new Error(`ux_truncation_check 失败: 模型 "${id}" 不在可用清单中。可用模型: ${available}。可用 list 动作查看。`)
  }
  return {
    id,
    name: entry.model,
    temperature: typeof entry.temperature === "number" ? entry.temperature : TEMPERATURE_DEFAULT,
  }
}

function numberOr(value: unknown, fallback: number): number {
  return typeof value === "number" && Number.isFinite(value) ? value : fallback
}

// 与 design-tools 同款: content 可能是字符串，也可能是 [{type:"text",text}] 分段数组
function extractContent(content: unknown): string {
  if (typeof content === "string") return content
  if (Array.isArray(content)) {
    return content
      .filter((part): part is { type: "text"; text: string } => !!part && part.type === "text" && typeof part.text === "string")
      .map((part) => part.text)
      .join("\n")
  }
  return ""
}

interface CallModelInput {
  apiKey: string
  endpoint: string
  modelName: string
  temperature: number
  image: string
  sessionID: string
  timeoutMs: number
  retryDelayMs: number
}

async function callModel(input: CallModelInput): Promise<{ content: string; raw: string }> {
  const response = await requestModel(input)
  if (!response.ok) {
    const body = await readLimitedText(response).catch(() => "")
    if (response.status === 401 || response.status === 403) {
      throw new Error(
        `服务端校验未通过（HTTP ${response.status}）: 访问令牌无效、账号权限不足或区域受限。请在 DevEco Code 中重新登录并确认实名状态后重试。${body ? ` 网关返回: ${body.slice(0, 200)}` : ""}`,
      )
    }
    throw new Error(`模型服务返回 HTTP ${response.status}${body ? `: ${body.slice(0, 200)}` : ""}`)
  }
  const raw = await readLimitedText(response)
  const body = JSON.parse(raw) as ChatCompletionResponse
  const content = extractContent(body.choices?.[0]?.message?.content)
  if (!content.trim()) throw new Error("模型没有返回任务结果（响应内容为空）。")
  return { content, raw }
}

async function requestModel(input: CallModelInput, retry = true): Promise<Response> {
  const response = await fetchModel(input).catch(async (error) => {
    if (!retry) throw error
    await Bun.sleep(input.retryDelayMs)
    return fetchModel(input)
  })
  if (!retry || response.status < 500) return response
  await response.body?.cancel()
  await Bun.sleep(input.retryDelayMs)
  return fetchModel(input)
}

function fetchModel(input: CallModelInput): Promise<Response> {
  // content 恒为 image-compare / component-recognition 同款的"内置提示词 + 图片"分段形态；文本提示词固定内置，不来自调用方
  const content = [
    { type: "image_url", image_url: { url: input.image } },
    { type: "text", text: FULL_PROMPT },
  ]
  return fetch(input.endpoint, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${input.apiKey}`,
      "Content-Type": "application/json",
      "Chat-Id": randomUUID().replaceAll("-", ""),
      "Session-Id": input.sessionID,
      lang: "en",
    },
    body: JSON.stringify({
      model: input.modelName,
      stream: false,
      temperature: input.temperature,
      messages: [{ role: "user", content }],
    }),
    signal: AbortSignal.timeout(input.timeoutMs),
  })
}
