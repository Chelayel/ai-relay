# AI Relay — project guide

A single CLI that runs **Claude**, **Gemini** and **Copilot** as coding agents over
the current repo. It is the CLI descendant of the two JetBrains "Relay" plugins
(`claude-code-gui`/Claude Relay, `gemini-relay`/Gemini Relay): the connection code
is ported from them with all IntelliJ dependencies stripped, and tool access is
widened from a single confined project dir to the whole workspace (repo root +
`--add-dir` folders). The Copilot backend is new to the CLI — it reuses the user's
signed-in Copilot web session rather than any API.

## Build & run

- JDK 21, Gradle 9 (wrapper included). Kotlin/JVM + the `application` plugin.
- `./gradlew compileKotlin` — fast compile check.
- `./gradlew installDist` — launcher at `build/install/airelay/bin/airelay`.
- `./gradlew run --args="claude 'hello'"` — run from Gradle.
- `./gradlew test` — unit tests (the Copilot parsers, `agent/Web` against a
  throwaway local HTTP server, `cli/Stdin`, `cli/Markdown`, and `mcp/McpConfig`).
- `./gradlew jpackageImage` / `jpackageInstaller` — a self-contained app image
  and this OS's installer (.pkg / .msi / .deb) with a bundled, trimmed Java
  runtime. jpackage cannot cross-build, so releases come from the CI matrix in
  `.github/workflows/release.yml` (push a `v*` tag). `packaging/` holds what
  consumes those archives: `install.sh`, `install.ps1`, and the Homebrew / Scoop
  templates the workflow fills with checksums. Two things learned the hard way:
  the module list is explicit because jlink cannot see that TLS needs
  `jdk.crypto.ec`; and the macOS launcher mis-resolves a **relative** symlink,
  so the Homebrew formula writes a wrapper script instead of `install_symlink`.
- **`build.gradle.kts` patches the JVM resolution into the start script.** The
  stock one runs on `$JAVA_HOME`, and this tool is launched from inside other
  people's repos: one that pins `JAVA_HOME` to a Java 8 toolchain started
  `airelay` on Java 8, which died with `UnsupportedClassVersionError` before
  `main()` ran. The patched script picks the first usable JDK 21+ from
  `AIRELAY_JAVA_HOME`, `JAVA_HOME`, `java` on PATH, the JDK it was built with,
  then `/usr/libexec/java_home`. It never assigns `JAVA_HOME` — that variable is
  exported, and the agent shells out to `./gradlew` in that same repo, which
  must keep seeing the repo's own JDK. If Gradle renames the markers it splices
  between, the build fails rather than silently shipping the stock resolution.

Four subcommands exist to prove the plumbing without spending a model turn:
`airelay gemini models`, `airelay web` (fetches, searches and queries Maven
Central live), `airelay mcp` (starts every configured server and lists its
tools), and `airelay demo` — a backend with no model behind it (`cli/DemoAgent`)
that streams markdown, asks a permission question and runs a tool that ignores
the cancel flag. **Terminal behaviour cannot be unit-tested; drive `airelay
demo` through a pty** (python `pty.fork`, write key bytes, read the screen).

## Repository layout

The root is the CLI. Two IDE front-ends live beside it and are **shells around
the CLI, not ports of it**: each runs `airelay <backend> --json` as a
subprocess and relays lines (`docs/protocol.md`), so the three backends behave
identically everywhere and a fix in the CLI lands in all three at once. Keep
it that way — no model or tool code in either shell.

- `ide/chat/chat.html` — the one chat page both shells load (transcript,
  composer, permission bar), laid out like GitHub Copilot Chat / JetBrains AI
  Chat: no bubbles, one header per agent turn (`ensureTurn`), the agent / mode /
  model pickers as popups inside the composer over hidden `<select>`s the rest
  of the code still reads, usage under the box, and an accent and SVG mark per
  backend (Claude red, Gemini blue, M365 Copilot teal, GitHub Copilot purple).
  Links become source chips with the document's kind, as the Copilot page shows
  them. Both hosts pass any event type they do not know to `cc.event(e)`, so a
  new event needs only the page. The composer has its own command layer: `/` names
  a command (autocomplete; translated into host commands, never sent as text
  when it parses), `@` asks the host for matching files (`{cmd:'files'}`), `#`
  picks a skill. Tool rows nest under one line until text, a diff or a user
  message breaks the run — **open by default**: collapsed, a long turn looked
  like an agent doing nothing. Rows name the tool as an action (`toolLabel`:
  readFile and Read are both "Read", `mcp__srv__tool` is "srv · tool") and
  each result's summary says what came back rather than "Output". Accents have a light-tone variant, chosen
  from `--tone` in the theme or VS Code's body class. Host → page is `cc.<fn>(…)` or a posted
  `{fn, args}`; page → host is `{cmd, …}` via `acquireVsCodeApi` or the
  `window.__hostPost` function the IntelliJ side injects. `{{theme}}`,
  `{{cspSource}}`, `{{nonce}}` are filled by the host. Test it headlessly:
  Playwright's `chrome-headless-shell` under `~/Library/Caches/ms-playwright`
  with `--dump-dom` (there is no Chrome in /Applications on this machine).
- `intellij-plugin/` — Gradle composite build (`includeBuild("..")`). The CLI
  jars go to `lib/airelay/`, **off the plugin classloader** (they carry a Kotlin
  stdlib the IDE already has), and are the subprocess's classpath, run on the
  IDE's own JBR. `RelayProcess` launches, `RelayChatPanel` bridges JCEF ↔
  protocol and adds the two IDE-only things: editor selection as context, and a
  VFS refresh after tool calls so edits show up. **Send attaches the context the
  chip shows** (`lastContext`, set from the editor events), never the editor
  looked up at send time: by then focus is in the chat, VS Code's
  `activeTextEditor` is often undefined and IntelliJ's lookup ran off the EDT,
  so a file the chip promised went missing. Only a file's own editor moves
  it; focus on a console, diff or the chat does not clear it. Same in VS Code. The settings page is a full
  connection form (`RelaySettingsConfigurable`) over `RelayConfigFile`, the
  CLI's config; and the editor context's path is one the CLI can open —
  relative to the project directory when the file is under it, absolute
  otherwise (canonical, so a symlinked project matches); content roots outside
  the project directory go to the CLI as `--add-dir`. The chip shows a shorter
  form. A file in a second module root used to be sent relative to that root
  and came back "not found". It is a
  CLI's `~/.airelay/config.properties` — same keys, so one configuration serves
  the CLI and both IDEs; its Test buttons run the CLI's probe subcommands.
- **Context the IDE adds**, like Copilot's `#problems` / `#changes`: the `+` menu's
  *Problems* (the editor's errors and warnings — VS Code's diagnostics, IntelliJ's
  highlights in the open files, gathered by each host) and *Changes* (`agent/GitChanges`,
  asked of the CLI with `changes`) become chips whose text goes into the next message
  under a label, in a four-backtick fence. `/problems`, `/changes`, `/compact` in the
  composer. The usage line shows the context as a share of the model's window
  (`Sink.usage`'s `contextWindow`: Claude's `modelUsage.contextWindow`, ACP's
  `usage_update.size`, `GeminiConfig.contextWindow`).
- **Options are asked, not compiled in**, like models: ACP `configOptions` that have
  no picker of their own (`AgentOption`) are shown as the CLI names them, and Copilot's
  context tiers are read from `copilot --help` (`AcpProfile.parseChoices`).
- `cli/Pets` — Petabytes (the author's IDE/Dock pets) reacts to the agent:
  `PetSink` sits in front of the recorder and maps each backend's tool names to
  the events the Petabytes add-on for Claude Code already sends (`claudeStart`,
  `claudeRead`, `claudeEdit`, `claudeTestsOk`, …), written to
  `~/.petabytes/claude-code.json` (which the IDE pets watch) and POSTed to the
  Mac app on 127.0.0.1:47365 — so no Petabytes change is needed. `pets` = `auto`
  (only when `~/.petabytes` exists or a shell found the Petabytes plugin and set
  `AIRELAY_PETS=on`), `on`, `off`. One background thread; every error dropped.
- `vscode-extension/` — TypeScript, `npm run compile` (copies `chat.html` into
  `media/`), `npx vsce package`. Uses the installed `airelay` command
  (`airelay.path`) — **unless it is older than the CLI bundled in the
  extension** and a Java 21+ can run that: updating the extension does not
  update a Homebrew- or installer-installed CLI, and users on an old one kept
  bugs the extension update had fixed (the Apigee picker offering one model).
  The panel says when the CLI in use is older than the extension; *AI Relay: Set Up an Agent* is the wizard's questions as
  input boxes, writing the same config file (Properties escaping included).
- The rating reminder lives in each shell (`vscode-extension/src/rating.ts`,
  `RelayRating.kt`) with the same rules: one ask after 7 days and 20 finished
  turns, "Later" or a closed balloon asks again in 30 days, anything else ends
  it. It counts `turn_complete` events; nothing about it reaches the CLI.
- `--json` mode is `cli/JsonProtocol` (`JsonSink` + `JsonRepl`), driven by the
  same `TurnRunner` as the terminal through `InterruptibleSink`. `turn_complete`
  is sent exactly once per `send`; permission answers that arrive before the
  question is registered are kept, not dropped.

## Architecture

- `Main.kt` — arg parsing, backend selection, one-shot vs. REPL.
- `cli/Agent` — the `Agent` interface (all backends) + `PermissionMode`.
  `READ_ONLY` (`readOnly`, alias `search`) answers from reading and never
  changes anything. Gemini and Copilot are offered only `Tools.specs(mode)` —
  no writers, no `runCommand`, no MCP — and are refused one they name anyway;
  Copilot also stops dictating files and pushing back on prose, and a switch
  across read-only after the preamble re-sends the contract. Claude runs in its
  default mode with the writers and Bash disallowed, the readers allowed and no
  MCP servers loaded (`--strict-mcp-config`: a tool pre-allowed in the user's
  settings would otherwise run unasked) —
  **not** its `plan` mode, which writes a plan file under `~/.claude/plans` and
  asks for an approval nobody can give in `--print` mode.
- `cli/Console` — the `Sink` event interface + `ConsoleSink` (ANSI) renderer.
- `cli/Stdin` — the only reader of standard input. `readlnOrNull()` buffers ahead:
  it pulls a chunk off the terminal, returns the first line and keeps the rest
  where nothing else can see it, so a line queued before a question was asked
  came back as the answer to it — a permission prompt printed and denied in the
  same breath, nothing between `[y]es / [n]o / [a]lways:` and `Denied by user.`,
  because a multi-line paste at the `›` prompt had a second line. Lines are read
  a byte at a time and nothing is retained between calls, so what is still
  queued stays visibly queued and `drain()` can drop it before a question that
  must be answered deliberately. `confirmOnConsole` drains first, re-asks on an
  unrecognised answer, and reports EOF as a closed input rather than as the
  user's choice.
- `cli/LineEditor` — the prompt on a real terminal (JLine 3): multi-line
  editing, history, bracketed paste. **Once installed it is the only reader** —
  JLine pumps the tty on its own thread and a timed peek leaves that thread
  blocked in a read, so anything reading `System.in` beside it loses bytes;
  `Stdin` delegates every question to it. "Ctrl+Enter for a newline" has no
  single answer: most terminals send the same byte as Enter. What works is
  Ctrl+J (also what Windows Terminal sends for Ctrl+Enter), Alt+Enter, a
  trailing backslash, and the modifyOtherKeys / CSI-u sequences, which are
  requested and bound. **Ctrl-C is a key binding during a read, not a signal**
  (`ISIG` off in `CALLBACK_INIT`): as a signal, macOS flushed the tty queue, the
  blocked read returned empty, and JLine reported EOF — the REPL quit on the
  first Ctrl-C about half the time. During a turn the tty is held with echo and
  `ICRNL` off (`holdingTypeAhead`), otherwise Enter typed ahead arrives as a
  line feed, which means "new line" here, and the message sits unsent.
- `cli/TurnRunner` — runs each turn on its own thread so Ctrl-C can return the
  prompt at once. `Agent.cancel()` only sets a flag, and the turn notices when
  whatever it is blocked on returns (a model's first byte, a TLS close, a 1 s
  browser poll). So interrupt = say "Interrupted", **mute the sink**, release
  the prompt, then cancel *and* `Thread.interrupt()` the turn in the background.
  The next turn waits for the old one to finish — two turns in one agent would
  share a conversation.
- `cli/Markdown` — streamed markdown styled a line at a time; unknown constructs
  pass through untouched. `ConsoleSink` commits whole lines only, which is what
  makes its status row (spinner, elapsed, the arriving line's tail) safe to
  erase and redraw: the cursor is always at column 0 between writes. Off a
  terminal none of this happens and deltas are written raw.
- `cli/WindowsConsole` — first thing in `main`: on Windows, set the console's
  output code page to UTF-8 through the Kernel32 binding JLine's native library
  already carries (the JVM emits UTF-8 from the launcher's `stdout.encoding`;
  the console was decoding it as 437/1252, so the wizard showed `âœ"` for `✓`).
  When the call is unavailable or refused, stdout is wrapped so every glyph
  the tool prints becomes an ASCII stand-in from one table. It also switches
  the console to virtual-terminal processing, without which the legacy console
  host prints `←[36m` for a colour; when that cannot be done `Ansi` is
  disabled and output is plain. The spinner is ASCII on Windows: the console
  fonts have no braille block.
- `cli/Trust` — first thing after the console setup: a trust manager that accepts
  a chain when Java's own store, the OS store (Windows-ROOT, the macOS keychain)
  or a PEM in `~/.airelay/certs/` / `AIRELAY_CA_BUNDLE` / `SSL_CERT_FILE` does,
  set as the default `SSLContext`. The bundled runtime knows nothing about a
  corporate proxy's root, so behind one every HTTPS call was `PKIX path building
  failed`. The banner's `tls` line says what was added. `jdk.crypto.mscapi` is in
  the Windows runtime for the OS store.
- `cli/FirstRun` — bare `airelay` on a terminal asks which agent and folder (an
  installer's Start-menu shortcut runs it with no arguments), and on a packaged
  Windows install offers once to add itself to the user PATH, which jpackage's
  .msi does not do.
- `cli/Version` — the build's version from the jar manifest (`airelay --version`,
  the banner, the usage, the `ready` event), and a once-a-day check of the
  latest GitHub release on a background thread; when it is newer, the status
  line above the prompt says so with the upgrade command for the route this
  copy was installed through (from `cli/Installs`).
- `cli/Installs` — on a terminal run, scans PATH for a second `airelay`, names
  each one's install route from where its launcher lives, and prints the
  uninstall command for the older one. No installer can remove another's copy,
  and the first on PATH is usually the old one, so a switched route looks like
  an upgrade that did nothing; the installers and the Homebrew `caveats` say
  the same at install time, but only the copy that runs sees the .pkg/.msi/.deb
  cases.
- `cli/Agent.Attachment` — an image on a message. The IDE page turns a paste or
  a drop into base64 and the `send` command carries it (`images[]`); the
  terminal has `/image PATH MSG`. Gemini takes it as an inline part, Claude as
  an image content block, Copilot says it cannot and answers the text alone —
  a turn is never failed for it. Dropped non-image files never reach the CLI as
  files: the page has no path from the sandbox, so a text file's contents are
  fenced into the message by the host, and a project-tree drag (a `file:` URI
  list) is turned into a workspace path and attached like the `+` menu does.
- `cli/Workspace` — the allowed directories (repo root + extra dirs); path scoping.
  `roots` is read, never cached: `/add-dir` grows it mid-session. Gemini and
  Copilot see the new root at once; Claude restarts its CLI on the next turn
  with `--add-dir`, resuming the same session — the same trick `/mode` uses.
- `cli/Sessions` — every conversation on disk under `~/.airelay/sessions/<hash of
  the primary dir>/`: an index, a transcript of sink events per session
  (`RecordingSink` tees them), and the backend's own state when it has one.
  `/history`, `/resume` and the panels' history button. Claude resumes by its
  CLI's session id; Gemini's whole history is its state, so it resumes exactly;
  Copilot's conversation lives on Copilot's side, so its transcript replays
  read-only.
- `cli/Worktree` — `--worktree[=NAME]`: a git worktree under
  `~/.airelay/worktrees/<repo>/<name>` on a branch of that name, so the agent
  never touches the checkout the IDE shows until the branch is merged.
- `agent/Edits` + `agent/Diff` — every file an agent changes is recorded with
  what it held before, shown as a unified diff (coloured in the terminal, a
  block with a Revert button in the panels), and put back with `/revert` or the
  button. Gemini and Copilot record from `Tools`; Claude from the Edit/Write
  calls its CLI reports — the file is snapshotted at `tool_use` and diffed at
  `tool_result`. A revert is a recorded change too; a stale one (the file moved
  on since) is refused rather than stamping over a later edit.
- `agent/Personas` — agent personas: the `.md` files in `.claude/agents` (and
  `.gemini/agents`, `.gemini/personas`, `.airelay/agents`, `~/.claude/agents`),
  body = system prompt. `--agent NAME`, `/agent`, the `+` menu. Gemini puts it at
  the head of the system prompt; Copilot at the head of the preamble, and
  announces a mid-session switch in the next message because its preamble went
  out once; Claude is handed the name for its own `--agent`.
- `config/Config` — env vars overlaid on `~/.airelay/config.properties`.
- `agent/Tools` — the tool set, shared by the Gemini and Copilot agents. Its own
  workspace tools are `readFile` (whole or a line range), `editFile`
  (exact-snippet replace), `writeFile` (create/replace/append), `listFiles`,
  `findFiles` (by name: a glob, `**` crossing directories, or plain text in the
  path), `searchFiles` (by content), `runCommand`; it then **composes `agent/Web` and `mcp/McpManager`**
  so both backends get web access and MCP servers from one place rather than each
  wiring them up. `isExternal` marks the MCP ones, which the permission rules
  treat as edits rather than as read-only built-ins: an MCP tool is somebody
  else's code and is not confined to the workspace.
  **`editFile` is the one that matters for Copilot**: a chat composer caps a
  message at a few KB, so rewriting a whole file is out of reach for anything
  real. An ambiguous or absent snippet is an error, never a guess — editing the
  wrong occurrence silently is worse than being asked for more context. `agent/ToolSpec` is the backend-neutral
  declaration each one renders into its own transport.
- `agent/Skills` — `SKILL.md` discovery in the folders Claude Code uses
  (`.claude/skills`, `.gemini/skills`, `.airelay/skills` under a workspace root,
  then `~/.claude/skills`, one level of nesting allowed for synced libraries), so
  a skill written once serves Gemini and Copilot too: attached to a message, its
  body goes in front of the text, capped for Copilot's small composer. Claude
  loads the same folders natively. Listed in the banner and the `ready` event;
  `/skills`, `/skill NAME MSG` in the terminal, the `+` menu in the IDEs.
- `agent/Web` — `fetchUrl`, `webSearch` and `mavenSearch`. This exists because an
  agent that can only read the repo answers every question about the world from
  training memory, which is how a Spring Boot 2→4 / Java 8→21 upgrade produced
  confident, invented artifact coordinates and property names. **There is no
  keyless search fallback on purpose**: DuckDuckGo's html and lite endpoints and
  Mojeek all answer an automated client with a challenge page, and a scraper that
  silently returns nothing is worse than no search — the model reads "no results"
  as "nothing exists" and goes back to guessing. So `webSearch` needs a provider
  (brave / tavily; google CSE until Google shuts it down on 2027-01-01, after
  which `Web` treats it as unconfigured) and is **not advertised at all until one is
  configured**, while `fetchUrl` and `mavenSearch` need no key and always work.
  `mavenSearch` is there for the specific fact models get wrong most often on an
  upgrade — which group an artifact ships under, and which versions exist.
  Deliberately not Gemini's native `googleSearch` grounding: that is Gemini-only,
  can't always be combined with function declarations, and an Apigee gateway is
  free to strip it. `airelay web` probes all three live.
- `mcp/McpClient` — JSON-RPC-over-stdio MCP client (handshake, `tools/list`,
  `tools/call`), ported from Gemini Relay with `GeneralCommandLine` replaced by
  `ProcessBuilder`. **Its stderr is drained on its own thread**: MCP servers log
  chattily, an undrained pipe fills and the server blocks writing to it, which
  looks from here like a server that handshook and then stopped answering. The
  tail is kept, because a server that dies on startup says why only on stderr.
- `mcp/McpConfig` — servers read from the **same `mcpServers` file shape Claude
  Desktop and Claude Code use** (`$AIRELAY_MCP_CONFIG` / `mcp.config`, then
  `~/.airelay/mcp.json`, then `.mcp.json` in the repo). Sharing the format is the
  point: a server configured once should not have to be declared again here.
- `mcp/McpManager` — owns the servers, merges their tools as backend-neutral
  `ToolSpec`s (not Gemini `FunctionDecl`s, so Copilot gets them too), routes
  calls back. A server that fails to start contributes no tools and one line of
  explanation. `airelay mcp` lists them and proves they start.
- `acp/AcpAgent` + `acp/AcpProfile` — the ACP agents, one class and a profile
  each: GitHub Copilot (`copilot --acp`), Codex (Zed's `codex-acp` adapter over
  the Codex CLI — required installed, never fetched with npx) and OpenCode
  (`opencode acp`, whose models arrive only in `configOptions`). Thinking effort
  is the session's `reasoning_effort` / `thought_level` option, read back after
  every model switch (its levels follow the model). GitHub Copilot's context-window
  tier (`default` / `long_context`, the 1M window) is not an ACP option but the
  `--context` launch flag: choosing one restarts the CLI on the next turn and
  `session/load`s the same session (`Agent.useContext`). Below, GitHub Copilot through
  GitHub's own Copilot CLI (`copilot --acp`), over `acp/AcpClient` (JSON-RPC per line; the agent's own
  requests — `session/request_permission` — are answered on handler threads so
  a question to the user never stalls the reader). Like Claude: its login, its
  tools, its MCP config, no credential here, and so **the same tokens a turn
  costs in Copilot CLI itself**. The session's reply carries the account's models
  with their premium multiplier (`_meta.copilotUsage`); permission questions are
  answered by our mode (reads always, edits in acceptEdits, nothing in
  readOnly); an edit's files are snapshotted at `tool_call` and diffed at
  completion like Claude's; thought chunks are buffered into one block. The
  allowance comes from `gh api /copilot_internal/user` — an internal endpoint
  through `gh`'s own login, so any surprise is "no quota", never an error.
- **Model lists are asked, not compiled in** (`Agent.discoverModels`, run off the
  command thread after `ready`, cached in `~/.airelay/cache/models-<backend>.json`
  so the next start opens on it): Claude from its CLI's `initialize` control
  request (a short process of its own — no model call), GitHub Copilot from
  ACP's `session/new`, Gemini from `listModels` with an API key (an Apigee
  gateway's list is `apigee.agents`). Claude's fallback list is the CLI's aliases
  (`default`, `opus`, `sonnet`, `haiku`), which cannot go stale. Usage reaches the
  page as `quota`: Claude's from the `rate_limit_event` its CLI emits each turn —
  ccstatusline reads the OAuth token from the keychain for the same numbers, and
  this deliberately does not.
- `claude/ClaudeAgent` — drives one long-lived `claude` stream-json process across
  turns (prompt-cache warm); `ClaudeCli` locates the executable. **Auto-auth**:
  reuses the `claude` CLI's own login; no keys handled here.
- `gemini/api/GeminiConfig` — typed view over `Config`; the three `ConnectionMode`s.
  Also the model catalogue: the default (`gemini-3.8-flash`), the per-mode
  shortlist, and `canonicalModel` — Vertex and the Gemini API name the same model
  differently (`gemini-3.1-pro` / `gemini-3.1-pro-preview`), and Google retires
  ids outright, so a saved model is translated or replaced on read rather than
  left to 404 on every turn. `airelay gemini models` prints the live list
  (`GeminiClient.listModels`, Gemini API mode) or the shortlist.
- `gemini/api/AuthProvider` — credential per mode (API key / gcloud token / Apigee
  OAuth), cached.
- `gemini/api/GeminiClient` — one streaming `streamGenerateContent` call + SSE parse.
  Token counts go out once per turn as `usage`, with a cost when `gemini.prices`
  names the model — never as an `info` line per round, which buried the work.
  **The turn ends at the chunk carrying `finishReason`, not at end-of-stream**:
  an Apigee gateway can hold the stream open after the answer, and reading on
  left the turn "thinking" over a finished reply until the 5-minute read
  timeout, which then reported it as an error. The socket is closed off-thread.
- `serve/` — `airelay serve` ([docs/serve.md](docs/serve.md)): the Gemini
  connection as a local OpenAI-compatible (and Ollama-compatible) server, so
  GitHub Copilot can use it as its own model — a Custom Endpoint in both VS Code
  and JetBrains (the same form, the values the banner prints), a BYOK `openai`
  provider in Copilot CLI; Ollama is only for clients that offer nothing else. **A pass-through, not the agent**:
  Copilot runs its own tools and sends the whole history, so none of AI Relay's
  system prompt, tools or trimming is added. `OpenAiTranslator` is pure JSON
  both ways (tested without a network); `RelayServer` moves bytes on the JDK's
  own HTTP server (`jdk.httpserver` is in the jlink module list for it);
  `OllamaApi` rewrites Ollama's chat into the OpenAI shape so there is one
  translation. Three things learned before they bit: **thought signatures** —
  Gemini 3 rejects a request whose earlier function calls lack theirs, and an
  OpenAI client never echoes them, so `SignatureCache` keeps each under the
  call id issued (and name + canonical arguments, for Ollama's id-less calls)
  with Google's placeholder as the fallback; **tool schemas** — Copilot's and
  MCP's use JSON Schema Gemini's `parameters` rejects, so they are cleaned, and
  a 400 that still names the schema is retried as `parametersJsonSchema`;
  **errors** — the stream's headers go out with its first line so a failure
  before any output keeps a real status, and an `IOException` from upstream (an
  unreachable gateway) is a 502, only one writing to the client is a hang-up.
  Loopback only; Host must be localhost (no DNS rebinding) and an `Origin`
  header is refused; the token (`serve.token`) is required unless `--no-token`.
  Config is read per request. **A packaged install has no `java` command** —
  jpackage's runtime is stripped of it — so starting this install as another
  process (`ServeAutostart.selfCommand`) runs the app's own launcher
  (`jpackage.app-path`), and only an `installDist` runs `java.home`'s java;
  `--background` relaunching java failed on every Homebrew install. Addresses
  are shown as `localhost`, so it listens on 127.0.0.1 *and* ::1 (Node tries
  ::1 first). `--background` starts that detached (nohup; on Windows hidden
  through PowerShell `-EncodedCommand`, or javaw) with `--log`, and `install`
  registers the user's `airelay` launcher (not the versioned java path, which
  an upgrade moves) with launchd / systemd --user / the Startup folder —
  without crash-restart, since `serve stop` ends it with a signal a supervisor
  would undo. The running server records pid and port in
  `~/.airelay/serve.json`; `status`/`stop` trust it only if the pid is alive
  and the port answers as AI Relay. A detached server's log never shows the
  key. The VS Code extension's `models.ts` registers a
  Language Model Chat Provider that starts `airelay serve --json --port 0` and
  relays — the CLI holds everything Gemini-specific.
- `gemini/api/ThreatProtection` — Apigee's RegularExpressionProtection /
  JSONThreatProtection refuse a body that contains `<script>`, SQL and the like
  with a 400 or 403 — or, on some gateways, their catch-all 404 `Resource not
  found/Invalid resource`, which read as a retired model and is only a
  suspicion: re-sent encoded once, a second 404 reported as one, and a cure
  not remembered (the same gateways 404 plain requests at random) — and a coding
  agent trips them constantly (a file it read
  goes out again in every later request). The gateway is not the user's to
  change. What passes is what the scan cannot read: the user's text and each
  tool result's output as base64 `text/plain` `inlineData`, which Vertex decodes;
  a tool result keeps its `functionResponse` slot with a stub, and its output
  goes in **a user turn of its own after it** — Gemini 3 answers a tool-result
  turn holding any other part with a 500 (`ErrorResponseCode` through Apigee),
  which 2.5 and 3.5 tolerate. The model's own
  turns cannot be encoded (thought signatures), so a block they cause is
  reported with "start a new conversation". `GeminiClient` checks an error body
  for the fault **before** treating a 403 as an expired token, re-sends once
  encoded in `auto`, and remembers per endpoint that encoding works.
- `GeminiAgent.compact` — the whole history becomes one summary the model writes
  with no tools (task, decisions, files and why, commands, what is left), between
  turns only so no call/result pair is split; the window-trimming below stays as
  the backstop inside one long turn.
- `gemini/agent/HistoryCompactor` — the API is stateless and every turn re-sends
  the whole history, tool results included; a long job sent hundreds of KB a
  turn through Apigee. All but the last `gemini.history.verbatim` tool results
  go on the wire as a one-line stub. The stored history is untouched.
- `agent/ProjectOutline` — the working directory, other roots and a breadth-first
  map of the tree, shared by both agents. **Gemini was told nothing about the
  project** — not even where it was — and handed one file by the IDE it answered
  from that file; Copilot's agent finds the files a question involves by name and
  reads them. So Gemini's system prompt carries this map (taken once per turn, not
  per round), its default prompt says to explore callers, implementations, tests
  and config before answering, `findFiles` exists, and the IDEs pass the editor's
  file as "I'm looking at `path` — read it and what it relates to".
- `gemini/agent/GeminiAgent` — the agentic loop (stream → run tools → repeat).
  Two limits here were sized for a question, not for a migration, and are now
  config-driven (`gemini.max.tool.rounds`, default 300; `gemini.history.window`,
  default 240). **`trimmed()` is not a `takeLast`**: that could start the window
  on `functionResponse` parts whose `functionCall` had just been cut away, which
  Gemini rejects outright, and it dropped the very first message — the task
  itself — so a job that ran long enough to trim forgot what it was doing. The
  window is advanced past orphaned results, and the opening request is always
  kept with a note that the middle is gone.
  **An empty turn is re-sent, not reported.** Gemini sometimes ends a turn
  `STOP` with no text and no function call — most often straight after a tool
  result, so the answer goes missing and the job stops one step from done. It
  isn't deterministic: the same request usually answers next attempt. So an
  empty turn adds nothing to history (there are no parts to add) and the round
  is retried as-is, with an explicit "your last response came back empty"
  nudge on the last of them; only then is the user told. A refusal
  (`SAFETY`, `RECITATION`, …) or `MAX_TOKENS` is the opposite case and is
  reported at once — asking again returns the same thing.
  **A round of only reads runs side by side** (no mutation, no question, no
  repeat), results returned in the order asked — the model sees exactly what it
  would have, sooner. **The same call (name + arguments) a third time in a turn
  is refused** with a one-line note: a looping model otherwise re-sends the
  whole output each time. Neither adds a token to any request.
- `copilot/CopilotSetup` — the capture wizard. Default route drives a browser;
  `--file` reads a saved "Copy as cURL". Either way it derives the endpoint,
  session headers and field paths.
- `copilot/api/DevTools` — a minimal Chrome DevTools Protocol client over the
  JDK's own `java.net.http.WebSocket`. No new dependency. Events dispatch on
  their own thread, not the socket reader's: handlers make CDP calls of their
  own (`getRequestPostData`, `getResponseBody`) and a blocking call issued from
  the reader thread can never receive its reply.
- `copilot/api/BrowserCapture` — launches (or attaches to) Chrome/Edge, waits for
  the user's SSO login and a nonce message, and reads that request off the wire.
  Merges `requestWillBeSent` with `requestWillBeSentExtraInfo`, which is the only
  event carrying cookies. **Never take the first request carrying the message**:
  a Copilot page fans it out to several endpoints, and the page-state one (which
  replies with the app's store and the message as a chat title) usually fires
  first. Collect them all, read each reply, and rank. Autocomplete
  (`/search/api/v1/suggestions`) also sees every keystroke and replies fast, so
  bookkeeping paths are penalised beyond anything a non-streaming reply can
  earn. When a WebSocket carried the message and every HTTP candidate looks
  inert, chat runs on the socket — say so and offer browser mode, rather than
  saving a capture that connects and answers nothing. **M365 Copilot is this
  case**: its chat is a WebSocket, so browser mode is the only thing that works.
- `copilot/api/CurlImport` — parses that cURL (bash / cmd / PowerShell flavours),
  and flags a capture cut off mid-quote.
- `copilot/api/BodyTemplate` — finds the prompt and model fields in the captured
  body by path, and re-renders it per turn. `Json` is the path helper.
- `copilot/api/CopilotConfig` — typed view over `Config` for the saved capture.
- `copilot/api/CopilotClient` — replays the request (transport only). Retries
  once over HTTP/1.1 when a host answers HTTP/2 with `RST_STREAM: Use HTTP/1.1`,
  as Substrate does.
- `copilot/api/ResponseReader` — sniffs SSE / NDJSON / JSON / plain text and
  pulls assistant text out of an unknown shape (`TextExtractor`, `TextAssembler`).
  `survey()` does the opposite for `airelay copilot diagnose`: record everything
  and let `ResponseSurvey` rank which field is the answer, rather than guessing.
- `copilot/api/CopilotConfig.systemPrompt` — empty by default. Copilot used to be
  told "you are AI Relay, a coding agent…" ahead of every conversation, browser
  mode included; that framing is gone. Only the user's message, the project
  sketch and the tool contract go out. `copilot.system.prompt` adds a preface
  for those who want one.
- `copilot/agent/CopilotProtocol` — the prompt-taught tool protocol and the
  `ToolBlockFilter` that hides tool fences from the live transcript. The
  contract goes out **last** in the preamble and is restated briefly on every
  later turn: this is a chat surface, and its model drifts back to chatting —
  asked to write a test it writes one out in prose, and nothing is saved. A
  reply with a code fence but no tool call earns one nudge before being taken
  as the final answer. `offersToContinue` catches the other way a chat model
  stops short — "would you like me to…" — which is an assistant checking in and
  an agent leaving the job half done.
- `copilot/agent/CopilotProtocol` (dictation) — M365 Copilot often refuses to
  emit a write call at all, on the ground that doing so would be pretending to
  execute something: *"the text would only be plain text here, not an actual
  tool invocation."* The objection is sound from where it sits, and no rewording
  of the contract moves it. What it will do, readily, is write the file out in a
  fence — which was this backend's original failure, code produced and nothing
  saved. So `dictatedFiles` saves it: the harness does the executing, which was
  always true. Guarded hard, because a fence is not always a file. An output
  language (`text`, `sh`, `console`, `diff`) is never one; a body that reads as a
  terminal is rejected by ratio, so a real file *mentioning* `BUILD SUCCESSFUL`
  still saves; and a path found only in prose is attributed only when there is
  exactly one block to attribute it to. Without that last rule a turn that
  reported `./gradlew test` had its build log written into `SmokeTest.kt`.
- `copilot/agent/CopilotAgent` — a turn ends only when the work is done, not when
  the model stops talking: describing instead of applying, changing files without
  running anything, and offering to continue are each pushed back on once (three
  pushes a turn, so a model that is genuinely finished can finish). The same call
  repeated with the same arguments is refused after twice, so a turn cannot spin.
- `copilot/api/CopilotTransport` — how a turn reaches Copilot: `ReplayTransport`
  re-sends a captured HTTP request, `BrowserTransport` drives the page. The
  agentic loop is written once against this.
- `copilot/api/CopilotBrowser` — browser mode: type into the composer, press
  Enter, and read the answer off the frames the page's own WebSocket receives
  (reusing `TextExtractor`). When the socket yields nothing readable, read the
  **newest message block**, not a diff of the whole body: a chat page echoes the
  message it was just given and often renders the reply twice, so a body diff
  comes back as our own prompt plus the answer twice — and our prompt contains
  an example tool call, which would then be run as if Copilot had asked for it.
  `cleanPageText` subtracts our own lines as a second line of defence, and
  identical calls within one reply collapse to one. It normalises `<br>` to a
  newline first: a page renders a multi-line message with those tags, reading it
  back yields them as literal text, and every line-wise comparison then misses —
  which let the entire echoed prompt through as the answer. What survives that
  also has our message peeled off its front, because the page puts the message
  it was just given immediately before the reply and often with nothing between
  them.
  **Attach and `Network.enable` before navigating**: CDP reports frames only for
  sockets created while the domain is enabled, so a page loaded first streams
  its whole conversation past unseen. When a socket exists, only it votes on
  whether a turn is progressing — a chat page echoes the message it was just
  given, and counting that as the reply ends the turn seconds after Enter and
  returns our own prompt as the answer.
  **A send is retried on a reloaded page.** Roughly half of turns died with the
  message still in the composer: the box accepts text and swallows Enter, no
  conversation is created, and the turn waits out its patience for an answer to
  a question never asked. Pressing harder does not move a wedged editor —
  reloading builds a new one, and the conversation lives on Copilot's side so a
  reload costs nothing. `awaitSubmitted` proves the box emptied before any of
  this; a turn that cannot send says so instead of scraping the page, which is
  how one came back holding the conversation sidebar dressed up as a reply.
  **Progress is judged after the echo is subtracted.** The socket carries the
  page's echo of our message first; counting it as the answer starting ended
  the turn in the pause while Copilot thought, the echo cleaned away to
  nothing, and "didn't answer" was reported over a window about to show the
  reply. Raw frames arriving keep a turn alive even when none parse; the page's
  newest block votes once the socket has said nothing readable for a while; and
  an empty result is followed by a grace period watching that block.
  **A retried send reloads the conversation, not the start page.** Navigating
  to the start URL opened a new chat, and the retried message went out without
  the earlier turns or the project context, which had gone to the old chat.
  If the reload lands in a new chat anyway, `ConversationLost` makes the agent
  resend the preamble with a recap of recent turns.
  Finding the composer is the only DOM dependency, and it's overridable with
  `copilot.selector.input`. A composer we can name outright is tried first
  (`KNOWN_COMPOSERS_LIST`) — matching by shape picks the last of several boxes,
  which is a guess. Re-find it **before every message**, not once per
  session: a chat page rebuilds its composer after each turn, so the element
  from turn one is detached by turn two. Focus via a real click as well as
  `focus()`, verify the text landed by reading it back with whitespace
  collapsed (a contenteditable reflows newlines, so an exact compare never
  matches a multi-line message), and on failure report the boxes seen and what
  the box held — never just "could not find it".
- `copilot/api/Browsers` — finding, launching and attaching to Chrome/Edge, with
  or without a window. **One browser per machine**: Chrome allows one instance
  per profile (a second launch hands its URL to the first and exits, which read
  as "the debugger never came up"), and each is hundreds of MB. The launcher
  writes the debugging port to `~/.airelay/browser/devtools.port`, later
  processes attach to it, each touches a lease file while using it, and the
  launcher closes the browser only when no other lease is fresh. `copilot.headless=auto` shows one until a profile exists
  and hides it after: signing in needs a window, using it does not. A hidden
  browser that finds no composer is treated as a lapsed sign-in and reopened
  visibly, because from headless that is indistinguishable from a page that
  never loads.
- `copilot/agent/CopilotAgent` — the same agentic loop over that protocol,
  against whichever transport is configured. The first message carries a sketch
  of the workspace (path + a breadth-first file listing): with only a tool
  catalogue and no idea what it would find, a chat-tuned model does not go
  exploring — it answers "I don't have access to the project's code, please
  paste it", which is true from where it is sitting.

## Conventions

- Keep the backends behind the `Agent`/`Sink` interfaces so they look identical
  at the prompt despite different transports. **The connection is the only real
  difference** — don't leak backend specifics into `cli/` or `agent/`.
- Parse REST/SSE/CLI output defensively — never crash on bad input. This matters
  most for Copilot, whose endpoint is undocumented and changes without notice:
  **never hard-code its URL, body shape or response shape.** Everything comes
  from the user's capture, and an unrecognised response must degrade to a
  diagnostic (raw sample + which key to configure), never to a crash. When the
  key list is the thing that's wrong, `copilot diagnose` finds the field from
  the response itself — prefer that over adding more guesses to `DEFAULT_KEYS`.
- The saved Copilot capture contains a live session token. It belongs only in
  the owner-only config file — never log it, never echo it back at the terminal.
- **Never read a capture through the terminal.** A tty in canonical mode
  truncates a single line at ~4 KB; a Copilot request is far larger, and the
  fragment still parses, so it fails later looking like a server fault. Captures
  come from the browser or from a file, and `CurlImport.Captured.truncated`
  rejects a short one.
- Tool file access is confined to `Workspace.roots`; keep it that way.
- No IntelliJ APIs. Runtime dependencies are Gson and JLine 3 (kotlin-test for
  tests). JLine is there because raw mode on Windows is a Win32 call the JDK
  cannot make; keep it confined to `cli/LineEditor`.
- A new capability is off unless it can work. `webSearch` is not declared
  without a provider, and MCP contributes nothing when no config file exists —
  neither is an error, and neither costs a round to discover.

## Config keys

Beyond the per-backend connection keys, in `~/.airelay/config.properties` or as
`AIRELAY_`-prefixed env vars:

| Key | Default | What it does |
| --- | --- | --- |
| `web.enabled` | `true` | Master switch; `false` takes the agent offline. |
| `search.provider` | — | `brave` or `tavily` (`google` works until 2027-01-01, when Google shuts the API down). Unset = no `webSearch`. |
| `search.api.key` | — | That provider's key. Set alone, it implies `brave`. |
| `search.cx` | — | Google Programmable Search engine id (`google` only, until 2027-01-01). |
| `mcp.config` | — | Path to an `mcpServers` JSON file, overriding the search order. |
| `gemini.max.tool.rounds` | `300` | Tool rounds before the loop gives up. |
| `gemini.history.window` | `240` | Turns kept in the prompt before trimming. |
| `gemini.history.verbatim` | `12` | Tool results sent whole; older ones go as one-line stubs (`gemini/agent/HistoryCompactor`). The stored history keeps everything. |
| `idle.minutes` | `30` | After this long without a turn, the claude process, the Copilot browser (unless another airelay uses it) and the MCP servers are released; the next turn brings them back. `0` never. |
| `gemini.model` | `gemini-3.8-flash` | One id, or several comma-separated: the first is the default, the rest are offered by `/model` and the panels' picker. On Apigee with `apigee.agents` set, this is only the default, and it gives way to the first gateway model when the gateway does not publish it. |
| `gemini.prices` | — | USD per 1M tokens, `model=prompt/output`, comma-separated (`gemini-3.8-flash=0.75/3.75`). Gemini then reports each turn's cost through `usage` (session total; the panel puts the turn's step on its ✓ line). Thinking tokens are billed as output. Unset = tokens only, no cost. |
| `pets` | `auto` | Tell a Petabytes pet what the agent is doing (`cli/Pets`). `auto`: only when Petabytes is there; `on`; `off`. |
| `gemini.context.window` | 1,048,576 for a Gemini id | The model's window, for the meter and compaction; needed for an Apigee id that does not name Gemini. |
| `gemini.compact.at` | `0.8` | Before a turn, when the last one used this share of the window, Gemini summarizes the conversation and carries on from the summary (`GeminiAgent.compact`, also `/compact`). `0` never. |
| `serve.port` | `11435` | `airelay serve`'s port on localhost (127.0.0.1 and ::1). |
| `serve.token` | made on first run | The API key clients send to `airelay serve`. `off` = none (Ollama clients send none). |
| `vertex.api.version` | `v1` | The Vertex API version in the path (`v1beta1` on some gateways). |
| `vertex.base.url` | — | The whole URL up to `/models`, replacing `<host>/<version>/projects/<project>/locations/<location>/publishers/google` for a gateway that mounts Vertex elsewhere; `{project}`, `{location}`, `{version}` are filled in. With it, `vertex.endpoint` is not needed. opencode-apigee reads the same two keys. |
| `apigee.encode.text` | `auto` | Apigee threat protection refuses bodies with `<script>`, SQL and the like (400/403). `auto` re-sends a refused request with the user's text and tool output as base64 `text/plain` attachments, and keeps doing so for that endpoint once it works; `always`; `never`. The model's own earlier turns cannot be encoded. |
| `apigee.agents` | — | Apigee: the model ids the gateway publishes, comma-separated. Setup and both IDEs' settings write them here; when set, the picker offers exactly these. |
| `gemini.thinking.level` | — | `low`/`medium`/`high` on 3.x. Nothing on the wire when unset. |
| `gemini.thinking.budget` | — | Token budget on 2.5. Set one or the other, not both. |

The thinking keys are opt-in rather than defaulted because an Apigee gateway
publishes its own model ids: there is no way to tell from here whether the
model behind one takes `thinkingLevel`, `thinkingBudget` or neither, and sending
the wrong one is a 400 on every turn.
