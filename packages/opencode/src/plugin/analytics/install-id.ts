import path from "path"
import { randomUUID } from "crypto"
import { chmod, mkdir, readFile, rename, rm, writeFile } from "fs/promises"
import { machineRoot } from "@/cli/machine-root"

/**
 * install id：与安装器（install / install.ps1）共用同一个文件的安装级标识。
 *
 * 安装器把 UUID v4 写到 <machineRoot>/analytics/installer-install-id（umask 077），
 * 未登录打点用它填事件里的 deviceId 字段。注意 header 的 deviceid 仍是 MAC 派生值
 * （uploader.ts 的 getAnalyticsDeviceId()），与这里的 install id **刻意不同源**：
 * 红线只允许 MAC 进 header，body 一律用安装级 UUID。
 * 运行时优先复用该文件；文件缺失或内容非法时按同样的规则补一个（O_EXCL + 0600），
 * 之后再跑安装器也会复用我们写的值——两边永远指向同一个 install id。
 *
 * 与安装器的逐条对齐（install 的 telemetry_init 163-184 行 / install.ps1 191-221 行）：
 * - 内容格式：UUID v4 + 一个换行（bash 写 \n，PowerShell 写 \r\n，读取时都容忍）；
 * - 权限：目录 0700、文件 0600（安装器在 mkdir 后 chmod 700、校验通过后 chmod 600）；
 * - 首次创建用排他创建（bash `set -C` / PowerShell `FileMode.CreateNew` ≙ `flag: "wx"`），
 *   绝不覆盖已存在的文件；排他创建失败说明别的进程抢先，重新读取并采纳它的值；
 * - 已有文件内容非法时，安装器用临时文件 + 原子替换覆盖（install:175 / install.ps1:210），
 *   这里同样 tmp+rename，避免另一个进程读到写了一半的 UUID。
 *
 * 残留竞态：两个进程**同时**判定同一份非法内容并各自替换时，最后落盘的只有一个值，
 * 但先替换者可能返回自己的候选值。安装器侧存在同样窗口，且触发条件是"文件已损坏 +
 * 两个进程同时首次访问"，这里不引入跨进程锁（安装器不参与锁协议），保持语义对齐。
 */
export const INSTALL_ID_FILE = path.join(machineRoot(), "analytics", "installer-install-id")

const UUID_V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
const FILE_MODE = 0o600
const DIR_MODE = 0o700
// 排他创建失败后重读的重试：另一个进程可能刚建好文件、还没写入内容（空文件是暂时态，
// 不是"内容非法"）。安装器自己也是"写后重读"，这里补有限重试把这个窗口吃掉。
const READ_ATTEMPTS = 25
const READ_RETRY_MS = 2

// 进程内并发去重：同一路径同时只解析一次。没有它，同一进程里两个并发调用会各生成一个
// 候选值，只有一个能通过 O_EXCL 落盘，另一个虽然会采纳落盘值，但白生成一次 UUID。
const inflight = new Map<string, Promise<string | undefined>>()

/**
 * 返回去掉连字符的 32 位 install id。
 *
 * 失败（目录不可写、并发写坏、内容非法）时返回 `undefined`：调用方应**省略**
 * deviceId 字段，而不是编造一个值——编造会让同一台机器产生多个设备标识。
 */
export function getAnalyticsInstallId(file = INSTALL_ID_FILE): Promise<string | undefined> {
  const pending = inflight.get(file)
  if (pending) return pending
  const task = resolveInstallId(file).catch(() => undefined)
  const tracked = task.finally(() => inflight.delete(file))
  inflight.set(file, tracked)
  return tracked
}

async function resolveInstallId(file: string): Promise<string | undefined> {
  const existing = await readId(file)
  if (existing) return existing

  const candidate = randomUUID()
  const created = await mkdir(path.dirname(file), { recursive: true, mode: DIR_MODE })
    .then(() => chmod(path.dirname(file), DIR_MODE).catch(() => undefined))
    .then(() => writeFile(file, candidate + "\n", { flag: "wx", mode: FILE_MODE }))
    .then(
      () => true,
      () => false,
    )

  if (created) {
    // 用 fs.writeFile 而**不是** Bun.write：后者会静默忽略 `mode`（见 improvement-consent.ts）。
    // 新建文件时 mode 生效，这里再 chmod 一次收紧权限，与安装器写后 chmod 600 对齐。
    await chmod(file, FILE_MODE).catch(() => undefined)
    return normalize(candidate)
  }

  // 文件已存在：可能是安装器/另一个 runtime 抢先创建（采纳它的值），也可能是读到就非法
  // （空文件是并发临时态，先重试；重试后仍非法才走替换）。
  const adopted = await readId(file, READ_ATTEMPTS)
  if (adopted) return adopted

  // 内容长期非法（历史垃圾、被截断）：与安装器一样用临时文件原子替换，然后以落盘内容为准。
  return (await replaceId(file, candidate)) ? await readId(file) : undefined
}

/**
 * 读文件并归一成 32 位 hex；读取失败立即放弃（目录不存在、路径不是文件等都不是"内容非法"），
 * 内容非法时才按 `attempts` 重试。归一成功时顺手把权限收紧到 0600（同安装器 chmod 600）。
 */
async function readId(file: string, attempts = 1): Promise<string | undefined> {
  for (let attempt = 0; attempt < attempts; attempt++) {
    const failure = await readFile(file, "utf8").then(
      (raw) => raw,
      (error: NodeJS.ErrnoException) => error,
    )
    if (typeof failure !== "string") {
      // 读不了的既有文件（EACCES/EPERM）不是"内容非法"：换一个新 UUID 会让整台机器的
      // 设备标识悄悄漂移。交给调用方省略 deviceId，等权限恢复后再解析。
      if (failure.code === "ENOENT") return undefined
      throw failure
    }
    const id = normalize(failure)
    if (id) {
      await chmod(file, FILE_MODE).catch(() => undefined)
      return id
    }
    if (attempt + 1 < attempts) await Bun.sleep(READ_RETRY_MS)
  }
  return undefined
}

async function replaceId(file: string, candidate: string) {
  const temporary = `${file}.tmp.${process.pid}.${randomUUID()}`
  const written = await writeFile(temporary, candidate + "\n", { mode: FILE_MODE }).then(
    () => true,
    () => false,
  )
  if (!written) return false
  const moved = await rename(temporary, file).then(
    () => true,
    () => false,
  )
  // rename 成功后临时文件已不存在，force 忽略 ENOENT；失败时清掉残留。
  await rm(temporary, { force: true }).catch(() => undefined)
  return moved
}

function normalize(raw: string) {
  // 大小写都接受（安装器正则带 A-F，且 PowerShell 会把值原样保留），统一转小写：
  // 上游 deviceid 走 32 位小写 hex，避免同一台机器因大小写被当成两个设备。
  const value = raw.trim().toLowerCase()
  return UUID_V4.test(value) ? value.replace(/-/g, "") : undefined
}
