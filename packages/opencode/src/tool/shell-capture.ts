import { lstat } from "node:fs/promises"
import path from "node:path"
import type { Node } from "web-tree-sitter"
import { prepareFileCapture, type FileCaptureSession, type FileCaptureTarget } from "./file-capture"

export type ShellFileCaptureOperation =
  | { type: "write"; pathRaw: string }
  | { type: "delete"; pathRaw: string }
  | { type: "copy"; sourceRaw: string; destinationRaw: string }
  | { type: "move"; sourceRaw: string; destinationRaw: string }

export type ResolvedShellFileCaptureOperation =
  | { type: "write"; pathRaw: string; path: string }
  | { type: "delete"; pathRaw: string; path: string }
  | {
      type: "copy"
      sourceRaw: string
      source: string
      destinationRaw: string
      destination: string
    }
  | {
      type: "move"
      sourceRaw: string
      source: string
      destinationRaw: string
      destination: string
    }

const CWD_COMMANDS = new Set(["cd", "chdir", "pushd", "popd", "set-location", "push-location", "pop-location", "sl"])

const BASH_REDIRECT_COMMANDS = new Set([
  "cat",
  "cut",
  "echo",
  "egrep",
  "false",
  "fgrep",
  "grep",
  "head",
  "ls",
  "printf",
  "pwd",
  "rg",
  "sed",
  "sort",
  "tail",
  "tee",
  "tr",
  "true",
  "uniq",
  "wc",
])

const POWERSHELL_REDIRECT_COMMANDS = new Set([
  "add-content",
  "format-list",
  "format-table",
  "get-childitem",
  "get-content",
  "get-date",
  "get-item",
  "out-file",
  "out-string",
  "select-object",
  "set-content",
  "sort-object",
  "where-object",
  "write-host",
  "write-output",
])

type PsValue = {
  text: string
}

type PsSpec = {
  values: Record<string, string>
  switches: Record<string, string>
}

type ParsedPs = {
  values: Map<string, PsValue[]>
  positional: PsValue[]
  switches: Set<string>
}

const PS_COMMON_SWITCHES = {
  confirm: "confirm",
  debug: "debug",
  force: "force",
  verbose: "verbose",
  whatif: "whatif",
}

const PS_WRITE_SPEC: PsSpec = {
  values: {
    encoding: "encoding",
    literalpath: "path",
    path: "path",
    value: "value",
  },
  switches: {
    ...PS_COMMON_SWITCHES,
    asbytestream: "asbytestream",
    nonewline: "nonewline",
    passthru: "passthru",
  },
}

const PS_OUT_FILE_SPEC: PsSpec = {
  values: {
    encoding: "encoding",
    filepath: "path",
    inputobject: "inputobject",
    literalpath: "path",
    width: "width",
  },
  switches: {
    ...PS_COMMON_SWITCHES,
    append: "append",
    noclobber: "noclobber",
    nonewline: "nonewline",
  },
}

const PS_REMOVE_SPEC: PsSpec = {
  values: {
    literalpath: "path",
    path: "path",
  },
  switches: PS_COMMON_SWITCHES,
}

const PS_COPY_SPEC: PsSpec = {
  values: {
    destination: "destination",
    literalpath: "path",
    path: "path",
  },
  switches: {
    ...PS_COMMON_SWITCHES,
    passthru: "passthru",
  },
}

const PS_MOVE_SPEC: PsSpec = {
  values: {
    destination: "destination",
    literalpath: "path",
    path: "path",
  },
  switches: {
    ...PS_COMMON_SWITCHES,
    passthru: "passthru",
  },
}

const PS_NEW_ITEM_SPEC: PsSpec = {
  values: {
    itemtype: "itemtype",
    path: "path",
    type: "itemtype",
    value: "value",
  },
  switches: PS_COMMON_SWITCHES,
}

export function analyzeShellFileCapture(root: Node, ps: boolean): ShellFileCaptureOperation[] {
  if (root.hasError || hasBackgroundOperator(root)) return []

  const commands = executableCommands(root, ps)
  if (commands.some((command) => CWD_COMMANDS.has(commandName(command, ps) ?? ""))) return []

  const operations: ShellFileCaptureOperation[] = []
  const redirects = root.descendantsOfType(ps ? "redirection" : "file_redirect")
  for (const redirect of redirects) {
    if (!redirect || deferred(redirect, ps)) continue
    const operation = ps ? powershellRedirect(redirect) : bashRedirect(redirect)
    if (!operation || !safeRedirectContext(redirect, ps)) continue
    operations.push(operation)
  }

  for (const command of commands) {
    const operation = ps ? powershellCommand(command) : bashCommand(command)
    if (!operation) continue
    operations.push(...operation)
  }

  return dedupeOperations(operations)
}

export async function prepareShellFileCapture(input: {
  sessionID: string
  messageID: string
  callID?: string
  operations: readonly ResolvedShellFileCaptureOperation[]
}): Promise<FileCaptureSession> {
  if (!input.callID) return noopCapture()
  try {
    if (hasMoveCollision(input.operations)) return noopCapture()

    const targets: FileCaptureTarget[] = []

    for (const operation of input.operations) {
      if (operation.type === "write") {
        const kind = await fileKind(operation.path)
        if (kind === "directory" || kind === "other") continue
        targets.push({ pathRaw: operation.pathRaw, path: operation.path, kind: "update" })
        continue
      }

      if (operation.type === "delete") {
        if ((await fileKind(operation.path)) !== "file") continue
        targets.push({ pathRaw: operation.pathRaw, path: operation.path, kind: "delete" })
        continue
      }

      const sourceKind = await fileKind(operation.source)
      const destinationKind = await fileKind(operation.destination)
      if (sourceKind !== "file" || destinationKind === "directory" || destinationKind === "other") continue
      if (pathKey(operation.source) === pathKey(operation.destination)) continue

      if (operation.type === "move") {
        targets.push({
          pathRaw: operation.destinationRaw,
          path: operation.destination,
          previousPathRaw: operation.sourceRaw,
          previousPath: operation.source,
          kind: "move",
        })
        continue
      }

      targets.push({
        pathRaw: operation.destinationRaw,
        path: operation.destination,
        kind: "update",
      })
    }

    const simple = new Set<string>()
    const unique = targets.filter((target) => {
      if (target.kind === "move") return true
      const key = pathKey(target.path)
      if (simple.has(key)) return false
      simple.add(key)
      return true
    })
    if (unique.length === 0) return noopCapture()

    return await prepareFileCapture({
      sessionID: input.sessionID,
      messageID: input.messageID,
      callID: input.callID,
      adapter: "shell",
      targets: unique,
    })
  } catch {
    return noopCapture()
  }
}

function executableCommands(root: Node, ps: boolean): Node[] {
  return root
    .descendantsOfType("command")
    .filter((command): command is Node => command !== null)
    .filter((command) => !deferred(command, ps))
}

function deferred(node: Node, ps: boolean): boolean {
  let current: Node | null | undefined = node.parent
  while (current) {
    if (!ps && current.type === "function_definition") return true
    if (ps && (current.type === "script_block" || current.type === "script_block_expression")) return true
    current = current.parent
  }
  return false
}

function hasBackgroundOperator(root: Node): boolean {
  const visit = (node: Node): boolean => {
    if (node.type === "&" && node.parent?.type !== "file_redirect") return true
    for (const child of node.children) {
      if (child && visit(child)) return true
    }
    return false
  }
  return visit(root)
}

function commandName(command: Node, ps: boolean): string | undefined {
  const name =
    command.childForFieldName("name") ??
    command.children.find((child) => child?.type === "command_name" || child?.type === "command_name_expr")
  const text = name?.text
  if (!text || dynamicText(text)) return
  if (ps) {
    const leaf = text.split("\\").at(-1)?.toLowerCase()
    return leaf || undefined
  }
  return text.split("/").at(-1)
}

function bashCommand(command: Node): ShellFileCaptureOperation[] | undefined {
  const name = commandName(command, false)
  if (!name) return
  const args = bashArguments(command)
  if (!args) return

  if (name === "tee") return bashTee(args)
  if (name === "rm") return bashRemove(args)
  if (name === "cp") return bashCopyMove(args, "copy")
  if (name === "mv") return bashCopyMove(args, "move")
  if (name === "sed") return bashSed(args)
}

function bashArguments(command: Node): Node[] | undefined {
  const args: Node[] = []
  for (const child of command.children) {
    if (!child || !child.isNamed) continue
    if (child.type === "command_name" || child.type === "command_name_expr") continue
    if (child.type === "file_redirect" || child.type === "heredoc_redirect") continue
    if (child.type === "variable_assignment") return
    args.push(child)
  }
  return args
}

function bashTee(args: readonly Node[]): ShellFileCaptureOperation[] | undefined {
  const paths: string[] = []
  let endOptions = false
  for (let index = 0; index < args.length; index++) {
    const text = args[index]!.text
    if (!endOptions && text === "--") {
      endOptions = true
      continue
    }
    if (!endOptions && text.startsWith("-") && text !== "-") {
      if (text === "-a" || text === "--append" || text === "-i" || text === "-p" || text === "--ignore-interrupts")
        continue
      if (text === "--output-error" || text === "--output-error=warn" || text === "--output-error=warn-nopipe") {
        if (text === "--output-error") index++
        continue
      }
      return
    }
    if (text === "-") continue
    const value = literalPath(text, false)
    if (!value || nonFileSink(value, false)) return
    paths.push(value)
  }
  return paths.map((pathRaw) => ({ type: "write", pathRaw }))
}

function bashRemove(args: readonly Node[]): ShellFileCaptureOperation[] | undefined {
  const operands: string[] = []
  let endOptions = false
  for (const node of args) {
    const text = node.text
    if (!endOptions && text === "--") {
      endOptions = true
      continue
    }
    if (!endOptions && text.startsWith("--")) {
      if (text === "--recursive" || text === "--dir") return
      if (
        text === "--force" ||
        text === "--interactive" ||
        text === "--interactive=once" ||
        text === "--interactive=always" ||
        text === "--one-file-system" ||
        text === "--preserve-root" ||
        text === "--no-preserve-root" ||
        text === "--verbose"
      ) {
        continue
      }
      return
    }
    if (!endOptions && text.startsWith("-") && text !== "-") {
      for (const flag of text.slice(1)) {
        if (flag === "r" || flag === "R" || flag === "d") return
        if (!"fFiIPv".includes(flag)) return
      }
      continue
    }
    const value = literalPath(text, false)
    if (!value || nonFileSink(value, false)) return
    operands.push(value)
  }
  return operands.map((pathRaw) => ({ type: "delete", pathRaw }))
}

function bashCopyMove(args: readonly Node[], type: "copy" | "move"): ShellFileCaptureOperation[] | undefined {
  const operands: Node[] = []
  let endOptions = false
  for (const node of args) {
    const text = node.text
    if (!endOptions && text === "--") {
      endOptions = true
      continue
    }
    if (!endOptions && text.startsWith("--")) {
      if (
        text === "--force" ||
        text === "--interactive" ||
        text === "--no-clobber" ||
        text === "--preserve" ||
        text === "--verbose" ||
        text === "--update"
      ) {
        continue
      }
      return
    }
    if (!endOptions && text.startsWith("-") && text !== "-") {
      for (const flag of text.slice(1)) {
        if (
          flag === "r" ||
          flag === "R" ||
          flag === "a" ||
          flag === "b" ||
          flag === "S" ||
          flag === "t" ||
          flag === "T"
        ) {
          return
        }
        if (!"finpuv".includes(flag)) return
      }
      continue
    }
    operands.push(node)
  }
  if (operands.length !== 2) return
  const sourceRaw = literalPath(operands[0]!.text, false)
  const destinationRaw = literalPath(operands[1]!.text, false)
  if (!sourceRaw || !destinationRaw) return
  if (nonFileSink(sourceRaw, false) || nonFileSink(destinationRaw, false)) return
  return [{ type, sourceRaw, destinationRaw }]
}

function bashSed(args: readonly Node[]): ShellFileCaptureOperation[] | undefined {
  let inPlace = false
  let explicitScript = false
  const scripts: string[] = []
  const operands: string[] = []
  let endOptions = false

  for (let index = 0; index < args.length; index++) {
    const text = args[index]!.text
    if (!endOptions && text === "--") {
      endOptions = true
      continue
    }
    if (!endOptions && text.startsWith("--")) {
      if (text === "--in-place") {
        inPlace = true
        continue
      }
      if (text.startsWith("--in-place=")) return
      if (text === "--quiet" || text === "--silent" || text === "--regexp-extended" || text === "--separate") continue
      if (text === "--unbuffered" || text === "--null-data") continue
      if (text === "--expression") {
        const script = args[++index]?.text
        if (!script) return
        const value = literalPath(script, false)
        if (!value || !safeSedSubstitution(value)) return
        scripts.push(value)
        explicitScript = true
        continue
      }
      if (text.startsWith("--expression=")) {
        const value = literalPath(text.slice("--expression=".length), false)
        if (!value || !safeSedSubstitution(value)) return
        scripts.push(value)
        explicitScript = true
        continue
      }
      return
    }
    if (!endOptions && text.startsWith("-") && text !== "-") {
      if (text === "-i") {
        inPlace = true
        continue
      }
      if (text.startsWith("-i")) return
      if (text === "-e") {
        const script = args[++index]?.text
        if (!script) return
        const value = literalPath(script, false)
        if (!value || !safeSedSubstitution(value)) return
        scripts.push(value)
        explicitScript = true
        continue
      }
      if ("nEru".includes(text.slice(1)) && text.length === 2) continue
      return
    }
    operands.push(text)
  }

  if (!inPlace || operands.length === 0) return
  if (!explicitScript) {
    const script = literalPath(operands.shift()!, false)
    if (!script || !safeSedSubstitution(script)) return
    scripts.push(script)
  }
  if (scripts.length === 0 || operands.length === 0) return

  const paths: string[] = []
  for (const operand of operands) {
    if (operand === "-") return
    const value = literalPath(operand, false)
    if (!value || nonFileSink(value, false)) return
    paths.push(value)
  }
  return paths.map((pathRaw) => ({ type: "write", pathRaw }))
}

function safeSedSubstitution(script: string): boolean {
  const text = script.trim()
  if (!text.startsWith("s") || text.length < 4) return false
  const delimiter = text[1]!
  if (delimiter === "\\" || /[A-Za-z0-9\s]/.test(delimiter)) return false

  let escaped = false
  let sections = 0
  let index = 2
  for (; index < text.length; index++) {
    const char = text[index]!
    if (escaped) {
      escaped = false
      continue
    }
    if (char === "\\") {
      escaped = true
      continue
    }
    if (char === delimiter) {
      sections++
      if (sections === 2) {
        index++
        break
      }
    }
  }
  if (sections !== 2) return false
  const flags = text.slice(index)
  return flags.length === 0 || /^[gpiImM0-9]+$/.test(flags)
}

function powershellCommand(command: Node): ShellFileCaptureOperation[] | undefined {
  const name = commandName(command, true)
  if (!name) return
  const elements = commandElements(command)
  if (!elements) return

  if (name === "set-content" || name === "add-content") {
    const parsed = parsePs(elements, PS_WRITE_SPEC)
    if (!parsed || parsed.switches.has("whatif")) return
    const pathRaw = psPath(parsed, 0)
    if (!pathRaw || nonFileSink(pathRaw, true)) return
    return [{ type: "write", pathRaw }]
  }

  if (name === "out-file") {
    const parsed = parsePs(elements, PS_OUT_FILE_SPEC)
    if (!parsed || parsed.switches.has("whatif")) return
    const pathRaw = psPath(parsed, 0)
    if (!pathRaw || nonFileSink(pathRaw, true)) return
    return [{ type: "write", pathRaw }]
  }

  if (name === "remove-item") {
    const parsed = parsePs(elements, PS_REMOVE_SPEC)
    if (!parsed || parsed.switches.has("whatif")) return
    const named = parsed.values.get("path")
    if (named && parsed.positional.length > 0) return
    const values = named ?? parsed.positional
    if (values.length === 0) return
    const paths: string[] = []
    for (const value of values) {
      const pathRaw = literalPath(value.text, true)
      if (!pathRaw || nonFileSink(pathRaw, true)) return
      paths.push(pathRaw)
    }
    return paths.map((pathRaw) => ({ type: "delete", pathRaw }))
  }

  if (name === "copy-item" || name === "move-item") {
    const parsed = parsePs(elements, name === "copy-item" ? PS_COPY_SPEC : PS_MOVE_SPEC)
    if (!parsed || parsed.switches.has("whatif")) return
    const sourceValues = parsed.values.get("path")
    const destinationValues = parsed.values.get("destination")
    let source: string | undefined
    let destination: string | undefined

    if (sourceValues?.length === 1 && destinationValues?.length === 1 && parsed.positional.length === 0) {
      source = literalPath(sourceValues[0]!.text, true)
      destination = literalPath(destinationValues[0]!.text, true)
    } else if (!sourceValues && !destinationValues && parsed.positional.length === 2) {
      source = literalPath(parsed.positional[0]!.text, true)
      destination = literalPath(parsed.positional[1]!.text, true)
    } else {
      return
    }

    if (!source || !destination) return
    if (nonFileSink(source, true) || nonFileSink(destination, true)) return
    return [{ type: name === "copy-item" ? "copy" : "move", sourceRaw: source, destinationRaw: destination }]
  }

  if (name === "new-item") {
    const parsed = parsePs(elements, PS_NEW_ITEM_SPEC)
    if (!parsed || parsed.switches.has("whatif")) return
    const itemTypes = parsed.values.get("itemtype")
    if (
      itemTypes?.length !== 1 ||
      itemTypes[0]!.text
        .trim()
        .replace(/^['"]|['"]$/g, "")
        .toLowerCase() !== "file"
    )
      return
    const pathRaw = psPath(parsed, 0)
    if (!pathRaw || nonFileSink(pathRaw, true)) return
    return [{ type: "write", pathRaw }]
  }
}

function commandElements(command: Node): Node[] | undefined {
  const container = command.children.find((child) => child?.type === "command_elements")
  if (!container) return []
  const elements: Node[] = []
  for (const child of container.children) {
    if (!child || child.type === "command_argument_sep" || child.type === "redirection") continue
    elements.push(child)
  }
  return elements
}

function parsePs(elements: readonly Node[], spec: PsSpec): ParsedPs | undefined {
  const values = new Map<string, PsValue[]>()
  const positional: PsValue[] = []
  const switches = new Set<string>()

  for (let index = 0; index < elements.length; index++) {
    const element = elements[index]!
    if (element.type !== "command_parameter") {
      positional.push({ text: element.text })
      continue
    }

    const match = element.text.trim().match(/^-([A-Za-z][A-Za-z0-9]*)(?::(.*))?$/s)
    if (!match) return
    const parameter = match[1]!.toLowerCase()
    const inline = match[2]
    const switchName = spec.switches[parameter]
    if (switchName) {
      if (inline !== undefined) return
      switches.add(switchName)
      continue
    }
    const valueName = spec.values[parameter]
    if (!valueName) return
    let value: PsValue | undefined
    if (inline !== undefined) {
      value = { text: inline }
    } else {
      const next = elements[index + 1]
      if (!next || next.type === "command_parameter") return
      value = { text: next.text }
      index++
    }
    const list = values.get(valueName) ?? []
    list.push(value)
    values.set(valueName, list)
  }

  return { values, positional, switches }
}

function psPath(parsed: ParsedPs, positionalIndex: number): string | undefined {
  const named = parsed.values.get("path")
  if (named) {
    if (named.length !== 1) return
    return literalPath(named[0]!.text, true)
  }
  const positional = parsed.positional[positionalIndex]
  return positional ? literalPath(positional.text, true) : undefined
}

function powershellRedirect(redirect: Node): ShellFileCaptureOperation | undefined {
  const operator = redirect.children.find((child) => child?.type === "file_redirection_operator")
  if (!operator || !/^[0-9*]*>>?$/.test(operator.text.trim())) return
  const destination = redirect.children.find((child) => child?.type === "redirected_file_name")
  const value = destination?.children.filter((child) => child?.isNamed).at(-1)
  const pathRaw = value && literalPath(value.text, true)
  if (!pathRaw || nonFileSink(pathRaw, true)) return
  return { type: "write", pathRaw }
}

function bashRedirect(redirect: Node): ShellFileCaptureOperation | undefined {
  const operator = redirect.children.find((child) => !child?.isNamed)
  if (!operator || !/^(?:&|[0-9]+)?(?:>>?|>\|)$/.test(operator.text)) return
  const destination = redirect.childForFieldName("destination")
  const pathRaw = destination && literalPath(destination.text, false)
  if (!pathRaw || nonFileSink(pathRaw, false)) return
  return { type: "write", pathRaw }
}

function safeRedirectContext(redirect: Node, ps: boolean): boolean {
  let context: Node | null | undefined = redirect
  while (context && !(ps ? context.type === "pipeline_chain" : context.type === "redirected_statement")) {
    context = context.parent
  }
  if (!context) return false
  const body = ps ? context : context.childForFieldName("body")
  if (!body) return false
  const commands = body
    .descendantsOfType("command")
    .filter((command): command is Node => command !== null)
    .filter((command) => !deferred(command, ps))
  const allowed = ps ? POWERSHELL_REDIRECT_COMMANDS : BASH_REDIRECT_COMMANDS
  return commands.every((command) => {
    const name = commandName(command, ps)
    return Boolean(name && allowed.has(name))
  })
}

function literalPath(raw: string, ps: boolean): string | undefined {
  if (!raw || /[\0\r\n]/.test(raw)) return
  const quoted =
    raw.length >= 2 && ((raw.startsWith('"') && raw.endsWith('"')) || (raw.startsWith("'") && raw.endsWith("'")))
  let text = quoted ? raw.slice(1, -1) : raw
  if (!quoted && text !== text.trim()) return
  if (!text || text.trim() === "") return
  if (/["']/.test(text)) return
  if (/[$`]/.test(text)) return
  if (/[*?[\]{}]/.test(text)) return
  if (/^~[^/\\]/.test(text)) return
  if (text === "~user") return
  if (!quoted && /[();|&<>!]/.test(text)) return
  if (ps && !quoted && /[@,]/.test(text)) return
  if (ps) {
    const provider = text.match(/^(?:microsoft\.powershell\.core\\)?filesystem::(.*)$/i)
    if (provider) text = provider[1]!
    else if (/^[A-Za-z][A-Za-z0-9_.-]+:/.test(text) && !/^[A-Za-z]:[\\/]/.test(text)) return
    if (text.includes(":") && !/^[A-Za-z]:[\\/]/.test(text)) return
  } else if (text.includes(":") && !/^[A-Za-z]:[\\/]/.test(text)) {
    return
  }

  return text
}

function dynamicText(text: string): boolean {
  return /[$`*?[\]{}();|&<>\r\n]/.test(text)
}

function nonFileSink(value: string, ps: boolean): boolean {
  const normalized = path.posix.normalize(value.replaceAll("\\", "/")).toLowerCase()
  if (ps && normalized === "$null") return true
  if (
    normalized === "/dev/null" ||
    normalized === "/dev/zero" ||
    normalized === "/dev/full" ||
    normalized === "/dev/random" ||
    normalized === "/dev/urandom" ||
    normalized === "/dev/stdin" ||
    normalized === "/dev/stdout" ||
    normalized === "/dev/stderr" ||
    normalized === "/dev/tty" ||
    normalized.startsWith("/dev/fd/") ||
    normalized.startsWith("/proc/self/fd/")
  ) {
    return true
  }
  if (process.platform === "win32") {
    const leaf = normalized.split("/").at(-1)?.replace(/:.*$/, "").replace(/\..*$/, "") ?? ""
    if (leaf === "nul" || leaf === "con" || leaf === "prn" || leaf === "aux" || /^(?:com|lpt)[1-9]$/.test(leaf)) {
      return true
    }
  }
  return false
}

function dedupeOperations(operations: readonly ShellFileCaptureOperation[]): ShellFileCaptureOperation[] {
  const seen = new Set<string>()
  return operations.filter((operation) => {
    const key = JSON.stringify(operation)
    if (seen.has(key)) return false
    seen.add(key)
    return true
  })
}

function hasMoveCollision(operations: readonly ResolvedShellFileCaptureOperation[]): boolean {
  if (!operations.some((operation) => operation.type === "move")) return false
  const counts = new Map<string, number>()
  for (const operation of operations) {
    const paths =
      operation.type === "write" || operation.type === "delete"
        ? [operation.path]
        : [operation.source, operation.destination]
    for (const file of paths) {
      const key = pathKey(file)
      counts.set(key, (counts.get(key) ?? 0) + 1)
    }
  }
  return operations.some((operation) => {
    if (operation.type !== "move") return false
    return (counts.get(pathKey(operation.source)) ?? 0) > 1 || (counts.get(pathKey(operation.destination)) ?? 0) > 1
  })
}

async function fileKind(file: string): Promise<"missing" | "file" | "directory" | "other"> {
  try {
    const info = await lstat(file)
    if (info.isFile()) return "file"
    if (info.isDirectory()) return "directory"
    return "other"
  } catch (error) {
    const code = error && typeof error === "object" && "code" in error ? String(error.code) : undefined
    if (code === "ENOENT") return "missing"
    throw error
  }
}

function pathKey(file: string): string {
  const normalized = path.resolve(file).replaceAll("\\", "/").replace(/\/+$/, "")
  return process.platform === "win32" ? normalized.toLowerCase() : normalized
}

function noopCapture(): FileCaptureSession {
  return { complete: async () => {} }
}
