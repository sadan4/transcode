# Transcode Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Compose Desktop app to browse video files on local + SSH machines, show ffprobe info, run bulk transcodes on a chosen machine (any machine can transcode any file), and review outputs before deleting originals.

**Architecture:** Single Kotlin Multiplatform module (`jvm()` target only) with Compose Desktop UI. Every machine action goes through a `CommandRunner` (local `ProcessBuilder`, or system `ssh` with ControlMaster). File copies use system `rsync` (scp fallback). Jobs are a persisted state machine (stage in → encode → stage out → cleanup → review) driven by a count-based scheduler with per-machine concurrency.

**Tech Stack:** Kotlin 2.5.0, Compose Multiplatform 1.13.0 (Material 3 `1.13.0`), Compose Hot Reload 1.3.0, kotlinx-coroutines 1.11.0, kotlinx-serialization-json 1.13.0, Kotest 6.2.7, Gradle 9.9.4 (foojay resolver 1.0.0), JDK 21, Nix flake devShell. These are the latest stable releases on Maven Central / Gradle Plugin Portal as of 2026-12-12; no alpha/beta/rc.

**Spec:** `docs/superpowers/specs/2026-12-12-transcode-design.md`

## Global Constraints

- Package root `zip.sadan.transcode`. Sources in `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/`, tests in `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/`.
- Tests are Kotest specs (`FunSpec`), run with `nix develop -c ./gradlew :composeApp:jvmTest`. Integration tests that need a real SSH host run only when env `TRANSCODE_SSH_TEST_HOST` is set (e.g. `10.0.0.97`). Otherwise they're disabled through Kotest `enabledIf`.
- The original file is never deleted except by `ReviewActions.accept` (Task 17).
- Every argv that runs remotely goes through `ShellQuote.join` (Task 2). No string concatenation of paths into shell commands anywhere else. The one exception is the fixed encode-launch/status/capability script templates, which interpolate only values already passed through `ShellQuote.quote`.
- All file paths handled by jobs are absolute POSIX paths. Relative paths are only allowed for `MachineSettings.tempDir`, where relative means relative to that machine's `$HOME`.
- ssh options on every ssh/rsync/scp invocation: `-o ControlMaster=auto -o ControlPath=<controlDir>/%C -o ControlPersist=10m -o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=15 -o ServerAliveCountMax=3`.
- Default preset: name `AV1 (script)`, args exactly `-map 0 -c:a copy -c:s copy -c:v libsvtav1`.
- Default per-machine settings: enabled `true`, maxConcurrent `1`, tempDir `.cache/transcode`, ffmpeg `ffmpeg`, ffprobe `ffprobe`.
- Config dir: `$XDG_CONFIG_HOME/transcode` or else `~/.config/transcode` (`settings.json`, `jobs.json`). ssh control dir: `$XDG_RUNTIME_DIR/transcode` or else `/tmp/transcode-$USER`, created with mode 700.
- Default video extensions: `mkv, mp4, m4v, avi, mov, webm, ts, m2ts, wmv, flv` (case-insensitive).
- Default output root = `<parent of selection root>/av1`, with subfolders mirrored. `autoAccept` default `false`.
- Theme: dark Material 3 by default.

## Open Questions

**OQ1 — answered 2026-12-12: encodes keep running when the app disconnects.** Encodes (local and remote) run detached on the worker (`nohup`/`setsid`), writing progress to a file the app polls; the app re-attaches after a reconnect, restart or crash. Cancel kills by saved pid. Closing the app asks whether to keep encodes running or cancel them. Tasks 12–15 and 18 below reflect this; the stdin watchdog is gone.

## Review Focus

1. **Hostile filenames** (spaces, `'`, `"`, `$`, backticks, unicode, newlines, leading `-`) must work in every command: listing, ffprobe, ffmpeg, rsync, rm, mv. Pinned in Task 2 (property test via real `sh`), Task 6 (parse), Task 13 (local job end-to-end with the name `it's a $test "x".mkv`).
2. **Host unreachable or auth needed** must fail fast with the ssh stderr shown, never hang. ConnectTimeout plus BatchMode. Pinned in Task 3 (unknown alias returns nonzero within 20 s, with stderr).
3. **Final output path appears after enqueue** (someone else created it). Stage out must not overwrite it: the job goes `Failed("output exists: …")` and its temp files are cleaned. Pinned in Task 13.
4. **ffmpeg fails** (bad preset, or a stream can't be copied into the container): job goes `Failed` with the stderr tail in `job.log`, the job dir is removed, and the original is untouched. Pinned in Task 13.
5. **Input with no known duration** gives indeterminate progress: no NaN, no crash, no ETA. Pinned in Task 9.

---

### Task 1: Scaffold project, flake, empty window, Kotest wiring

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, `gradle/wrapper/*`, `gradlew`, `gradlew.bat` (copy wrapper files from `/home/meyer/dev/kt/sample-kmp`), `composeApp/build.gradle.kts`, `flake.nix`, `.gitignore`
- Create: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/Main.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/SmokeSpec.kt`

**Interfaces:**
- Produces: `fun main()` in `zip.sadan.transcode.MainKt` opening a window titled `Transcode`. Later tasks replace the window content with `App(model)`.

- [ ] **Step 1: `.gitignore`** (repo already initialised): `build/`, `.gradle/`, `.kotlin/`, `.idea/`, `local.properties`, `result`.
- [ ] **Step 2: Gradle files.**
  - Generate the wrapper at Gradle 9.9.4: copy the wrapper files from sample-kmp, then run `./gradlew wrapper --gradle-version 9.9.4` and check `gradle/wrapper/gradle-wrapper.properties` points at `gradle-9.9.4-bin.zip`.
  - `settings.gradle.kts`: rootProject `transcode`, same repositories as sample-kmp, foojay plugin `1.0.0`, `include(":composeApp")`.
  - `gradle.properties`: copied from sample-kmp.
  - `libs.versions.toml`: versions from the Tech Stack line, plus plugins `kotlinMultiplatform`, `composeMultiplatform`, `composeCompiler`, `composeHotReload` (1.3.0), `kotlinSerialization` (`org.jetbrains.kotlin.plugin.serialization`, version ref kotlin), and libs `kotlinx-coroutinesSwing`, `kotlinx-serializationJson`, `kotest-runnerJunit5`, `kotest-assertionsCore`, `kotest-property`.
  - Pin every version exactly as in the Tech Stack line. Library `compose-material3` = `org.jetbrains.compose.material3:material3:1.13.0`. Use direct coordinates, not the deprecated `compose.material3` accessor.
- [ ] **Step 3: `composeApp/build.gradle.kts`.**
  - `kotlin { jvm { testRuns["test"].executionTask.configure { useJUnitPlatform() } } }`, plus `jvmToolchain(21)`.
  - jvmMain deps: `compose.desktop.currentOs`, `libs.compose.material3`, coroutines-swing, serialization-json.
  - No `material-icons-extended`: it stopped at 1.7.3 and doesn't track CMP 1.13. UI uses text buttons and unicode glyphs (↑ ↓ ⟳ ⚙ ✕) instead of icons.
  - Fix every deprecation warning the build prints before committing. Kotlin 2.5 and CMP 1.13 may have renamed DSL calls; follow the replacement the warning names.
  - jvmTest deps: the three kotest libs.
  - `compose.desktop.application.mainClass = "zip.sadan.transcode.MainKt"`, packageName `transcode`.
- [ ] **Step 4: `flake.nix`.** Copy the structure of `/home/meyer/dev/kt/goodclipboardmanager/flake.nix`.
  - packages: `jdk21 ffmpeg rsync openssh vlc`. Drop `cmake`, `pkg-config` and the xorg clip-watcher packages.
  - Keep the whole `LD_LIBRARY_PATH` list.
  - Set `JAVA_HOME = pkgs.jdk21.home`.
- [ ] **Step 5: Write `SmokeSpec`.** `FunSpec { test("kotest runs") { (1 + 1) shouldBe 2 } }`
- [ ] **Step 6: Write `Main.kt`.** `application { Window(title = "Transcode", onCloseRequest = ::exitApplication) { MaterialTheme(colorScheme = darkColorScheme()) { Text("Transcode") } } }`
- [ ] **Step 7: Verify.** `nix develop -c ./gradlew :composeApp:jvmTest` → BUILD SUCCESSFUL with 1 test passed. `nix develop -c ./gradlew :composeApp:run` → window opens with "Transcode".
- [ ] **Step 8: Commit.** `git add -A && git commit -m "scaffold compose desktop app with kotest and nix devshell"`

---

### Task 2: ShellQuote

**Files:**
- Create: `composeApp/src/jvmMain/kotlin/zip/sadan/transcode/machine/ShellQuote.kt`
- Test: `composeApp/src/jvmTest/kotlin/zip/sadan/transcode/machine/ShellQuoteSpec.kt`

**Interfaces:**
- Produces:
  - `object ShellQuote { fun quote(arg: String): String; fun join(args: List<String>): String; fun split(line: String): List<String> }`
  - `quote` always single-quotes. `join` = args quoted, joined by one space. `split` is a POSIX-ish tokenizer (single quotes, double quotes with `\"`/`\\`, backslash escapes, whitespace separation), used for preset args text. `split` throws `IllegalArgumentException("unterminated quote")` on an unbalanced quote.

- [ ] **Step 1: Write failing tests.**
  - `quote("abc") shouldBe "'abc'"`
  - `quote("") shouldBe "''"`
  - `quote("it's") shouldBe "'it'\\''s'"`
  - `join(listOf("ls", "a b")) shouldBe "'ls' 'a b'"`
  - `split("-map 0 -c:v libsvtav1") shouldBe listOf("-map","0","-c:v","libsvtav1")`
  - `split("-metadata title=\"a b\" 'c d' e\\ f") shouldBe listOf("-metadata","title=a b","c d","e f")`
  - `shouldThrow<IllegalArgumentException> { split("'oops") }`
  - Property test: `checkAll(Arb.string(0..40, Codepoint.printableAscii()), Arb.of("it's a \$test \"x\" `y`", "-rf", "ünï cødé", "line\nbreak"))`. For each `s`, run `ProcessBuilder("sh","-c","printf %s " + quote(s))` and assert stdout == `s`. Also assert `split(join(listOf(s))) == listOf(s)` for every `s` without a newline.
- [ ] **Step 2: Run, expect FAIL** (unresolved `ShellQuote`): `nix develop -c ./gradlew :composeApp:jvmTest --tests '*ShellQuoteSpec'`
- [ ] **Step 3: Implement `ShellQuote`** to the interface above.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git commit -am "add shell quoting"` (stage the new files first).

---

### Task 3: Machines, ssh config hosts, command runners

**Files:**
- Create in `machine/`: `Machine.kt`, `SshConfigParser.kt`, `CommandRunner.kt`, `LocalRunner.kt`, `SshRunner.kt`, `MachineRegistry.kt`, `Paths.kt`
- Test in `machine/`: `SshConfigParserSpec.kt`, `RunnerSpec.kt`

**Interfaces:**
- Produces:
```kotlin
@Serializable sealed interface Machine {
    val id: String
    @Serializable @SerialName("local") data object Local : Machine { override val id get() = "local" }
    @Serializable @SerialName("remote") data class Remote(val alias: String) : Machine { override val id get() = "ssh:$alias" }
}
@Serializable data class Location(val machine: Machine, val path: String)

data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String) { val ok get() = exitCode == 0 }

class RunningProcess(val process: Process) {
    /** Reads stdout/stderr lines (split on '\n' and '\r', empties dropped) on IO threads until exit; returns exit code.
     *  On coroutine cancellation: closes stdin, destroyForcibly(), rethrows. Stdin stays OPEN until then (watchdog relies on it). */
    suspend fun await(onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int
    fun closeStdin()
    fun destroy()
}

interface CommandRunner {
    val machine: Machine
    suspend fun run(args: List<String>): CommandResult      // stdin closed immediately
    fun start(args: List<String>): RunningProcess            // stdin left open
}
class LocalRunner : CommandRunner
class SshRunner(val alias: String, private val controlDir: Path) : CommandRunner {
    companion object {
        fun sshOptions(controlDir: Path): List<String>   // the -o list from Global Constraints, in that order
        fun buildArgv(alias: String, controlDir: Path, args: List<String>): List<String>
        // = listOf("ssh") + sshOptions(controlDir) + listOf(alias, "--", ShellQuote.join(args))
    }
}
object SshConfigParser { fun hosts(configText: String): List<String> }
class MachineRegistry(val controlDir: Path) { fun runner(machine: Machine): CommandRunner }  // caches SshRunner per alias
object AppPaths { val configDir: Path; val controlDir: Path; val localCacheDir: Path /* ~/.cache/transcode */ }
```

- [ ] **Step 1: Write failing `SshConfigParserSpec`.** Input:
```
Host sadanvps
  HostName 1.2.3.4
host 10.0.0.97 nas
Host *.example *
Host !bad good
Match host foo
  User x
```
  Expected: `listOf("sadanvps","10.0.0.97","nas","good")`. Rules: case-insensitive keyword; skip tokens containing `*`, `?` or starting with `!`; `Match` blocks ignored; `#` comments ignored; first occurrence order, deduplicated. `Include` is not followed (v1).
- [ ] **Step 2: Write failing `RunnerSpec`.**
  - `SshRunner.buildArgv("h", Path("/c"), listOf("ls","a b")).takeLast(3) shouldBe listOf("h","--","'ls' 'a b'")`
  - `buildArgv(...)` contains `"ControlPath=/c/%C"` and `"BatchMode=yes"`
  - `LocalRunner().run(listOf("printf","%s","x y")).stdout shouldBe "x y"`
  - `LocalRunner().run(listOf("sh","-c","echo e >&2; exit 3"))` has `exitCode == 3`, `stderr.trim() == "e"`
  - Cancelling a coroutine awaiting `LocalRunner().start(listOf("sleep","30")).await({},{})` makes `process.isAlive` false within 2 s
  - Review Focus 2: `SshRunner("transcode-no-such-host.invalid", tmp).run(listOf("true"))` returns nonzero with non-empty stderr in under 20 s
  - Gated on `TRANSCODE_SSH_TEST_HOST`: `run(listOf("printf","%s","it's \$x"))` stdout equals `it's $x`
- [ ] **Step 3: Run, expect FAIL.**
- [ ] **Step 4: Implement** `Machine`, `Location`, `SshConfigParser`, `CommandResult`, `RunningProcess`, `LocalRunner`, `SshRunner`, `MachineRegistry`, `AppPaths`.
  - `run` reads both streams concurrently on `Dispatchers.IO` (no pipe deadlock).
  - `AppPaths.controlDir` is created with 700 permissions.
- [ ] **Step 5: Run, expect PASS.**
- [ ] **Step 6: Commit.** `git add -A && git commit -m "add machines, ssh config parsing, local and ssh runners"`

---

### Task 4: Presets and settings store

**Files:**
- Create: `transcode/Preset.kt`, `store/Settings.kt`
- Test: `transcode/PresetSpec.kt`, `store/SettingsSpec.kt`

**Interfaces:**
- Consumes: `Machine`, `ShellQuote.split` (preset text field parsing happens in UI, Task 18).
- Produces:
```kotlin
@Serializable data class Preset(val name: String, val args: List<String>) {
    /** Encoder names after -c:v/-c:a/-c:s/-vcodec/-acodec/-scodec/-codec:v/-codec:a/-c:v:N etc., excluding "copy". */
    fun requiredEncoders(): Set<String>
    companion object { val DEFAULT = Preset("AV1 (script)", listOf("-map","0","-c:a","copy","-c:s","copy","-c:v","libsvtav1")) }
}
@Serializable data class MachineSettings(val machine: Machine, val enabled: Boolean = true, val maxConcurrent: Int = 1,
    val tempDir: String = ".cache/transcode", val ffmpeg: String = "ffmpeg", val ffprobe: String = "ffprobe")
@Serializable data class Settings(
    val machines: List<MachineSettings> = listOf(MachineSettings(Machine.Local)),
    val manualHosts: List<String> = emptyList(),
    val presets: List<Preset> = listOf(Preset.DEFAULT),
    val videoExtensions: List<String> = listOf("mkv","mp4","m4v","avi","mov","webm","ts","m2ts","wmv","flv"),
    val autoAccept: Boolean = false,
) { fun machineSettings(m: Machine): MachineSettings /* existing entry or defaults */ }
class SettingsStore(private val file: Path) {
    val settings: StateFlow<Settings>
    fun update(transform: (Settings) -> Settings)   // writes atomically: tmp file + ATOMIC_MOVE
}
```

- [ ] **Step 1: Write failing tests.**
  - `Preset.DEFAULT.requiredEncoders() shouldBe setOf("libsvtav1")`
  - `Preset("x", ShellQuote.split("-c:v libx265 -c:a:0 libopus -c:s copy -vcodec h264")).requiredEncoders() shouldBe setOf("libx265","libopus","h264")`
  - Store round trip: update to `autoAccept = true`, then a new `SettingsStore` on the same file reads `true`
  - Missing file gives `Settings()` defaults, and `presets.first() == Preset.DEFAULT`
  - Corrupt JSON gives defaults and the bad file is renamed to `settings.json.bad`
  - `Settings().machineSettings(Machine.Remote("x")).maxConcurrent shouldBe 1`
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** Json config: `ignoreUnknownKeys = true`, `encodeDefaults = true`, `prettyPrint = true`.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add presets and settings store"`

---

### Task 5: Machine capabilities, disk free, machine service

**Files:**
- Create: `machine/Capabilities.kt`, `machine/MachineService.kt`
- Test: `machine/CapabilitiesSpec.kt`

**Interfaces:**
- Consumes: `CommandRunner`, `MachineRegistry`, `SettingsStore`, `SshConfigParser`.
- Produces:
```kotlin
data class Capabilities(val home: String, val ffmpeg: Boolean, val ffprobe: Boolean, val rsync: Boolean,
                        val gnuFind: Boolean, val encoders: Set<String>) {
    fun resolve(path: String): String            // absolute stays; relative -> "$home/$path"
    companion object {
        fun script(s: MachineSettings): String    // sh script printing KEY=VALUE lines, then a line "ENCODERS", then `ffmpeg -hide_banner -encoders` output
        fun parse(output: String): Capabilities
        fun parseEncoders(ffmpegEncodersOutput: String): Set<String>   // lines like " V....D libsvtav1  SVT-AV1..." after the "------" line
    }
}
sealed interface MachineStatus { data object Unknown; data object Connecting; data class Online(val caps: Capabilities); data class Offline(val error: String) }
object DiskFree { suspend fun freeBytes(runner: CommandRunner, dir: String): Long; fun parseDf(output: String): Long }  // `df -Pk dir`, 4th column * 1024 of last line; mkdir -p dir first
class MachineService(private val registry: MachineRegistry, private val settings: SettingsStore, private val scope: CoroutineScope,
                     private val sshConfig: Path = Path(System.getProperty("user.home"), ".ssh/config")) {
    val machines: StateFlow<List<Machine>>        // Local + ssh config hosts + manualHosts, filtered by MachineSettings.enabled
    val allMachines: StateFlow<List<Machine>>     // unfiltered, for settings screen
    val status: StateFlow<Map<String, MachineStatus>>   // keyed by Machine.id
    fun connect(machine: Machine)                 // launches capability check -> Online/Offline(stderr)
    fun capabilities(machine: Machine): Capabilities?
}
```
  Script keys: `HOME`, `FFMPEG`, `FFPROBE`, `RSYNC`, `GNUFIND` (each `1`/`0`, via `command -v` on the configured paths). GNU find test: `find / -maxdepth 0 -printf x`.

- [ ] **Step 1: Write failing tests.**
  - `parse("HOME=/home/u\nFFMPEG=1\nFFPROBE=1\nRSYNC=0\nGNUFIND=1\nENCODERS\n Encoders:\n V..... = Video\n ------\n V....D libsvtav1            SVT-AV1\n A....D aac                  AAC\n")` gives `Capabilities("/home/u", true, true, false, true, setOf("libsvtav1","aac"))`
  - `resolve(".cache/transcode") == "/home/u/.cache/transcode"`, `resolve("/tmp/x") == "/tmp/x"`
  - `DiskFree.parseDf("Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/sda1 100 50 42 55% /\n") == 42L * 1024`
  - Running `Capabilities.script(MachineSettings(Machine.Local))` locally through `LocalRunner` and parsing gives `ffmpeg == true` and `"libsvtav1" in encoders` (local ffmpeg has it)
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** `connect` runs `listOf("sh","-c", script)` through the runner. Non-zero exit gives `Offline(stderr.trim().ifEmpty { "exit $code" })`.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add capability checks and machine service"`

---

### Task 6: File listing

**Files:**
- Create: `fs/FileLister.kt`
- Test: `fs/FileListerSpec.kt`

**Interfaces:**
- Consumes: `CommandRunner`, `Capabilities.gnuFind`.
- Produces:
```kotlin
data class FileEntry(val name: String, val path: String, val isDir: Boolean, val size: Long, val mtimeMs: Long)
interface FileLister {
    suspend fun list(dir: String): List<FileEntry>                                   // dirs first, then name (case-insensitive)
    suspend fun listRecursive(dir: String, extensions: Set<String>): List<FileEntry> // files only, matching extension, sorted by path
}
class LocalFileLister : FileLister                      // java.nio, follows no symlink loops
class RemoteFileLister(private val runner: CommandRunner, private val gnuFind: Boolean) : FileLister
object FindOutput { fun parse(dir: String, output: String, recursive: Boolean): List<FileEntry> }
```
  - GNU `list`: `find <dir> -mindepth 1 -maxdepth 1 -printf '%y\t%s\t%T@\t%f\0'`
  - GNU `listRecursive`: `find <dir> -type f -printf 'f\t%s\t%T@\t%P\0'`
  - Non-GNU `list` (POSIX loop, mtime 0): `for f in "$1"/* "$1"/.[!.]*; do [ -e "$f" ] || continue; if [ -d "$f" ]; then t=d; else t=f; fi; s=$(wc -c < "$f" 2>/dev/null || echo 0); printf '%s\t%s\t0\t%s\0' "$t" "$s" "${f##*/}"; done`, run as `sh -c <script> sh <dir>`.
  - Non-GNU recursive: `find <dir> -type f -print0` with size 0.
  - Records are NUL-separated. Each record is split into at most 4 fields on `\t` (the name may contain tabs and newlines). `%T@` is seconds as a float, converted to ms. Symlinks (`%y == l`) are treated as files.

- [ ] **Step 1: Write failing tests.**
  - `FindOutput.parse("/m", "d\t4096\t1700000000.5\tsub\u0000f\t10\t1700000001.0\ta\tb\nc.mkv\u0000", recursive=false)` gives `[FileEntry("sub","/m/sub",true,4096,1700000000500), FileEntry("a\tb\nc.mkv","/m/a\tb\nc.mkv",false,10,1700000001000)]`
  - Recursive: `%P` = `"x/y.mkv"` gives path `/m/x/y.mkv` and name `y.mkv`
  - `parse("/", ...)` paths join without a double slash
  - `LocalFileLister` on a temp dir containing `it's a $test "x".mkv`, `sub/b.MP4` and `c.txt`: `listRecursive(dir, setOf("mkv","mp4"))` returns the two video files
  - `RemoteFileLister(LocalRunner(), gnuFind = true)` on the same temp dir returns the same names as `LocalFileLister`. Same for `gnuFind = false`, comparing names and isDir only.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add local and remote file listing"`

---

### Task 7: ffprobe

**Files:**
- Create: `probe/ProbeModels.kt`, `probe/Ffprobe.kt`
- Test: `probe/ProbeSpec.kt`, resource `composeApp/src/jvmTest/resources/probe-h264-aac.json`

**Interfaces:**
- Consumes: `MachineRegistry`, `SettingsStore` (ffprobe path), `Location`.
- Produces:
```kotlin
@Serializable data class ProbeFormat(val filename: String? = null, @SerialName("format_name") val formatName: String? = null,
    val duration: String? = null, val size: String? = null, @SerialName("bit_rate") val bitRate: String? = null,
    val tags: Map<String, String> = emptyMap()) { val durationSec: Double?; val sizeBytes: Long? }
@Serializable data class ProbeStream(val index: Int, @SerialName("codec_type") val codecType: String? = null,
    @SerialName("codec_name") val codecName: String? = null, val profile: String? = null, val width: Int? = null, val height: Int? = null,
    @SerialName("avg_frame_rate") val avgFrameRate: String? = null, @SerialName("pix_fmt") val pixFmt: String? = null,
    @SerialName("color_transfer") val colorTransfer: String? = null, @SerialName("color_primaries") val colorPrimaries: String? = null,
    @SerialName("bit_rate") val bitRate: String? = null, val channels: Int? = null, @SerialName("channel_layout") val channelLayout: String? = null,
    val tags: Map<String, String> = emptyMap()) {
    val fps: Double?          // "24000/1001" -> 23.976; "0/0" -> null
    val language: String?     // tags["language"]
    val title: String?
    fun summary(): String
}
data class ProbeResult(val format: ProbeFormat, val streams: List<ProbeStream>, val rawJson: String)
object ProbeParser { fun parse(json: String): ProbeResult }
class Ffprobe(private val registry: MachineRegistry, private val settings: SettingsStore) {
    suspend fun probe(location: Location, sizeHint: Long? = null, mtimeHint: Long? = null): Result<ProbeResult>  // cached when both hints given
}
```
  - argv: `<ffprobe> -v error -print_format json -show_format -show_streams <path>`.
  - Summary formats:
    - video: `"V0 h264 High 320x240 24fps yuv420p"`, with ` HDR(smpte2084)` appended when colorTransfer is `smpte2084` or `arib-std-b67`
    - audio: `"A1 aac LC 1ch mono eng"`
    - subtitle: `"S2 subrip eng"`
  - Empty parts are omitted, and fps is shown with up to 3 decimals, trailing zeros stripped.

- [ ] **Step 1: Generate the fixture.**
  - `ffmpeg -f lavfi -i testsrc2=size=320x240:rate=24:duration=2 -f lavfi -i sine=duration=2 -c:v libx264 -profile:v high -c:a aac -shortest /tmp/fx.mkv`
  - `ffprobe -v error -print_format json -show_format -show_streams /tmp/fx.mkv > composeApp/src/jvmTest/resources/probe-h264-aac.json`
- [ ] **Step 2: Write failing tests.** On the fixture:
  - `streams.size == 2`
  - `streams[0].summary() == "V0 h264 High 320x240 24fps yuv420p"`
  - `streams[1].summary()` starts with `"A1 aac"`
  - `format.durationSec!!` within `1.9..2.1`
  - `ProbeStream(index=0, avgFrameRate="24000/1001").fps!!` within `23.975..23.977`, and `"0/0"` gives null
  - `parse("""{"format":{},"streams":[]}""").format.durationSec == null`
  - `Ffprobe.probe(Location(Machine.Local, "/nonexistent.mkv"))` returns `isFailure`, with ffprobe's stderr in the message
- [ ] **Step 3: Run, expect FAIL.**
- [ ] **Step 4: Implement.**
- [ ] **Step 5: Run, expect PASS.**
- [ ] **Step 6: Commit.** `git add -A && git commit -m "add ffprobe parsing"`

---

### Task 8: App model, browser screen, info panel

**Files:**
- Create: `AppModel.kt`, `ui/App.kt`, `ui/BrowserScreen.kt`, `ui/InfoPanel.kt`, `ui/BrowserState.kt`
- Modify: `Main.kt` (window content `App(model)`)
- Test: `ui/BrowserStateSpec.kt`

**Interfaces:**
- Consumes: `MachineService`, `FileLister` impls, `Ffprobe`, `SettingsStore`, `PosixPath` (defined here).
- Produces:
```kotlin
object PosixPath { fun parent(p: String): String; fun join(a: String, b: String): String; fun name(p: String): String
                   fun relativize(root: String, p: String): String; fun extension(p: String): String }  // "/".parent == "/"
class BrowserState(val machine: Machine, private val lister: FileLister, private val scope: CoroutineScope, initialDir: String) {
    val dir: StateFlow<String>; val entries: StateFlow<List<FileEntry>>; val loading: StateFlow<Boolean>; val error: StateFlow<String?>
    val selected: StateFlow<Set<String>>   // paths
    val focused: StateFlow<FileEntry?>     // drives InfoPanel
    var showAll: Boolean                    // false = dirs + video extensions only
    fun open(dir: String); fun up(); fun refresh()
    fun toggle(path: String); fun selectAllVideos(); fun clearSelection()
    suspend fun selectRecursive(dir: String) // adds listRecursive results to selection
    val selectionRoot: String               // dir at time of selection; used by Task 10
}
class AppModel(scope: CoroutineScope) {     // wires everything; later tasks add scheduler, review
    val settings: SettingsStore; val machineService: MachineService; val registry: MachineRegistry; val ffprobe: Ffprobe
    fun browser(machine: Machine): BrowserState   // one per machine, created on first use; remote initialDir = caps.home, local = user.home
    fun lister(machine: Machine): FileLister
}
```
  UI behaviour:
  - Top: one tab per machine from `machineService.machines`, with a status dot (grey Unknown, amber Connecting, green Online, red Offline plus tooltip error).
  - Selecting an Offline or Unknown tab calls `connect`. An Offline tab shows the error text and a Retry button.
  - Path bar (editable `TextField`, Enter = open) plus Up and Refresh buttons.
  - File list: `LazyColumn` with a checkbox per file, size via `formatBytes` (1024-based, 1 decimal, e.g. `4.2 GiB`), and mtime. Double-click opens a dir. Context menu on a dir: "Select all videos recursively".
  - Right pane `InfoPanel(probe: ProbeResult?)`: format line (name, container, duration `H:MM:SS`, size, bitrate), one row per stream `summary()` plus title, and a "Raw JSON" toggle showing `rawJson` in a scrollable monospace `SelectionContainer`.
  - Bottom bar: "N selected" plus a "Transcode…" button, disabled until Task 15 wires it.

- [ ] **Step 1: Write failing tests.**
  - PosixPath: `parent("/a/b") == "/a"`, `parent("/a") == "/"`, `parent("/") == "/"`, `join("/","x") == "/x"`, `relativize("/m/orig","/m/orig/extras/x.mkv") == "extras/x.mkv"`, `extension("a.B.MKV") == "mkv"`
  - BrowserState with a fake `FileLister`: `open("/m")` loads entries; `up()` from `/m` goes to `/`; `toggle` adds then removes; `selectAllVideos()` with showAll=false selects only video-extension files (not dirs)
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement** PosixPath, BrowserState, AppModel, and the UI.
- [ ] **Step 4: Run tests, expect PASS.** Then `nix develop -c ./gradlew :composeApp:run`:
  - Local tab lists `~`.
  - `sadanvps` and `10.0.0.97` tabs connect and list their home dirs.
  - Clicking a video in `/home/meyer/Videos/movies/convert-testing/orig` shows streams in the info panel.
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add file browser and probe info panel"`

---

### Task 9: ffmpeg progress parsing

**Files:**
- Create: `transcode/FfmpegProgress.kt`
- Test: `transcode/FfmpegProgressSpec.kt`

**Interfaces:**
- Produces:
```kotlin
data class EncodeProgress(val outTimeMs: Long, val fps: Double?, val speed: Double?, val done: Boolean) {
    fun fraction(durationSec: Double?): Double?    // null if duration null/<=0; clamped 0..1
    fun etaSeconds(durationSec: Double?): Long?    // null if fraction null or speed null/<=0
}
class FfmpegProgressParser { fun feed(line: String): EncodeProgress? }   // emits on "progress=continue|end"
```
  - `out_time_us` is preferred, falling back to `out_time_ms` (also microseconds in ffmpeg). `N/A` values become null/0.
  - `speed=1.5x` gives 1.5.
  - ETA = (duration − outTime) / speed.

- [ ] **Step 1: Write failing tests.**
  - Feeding `frame=10`, `fps=24.5`, `out_time_us=5000000`, `speed=2.0x`, `progress=continue` returns `EncodeProgress(5000, 24.5, 2.0, false)`. The earlier lines return null.
  - `fraction(10.0) == 0.5` and `etaSeconds(10.0) == 2L` for that progress
  - `progress=end` gives `done == true`
  - Review Focus 5: `fraction(null) == null`, `fraction(0.0) == null`, `etaSeconds(null) == null`
  - `speed=N/A` gives `speed == null` and `etaSeconds(10.0) == null`
  - `out_time_us=N/A` gives `outTimeMs == 0`
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add ffmpeg progress parser"`

---

### Task 10: Output path planning

**Files:**
- Create: `transcode/OutputPlanner.kt`
- Test: `transcode/OutputPlannerSpec.kt`

**Interfaces:**
- Consumes: `PosixPath`.
- Produces:
```kotlin
data class PlannedOutput(val input: String, val output: String, val conflict: String?)   // conflict = human message or null
object OutputPlanner {
    fun defaultRoot(selectionRoot: String): String = PosixPath.join(PosixPath.parent(selectionRoot), "av1")
    fun plan(selectionRoot: String, inputs: List<String>, outputRoot: String, forceMkv: Boolean,
             existing: Set<String>, queuedOutputs: Set<String>): List<PlannedOutput>
}
```
  - Output = `outputRoot/relativize(selectionRoot, input)`, with the extension replaced by `mkv` when `forceMkv`.
  - Conflict messages:
    - `"exists"` if the output is in `existing`
    - `"already queued"` if it's in `queuedOutputs`
    - `"duplicate in batch"` if two inputs map to the same output
    - `"output is the input"` if output == input
    - `"output root inside source folder"` if outputRoot equals selectionRoot or is under it, applied to every row
  - Inputs not under selectionRoot fall back to the bare file name.

- [ ] **Step 1: Write failing tests.**
  - `defaultRoot("/m/orig") == "/m/av1"`, `defaultRoot("/") == "/av1"`
  - `plan("/m/orig", listOf("/m/orig/a.mkv","/m/orig/extras/a.mkv"), "/m/av1", false, emptySet(), emptySet())` outputs `/m/av1/a.mkv` and `/m/av1/extras/a.mkv`, with no conflicts
  - `forceMkv = true`: `/m/orig/b.mp4` gives `/m/av1/b.mkv`
  - `forceMkv` with `a.mp4` and `a.mkv` in the same dir: both get `"duplicate in batch"`
  - `existing = setOf("/m/av1/a.mkv")` gives `"exists"`
  - `outputRoot = "/m/orig/out"`: every row gets `"output root inside source folder"`
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add output path planner"`

---

### Task 11: Transfers

**Files:**
- Create: `transcode/Transfer.kt`
- Test: `transcode/TransferSpec.kt`

**Interfaces:**
- Consumes: `MachineRegistry`, `SshRunner.sshOptions`, `MachineService.capabilities` (rsync flag), `Location`, `AppPaths.localCacheDir`.
- Produces:
```kotlin
class Transfer(private val registry: MachineRegistry, private val hasRsync: (Machine) -> Boolean, private val hopDir: (jobId: String) -> String) {
    /** Copies file `from` to exact path `to`, creating parent dirs on the destination. Same machine -> `cp --` (or `mv --` when move=true).
     *  Local<->Remote -> rsync (or scp fallback). Remote<->Remote (different hosts) -> two hops via hopDir(jobId) on local, hop file removed after. */
    suspend fun copy(jobId: String, from: Location, to: Location, move: Boolean = false, onProgress: (Double?) -> Unit)
    internal suspend fun copyViaHop(jobId: String, from: Location, to: Location, onProgress: (Double?) -> Unit)  // used by copy for remote<->remote; internal for tests
    companion object {
        fun rsyncArgv(from: String, to: String, controlDir: Path): List<String>
        // listOf("rsync","--partial","--info=progress2","-s","-e", "ssh " + sshOptions(controlDir).joinToString(" ") { ShellQuote.quote(it) }, from, to)
        fun scpArgv(from: String, to: String, controlDir: Path): List<String>   // listOf("scp") + sshOptions + listOf(from, to)
        fun remoteSpec(alias: String, path: String): String = "$alias:$path"
        fun parseRsyncProgress(line: String): Double?   // "  1,234,567  45%  10.5MB/s  0:00:12" -> 0.45
    }
}
```
  - Destination parent dir: `mkdir -p --` through that machine's runner before copying.
  - Copy failure: throw `TransferException(stderrTail)`.
  - `-s` (protect args) means remote paths are not shell-split. scp ≥ 9 uses SFTP, so paths are literal there too.

- [ ] **Step 1: Write failing tests.**
  - `parseRsyncProgress("    32,768  45%   1.02MB/s    0:00:01") == 0.45`
  - `parseRsyncProgress("sending incremental file list") == null`
  - `rsyncArgv("a","h:/b c",Path("/c")).last() == "h:/b c"`, and argv contains `"--partial"` and `"-s"`
  - Local→local copy of a file named `it's a $test "x".mkv` into a nested non-existent dir produces identical bytes. With `move = true` the source is gone.
  - Gated on `TRANSCODE_SSH_TEST_HOST`, with a 1 MiB random file: local→remote, remote→local and remote→remote (same host as both ends, but forced through the 2-hop path by testing the internal `copyViaHop`) all keep the SHA-256. The remote test dir is removed afterwards.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS** (with and without `TRANSCODE_SSH_TEST_HOST=10.0.0.97`).
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add rsync/scp transfers"`

---

### Task 12: Job model and job store

**Files** (package `zip.sadan.transcode.job` for Job, per ledger ruling R7):
- Create: `job/Job.kt`, `store/JobStore.kt`
- Test: `store/JobStoreSpec.kt`

**Interfaces:**
- Consumes: `Location`, `Machine`, `Preset`.
- Produces:
```kotlin
@Serializable enum class JobState { Queued, BlockedLowDisk, StagingIn, Encoding, StagingOut, AwaitingReview,
                                    Accepted, Rejected, Failed, Cancelled, Interrupted;
    val active get() = this in setOf(StagingIn, Encoding, StagingOut)
    val terminal get() = this in setOf(Accepted, Rejected, Failed, Cancelled) }
@Serializable data class Job(val id: String /* UUID */, val source: Location, val worker: Machine, val preset: Preset,
    val output: Location /* final path on source machine */, val state: JobState = JobState.Queued,
    val workerJobDir: String? = null /* absolute, on worker */, val hopDir: String? = null /* local */,
    val partialOutput: String? = null /* on source machine */, val error: String? = null,
    val log: List<String> = emptyList() /* stderr tail, max 200 */, val inputDurationSec: Double? = null,
    val encodePid: Long? = null /* ffmpeg pid on the worker while a detached encode runs */,
    val cleanupPending: Boolean = false /* cancel/cleanup couldn't reach the worker yet */,
    val createdAt: Long, val finishedAt: Long? = null)
data class JobProgress(val phase: JobState, val fraction: Double?, val fps: Double?, val speed: Double?, val etaSeconds: Long?,
                       val reconnecting: Boolean = false)
class JobStore(private val file: Path) {
    val jobs: StateFlow<List<Job>>        // queue order
    fun upsert(job: Job); fun remove(id: String); fun move(id: String, delta: Int); fun get(id: String): Job?
    /** On load: StagingIn, StagingOut, BlockedLowDisk -> Interrupted. Encoding with encodePid != null stays Encoding
     *  (the scheduler re-attaches to the still-running encode). Encoding with encodePid == null -> Interrupted. Everything else kept. */
}
```
  Saves are atomic (tmp + ATOMIC_MOVE) and happen on every mutation.

- [ ] **Step 1: Write failing tests.**
  - Upsert 3 jobs, reload from the file: same order and fields
  - On reload: `StagingIn` → `Interrupted`; `Encoding` with `encodePid = 123` stays `Encoding` with pid 123; `Encoding` with no pid → `Interrupted`; `AwaitingReview` unchanged; `cleanupPending = true` survives
  - `move(id, -1)` swaps with the previous job. Moving the first job up is a no-op.
  - The `log` field is capped at 200 lines by a helper `Job.withLog(lines)`: given 250 lines, it keeps the last 200
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git commit -m "add job model and persistent job store"` (explicit paths)

---

### Task 13: Job runner (pipeline, detached encode, re-attach, cancel, recovery)

**Files:**
- Create: `job/JobRunner.kt`, `job/EncodeScripts.kt`
- Test: `job/JobRunnerSpec.kt`, `job/EncodeScriptsSpec.kt`

**Interfaces:**
- Consumes: `MachineRegistry`, `MachineService.capabilities`, `SettingsStore`, `Transfer`, `Ffprobe`, `FfmpegProgressParser`, `JobStore`, `ShellQuote`.
- Produces:
```kotlin
interface JobExecutor {
    /** Fresh job: full pipeline. Job in Encoding with encodePid != null: re-attach (skip stage-in and launch).
     *  Returns the job in AwaitingReview | Failed. On coroutine cancellation it persists the outcome (see Cancellation) and rethrows. */
    suspend fun execute(job: Job, onProgress: (JobProgress) -> Unit, userCancelled: () -> Boolean): Job
    suspend fun cleanupInterrupted(job: Job)
}
object EncodeScripts {
    fun ffmpegArgv(ffmpeg: String, input: String, preset: Preset, output: String, progressFile: String): List<String>
    // listOf(ffmpeg,"-nostdin","-hide_banner","-y","-i",input) + preset.args + listOf("-progress",progressFile,"-nostats",output)
    fun launchScript(jobDir: String, argv: List<String>): String
    fun statusScript(jobDir: String, pid: Long): String
    fun parseStatus(output: String): EncodeStatus   // last "STATUS:" line wins
}
sealed interface EncodeStatus { val progressLines: List<String>
    data class Running(override val progressLines: List<String>) : EncodeStatus
    data class Exited(val code: Int, override val progressLines: List<String>) : EncodeStatus
    data class Gone(override val progressLines: List<String>) : EncodeStatus }
class JobRunner(..., private val pollIntervalMs: Long = 2_000, private val maxBackoffMs: Long = 30_000) : JobExecutor
```
  Files inside `workerJobDir`: `in.<ext>` (staged input), `out.<ext>`, `progress.log`, `stderr.log`, `ffmpeg.pid`, `exit.code`.

  **Detached encode** (same mechanism for local and remote workers; scripts run via `listOf("sh","-c", script)` through the worker's runner):
  - `launchScript`: `cd` into the job dir, then start a background wrapper that survives the launching shell/ssh session ending (stdin `</dev/null`, stdout/stderr redirected, `nohup`, and `setsid` when `command -v setsid` succeeds). The wrapper runs ffmpeg in the background with `2>stderr.log`, writes ffmpeg's own pid to `ffmpeg.pid`, waits for it, then writes its exit code to `exit.code`. The launch script waits up to 5 s for `ffmpeg.pid` to be non-empty and prints `PID:<n>`; non-zero exit if it never appears. Values are interpolated only via `ShellQuote.quote`/`join`.
  - `statusScript`: prints `tail -n 40 progress.log` (if present), then exactly one final line: `STATUS:EXIT:<code>` if `exit.code` exists, else `STATUS:RUNNING` if `kill -0 <pid>` succeeds, else `STATUS:GONE`.

  Pipeline. Each step persists via `JobStore.upsert` before acting:
  1. Resolve the worker temp dir: `caps(worker).resolve(settings.machineSettings(worker).tempDir)`, `workerJobDir = "$tempDir/${job.id}"`. Persist, `mkdir -p`.
  2. Probe the input on the source machine for `inputDurationSec`. Failure → `Failed("probe failed: …")`.
  3. **StagingIn**: if `source.machine != worker`, `Transfer.copy` to `"$workerJobDir/in.<ext>"`; else use the input in place.
  4. **Encoding**: run `launchScript` with `ffmpegArgv(..., output = "$workerJobDir/out.<ext of job.output>", progressFile = "$workerJobDir/progress.log")`; parse `PID:<n>`; persist `encodePid` immediately.
  5. **Poll** every `pollIntervalMs`: run `statusScript`, feed `progressLines` to a fresh `FfmpegProgressParser`, report the last emitted progress via `onProgress`.
     - Runner failure (exception, or ssh exit 255) → `onProgress(... reconnecting = true)`, back off (double, cap `maxBackoffMs`), keep polling. Never fails the job on its own.
     - `Exited(0)` → stage out. `Exited(n)` → `Failed("ffmpeg exited n")`, `log` = `tail -n 200 stderr.log`. `Gone` → `Failed("encode process disappeared (worker rebooted?)")`.
  6. **StagingOut**: `partialOutput = "<dir of output>/.<name>.partial.<ext>"`, persist. If `job.output.path` exists on the source (`test -e`) → `Failed("output exists: <path>")` (Review Focus 3). Else copy (same machine: `move = true`) to partial, `mv -n -- partial final`, verify partial gone.
  7. **Cleanup**: `rm -rf -- workerJobDir` and the hop dir, under `withContext(NonCancellable)`, for AwaitingReview / Failed / user-Cancelled outcomes (NOT for shutdown-detach, below).
  8. Return `AwaitingReview` with `finishedAt`, `encodePid = null`.

  **Re-attach**: `execute` on a job with `state == Encoding && encodePid != null` starts at step 5.

  **Cancellation** (coroutine cancelled), in `NonCancellable`:
  - `userCancelled() == true`: if `encodePid` known → `kill -TERM <pid>`, wait up to 5 s for `kill -0` to fail, then `kill -KILL <pid>`; then cleanup and partial removal; persist `Cancelled`. If the worker is unreachable → persist `Cancelled` with `cleanupPending = true`. Rethrow.
  - `userCancelled() == false` (app shutdown): during Encoding with a pid → persist the job unchanged (state `Encoding`, `encodePid` set) and rethrow, leaving ffmpeg running. During any other phase → cleanup, persist as `Queued` with runtime fields cleared (it restarts next launch). Rethrow.

  `cleanupInterrupted(job)` (also used for `cleanupPending`): best-effort `kill -KILL <encodePid>` if alive, remove `workerJobDir` on the worker, `hopDir`, and `partialOutput` on the source; on success clear `cleanupPending`; if the machine is offline keep/set `cleanupPending = true` with error `"cleanup pending: <machine> offline"`.

- [ ] **Step 1: Write failing tests.** Test preset `Preset("fast", listOf("-map","0","-c:a","copy","-c:v","libx264","-preset","ultrafast"))`; inputs from lavfi (2 s clip; a 120 s 1080p clip for cancel/detach tests); local source and worker; temp dir under a Kotest `tempdir()`; `pollIntervalMs = 200`.
  - `EncodeScriptsSpec`: `ffmpegArgv` exact list; `parseStatus("frame=1\nprogress=continue\nSTATUS:RUNNING")` → `Running` with 2 progress lines; `"STATUS:EXIT:3"` → `Exited(3, …)`; `"STATUS:GONE"` → `Gone`. Launch detaches: run `launchScript` locally with argv `listOf("sleep","30")` through `LocalRunner`; after the launching process has exited, `kill -0 <pid>` succeeds; then kill it.
  - Happy path, input named `it's a $test "x".mkv`: `AwaitingReview`; output at `job.output.path` with 2 streams; `workerJobDir` gone; input exists; progress includes `Encoding` with fraction > 0.
  - Review Focus 4, preset `-c:v doesnotexist`: `Failed`, error contains `ffmpeg exited`, `log` non-empty, job dir gone, input exists.
  - Review Focus 3, output pre-created: `Failed`, error starts `output exists`, pre-existing output bytes unchanged, job dir gone, no `.partial` left.
  - User cancel: after an `Encoding` progress, cancel with `userCancelled = { true }` → within 6 s `kill -0 <encodePid>` fails, job dir gone, persisted `Cancelled`.
  - **Survives shutdown + re-attach**: after an `Encoding` progress, cancel with `userCancelled = { false }` → `kill -0 <encodePid>` still succeeds, persisted job is `Encoding` with that pid; then `execute(persistedJob, …)` again → `AwaitingReview` and the job dir gone.
  - Gone: a persisted `Encoding` job with the pid of an exited process and no `exit.code` → `Failed`, error contains `disappeared`.
  - Reconnecting: worker runner seam whose status call fails twice then delegates to the real runner → progress saw `reconnecting = true`, job still completes `AwaitingReview`.
  - `cleanupInterrupted`: fake job dir, hop dir, partial → all gone; with a live `sleep` pid as `encodePid` → it is killed.
  - Carried from Task 3 review (ledger): a `RunningProcess`/runner test that stdin stays open until cancel is no longer load-bearing (no watchdog); skip it.
  - Gated on `TRANSCODE_SSH_TEST_HOST`: remote worker, local source → `AwaitingReview`, remote job dir gone; remote user cancel → `ssh host kill -0 <pid>` fails within 6 s; remote shutdown-detach then re-attach → `AwaitingReview`.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run, expect PASS** (local, then with `TRANSCODE_SSH_TEST_HOST=10.0.0.97`).
- [ ] **Step 5: Commit.** `git commit -m "add job runner with detached encodes, re-attach and recovery"` (explicit paths)

---

### Task 14: Scheduler

**Files:**
- Create: `job/Scheduler.kt`
- Modify: `job/Job.kt` (add `val inputSize: Long = 0`)
- Test: `job/SchedulerSpec.kt`

**Interfaces:**
- Consumes: `JobStore`, `JobExecutor`, `SettingsStore`.
- Produces (ledger rulings R3, R4 applied):
```kotlin
class Scheduler(private val store: JobStore, private val executor: JobExecutor, private val settings: SettingsStore,
                private val isOnline: (Machine) -> Boolean,
                private val freeBytes: suspend (Machine) -> Long?,   // resolves the worker temp dir itself; null = unknown -> not startable this tick
                private val scope: CoroutineScope,
                private val onJobFinished: suspend (Job) -> Unit = {},  // called when a job reaches AwaitingReview
                private val recheckIntervalMs: Long = 30_000) {
    val progress: StateFlow<Map<String, JobProgress>>
    val runningCount: StateFlow<Int>
    fun start()     // cleanupInterrupted for Interrupted and cleanupPending jobs; re-attach (execute) every Encoding job with encodePid; then dispatch loop
    fun enqueue(jobs: List<Job>)
    fun cancel(id: String)          // user cancel: running -> userCancelled=true + cancel coroutine; queued/blocked -> Cancelled
    fun retry(id: String)           // Failed/Cancelled/Interrupted/Rejected -> new Queued copy, runtime fields cleared
    fun reassign(id: String, worker: Machine)   // only Queued/BlockedLowDisk/Interrupted/Failed
    fun move(id: String, delta: Int); fun remove(id: String)   // remove only non-active
    suspend fun shutdown(cancelEncodes: Boolean)  // cancels every running job coroutine with userCancelled = cancelEncodes, joins them
}
```
  Dispatch loop. Wakes on enqueue, job completion, settings change, or the recheck tick.
  - Walk Queued and BlockedLowDisk jobs in store order. Skip when the worker has `running >= maxConcurrent` or `!isOnline(worker)`.
  - `freeBytes(worker)`: null → skip this tick; `< inputSize * 2` → `BlockedLowDisk`; enough again → start.
  - Launch `executor.execute(job, onProgress, userCancelled = { flag for this job })` in a child job tracked by id.
  - Re-attached jobs count toward `running` but are started regardless of `maxConcurrent` and `isOnline` (the runner's poll loop handles reconnecting).
  - Lowering maxConcurrent affects only new starts.

- [ ] **Step 1: Write failing tests** with a fake `JobExecutor` (suspends on a per-job `CompletableDeferred`, records max concurrent per worker and the `userCancelled()` value seen at cancellation).
  - Local max 1, remote max 1; enqueue L1, L2, L3, R1: L1 and R1 run, L2/L3 Queued. Completing L1 starts L2.
  - Local max 2: two local jobs at once.
  - `cancel` on a running job: fake sees cancellation with `userCancelled() == true`.
  - `shutdown(cancelEncodes = false)`: fake sees `userCancelled() == false`; `shutdown(true)`: `true`.
  - `freeBytes` 100 with `inputSize = 100` → `BlockedLowDisk`; flip to 1000, advance past recheck (use a small `recheckIntervalMs`) → runs.
  - `reassign` queued job Local→Remote → runs on Remote.
  - `retry` of Failed → Queued, `error == null`, `log` empty.
  - `start()`: `cleanupInterrupted` once per Interrupted job and once per `cleanupPending` job; an `Encoding` job with `encodePid` is executed immediately even when its worker is offline.
  - `onJobFinished` called with the job when the fake returns `AwaitingReview`.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** Add `inputSize` to `Job`.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git commit -m "add per-machine job scheduler"` (explicit paths)

---

### Task 15: Transcode dialog and queue UI

**Files:**
- Create: `ui/TranscodeDialog.kt`, `ui/QueueScreen.kt`
- Modify: `AppModel.kt` (add `jobStore`, `transfer`, `jobRunner`, `scheduler`; `scheduler.start()` on init), `ui/App.kt`, `ui/BrowserScreen.kt`, `Main.kt`
- Test: `ui/TranscodeFormSpec.kt`

**Interfaces:**
- Consumes: `OutputPlanner`, `Scheduler`, `MachineService`, `Preset.requiredEncoders`, `BrowserState.selected/selectionRoot`.
- Produces:
```kotlin
class TranscodeForm(val source: Machine, val selectionRoot: String, val inputs: List<FileEntry>, presets: List<Preset>) {
    var worker: Machine; var preset: Preset; var outputRoot: String /* default OutputPlanner.defaultRoot */; var forceMkv: Boolean
    fun workerEligibility(m: Machine, status: MachineStatus): String?   // null = ok; else "offline" | "missing encoder: x"
    fun plan(existing: Set<String>, queuedOutputs: Set<String>): List<PlannedOutput>
    fun toJobs(now: Long): List<Job>    // only when plan has no conflicts
}
```
  - `existing` is found by checking planned outputs on the source machine with one `sh -c 'for f; do [ -e "$f" ] && printf "%s\0" "$f"; done' sh <paths…>` call. The paths are passed as argv, never interpolated.
  - Dialog: worker dropdown (ineligible entries disabled, with reason), preset dropdown, output root field, "Force .mkv" checkbox, preview list (input → output, conflicts in red), and an Enqueue button disabled while any conflict exists.
  - Queue panel is a right-side drawer toggled by "Queue (N running)" in the top bar. Each row shows:
    - file name, worker chip, state, `LinearProgressIndicator` (indeterminate when fraction is null), `%`, fps, `speed x`, ETA `m:ss`
    - buttons: Cancel (active/queued), Retry (Failed/Cancelled/Interrupted/Rejected), Remove (non-active), ↑/↓, "Move to…" menu (reassign), "Log" (dialog showing `job.log` in monospace)
  - Window close while `runningCount > 0`: a dialog "N jobs running" with **Keep encodes running** (`scheduler.shutdown(cancelEncodes = false)`: encodes keep going on their workers and are re-attached next launch; jobs mid-transfer restart next launch), **Cancel all** (`shutdown(true)`), and **Back**. Wait at most 15 s for shutdown, then exit.
  - Queue rows show "reconnecting…" while `progress.reconnecting` is true.

- [ ] **Step 1: Write failing tests.**
  - `workerEligibility(Remote("x"), Online(caps without libsvtav1))` with DEFAULT preset gives `"missing encoder: libsvtav1"`
  - `Offline` gives `"offline"`
  - `toJobs` produces jobs with `output.machine == source`, `inputSize` from the entry, and `worker == form.worker`
  - `toJobs` throws `IllegalStateException` when the plan has a conflict
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement** the form, dialog, queue, and close-confirm.
- [ ] **Step 4: Run tests, expect PASS.** Manual check: select 2 test clips locally, transcode on Local and the other on `10.0.0.97`; both run in parallel with live progress; outputs appear under `../av1/`.
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add transcode dialog and queue ui"`

---

### Task 16: Verification report and player

**Files:**
- Create: `review/Verify.kt`, `review/Player.kt`
- Test: `review/VerifySpec.kt`, `review/PlayerSpec.kt`

**Interfaces:**
- Consumes: `ProbeResult`, `MachineRegistry`, `Transfer`, `Location`, `AppPaths.localCacheDir`.
- Produces:
```kotlin
sealed interface VerifyIssue { val message: String
    data class DurationMismatch(val inputSec: Double, val outputSec: Double)   // |diff| > 1.0
    data class StreamCountMismatch(val type: String, val input: Int, val output: Int)  // per codec_type: video/audio/subtitle/attachment/data
    data object OutputLarger
    data object MissingDuration }
data class VerifyReport(val inputSize: Long, val outputSize: Long, val savedPercent: Double, val issues: List<VerifyIssue>)
object Verify { fun compare(input: ProbeResult, output: ProbeResult): VerifyReport }   // sizes from format.size
data class SshTarget(val user: String, val host: String, val port: Int)
class Player(private val registry: MachineRegistry, private val transfer: Transfer) {
    companion object {
        fun parseSshG(output: String): SshTarget                     // lines "user x", "hostname y", "port 22"
        fun sftpUrl(t: SshTarget, path: String): String              // "sftp://user@host:port" + each segment percent-encoded (RFC 3986, space -> %20)
    }
    suspend fun play(location: Location)                             // Local -> `vlc <path>`; Remote -> `ssh -G alias` then `vlc <sftpUrl>`; detached ProcessBuilder
    suspend fun downloadAndPlay(jobId: String, location: Location, onProgress: (Double?) -> Unit)  // copy to localCacheDir/review/<jobId>/<name>, then vlc
    fun clearCache(jobId: String)
}
```

- [ ] **Step 1: Write failing tests.**
  - Fixture compared with itself: no issues, `savedPercent == 0.0`
  - Output with the audio stream removed: `StreamCountMismatch("audio",1,0)`
  - Output duration 5.0 vs 2.0: `DurationMismatch`
  - Output size bigger: `OutputLarger`
  - `parseSshG("user meyer\nhostname 10.0.0.97\nport 2222\n") == SshTarget("meyer","10.0.0.97",2222)`
  - `sftpUrl(SshTarget("u","h",22), "/m/it's a ü.mkv") == "sftp://u@h:22/m/it%27s%20a%20%C3%BC.mkv"`
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** VLC is launched with `ProcessBuilder(...).redirectOutput(DISCARD).redirectError(DISCARD).start()` and not awaited.
- [ ] **Step 4: Run, expect PASS.**
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add output verification and vlc player"`

---

### Task 17: Review panel, accept/reject, auto-accept

**Files:**
- Create: `review/ReviewActions.kt`, `ui/ReviewPanel.kt`
- Modify: `AppModel.kt`, `ui/QueueScreen.kt` (AwaitingReview rows open ReviewPanel; bulk "Accept selected")
- Test: `review/ReviewActionsSpec.kt`

**Interfaces:**
- Consumes: `JobStore`, `MachineRegistry`, `Ffprobe`, `Verify`, `Player`, `SettingsStore`, `Scheduler` (completion hook).
- Produces:
```kotlin
class ReviewActions(private val store: JobStore, private val registry: MachineRegistry, private val ffprobe: Ffprobe,
                    private val player: Player, private val settings: SettingsStore) {
    suspend fun report(job: Job): Result<VerifyReport>      // probes source + output, cached per job id
    suspend fun accept(job: Job): Result<Job>               // requires state AwaitingReview; verifies output still exists (test -s) first; then `rm -- <source>` on source machine; clearCache; -> Accepted
    suspend fun reject(job: Job): Result<Job>               // requires AwaitingReview; `rm -- <output>`; clearCache; -> Rejected
    suspend fun onFinished(job: Job)                        // if settings.autoAccept && report ok && issues.isEmpty() -> accept
}
```
  - `accept` refuses with `Result.failure` when the output is missing or empty. In that case the original is NOT deleted.
  - ReviewPanel shows input vs output side by side: size, saved %, duration, per-stream summaries, and the issues list (warning colour). Buttons: Play output, Play original, Download & play output (remote only), Accept, Reject.
  - Bulk Accept opens a confirm dialog listing every original that will be deleted, with machine and path.
  - The scheduler calls `onFinished` when a job reaches AwaitingReview.

- [ ] **Step 1: Write failing tests.** Local jobs with real files:
  - `accept` deletes the source, keeps the output, and sets state `Accepted`
  - `reject` deletes the output, keeps the source, and sets state `Rejected`
  - `accept` when the output file was deleted beforehand: failure, source still exists
  - `accept` on a `Queued` job: failure, source still exists
  - `onFinished` with `autoAccept = false`: state stays `AwaitingReview`, source exists
  - `autoAccept = true` with an output missing its audio stream (issue present): stays AwaitingReview, source exists
  - `autoAccept = true` with a clean output: `Accepted`
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement** ReviewActions, the panel, bulk accept, and the scheduler hook.
- [ ] **Step 4: Run tests, expect PASS.** Manual check: finish a remote job, use Play output (sftp in VLC); if VLC prompts for auth or fails, Download & play works. Then Accept removes the original on the server.
- [ ] **Step 5: Commit.** `git add -A && git commit -m "add review panel with accept/reject and auto-accept"`

---

### Task 18: Settings screen and end-to-end verification

**Files:**
- Create: `ui/SettingsScreen.kt`
- Modify: `ui/App.kt` (gear button opens settings)
- Test: `ui/PresetFormSpec.kt`

**Interfaces:**
- Consumes: `SettingsStore`, `MachineService.allMachines/status/connect`, `ShellQuote.split/join`, `Capabilities`.
- Produces:
```kotlin
object PresetForm {
    fun parseArgs(text: String): Result<List<String>>                         // ShellQuote.split, failure message on bad quoting
    fun withSvt(args: List<String>, svtPreset: Int?, crf: Int?): List<String> // replaces/inserts "-preset N" and "-crf N" right after "-c:v libsvtav1"; null removes
}
```
  Settings screen sections:
  - **Machines**: per machine, an enabled toggle, max concurrent (1–16), temp dir, ffmpeg/ffprobe paths, capability chips (ffmpeg, ffprobe, rsync, GNU find, svtav1 yes/no) and a Re-check button. Plus an "Add host" field for manual aliases.
  - **Presets**: list with add/duplicate/delete (the last preset can't be deleted), name, args text field (inline red error from `parseArgs`), and optional SVT preset (0–13) / CRF (0–63) fields applied via `withSvt`.
  - **General**: video extensions (comma list) and the auto-accept toggle with a caption ("Deletes the original automatically when all checks pass").

- [ ] **Step 1: Write failing tests.**
  - `withSvt(Preset.DEFAULT.args, 6, 30) == listOf("-map","0","-c:a","copy","-c:s","copy","-c:v","libsvtav1","-preset","6","-crf","30")`
  - Applying `withSvt(that, null, 28)` removes `-preset 6` and sets crf 28
  - `parseArgs("'oops").isFailure`
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement** PresetForm and the settings screen.
- [ ] **Step 4: Run all tests:** `nix develop -c ./gradlew :composeApp:jvmTest`, then again with `TRANSCODE_SSH_TEST_HOST=10.0.0.97`. Expect all pass.
- [ ] **Step 5: End-to-end manual run** (`nix develop -c ./gradlew :composeApp:run`), using 10 s test clips generated with the lavfi command from the spec. Covers the spec's Verification section:
  - local→local
  - local file encoded on `10.0.0.97`
  - `10.0.0.97` file encoded locally
  - `10.0.0.97` file encoded on `sadanvps` (2-hop)
  - For each: output plays, streams match, worker temp dirs are empty (`ls ~/.cache/transcode` on each machine), and the original is removed only after Accept.
  - Cancel a remote encode: `ssh 10.0.0.97 pgrep ffmpeg` is empty.
  - `kill -9` the app mid-encode on both a local and a remote job. Both ffmpeg processes keep running. On relaunch both jobs show Encoding (re-attached) with live progress and finish normally.
  - Mid remote encode, cut the network for ~2 min (or suspend the laptop): the job shows "reconnecting…", then resumes progress without restarting.
  - Close the app with an encode running and pick **Cancel all**: ffmpeg is gone on the worker and the temp dir removed.
  - Recursive select with same-named files in two subfolders mirrors into `av1/<sub>/` with no conflict.
- [ ] **Step 6: Commit.** `git add -A && git commit -m "add settings screen"`
