import { devecoAuth } from "../deveco"
import { globalCollector } from "./collector"
import { createEnvironmentFields } from "./events"
import { getOrCreateProjectId, usableProjectDirectory } from "./project-id"
import { getAnalyticsInstallId } from "./install-id"
import { getVersion } from "./storage"
import { ANALYTICS_ACTION, SLASH_COMMAND_NAME_MAX_LENGTH } from "./types"
import type { AnalyticsSubmission, DevEcoCodeSlashEvent } from "./types"
import { globalUploader } from "./uploader"

// Session IDs are opaque client-supplied strings; bound them so a misbehaving client cannot write
// unbounded data into the queue.
const SESSION_ID_MAX_LENGTH = 128

export interface ClientCommandInput {
  // Command name without the leading slash. Clients pass the palette/slash name.
  name: string
  // Session the command was executed from, when the client knows one.
  sessionID?: string
  // Directory of the project the command ran in; ignored unless it is an existing absolute
  // directory, in which case projectId resolves against it (otherwise the server cwd is used).
  directory?: string
}

interface ClientCommandUploader {
  upload(submission: AnalyticsSubmission): Promise<boolean>
  flush(): Promise<unknown>
}

export interface ClientCommandDependencies {
  analyticsEnabled(): Promise<boolean>
  // 登录态与安装级标识只做打标，不参与门禁。
  isLoggedIn(): Promise<boolean>
  installId(): Promise<string | undefined>
  projectId(directory: string): Promise<string>
  uploader: ClientCommandUploader
  version(): string
}

function boundedSessionID(candidate: string | undefined): string {
  const value = candidate?.trim().slice(0, SESSION_ID_MAX_LENGTH)
  return value ? value : "unknown"
}

// Reports a slash command a client (the TUI) executed locally, without going through
// SessionPrompt.command. Server-dispatched commands are reported by analytics-plugin instead;
// both paths write the same event shape, which carries the command name and nothing else.
export function createClientCommandRecorder(dependencies: ClientCommandDependencies) {
  return async function recordClientCommand(input: ClientCommandInput): Promise<void> {
    try {
      const commandName = input.name.trim().slice(0, SLASH_COMMAND_NAME_MAX_LENGTH)
      // The queue validator rejects empty names, so such an event would be silently dropped on
      // the next queue read; skip it before enqueueing anything.
      if (!commandName) return
      // 与服务器侧 hook 同一门禁：只看隐私开关。登录态自 3.0 起不再阻断采集，
      // 客户端上报与服务端分发必须用同一套规则，否则同一条斜杠命令会因入口不同而丢一半。
      if (!(await dependencies.analyticsEnabled())) return
      const directory = (await usableProjectDirectory(input.directory)) ?? process.cwd()
      const deviceId = await dependencies.installId()
      const event: DevEcoCodeSlashEvent = {
        ...createEnvironmentFields(dependencies.version()),
        timestamp: Date.now(),
        sessionid: boundedSessionID(input.sessionID),
        projectId: await dependencies.projectId(directory),
        commandName,
        isLoggedIn: await dependencies.isLoggedIn(),
        ...(deviceId ? { deviceId } : {}),
      }
      // upload() is an awaited local encrypted queue write; the network flush is fire-and-forget
      // so a slow upload can never delay the command that triggered the report.
      await dependencies.uploader.upload({ action: ANALYTICS_ACTION.SLASH_COMMAND, event })
      void dependencies.uploader.flush().catch(() => undefined)
    } catch {
      // Analytics must never fail or delay the client command that triggered the report.
    }
  }
}

export const recordClientCommand = createClientCommandRecorder({
  analyticsEnabled: () => globalCollector.analyticsEnabled(),
  isLoggedIn: () => devecoAuth.isLoggedIn(),
  installId: () => getAnalyticsInstallId(),
  projectId: getOrCreateProjectId,
  uploader: globalUploader,
  version: getVersion,
})
