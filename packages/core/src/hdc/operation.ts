import { Schema } from "effect"

// ─── HdcOperation: normalized operation model (architecture §5.2) ──
// Parser output: stable structured operation for policy evaluation.
// TargetDeviceFact is provided by coordinator from trusted product context.

export const TargetDeviceSelection = Schema.Literals(["explicit", "implicit-single", "raw"])
export type TargetDeviceSelection = typeof TargetDeviceSelection.Type

export const TargetDeviceFact = Schema.Struct({
  selection: TargetDeviceSelection,
  displayLabel: Schema.String,
  permissionResource: Schema.String,
}).annotate({
  identifier: "HdcGuard.TargetDeviceFact",
  description: "Target device fact from trusted product context; not from client token",
})
export type TargetDeviceFact = typeof TargetDeviceFact.Type

export const NoTargetDevice = Schema.Struct({
  selection: Schema.Literal("not_applicable"),
}).annotate({
  identifier: "HdcGuard.NoTargetDevice",
  description: "Non-device operations (version/help) must not fabricate a target device",
})
export type NoTargetDevice = typeof NoTargetDevice.Type

export const DeviceTarget = Schema.Union([TargetDeviceFact, NoTargetDevice]).annotate({
  identifier: "HdcGuard.DeviceTarget",
})
export type DeviceTarget = typeof DeviceTarget.Type

// ─── Operation kinds ───────────────────────────────────────
// Each kind carries only the fields policy needs for evaluation.
// unclassified preserves originalArgv for approval display and execution.

export const VersionOrHelp = Schema.Struct({
  kind: Schema.Literal("versionOrHelp"),
}).annotate({ identifier: "HdcGuard.Operation.VersionOrHelp" })

export const ListTargets = Schema.Struct({
  kind: Schema.Literal("listTargets"),
}).annotate({ identifier: "HdcGuard.Operation.ListTargets" })

export const Discover = Schema.Struct({
  kind: Schema.Literal("discover"),
}).annotate({ identifier: "HdcGuard.Operation.Discover" })

export const Shell = Schema.Struct({
  kind: Schema.Literal("shell"),
  deviceArgv: Schema.Array(Schema.String),
  interactive: Schema.Boolean,
}).annotate({ identifier: "HdcGuard.Operation.Shell" })

export const Hilog = Schema.Struct({
  kind: Schema.Literal("hilog"),
  args: Schema.Array(Schema.String),
}).annotate({ identifier: "HdcGuard.Operation.Hilog" })

export const FileSend = Schema.Struct({
  kind: Schema.Literal("fileSend"),
  localPath: Schema.String,
  remotePath: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.FileSend" })

export const FileRecv = Schema.Struct({
  kind: Schema.Literal("fileRecv"),
  remotePath: Schema.String,
  localPath: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.FileRecv" })

export const Install = Schema.Struct({
  kind: Schema.Literal("install"),
  packagePath: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.Install" })

export const Uninstall = Schema.Struct({
  kind: Schema.Literal("uninstall"),
  bundleName: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.Uninstall" })

export const AppControl = Schema.Struct({
  kind: Schema.Literal("appControl"),
  action: Schema.String,
  bundleName: Schema.String.pipe(Schema.optional),
}).annotate({ identifier: "HdcGuard.Operation.AppControl" })

export const Bugreport = Schema.Struct({
  kind: Schema.Literal("bugreport"),
  localPath: Schema.String.pipe(Schema.optional),
}).annotate({ identifier: "HdcGuard.Operation.Bugreport" })

export const TransportConnect = Schema.Struct({
  kind: Schema.Literal("transportConnect"),
  endpoint: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.TransportConnect" })

export const PortForward = Schema.Struct({
  kind: Schema.Literal("portForward"),
  direction: Schema.Literals(["forward", "reverse"]),
  args: Schema.Array(Schema.String),
}).annotate({ identifier: "HdcGuard.Operation.PortForward" })

export const ModeOrDaemon = Schema.Struct({
  kind: Schema.Literal("modeOrDaemon"),
  action: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.ModeOrDaemon" })

export const RebootOrBoot = Schema.Struct({
  kind: Schema.Literal("rebootOrBoot"),
}).annotate({ identifier: "HdcGuard.Operation.RebootOrBoot" })

export const FirmwareMutation = Schema.Struct({
  kind: Schema.Literal("firmwareMutation"),
  command: Schema.String,
}).annotate({ identifier: "HdcGuard.Operation.FirmwareMutation" })

export const Unclassified = Schema.Struct({
  kind: Schema.Literal("unclassified"),
  originalArgv: Schema.Array(Schema.String),
}).annotate({ identifier: "HdcGuard.Operation.Unclassified" })

// ─── Union type ─────────────────────────────────────────────
export const HdcOperation = Schema.Union([
  VersionOrHelp,
  ListTargets,
  Discover,
  Shell,
  Hilog,
  FileSend,
  FileRecv,
  Install,
  Uninstall,
  AppControl,
  Bugreport,
  TransportConnect,
  PortForward,
  ModeOrDaemon,
  RebootOrBoot,
  FirmwareMutation,
  Unclassified,
]).annotate({
  identifier: "HdcGuard.HdcOperation",
  description: "Normalized HDC operation from versioned argv parsing; immutable per request",
})
export type HdcOperation = typeof HdcOperation.Type

// ─── Operation category for telemetry and policy lookup ─────
export const OperationCategory = Schema.Literals([
  "non_device_query",
  "device_readonly",
  "install_start",
  "file_transfer",
  "app_lifecycle",
  "device_file_change",
  "param_change",
  "diagnostic",
  "connection_forward",
  "system_state",
  "firmware_mutation",
  "unclassified",
]).annotate({ identifier: "HdcGuard.OperationCategory" })
export type OperationCategory = typeof OperationCategory.Type

// Map operation kind to category for telemetry and policy lookup
export function categoryOf(op: HdcOperation): OperationCategory {
  switch (op.kind) {
    case "versionOrHelp":
    case "listTargets":
    case "discover":
      return "non_device_query"
    case "shell":
      return categoryOfShell(op.deviceArgv)
    case "hilog":
      // -r clears the device log buffer and -w writes log files onto the
      // device; either flag makes the command destructive and approval-
      // gated instead of silently auto-allowed as a read (audit finding,
      // 2026-11-04). Plain log reading stays device_readonly.
      return hasDestructiveHilogFlag(op.args) ? "device_file_change" : "device_readonly"
    case "install":
      return "install_start"
    case "appControl":
      // aa start pairs with install in the install_start category
      // (SR2 §2.3: install/aa start widen to allow, Always-allow
      // eligible — FR-APPROVAL-101). force-stop/stop stay
      // app_lifecycle (ceiling allow, Always-allow eligible).
      return categoryOfAppControl(op.action)
    case "fileSend":
    case "fileRecv":
      return "file_transfer"
    case "uninstall":
      return "app_lifecycle"
    case "bugreport":
      return "diagnostic"
    case "transportConnect":
    case "portForward":
      return "connection_forward"
    case "modeOrDaemon":
    case "rebootOrBoot":
      return "system_state"
    case "firmwareMutation":
      return "firmware_mutation"
    case "unclassified":
      return "unclassified"
    default:
      return "unclassified"
  }
}

// Shell with getprop/param get is device_readonly; the ordering of the
// checks mirrors the fixed processing order (§1) and must stay as is.
function categoryOfShell(deviceArgv: readonly string[]): OperationCategory {
  if (isShellReadonly(deviceArgv)) return "device_readonly"
  // Non-lightweight hidumper (full dump, `-c` CPU sampling, unknown flags):
  // diagnostic (ask default, allow ceiling — Always-allow eligible) rather
  // than unclassified (ask/ask), so a repeated diagnostic can be saved.
  if (deviceArgv[0] === "hidumper") return "diagnostic"
  if (isShellParamSet(deviceArgv)) return "param_change"
  if (isShellFileChange(deviceArgv)) return "device_file_change"
  if (isShellAppControl(deviceArgv)) return categoryOfShellAppControl(deviceArgv)
  if (isShellSystemState(deviceArgv)) return "system_state"
  return "unclassified"
}

// Normally the parser lifts aa start/stop/force-stop into appControl kind,
// so this is a defensive fallback for raw shell operations.
function categoryOfShellAppControl(deviceArgv: readonly string[]): OperationCategory {
  if (deviceArgv[0] === "aa" && deviceArgv[1] === "start") return "install_start"
  return "app_lifecycle"
}

function categoryOfAppControl(action: string): OperationCategory {
  return action === "aa start" ? "install_start" : "app_lifecycle"
}

// ─── Shell subcommand detection helpers ────────────────────
// These identify known shell subcommands for category mapping.
// The parser itself does deeper argv analysis; these are for
// category classification after parsing.

function isShellReadonly(argv: readonly string[]): boolean {
  if (argv.length === 0) return false
  const cmd = argv[0]
  if (cmd === "getprop") return true
  if (cmd === "param" && argv[1] === "get") return true
  if (cmd === "ps") return true
  if (cmd === "ls") return true
  if (cmd === "cat") return true
  // Legacy device diagnostic dumper: still present on device images and
  // read-only, so it stays device_readonly like the other queries.
  if (cmd === "dumpsys") return true
  // echo only prints to stdout. Shell redirection (`>` / `>>` / `|`) is
  // rejected up front by the parser, so it cannot write a device file.
  if (cmd === "echo") return true
  if (cmd === "hilog") return !hasDestructiveHilogFlag(argv.slice(1))
  // hidumper lightweight queries (`-ls` list, `-s <service>` single dump) are
  // bounded reads; other forms fall to the diagnostic category (see
  // categoryOfShell) instead of silently auto-allowing as reads.
  if (cmd === "hidumper") return isLightweightHidumperQuery(argv.slice(1))
  return false
}

// hilog flags that make a nominally "read" command destructive: -r clears
// the device log buffer, -w writes log files onto the device. Either flag
// anywhere in the args disqualifies device_readonly (silent auto-allow).
function hasDestructiveHilogFlag(args: readonly string[]): boolean {
  return args.includes("-r") || args.includes("-w")
}

// Lightweight hidumper queries: `-ls` (list services) and `-s <service>`
// (dump one named service). Full dump (no args), `-c` CPU sampling, and
// unknown flags are heavier diagnostics — they must ask, never auto-allow.
function isLightweightHidumperQuery(args: readonly string[]): boolean {
  if (args[0] === "-ls") return true
  return args[0] === "-s" && args[1] !== undefined && !args[1].startsWith("-")
}

function isShellParamSet(argv: readonly string[]): boolean {
  if (argv.length < 2) return false
  return argv[0] === "param" && argv[1] === "set"
}

function isShellFileChange(argv: readonly string[]): boolean {
  if (argv.length === 0) return false
  const cmd = argv[0]
  return cmd === "rm" || cmd === "chmod" || cmd === "chown" || cmd === "mkdir" || cmd === "rmdir"
}

function isShellAppControl(argv: readonly string[]): boolean {
  if (argv.length < 2) return false
  if (argv[0] === "aa" && (argv[1] === "start" || argv[1] === "force-stop" || argv[1] === "stop")) return true
  if (argv[0] === "bm" && (argv[1] === "uninstall" || argv[1] === "install")) return true
  return false
}

// Detect shell-wrapped system state commands: reboot, shutdown, poweroff, etc.
// These mirror the top-level `hdc reboot`/`hdc boot` commands and must be
// classified as system_state (productDefault=deny, productCeiling=deny),
// not unclassified (which would get productDefault=ask).
function isShellSystemState(argv: readonly string[]): boolean {
  if (argv.length === 0) return false
  const cmd = argv[0]
  return cmd === "reboot" || cmd === "shutdown" || cmd === "poweroff" || cmd === "halt"
}
