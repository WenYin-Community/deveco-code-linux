import { expect, test } from "bun:test"
import { CString, type Pointer } from "bun:ffi"
import {
  buildShimToastXml,
  openToastShim,
  parseActivation,
  resolveShimPath,
  type ShimLibrary,
} from "../src/notify-shim"

test("resolves the DLL in versioned and standalone package vendor directories", () => {
  for (const vendorDir of ["D:\\data\\deveco\\versions\\0.4.0\\vendor", "C:\\app\\vendor"]) {
    const expected = vendorDir + "\\notifications\\notify_shim.dll"
    expect(resolveShimPath({ vendorDir, env: {}, exists: (file) => file === expected })).toBe(expected)
  }
})

test("a missing installation never picks up a shared or stale DLL", () => {
  const env = { LOCALAPPDATA: "C:\\Users\\me\\AppData\\Local" }
  const vendorDir = "C:\\Users\\me\\.LOCAL\\bin\\..\\vendor"
  expect(resolveShimPath({ vendorDir, env, exists: () => true })).toBeUndefined()
  expect(resolveShimPath({ vendorDir: "D:\\app\\vendor", env, exists: (file) => file.startsWith("C:") })).toBeUndefined()
})

test("resolveShimPath honors the env override", () => {
  const shim = resolveShimPath({
    env: { DEVECO_NOTIFY_SHIM_DLL: "D:\\build\\notify_shim.dll" },
    exists: (candidate) => candidate === "D:\\build\\notify_shim.dll",
  })
  expect(shim).toBe("D:\\build\\notify_shim.dll")
})

test("parseActivation carries session and request ids", () => {
  expect(parseActivation("deveco-attention://open?sessionId=ses_1&requestId=perm-1&answer=allow_once")).toEqual({
    kind: "answer",
    optionId: "allow_once",
    sessionId: "ses_1",
    requestId: "perm-1",
  })
  expect(parseActivation("deveco-attention://open?sessionId=ses_1")).toEqual({
    kind: "open",
    sessionId: "ses_1",
    requestId: undefined,
  })
})

test("buildShimToastXml renders permission choices and escapes the uri", () => {
  const xml = buildShimToastXml(
    {
      title: "t",
      message: "Permission required: $ git status\nAlways allow: git status *",
      sessionId: "ses_1",
      requestId: "perm-1",
      choices: [{ id: "once", label: "允许" }],
    },
    "deveco-tui-attention://open?sessionId=ses_1&requestId=perm-1",
  )
  expect(xml).toContain('duration="short"')
  expect(xml).toContain("<text>Permission required: $ git status\nAlways allow: git status *</text>")
  expect(xml).not.toContain("scenario=")
  expect(xml).toContain("&amp;answer=once")
  expect(xml).not.toContain("<input")
  expect(xml).toContain('<audio silent="true"/>')
})

test("the details button opens the session without answering the permission", () => {
  const uri = "deveco-tui-attention://open?sessionId=ses_1&requestId=perm-1"
  const xml = buildShimToastXml({ message: "Review", choices: [{ id: "details", label: "View details" }] }, uri)
  const args = xml.match(/arguments="([^"]+)"/)?.[1]?.replaceAll("&amp;", "&")
  expect(args).toBe(uri)
  expect(parseActivation(args ?? "")).toMatchObject({ kind: "open", sessionId: "ses_1", requestId: "perm-1" })
})

test("buildShimToastXml keeps the reminder scenario and rejects unknown ones", () => {
  const reminder = buildShimToastXml({ message: "m", scenario: "reminder" }, "deveco-tui-attention://open")
  expect(reminder).toContain('scenario="reminder"')
  expect(reminder).toContain('duration="short"')

  const unknown = buildShimToastXml({ message: "m", scenario: "made-up" }, "deveco-tui-attention://open")
  expect(unknown).not.toContain("scenario=")
})

type FakeShim = {
  library: ShimLibrary
  closed: bigint[]
  tags: string[]
  xmls: string[]
  expirations: bigint[]
}

// Injects the library instead of dlopen: the lifecycle (replace, close, dispose)
// is exactly what cannot be exercised against a real DLL in CI.
function createFakeShim(options: { version?: number | null } = {}): FakeShim {
  const closed: bigint[] = []
  const tags: string[] = []
  const xmls: string[] = []
  const expirations: bigint[] = []
  let next = 1n
  const show = (xml: Pointer, tag: Pointer) => {
    xmls.push(new CString(xml).toString())
    tags.push(new CString(tag).toString())
    const handle = next
    next += 1n
    return handle
  }
  const symbols: Record<string, unknown> = {
    DevNotifyInit: () => 0,
    DevNotifyShow: show,
    DevNotifyShowEx: (
      xml: Pointer,
      tag: Pointer,
      _cb: Pointer | null,
      _user: Pointer | null,
      expiration: bigint,
    ) => {
      expirations.push(expiration)
      return show(xml, tag)
    },
    DevNotifyPoll: () => 0,
    DevNotifyClose: (handle: bigint) => {
      closed.push(handle)
      return 0
    },
    DevNotifySetting: () => 0,
    DevNotifyLastError: () => null,
  }
  if (options.version !== null) symbols.DevNotifyApiVersion = () => options.version ?? 2
  return { library: { symbols, close() {} } as unknown as ShimLibrary, closed, tags, xmls, expirations }
}

function openShim(fake: FakeShim) {
  return openToastShim({
    platform: () => "win32",
    env: { DEVECO_NOTIFY_SHIM_DLL: "C:\\shim\\notify_shim.dll" },
    exists: () => true,
    load: () => fake.library,
    log: () => {},
  })
}

test("a second DONE toast for one session replaces the previous handle", () => {
  const fake = createFakeShim()
  const shim = openShim(fake)
  expect(shim).not.toBeNull()

  expect(shim?.show({ message: "done #1", sessionId: "ses_1", event: "done" })).toBe(true)
  expect(shim?.show({ message: "done #2", sessionId: "ses_1", event: "done" })).toBe(true)

  // A counter-based tag would keep both entries in the Action Center and leak
  // the first handle forever.
  expect(fake.closed).toEqual([1n])
})

test("re-showing one request id replaces the previous handle", () => {
  const fake = createFakeShim()
  const shim = openShim(fake)

  expect(shim?.show({ message: "first", sessionId: "ses_1", requestId: "perm-1" })).toBe(true)
  expect(shim?.show({ message: "retry", sessionId: "ses_1", requestId: "perm-1" })).toBe(true)

  expect(fake.closed).toEqual([1n])
})

test("clamps a long request id to the Windows tag limit", () => {
  const fake = createFakeShim()
  const shim = openShim(fake)
  const requestId = `req-${"x".repeat(120)}`

  expect(shim?.show({ message: "m", sessionId: "ses_1", requestId })).toBe(true)
  expect(shim?.show({ message: "m again", sessionId: "ses_1", requestId })).toBe(true)

  // WinRT rejects a ToastNotification.Tag longer than 64 characters.
  expect(fake.tags[0]?.length).toBeLessThanOrEqual(64)
  // Stable, so a repeat replaces the same entry instead of stacking a new one.
  expect(fake.tags[1]).toBe(fake.tags[0])

  // close() must derive the same tag, or the toast can never be removed.
  shim?.close(requestId)
  // [1n] from replacing the first toast, [2n] from the explicit close.
  expect(fake.closed).toEqual([1n, 2n])
})

function openWithLogs(fake: FakeShim) {
  const logs: string[] = []
  const shim = openToastShim({
    platform: () => "win32",
    env: { DEVECO_NOTIFY_SHIM_DLL: "C:\\shim\\notify_shim.dll" },
    exists: () => true,
    load: () => fake.library,
    log: (detail) => logs.push(detail),
  })
  return { shim, logs }
}

test("rejects a shim built for another ABI", () => {
  const { shim, logs } = openWithLogs(createFakeShim({ version: 1 }))

  expect(shim).toBeNull()
  expect(logs.some((line) => line.includes("abi-mismatch"))).toBe(true)
})

test("rejects a shim that does not expose the ABI version", () => {
  const { shim, logs } = openWithLogs(createFakeShim({ version: null }))

  expect(shim).toBeNull()
  expect(logs.some((line) => line.includes("abi-mismatch"))).toBe(true)
})

test("buildShimToastXml keeps the schema order visual, audio, actions", () => {
  const xml = buildShimToastXml(
    { message: "m", choices: [{ id: "once", label: "Allow" }] },
    "deveco-tui-attention://open",
  )

  // Windows rejects the whole toast when these are out of order.
  expect(xml.indexOf("<visual")).toBeLessThan(xml.indexOf("<audio"))
  expect(xml.indexOf("<audio")).toBeLessThan(xml.indexOf("<actions"))
})

test("buildShimToastXml renders the hero image as an encoded file URI", () => {
  const xml = buildShimToastXml({ message: "m", heroPath: "C:\\icons\\a b.png" }, "deveco-tui-attention://open")

  // Text nodes must precede image nodes in ToastGeneric, and the drive colon is
  // preserved while spaces are percent-encoded.
  expect(xml).toContain('<image placement="hero" src="file:///C:/icons/a%20b.png"/>')
  expect(xml.indexOf("<text>m</text>")).toBeLessThan(xml.indexOf('<image placement="hero"'))
})

test("buildShimToastXml resolves a relative hero path before encoding it", () => {
  const xml = buildShimToastXml({ message: "m", heroPath: "icons/logo.png" }, "deveco-tui-attention://open")
  const src = /<image placement="hero" src="([^"]+)"\/>/.exec(xml)?.[1]

  expect(src?.startsWith("file:///")).toBe(true)
  expect(src?.endsWith("/icons/logo.png")).toBe(true)
})

test("buildShimToastXml escapes text and attributes", () => {
  const xml = buildShimToastXml(
    { title: 'a&b<c>d"e', message: 'm&m<m>m"m', choices: [{ id: "once", label: "A&B" }] },
    "deveco-tui-attention://open?sessionId=ses_1&requestId=p&x=1",
  )

  expect(xml).toContain("a&amp;b&lt;c&gt;d&quot;e")
  expect(xml).toContain("m&amp;m&lt;m&gt;m&quot;m")
  expect(xml).toContain('content="A&amp;B"')
  expect(xml).toContain("sessionId=ses_1&amp;requestId=p&amp;x=1")
})

test("buildShimToastXml budgets five buttons", () => {
  const choices = ["a", "b", "c", "d", "e", "f"].map((id) => ({ id, label: id }))
  const plain = buildShimToastXml({ message: "m", choices }, "deveco-tui-attention://open")
  expect((plain.match(/<action /g) ?? []).length).toBe(5)
})

test("completion and error toasts only open the session", () => {
  const fake = createFakeShim()
  const shim = openShim(fake)
  for (const event of ["done", "error"]) {
    expect(shim?.show({ message: event, sessionId: "ses_1", event })).toBe(true)
    const xml = fake.xmls.at(-1)
    expect(xml).toContain('launch="deveco-tui-attention://open?sessionId=ses_1"')
    expect(xml).not.toContain("<actions")
    expect(xml).not.toContain("<input")
  }
  shim?.dispose()
})

test("passes the expiry to the shim", () => {
  const fake = createFakeShim()
  const shim = openShim(fake)

  shim?.show({ message: "m", sessionId: "ses_1", event: "done", timeout: 5 })

  expect(fake.expirations).toHaveLength(1)
  expect(fake.expirations[0]).toBeGreaterThanOrEqual(BigInt(Math.floor(Date.now() / 1000) + 4))
})
