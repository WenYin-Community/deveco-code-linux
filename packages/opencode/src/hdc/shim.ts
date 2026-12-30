export * as HdcShim from "./shim"

import net from "node:net"
import { Option } from "effect"
import { HdcProtocol } from "./protocol"
import { HdcReason } from "./reason"

// ─── HDC shim client (SR1) ──────────────────────────────────
// Entered via `deveco __hdc-shim -- <argv>` from the `hdc`
// shim script in Global.Path.bin. Connects to this process's
// guard IPC server, forwards the argv, streams output, and
// mirrors the exit code.
//
// Fail closed: missing guard env, unreachable server, or any
// protocol violation prints a denial and exits 1. The real hdc
// is never invoked directly.

export function printDenial(reasonCode: HdcReason.ReasonCode, message: string) {
  process.stderr.write(`[hdc-guard] reason_code=${reasonCode} message=${message}\n`)
}

function guardEnv() {
  return {
    endpoint: process.env.DEVECO_CODE_HDC_ENDPOINT,
    token: process.env.DEVECO_CODE_HDC_TOKEN,
    sessionID: process.env.DEVECO_CODE_HDC_SESSION,
    callID: process.env.DEVECO_CODE_HDC_CALL,
  }
}

interface ShimConnection {
  token: string
  sessionID: string
  callID: string | undefined
  argv: string[]
}

export async function runHdcShim(argv: string[]): Promise<number> {
  const env = guardEnv()
  if (!env.endpoint || !env.token || !env.sessionID) {
    printDenial("guard_unavailable", "hdc shim invoked outside a guarded deveco shell; refusing to run (fail closed)")
    return 1
  }

  const socket = net.createConnection(env.endpoint)
  let cancelled = false
  let outputBroken = false
  const breakOutput = () => {
    if (outputBroken) return
    outputBroken = true
    cancelled = true
    // Destroying the socket makes the server abort the in-flight
    // request (socket close = cancel) and kill the spawned hdc.
    socket.destroy()
  }
  const onSignal = () => {
    cancelled = true
    socket.destroy()
  }
  const onOutputError = () => breakOutput()
  process.once("SIGINT", onSignal)
  process.once("SIGTERM", onSignal)
  process.stdout.on("error", onOutputError)
  process.stderr.on("error", onOutputError)

  try {
    return await exchange(socket, {
      token: env.token,
      sessionID: env.sessionID,
      callID: env.callID,
      argv,
    }, {
      isCancelled: () => cancelled,
      isOutputBroken: () => outputBroken,
      breakOutput,
    })
  } catch (error) {
    if (!outputBroken) printDenial("guard_unavailable", `unable to reach hdc guard: ${errorMessage(error)}`)
    return 1
  } finally {
    process.removeListener("SIGINT", onSignal)
    process.removeListener("SIGTERM", onSignal)
    process.stdout.removeListener("error", onOutputError)
    process.stderr.removeListener("error", onOutputError)
    socket.destroy()
  }
}

interface OutputControl {
  isCancelled: () => boolean
  isOutputBroken: () => boolean
  breakOutput: () => void
}

interface ExchangeState {
  socket: net.Socket
  reader: ResponseReader
  output: OutputControl
  paused: boolean
  resolve: (code: number) => void
  reject: (error: Error) => void
}

// Runs one request/response exchange over the guard socket and resolves
// with the remote exit code.
function exchange(socket: net.Socket, connection: ShimConnection, output: OutputControl): Promise<number> {
  return new Promise<number>((resolve, reject) => {
    const state: ExchangeState = {
      socket,
      reader: { buffer: Buffer.alloc(0) },
      output,
      paused: false,
      resolve,
      reject,
    }
    socket.on("error", (error) => onSocketError(state, error))
    socket.on("connect", () => onSocketConnect(state, connection))
    socket.on("data", (chunk: Buffer) => onSocketData(state, chunk))
    socket.on("close", () => onSocketClose(state))
  })
}

function onSocketConnect(state: ExchangeState, connection: ShimConnection): void {
  state.socket.write(HdcProtocol.encodeFrame(buildRequest(connection)))
  forwardStdin(state.socket)
}

function onSocketData(state: ExchangeState, chunk: Buffer): void {
  const outcome = readFrames(state.reader, chunk, (kind, data) => writeOutput(state, kind, data))
  if (outcome._tag === "continue") return
  if (outcome._tag === "fail") {
    state.reject(outcome.error)
    return
  }
  state.resolve(outcome.code)
}

function onSocketError(state: ExchangeState, error: Error): void {
  if (state.output.isOutputBroken()) {
    state.resolve(1)
    return
  }
  state.reject(error)
}

function onSocketClose(state: ExchangeState): void {
  if (state.output.isOutputBroken()) {
    state.resolve(1)
    return
  }
  if (state.output.isCancelled()) {
    printDenial("cancelled", "client disconnected before completion")
    state.resolve(1)
    return
  }
  state.reject(new Error("connection closed by guard server"))
}

function writeOutput(state: ExchangeState, kind: "stdout" | "stderr", chunk: Buffer): void {
  if (state.output.isOutputBroken()) return
  const stream = kind === "stdout" ? process.stdout : process.stderr
  if (stream.destroyed || stream.writableEnded) {
    state.output.breakOutput()
    return
  }
  let flushed = false
  try {
    flushed = stream.write(chunk, (error) => onOutputWritten(state, error))
  } catch {
    state.output.breakOutput()
    return
  }
  // Honor backpressure instead of buffering or spinning on a slow/broken pipe.
  if (!flushed && !state.paused && !state.output.isOutputBroken() && !state.socket.destroyed) {
    state.paused = true
    state.socket.pause()
  }
}

function onOutputWritten(state: ExchangeState, error?: Error | null): void {
  if (error) {
    state.output.breakOutput()
    return
  }
  if (!state.paused) return
  state.paused = false
  if (!state.socket.destroyed) state.socket.resume()
}

function buildRequest(connection: ShimConnection): HdcProtocol.RequestFrame {
  return {
    v: HdcProtocol.PROTOCOL_VERSION,
    token: connection.token,
    sessionID: connection.sessionID,
    callID: connection.callID,
    pid: process.pid,
    caps: [...HdcProtocol.PROTOCOL_CAPS],
    cwd: process.cwd(),
    argv: connection.argv,
  }
}

// Forward the client's stdin to the guard as stdin frames so
// interactive/piped hdc commands (`hdc shell`) get input. EOF
// sends a final stdinEnd frame.
function forwardStdin(sock: net.Socket) {
  const sendChunk = (chunk: Buffer) => {
    if (sock.destroyed) return
    sock.write(HdcProtocol.encodeFrame({ type: "stdin", data: chunk.toString("base64") }))
  }
  process.stdin.on("data", sendChunk)
  process.stdin.on("end", () => {
    if (sock.destroyed) return
    sock.write(HdcProtocol.encodeFrame({ type: "stdinEnd" }))
  })
}

interface ResponseReader {
  buffer: Buffer
}

type FrameOutcome = { _tag: "continue" } | { _tag: "exit"; code: number } | { _tag: "fail"; error: Error }
type OutputWriter = (kind: "stdout" | "stderr", chunk: Buffer) => void

function readFrames(reader: ResponseReader, chunk: Buffer, write: OutputWriter): FrameOutcome {
  reader.buffer = Buffer.concat([reader.buffer, chunk])
  while (reader.buffer.length >= HdcProtocol.LENGTH_PREFIX_BYTES) {
    const frameLength = reader.buffer.readUInt32BE(0)
    if (frameLength > HdcProtocol.MAX_FRAME_BYTES) {
      return { _tag: "fail", error: new Error("response frame exceeds size limit") }
    }
    // Partial frame (e.g. macOS UDS splits ~10KB frames across data
    // events): stop looping on the same buffer and wait for the next
    // chunk, otherwise this spins synchronously forever.
    if (reader.buffer.length < HdcProtocol.LENGTH_PREFIX_BYTES + frameLength) return { _tag: "continue" }
    const outcome = readOneFrame(reader, write)
    if (outcome._tag !== "continue") return outcome
  }
  return { _tag: "continue" }
}

function readOneFrame(reader: ResponseReader, write: OutputWriter): FrameOutcome {
  const total = HdcProtocol.LENGTH_PREFIX_BYTES + reader.buffer.readUInt32BE(0)
  const body = reader.buffer.subarray(HdcProtocol.LENGTH_PREFIX_BYTES, total)
  reader.buffer = reader.buffer.subarray(total)

  const decoded = decodeJson(body)
  if (!decoded.ok) return { _tag: "fail", error: new Error("response frame is not valid JSON") }

  const frame = HdcProtocol.decodeServerFrame(decoded.value)
  if (Option.isNone(frame)) {
    return { _tag: "fail", error: new Error("response frame failed schema validation") }
  }
  return handleFrame(frame.value, write)
}

function decodeJson(body: Buffer): { ok: true; value: unknown } | { ok: false } {
  try {
    return { ok: true, value: JSON.parse(body.toString("utf-8")) }
  } catch {
    return { ok: false }
  }
}

function handleFrame(frame: HdcProtocol.ServerFrame, write: OutputWriter): FrameOutcome {
  if (frame.type === "stdout") {
    write("stdout", Buffer.from(frame.data, "base64"))
    return { _tag: "continue" }
  }
  if (frame.type === "stderr") {
    write("stderr", Buffer.from(frame.data, "base64"))
    return { _tag: "continue" }
  }
  if (frame.type === "exit") return { _tag: "exit", code: frame.code }
  printDenial(frame.reasonCode, frame.message)
  return { _tag: "exit", code: 1 }
}

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error)
}
