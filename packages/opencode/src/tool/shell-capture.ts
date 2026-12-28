import { lstat } from "node:fs/promises"
import path from "node:path"
import type { Node } from "web-tree-sitter"
import {
  isShellFileCaptureEnabled,
  prepareFileCapture,
  type FileCaptureSession,
  type FileCaptureTarget,
} from "./file-capture"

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

type BashArgumentToken =
  | { type: "invalid" }
  | { type: "end-options" }
  | { type: "skip"; consumeNext?: true }
  | { type: "operand"; value: string }

type BashSedState = {
  inPlace: boolean
  explicitScript: boolean
  scripts: string[]
  operands: string[]
}

type BashSedToken =
  | { type: "invalid" }
  | { type: "end-options" }
  | { type: "in-place" }
  | { type: "skip" }
  | { type: "operand"; value: string }
  | { type: "script"; value: string; consumeNext?: true }

const BASH_INVALID: BashArgumentToken = { type: "invalid" }
const BASH_END_OPTIONS: BashArgumentToken = { type: "end-options" }
const BASH_SKIP: BashArgumentToken = { type: "skip" }
const SED_INVALID: BashSedToken = { type: "invalid" }
const SED_END_OPTIONS: BashSedToken = { type: "end-options" }
const SED_IN_PLACE: BashSedToken = { type: "in-place" }
const SED_SKIP: BashSedToken = { type: "skip" }

const BASH_SED_IGNORED_LONG_OPTIONS = new Set([
  "--quiet",
  "--silent",
  "--regexp-extended",
  "--separate",
  "--unbuffered",
  "--null-data",
])
const BASH_SED_IGNORED_SHORT_OPTIONS = new Set(["n", "E", "r", "u"])
const BASH_TEE_IGNORED_OPTIONS = new Set(["-a", "--append", "-i", "-p", "--ignore-interrupts"])
const BASH_TEE_WARN_OUTPUT_OPTIONS = new Set(["--output-error=warn", "--output-error=warn-nopipe"])
const BASH_REMOVE_DIRECTORY_OPTIONS = new Set(["--recursive", "--dir"])
const BASH_REMOVE_IGNORED_LONG_OPTIONS = new Set([
  "--force",
  "--interactive",
  "--interactive=once",
  "--interactive=always",
  "--one-file-system",
  "--preserve-root",
  "--no-preserve-root",
  "--verbose",
])
const BASH_REMOVE_REJECTED_FLAGS = new Set(["r", "R", "d"])
const BASH_REMOVE_ALLOWED_FLAGS = new Set(["f", "F", "i", "I", "p", "v"])
const BASH_COPY_MOVE_IGNORED_OPTIONS = new Set([
  "--force",
  "--interactive",
  "--no-clobber",
  "--preserve",
  "--verbose",
  "--update",
])
const BASH_COPY_MOVE_REJECTED_FLAGS = new Set(["r", "R", "a", "b", "S", "t", "T"])
const BASH_COPY_MOVE_ALLOWED_FLAGS = new Set(["f", "i", "n", "p", "u", "v"])
const POSIX_NON_FILE_SINKS = new Set([
  "/dev/null",
  "/dev/zero",
  "/dev/full",
  "/dev/random",
  "/dev/urandom",
  "/dev/stdin",
  "/dev/stdout",
  "/dev/stderr",
  "/dev/tty",
])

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
  if (hasCwdCommand(commands, ps)) return []
  const operations = commandOperations(commands, ps)
  if (!operations) return []
  return dedupeOperations([...redirectOperations(root, ps), ...operations])
}

export async function prepareShellFileCapture(input: {
  sessionID: string
  messageID: string
  callID?: string
  operations: readonly ResolvedShellFileCaptureOperation[]
}): Promise<FileCaptureSession> {
  if (!isShellFileCaptureEnabled()) return noopCapture()
  if (!input.callID) return noopCapture()
  try {
    return await prepareResolvedShellCapture(input, input.callID)
  } catch {
    return noopCapture()
  }
}

function hasCwdCommand(commands: readonly Node[], ps: boolean): boolean {
  return commands.some((command) => CWD_COMMANDS.has(commandName(command, ps) ?? ""))
}

function redirectOperations(root: Node, ps: boolean): ShellFileCaptureOperation[] {
  const operations: ShellFileCaptureOperation[] = []
  const redirects = root.descendantsOfType(ps ? "redirection" : "file_redirect")
  for (const redirect of redirects) {
    if (!redirect || deferred(redirect, ps)) continue
    const operation = ps ? powershellRedirect(redirect) : bashRedirect(redirect)
    if (!operation || !safeRedirectContext(redirect, ps)) continue
    operations.push(operation)
  }
  return operations
}

function commandOperations(
  commands: readonly Node[],
  ps: boolean,
): ShellFileCaptureOperation[] | undefined {
  const operations: ShellFileCaptureOperation[] = []
  const allowed = ps ? POWERSHELL_REDIRECT_COMMANDS : BASH_REDIRECT_COMMANDS
  for (const command of commands) {
    const operation = ps ? powershellCommand(command) : bashCommand(command)
    if (operation) {
      operations.push(...operation)
      continue
    }
    const name = commandName(command, ps)
    if (!name || !allowed.has(name)) return undefined
  }
  return operations
}

async function prepareResolvedShellCapture(
  input: {
    sessionID: string
    messageID: string
    operations: readonly ResolvedShellFileCaptureOperation[]
  },
  callID: string,
): Promise<FileCaptureSession> {
  if (hasMoveCollision(input.operations)) return noopCapture()
  const targets = await resolvedShellCaptureTargets(input.operations)
  if (targets.length === 0) return noopCapture()
  return prepareFileCapture({
    sessionID: input.sessionID,
    messageID: input.messageID,
    callID,
    adapter: "shell",
    targets,
  })
}

async function resolvedShellCaptureTargets(
  operations: readonly ResolvedShellFileCaptureOperation[],
): Promise<FileCaptureTarget[]> {
  const targets: FileCaptureTarget[] = []
  for (const operation of operations) {
    const target = await resolveShellCaptureTarget(operation)
    if (target) targets.push(target)
  }
  return uniqueSimpleTargets(targets)
}

async function resolveShellCaptureTarget(
  operation: ResolvedShellFileCaptureOperation,
): Promise<FileCaptureTarget | undefined> {
  if (operation.type === "write") return resolveWriteTarget(operation)
  if (operation.type === "delete") return resolveDeleteTarget(operation)
  return resolveCopyMoveTarget(operation)
}

async function resolveWriteTarget(
  operation: Extract<ResolvedShellFileCaptureOperation, { type: "write" }>,
): Promise<FileCaptureTarget | undefined> {
  const kind = await fileKind(operation.path)
  if (kind === "directory" || kind === "other") return undefined
  return { pathRaw: operation.pathRaw, path: operation.path, kind: "update" }
}

async function resolveDeleteTarget(
  operation: Extract<ResolvedShellFileCaptureOperation, { type: "delete" }>,
): Promise<FileCaptureTarget | undefined> {
  if ((await fileKind(operation.path)) !== "file") return undefined
  return { pathRaw: operation.pathRaw, path: operation.path, kind: "delete" }
}

async function resolveCopyMoveTarget(
  operation: Extract<ResolvedShellFileCaptureOperation, { type: "copy" | "move" }>,
): Promise<FileCaptureTarget | undefined> {
  const sourceKind = await fileKind(operation.source)
  const destinationKind = await fileKind(operation.destination)
  if (sourceKind !== "file" || destinationKind === "directory" || destinationKind === "other") return undefined
  if (pathKey(operation.source) === pathKey(operation.destination)) return undefined
  if (operation.type === "move") {
    return {
      pathRaw: operation.destinationRaw,
      path: operation.destination,
      previousPathRaw: operation.sourceRaw,
      previousPath: operation.source,
      kind: "move",
    }
  }
  return {
    pathRaw: operation.destinationRaw,
    path: operation.destination,
    kind: "update",
  }
}

function uniqueSimpleTargets(targets: readonly FileCaptureTarget[]): FileCaptureTarget[] {
  const simple = new Set<string>()
  const unique: FileCaptureTarget[] = []
  for (const target of targets) {
    if (target.kind === "move") {
      unique.push(target)
      continue
    }
    const key = pathKey(target.path)
    if (simple.has(key)) continue
    simple.add(key)
    unique.push(target)
  }
  return unique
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
  return hasBackgroundNode(root)
}

function hasBackgroundNode(node: Node): boolean {
  if (node.type === "&" && node.parent?.type !== "file_redirect") return true
  for (const child of node.children) {
    if (child && hasBackgroundNode(child)) return true
  }
  return false
}

function commandName(command: Node, ps: boolean): string | undefined {
  const name =
    command.childForFieldName("name") ??
    command.children.find((child) => child?.type === "command_name" || child?.type === "command_name_expr")
  const text = name?.text
  if (!text || dynamicText(text)) return undefined
  if (ps) {
    const leaf = text.split("\\").at(-1)?.toLowerCase()
    return leaf || undefined
  }
  return text.split("/").at(-1)
}

function bashCommand(command: Node): ShellFileCaptureOperation[] | undefined {
  const name = commandName(command, false)
  if (!name) return undefined
  const args = bashArguments(command)
  if (!args) return undefined

  if (name === "tee") return bashTee(args)
  if (name === "rm") return bashRemove(args)
  if (name === "cp") return bashCopyMove(args, "copy")
  if (name === "mv") return bashCopyMove(args, "move")
  if (name === "sed") return bashSed(args)
  return undefined
}

function bashArguments(command: Node): Node[] | undefined {
  const args: Node[] = []
  for (const child of command.children) {
    if (!child || !child.isNamed) continue
    if (child.type === "command_name" || child.type === "command_name_expr") continue
    if (child.type === "file_redirect" || child.type === "heredoc_redirect") continue
    if (child.type === "variable_assignment") return undefined
    args.push(child)
  }
  return args
}

function collectBashArguments(
  args: readonly Node[],
  parse: (text: string, endOptions: boolean) => BashArgumentToken,
): string[] | undefined {
  const operands: string[] = []
  let endOptions = false
  for (let index = 0; index < args.length; index++) {
    const token = parse(args[index]!.text, endOptions)
    if (token.type === "invalid") return undefined
    if (token.type === "end-options") {
      endOptions = true
      continue
    }
    if (token.type === "skip") {
      index += token.consumeNext ? 1 : 0
      continue
    }
    operands.push(token.value)
  }
  return operands
}

function parseBashTeeArgument(text: string, endOptions: boolean): BashArgumentToken {
  if (!endOptions && text === "--") return BASH_END_OPTIONS
  if (!endOptions && text.startsWith("-") && text !== "-") return parseBashTeeOption(text)
  if (text === "-") return BASH_SKIP
  return parseBashTeeOperand(text)
}

function parseBashTeeOption(text: string): BashArgumentToken {
  if (BASH_TEE_IGNORED_OPTIONS.has(text)) return BASH_SKIP
  if (text === "--output-error") return { type: "skip", consumeNext: true }
  if (BASH_TEE_WARN_OUTPUT_OPTIONS.has(text)) return BASH_SKIP
  return BASH_INVALID
}

function parseBashTeeOperand(text: string): BashArgumentToken {
  const value = literalPath(text, false)
  if (!value || nonFileSink(value, false)) return BASH_INVALID
  return { type: "operand", value }
}

function bashTee(args: readonly Node[]): ShellFileCaptureOperation[] | undefined {
  const operands = collectBashArguments(args, parseBashTeeArgument)
  if (!operands) return undefined
  return operands.map((pathRaw) => ({ type: "write", pathRaw }))
}

function parseBashRemoveArgument(text: string, endOptions: boolean): BashArgumentToken {
  if (!endOptions && text === "--") return BASH_END_OPTIONS
  if (!endOptions && text.startsWith("-") && text !== "-") return parseBashRemoveOption(text)
  const value = literalPath(text, false)
  if (!value || nonFileSink(value, false)) return BASH_INVALID
  return { type: "operand", value }
}

function parseBashRemoveOption(text: string): BashArgumentToken {
  if (text.startsWith("--")) {
    if (BASH_REMOVE_DIRECTORY_OPTIONS.has(text)) return BASH_INVALID
    if (BASH_REMOVE_IGNORED_LONG_OPTIONS.has(text)) return BASH_SKIP
    return BASH_INVALID
  }
  for (const flag of text.slice(1)) {
    if (BASH_REMOVE_REJECTED_FLAGS.has(flag)) return BASH_INVALID
    if (!BASH_REMOVE_ALLOWED_FLAGS.has(flag)) return BASH_INVALID
  }
  return BASH_SKIP
}

function bashRemove(args: readonly Node[]): ShellFileCaptureOperation[] | undefined {
  const operands = collectBashArguments(args, parseBashRemoveArgument)
  if (!operands) return undefined
  return operands.map((pathRaw) => ({ type: "delete", pathRaw }))
}

function parseBashCopyMoveArgument(text: string, endOptions: boolean): BashArgumentToken {
  if (!endOptions && text === "--") return BASH_END_OPTIONS
  if (!endOptions && text.startsWith("-") && text !== "-") return parseBashCopyMoveOption(text)
  return { type: "operand", value: text }
}

function parseBashCopyMoveOption(text: string): BashArgumentToken {
  if (text.startsWith("--")) {
    if (BASH_COPY_MOVE_IGNORED_OPTIONS.has(text)) return BASH_SKIP
    return BASH_INVALID
  }
  for (const flag of text.slice(1)) {
    if (BASH_COPY_MOVE_REJECTED_FLAGS.has(flag)) return BASH_INVALID
    if (!BASH_COPY_MOVE_ALLOWED_FLAGS.has(flag)) return BASH_INVALID
  }
  return BASH_SKIP
}

function bashCopyMove(args: readonly Node[], type: "copy" | "move"): ShellFileCaptureOperation[] | undefined {
  const operands = collectBashArguments(args, parseBashCopyMoveArgument)
  if (!operands || operands.length !== 2) return undefined
  const sourceRaw = literalPath(operands[0]!, false)
  const destinationRaw = literalPath(operands[1]!, false)
  if (!sourceRaw || !destinationRaw) return undefined
  if (nonFileSink(sourceRaw, false) || nonFileSink(destinationRaw, false)) return undefined
  return [{ type, sourceRaw, destinationRaw }]
}

function parseBashSedArguments(args: readonly Node[]): BashSedState | undefined {
  const state: BashSedState = { inPlace: false, explicitScript: false, scripts: [], operands: [] }
  let endOptions = false
  for (let index = 0; index < args.length; index++) {
    const token = parseBashSedArgument(args, index, endOptions)
    if (token.type === "invalid") return undefined
    if (token.type === "end-options") {
      endOptions = true
      continue
    }
    if (token.type === "in-place") {
      state.inPlace = true
      continue
    }
    if (token.type === "skip") continue
    if (token.type === "script") {
      state.scripts.push(token.value)
      state.explicitScript = true
      index += token.consumeNext ? 1 : 0
      continue
    }
    state.operands.push(token.value)
  }
  return state
}

function parseBashSedArgument(args: readonly Node[], index: number, endOptions: boolean): BashSedToken {
  const text = args[index]!.text
  if (!endOptions && text === "--") return SED_END_OPTIONS
  if (!endOptions && text.startsWith("--")) return parseBashSedLongArgument(args, index, text)
  if (!endOptions && text.startsWith("-") && text !== "-") return parseBashSedShortArgument(args, index, text)
  return { type: "operand", value: text }
}

function parseBashSedLongArgument(args: readonly Node[], index: number, text: string): BashSedToken {
  if (text === "--in-place") return SED_IN_PLACE
  if (text.startsWith("--in-place=")) return SED_INVALID
  if (BASH_SED_IGNORED_LONG_OPTIONS.has(text)) return SED_SKIP
  if (text === "--expression") return sedScriptToken(args[index + 1]?.text, true)
  if (text.startsWith("--expression=")) return sedScriptToken(text.slice("--expression=".length), false)
  return SED_INVALID
}

function parseBashSedShortArgument(args: readonly Node[], index: number, text: string): BashSedToken {
  if (text === "-i") return SED_IN_PLACE
  if (text.startsWith("-i")) return SED_INVALID
  if (text === "-e") return sedScriptToken(args[index + 1]?.text, true)
  if (text.length === 2 && BASH_SED_IGNORED_SHORT_OPTIONS.has(text.slice(1))) return SED_SKIP
  return SED_INVALID
}

function sedScriptToken(raw: string | undefined, consumeNext: boolean): BashSedToken {
  const value = safeSedScript(raw)
  if (!value) return SED_INVALID
  if (consumeNext) return { type: "script", value, consumeNext: true }
  return { type: "script", value }
}

function bashSed(args: readonly Node[]): ShellFileCaptureOperation[] | undefined {
  const parsed = parseBashSedArguments(args)
  if (!parsed) return undefined
  return resolveBashSedOperations(parsed)
}

function resolveBashSedOperations(state: BashSedState): ShellFileCaptureOperation[] | undefined {
  if (!state.inPlace || state.operands.length === 0) return undefined
  const operands = [...state.operands]
  const scripts = [...state.scripts]
  if (!state.explicitScript) {
    const script = safeSedScript(operands.shift())
    if (!script) return undefined
    scripts.push(script)
  }
  if (scripts.length === 0 || operands.length === 0) return undefined
  const paths = sedPaths(operands)
  if (!paths) return undefined
  return paths.map((pathRaw) => ({ type: "write", pathRaw }))
}

function sedPaths(operands: readonly string[]): string[] | undefined {
  const paths: string[] = []
  for (const operand of operands) {
    if (operand === "-") return undefined
    const value = literalPath(operand, false)
    if (!value || nonFileSink(value, false)) return undefined
    paths.push(value)
  }
  return paths
}

function safeSedScript(raw: string | undefined): string | undefined {
  if (!raw) return undefined
  const value = literalPath(raw, false)
  if (!value || !safeSedSubstitution(value)) return undefined
  return value
}

function safeSedSubstitution(script: string): boolean {
  const text = script.trim()
  if (!text.startsWith("s") || text.length < 4) return false
  const delimiter = text[1]!
  if (delimiter === "\\" || /[A-Za-z0-9\s]/.test(delimiter)) return false

  const end = substitutionEnd(text, delimiter)
  if (end === undefined) return false
  const flags = text.slice(end)
  return flags.length === 0 || /^[gpiImM0-9]+$/.test(flags)
}

function substitutionEnd(text: string, delimiter: string): number | undefined {
  let escaped = false
  let sections = 0
  for (let index = 2; index < text.length; index++) {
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
      if (sections === 2) return index + 1
    }
  }
  return undefined
}

function powershellCommand(command: Node): ShellFileCaptureOperation[] | undefined {
  const name = commandName(command, true)
  if (!name) return undefined
  const elements = commandElements(command)
  if (!elements) return undefined

  if (name === "set-content" || name === "add-content")
    return powershellWriteOperation(elements, PS_WRITE_SPEC)
  if (name === "out-file") return powershellWriteOperation(elements, PS_OUT_FILE_SPEC)
  if (name === "remove-item") return powershellRemoveOperation(elements)
  if (name === "copy-item" || name === "move-item") return powershellCopyMoveOperation(elements, name)
  if (name === "new-item") return powershellNewItemOperation(elements)
  return undefined
}

function powershellWriteOperation(elements: readonly Node[], spec: PsSpec): ShellFileCaptureOperation[] | undefined {
  const parsed = parsePs(elements, spec)
  if (!parsed || parsed.switches.has("whatif")) return undefined
  const pathRaw = psPath(parsed, 0)
  if (!pathRaw || nonFileSink(pathRaw, true)) return undefined
  return [{ type: "write", pathRaw }]
}

function powershellRemoveOperation(
  elements: readonly Node[],
): ShellFileCaptureOperation[] | undefined {
  const parsed = parsePs(elements, PS_REMOVE_SPEC)
  if (!parsed || parsed.switches.has("whatif")) return undefined
  const named = parsed.values.get("path")
  if (named && parsed.positional.length > 0) return undefined
  const values = named ?? parsed.positional
  if (values.length === 0) return undefined
  const paths = literalPaths(values)
  if (!paths) return undefined
  return paths.map((pathRaw) => ({ type: "delete", pathRaw }))
}

function literalPaths(values: readonly PsValue[]): string[] | undefined {
  const paths: string[] = []
  for (const value of values) {
    const pathRaw = literalPath(value.text, true)
    if (!pathRaw || nonFileSink(pathRaw, true)) return undefined
    paths.push(pathRaw)
  }
  return paths
}

function powershellCopyMoveOperation(
  elements: readonly Node[],
  name: "copy-item" | "move-item",
): ShellFileCaptureOperation[] | undefined {
  const parsed = parsePs(elements, name === "copy-item" ? PS_COPY_SPEC : PS_MOVE_SPEC)
  if (!parsed || parsed.switches.has("whatif")) return undefined
  const paths = powershellCopyMovePaths(parsed)
  if (!paths) return undefined
  if (nonFileSink(paths.source, true) || nonFileSink(paths.destination, true)) return undefined
  return [
    {
      type: name === "copy-item" ? "copy" : "move",
      sourceRaw: paths.source,
      destinationRaw: paths.destination,
    },
  ]
}

function powershellCopyMovePaths(
  parsed: ParsedPs,
): { source: string; destination: string } | undefined {
  const sourceValues = parsed.values.get("path")
  const destinationValues = parsed.values.get("destination")
  if (sourceValues?.length === 1 && destinationValues?.length === 1 && parsed.positional.length === 0) {
    return literalPathPair(sourceValues[0]!, destinationValues[0]!)
  }
  if (sourceValues || destinationValues || parsed.positional.length !== 2) return undefined
  return literalPathPair(parsed.positional[0]!, parsed.positional[1]!)
}

function literalPathPair(
  source: PsValue,
  destination: PsValue,
): { source: string; destination: string } | undefined {
  const sourcePath = literalPath(source.text, true)
  const destinationPath = literalPath(destination.text, true)
  if (!sourcePath || !destinationPath) return undefined
  return { source: sourcePath, destination: destinationPath }
}

function powershellNewItemOperation(
  elements: readonly Node[],
): ShellFileCaptureOperation[] | undefined {
  const parsed = parsePs(elements, PS_NEW_ITEM_SPEC)
  if (!parsed || parsed.switches.has("whatif") || !isFileNewItem(parsed)) return undefined
  const pathRaw = psPath(parsed, 0)
  if (!pathRaw || nonFileSink(pathRaw, true)) return undefined
  return [{ type: "write", pathRaw }]
}

function isFileNewItem(parsed: ParsedPs): boolean {
  const itemTypes = parsed.values.get("itemtype")
  if (itemTypes?.length !== 1) return false
  return unquoteEdge(itemTypes[0]!.text.trim()).toLowerCase() === "file"
}

function unquoteEdge(text: string): string {
  const leading = text.startsWith("'") || text.startsWith('"') ? 1 : 0
  const trailing = text.endsWith("'") || text.endsWith('"') ? 1 : 0
  return text.slice(leading, text.length - trailing)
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

function takePsValue(
  elements: readonly Node[],
  index: number,
  inline: string | undefined,
): { value: PsValue; nextIndex: number } | undefined {
  if (inline !== undefined) return { value: { text: inline }, nextIndex: index }
  const next = elements[index + 1]
  if (!next || next.type === "command_parameter") return undefined
  return { value: { text: next.text }, nextIndex: index + 1 }
}

function emptyParsedPs(): ParsedPs {
  return { values: new Map(), positional: [], switches: new Set() }
}

function parsePs(elements: readonly Node[], spec: PsSpec): ParsedPs | undefined {
  const parsed = emptyParsedPs()
  let index = 0
  while (index >= 0 && index < elements.length) {
    index = parsePsElement(elements, index, spec, parsed)
  }
  return index < 0 ? undefined : parsed
}

function parsePsElement(elements: readonly Node[], index: number, spec: PsSpec, parsed: ParsedPs): number {
  const element = elements[index]!
  if (element.type === "command_parameter") return parsePsParameter(elements, element.text, index, spec, parsed)
  parsed.positional.push({ text: element.text })
  return index + 1
}

function parsePsParameter(
  elements: readonly Node[],
  raw: string,
  index: number,
  spec: PsSpec,
  parsed: ParsedPs,
): number {
  const match = raw.trim().match(/^-([A-Za-z][A-Za-z0-9]*)(?::(.*))?$/s)
  if (!match) return -1
  const parameter = match[1]!.toLowerCase()
  const inline = match[2]
  const switchName = spec.switches[parameter]
  if (switchName) return addPsSwitch(parsed, switchName, inline, index)
  const valueName = spec.values[parameter]
  if (!valueName) return -1
  return addPsValue(elements, parsed, valueName, index, inline)
}

function addPsSwitch(parsed: ParsedPs, name: string, inline: string | undefined, index: number): number {
  if (inline !== undefined) return -1
  parsed.switches.add(name)
  return index + 1
}

function addPsValue(
  elements: readonly Node[],
  parsed: ParsedPs,
  name: string,
  index: number,
  inline: string | undefined,
): number {
  const taken = takePsValue(elements, index, inline)
  if (!taken) return -1
  const list = parsed.values.get(name) ?? []
  list.push(taken.value)
  parsed.values.set(name, list)
  return taken.nextIndex + 1
}

function psPath(parsed: ParsedPs, positionalIndex: number): string | undefined {
  const named = parsed.values.get("path")
  if (named) {
    if (named.length !== 1) return undefined
    return literalPath(named[0]!.text, true)
  }
  const positional = parsed.positional[positionalIndex]
  return positional ? literalPath(positional.text, true) : undefined
}

function powershellRedirect(redirect: Node): ShellFileCaptureOperation | undefined {
  const operator = redirect.children.find((child) => child?.type === "file_redirection_operator")
  if (!operator || !/^[0-9*]*>>?$/.test(operator.text.trim())) return undefined
  const destination = redirect.children.find((child) => child?.type === "redirected_file_name")
  const value = destination?.children.filter((child) => child?.isNamed).at(-1)
  const pathRaw = value && literalPath(value.text, true)
  if (!pathRaw || nonFileSink(pathRaw, true)) return undefined
  return { type: "write", pathRaw }
}

function bashRedirect(redirect: Node): ShellFileCaptureOperation | undefined {
  const operator = redirect.children.find((child) => !child?.isNamed)
  if (!operator || !/^(?:&|[0-9]+)?(?:>>?|>\|)$/.test(operator.text)) return undefined
  const destination = redirect.childForFieldName("destination")
  const pathRaw = destination && literalPath(destination.text, false)
  if (!pathRaw || nonFileSink(pathRaw, false)) return undefined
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
  const literal = unquoteLiteralPath(raw)
  if (!literal) return undefined
  if (ps) return powershellLiteralPath(literal.text, literal.quoted)
  return posixLiteralPath(literal.text)
}

function unquoteLiteralPath(raw: string): { text: string; quoted: boolean } | undefined {
  if (!raw || /[\0\r\n]/.test(raw)) return undefined
  const quoted =
    raw.length >= 2 && ((raw.startsWith('"') && raw.endsWith('"')) || (raw.startsWith("'") && raw.endsWith("'")))
  const text = quoted ? raw.slice(1, -1) : raw
  if (!quoted && text !== text.trim()) return undefined
  if (!text || text.trim() === "") return undefined
  if (hasLiteralForbiddenChars(text)) return undefined
  if (/[*?[\]{}]/.test(text)) return undefined
  if (/^~[^/\\]/.test(text)) return undefined
  if (!quoted && (text === "~" || /^~[/\\]/.test(text))) return undefined
  if (text === "~user") return undefined
  if (!quoted && /[();|&<>!]/.test(text)) return undefined
  return { text, quoted }
}

function hasLiteralForbiddenChars(text: string): boolean {
  if (text.includes("'") || text.includes('"')) return true
  return text.includes("$") || text.includes("`")
}

function posixLiteralPath(text: string): string | undefined {
  if (text.includes(":") && !/^[A-Za-z]:[\\/]/.test(text)) return undefined
  return text
}

function powershellLiteralPath(text: string, quoted: boolean): string | undefined {
  if (!quoted && /[@,]/.test(text)) return undefined
  const provider = text.match(/^(?:microsoft\.powershell\.core\\)?filesystem::(.*)$/i)
  const normalized = provider ? (provider[1] ?? text) : text
  if (
    !provider &&
    /^[A-Za-z][A-Za-z0-9_.-]+:/.test(normalized) &&
    !/^[A-Za-z]:[\\/]/.test(normalized)
  ) {
    return undefined
  }
  if (normalized === "~" || /^~[/\\]/.test(normalized)) return undefined
  if (normalized.includes(":") && !/^[A-Za-z]:[\\/]/.test(normalized)) return undefined
  return normalized
}

function dynamicText(text: string): boolean {
  return text.includes("`") || /[$*?[\]{}();|&<>\r\n]/.test(text)
}

function nonFileSink(value: string, ps: boolean): boolean {
  const normalized = path.posix.normalize(value.replaceAll("\\", "/")).toLowerCase()
  if (ps && normalized === "$null") return true
  if (POSIX_NON_FILE_SINKS.has(normalized)) return true
  if (normalized.startsWith("/dev/fd/") || normalized.startsWith("/proc/self/fd/")) return true
  return isWindowsDevice(normalized)
}

function isWindowsDevice(normalized: string): boolean {
  if (process.platform !== "win32") return false
  const leaf = normalized.split("/").at(-1)?.replace(/:.*$/, "").replace(/\..*$/, "") ?? ""
  return leaf === "nul" || leaf === "con" || leaf === "prn" || leaf === "aux" || /^(?:com|lpt)[1-9]$/.test(leaf)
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
