import path from "path"
import { randomUUID } from "crypto"
import { mkdir, rename, writeFile } from "fs/promises"
import { Global } from "@opencode-ai/core/global"
import { AGREEMENT_DEFAULTS } from "./deveco-legal"
import { regionPolicy, MAINLAND_CHINA_ONLY_MESSAGE } from "@/plugin/deveco/region-policy"

declare const DEVECO_SKIP_AGREEMENT: boolean | undefined

export class ProductAgreementVersionError extends Error {}

export const PRODUCT_AGREEMENT_VERSION = "1"

export const AGREEMENT_REVIEW_REQUIRED_MESSAGE =
  "The DevEco Code service agreements changed. Review and accept them before retrying your request."

// required 产品协议的接受记录跟随当前产品形态各自的 state 根（Global.Path.state）。
// 记录只按"这台机器签过"这一件事存在：文件名不区分账号、内容里也只有版本与时间，
// 因此任何一次签署（不管当时登录的是哪个账号）对之后的所有账号都生效，退出登录
// 或改用三方模型也不会再弹协议；只有本地完全没有任何记录时才要求签署。
function agreementFile() {
  return path.join(Global.Path.state, "product-agreement.json")
}

async function readAcceptance(file: string) {
  const stored: unknown = await Bun.file(file)
    .json()
    .catch(() => null)
  const record = typeof stored === "object" && stored !== null ? (stored as Record<string, unknown>) : undefined
  return {
    accepted: record?.version === PRODUCT_AGREEMENT_VERSION,
    acceptedAt: typeof record?.acceptedAt === "number" ? record.acceptedAt : undefined,
  }
}

async function writeAcceptance(acceptedAt: number) {
  const file = agreementFile()
  await mkdir(path.dirname(file), { recursive: true, mode: 0o700 })
  const temporary = `${file}.${randomUUID()}.tmp`
  // Bun.write 会静默忽略 mode（实测落盘仍受 umask 影响），协议记录用 fs.writeFile 才能真拿到 0600。
  await writeFile(temporary, JSON.stringify({ version: PRODUCT_AGREEMENT_VERSION, acceptedAt }), { mode: 0o600 })
  await rename(temporary, file)
}

export async function productAgreement() {
  const effective = await readAcceptance(agreementFile())
  return {
    version: PRODUCT_AGREEMENT_VERSION,
    termsUrl: AGREEMENT_DEFAULTS.terms_url,
    privacyUrl: AGREEMENT_DEFAULTS.privacy_url,
    acceptedAt: effective.acceptedAt,
    accepted: effective.accepted,
  }
}

export async function acceptProductAgreement(version: string, serviceRevision?: string) {
  if (version !== PRODUCT_AGREEMENT_VERSION)
    throw new ProductAgreementVersionError("The product agreements changed. Review them again before accepting.")
  const { acceptServiceRevision, uploadAgreement } = await import("./deveco-agreement-sync")
  if (serviceRevision) await acceptServiceRevision(serviceRevision)
  await writeAcceptance(Date.now())
  // 未登录时 uploadAgreement 直接返回（账号级上报没有载体），本地接受记录照常生效。
  await uploadAgreement()
  return productAgreement()
}

export async function requireProductAccess() {
  const region = await regionPolicy.checkAccess()
  if (!region.allowed) throw new Error(MAINLAND_CHINA_ONLY_MESSAGE)
  // Only the compile-time define (`script/build.ts --skip-agreement`, for
  // source/internal builds) may bypass acceptance. Released binaries bake
  // `false`, and no runtime env channel exists: the product agreements are
  // mandatory for every feature of a distributed build.
  if (agreementBypassEnabled()) return
  await requireLocalAcceptance()
  const { waitForAgreementSync, agreementUploadStatus } = await import("./deveco-agreement-sync")
  await waitForAgreementSync()
  if ((await agreementUploadStatus()).state === "review_required") {
    throw new Error(AGREEMENT_REVIEW_REQUIRED_MESSAGE)
  }
}

function agreementBypassEnabled() {
  return typeof DEVECO_SKIP_AGREEMENT !== "undefined" && DEVECO_SKIP_AGREEMENT
}

async function requireLocalAcceptance() {
  if (!(await productAgreement()).accepted) {
    throw new Error(
      "Review the product agreements in DevEco Code or run `deveco auth consent` on the server before continuing.",
    )
  }
}

export async function productAgreementDetails() {
  const { waitForAgreementSync, agreementUploadStatus } = await import("./deveco-agreement-sync")
  await waitForAgreementSync()
  return { ...(await productAgreement()), upload: await agreementUploadStatus() }
}
