package com.chelayel.airelay

import com.chelayel.airelay.agent.PermissionDecision
import com.chelayel.airelay.agent.Web
import com.chelayel.airelay.claude.ClaudeAgent
import com.chelayel.airelay.cli.Agent
import com.chelayel.airelay.cli.Ansi
import com.chelayel.airelay.cli.ConsoleSink
import com.chelayel.airelay.cli.DemoAgent
import com.chelayel.airelay.cli.FirstRun
import com.chelayel.airelay.cli.Installs
import com.chelayel.airelay.cli.InterruptibleSink
import com.chelayel.airelay.cli.JsonRepl
import com.chelayel.airelay.cli.JsonSink
import com.chelayel.airelay.cli.LineEditor
import com.chelayel.airelay.cli.ModelCache
import com.chelayel.airelay.cli.ModelInfo
import com.chelayel.airelay.cli.PermissionMode
import com.chelayel.airelay.cli.Stdin
import com.chelayel.airelay.cli.TurnRunner
import com.chelayel.airelay.cli.Workspace
import com.chelayel.airelay.config.Config
import com.chelayel.airelay.copilot.CopilotSetup
import com.chelayel.airelay.copilot.agent.CopilotAgent
import com.chelayel.airelay.copilot.api.CopilotConfig
import com.chelayel.airelay.gemini.GeminiSetup
import com.chelayel.airelay.gemini.agent.GeminiAgent
import com.chelayel.airelay.gemini.api.ConnectionMode
import com.chelayel.airelay.gemini.api.GeminiConfig
import com.chelayel.airelay.agent.Skills
import com.chelayel.airelay.mcp.McpConfig
import com.chelayel.airelay.mcp.McpManager
import com.google.gson.JsonObject
import kotlin.system.exitProcess

/**
 * AI Relay — one CLI, six agent backends that differ only in how they connect:
 *
 *   airelay claude   → drives the local `claude` CLI (automatic auth, like Claude Relay)
 *   airelay gemini   → talks REST via Gemini API / Vertex / Apigee (like Gemini Relay)
 *   airelay copilot  → replays your signed-in Microsoft 365 Copilot web session
 *   airelay github   → drives GitHub's Copilot CLI over ACP (its own login and tools)
 *   airelay codex    → drives OpenAI's Codex CLI over ACP (Zed's codex-acp adapter)
 *   airelay opencode → drives OpenCode over ACP (`opencode acp`)
 *
 * All of them run as coding agents over the current repo (plus any `--add-dir`
 * folders), one-shot when given a prompt or interactive otherwise.
 */
/** Subcommands of `airelay copilot` that manage the capture instead of chatting. */
private val COPILOT_SUBCOMMANDS =
    listOf("setup", "config", "capture", "login", "relogin", "refresh", "models", "test", "diagnose", "reset")

/** Flags for `airelay copilot setup|login`, which capture the browser session. */
private fun captureOptions(args: List<String>): CopilotSetup.Options {
    var mode: String? = null
    var file: String? = null
    var attach: Int? = null
    var timeout = 300L
    var url: String? = null
    var i = 0
    fun next(flag: String): String {
        if (i + 1 >= args.size) { System.err.println("Missing value for $flag"); exitProcess(2) }
        return args[++i]
    }
    while (i < args.size) {
        when (val a = args[i]) {
            "--browser" -> mode = "browser"
            "--replay", "--capture" -> mode = "replay"
            "--file", "--curl", "--from-file" -> file = next(a)
            "--attach", "--port" -> attach = next(a).toIntOrNull()
                ?: run { System.err.println("--attach needs a port number"); exitProcess(2) }
            "--timeout" -> timeout = next(a).toLongOrNull()?.coerceIn(10, 3600)
                ?: run { System.err.println("--timeout needs a number of seconds"); exitProcess(2) }
            "--url" -> url = next(a)
            else -> System.err.println(Ansi.dim("Ignoring unknown option '$a' — see `airelay copilot setup --help`."))
        }
        i++
    }
    return CopilotSetup.Options(
        mode = mode, curlFile = file, attachPort = attach, timeoutSeconds = timeout, url = url,
    )
}

/** Runs a wizard; Ctrl-C or a closed input ends it with a note instead of looping on the question. */
private fun <T> wizard(block: () -> T): T? = try { block() } catch (_: com.chelayel.airelay.cli.Prompt.Aborted) { println(Ansi.dim("\nSetup cancelled.")); null }

fun main(rawArgs: Array<String>) {
    // Before the first byte is printed: a Windows console must be told the
    // output is UTF-8, or every glyph in the wizard and the banner is mojibake.
    // Under an IDE there is no console and stdout is a pipe read as UTF-8: the
    // JSON events must go out as UTF-8 too, not as the console's stand-ins.
    if ("--json" in rawArgs) com.chelayel.airelay.cli.WindowsConsole.setupPiped() else com.chelayel.airelay.cli.WindowsConsole.setup()
    // Trust what the machine trusts: a corporate proxy's root certificate lives in the OS
    // store, not in the bundled runtime's, and without this every HTTPS call is a PKIX error.
    com.chelayel.airelay.cli.Trust.install(System.getenv("AIRELAY_SSL_CA_BUNDLE"))
    val args = rawArgs.toMutableList()
    // Two installs and the wrong one running is the commonest "the upgrade did
    // nothing" — and only the copy that actually runs can see it. Not in --json
    // mode: an IDE shell is not the one who can fix it.
    if (Ansi.enabled && "--json" !in rawArgs) Installs.warnIfDuplicated()
    if (args.isEmpty() && Ansi.enabled) {
        // Nobody typed anything and somebody is there to ask: see FirstRun.
        try {
            FirstRun.offerWindowsPath()
            args.addAll(FirstRun.chooseArguments())
        } catch (_: com.chelayel.airelay.cli.Prompt.Aborted) { println(); return }
    }
    if (args.firstOrNull() in listOf("--version", "-V", "version")) { println("airelay ${com.chelayel.airelay.cli.Version.current}"); return }
    if (args.isEmpty() || args[0] in listOf("-h", "--help", "help")) {
        printUsage()
        return
    }

    // Top-level config subcommands stay Gemini's, for compatibility; Claude needs
    // no setup, and Copilot's lives under `airelay copilot setup`.
    when (args[0].lowercase()) {
        "setup", "config" -> { wizard { GeminiSetup.run() }; return }
        "reset" -> { wizard { GeminiSetup.reset() }; return }
        "mcp" -> { printMcp(args.drop(1)); return }
        "web" -> { printWeb(); return }
        "serve" -> exitProcess(com.chelayel.airelay.serve.Serve.run(args.drop(1)))
    }

    val backend = args.removeAt(0).lowercase()
    if (backend !in listOf("claude", "gemini", "copilot", "github", "codex", "opencode", "demo")) {
        System.err.println(
            "Unknown agent '$backend'. Expected 'gemini', 'copilot', 'github', 'codex', 'opencode' or 'claude' (or 'serve', 'setup', 'reset').\n",
        )
        printUsage()
        exitProcess(2)
    }

    // `airelay gemini setup|models|reset` — manage the connection.
    if (backend == "gemini" && args.firstOrNull()?.lowercase() in listOf("setup", "config", "models", "reset")) {
        wizard {
            when (args.first().lowercase()) {
                "reset" -> GeminiSetup.reset()
                "models" -> GeminiSetup.models()
                else -> GeminiSetup.run()
            }
        }
        return
    }

    // `airelay copilot setup|login|models|reset` — manage the captured session.
    if (backend == "copilot" && args.firstOrNull()?.lowercase() in COPILOT_SUBCOMMANDS) {
        val sub = args.removeAt(0).lowercase()
        if (args.firstOrNull() in listOf("-h", "--help")) { CopilotSetup.printSetupHelp(); return }
        wizard {
            when (sub) {
                "reset" -> CopilotSetup.reset()
                "models" -> CopilotSetup.models()
                "test" -> CopilotSetup.test()
                "diagnose" -> CopilotSetup.diagnose()
                "login", "relogin", "refresh" -> CopilotSetup.run(relogin = true, options = captureOptions(args))
                else -> CopilotSetup.run(options = captureOptions(args))
            }
        }
        return
    }

    val opts = parseOptions(args)
    // --worktree: a branch of its own, in a worktree the IDE's checkout never sees until merged.
    if (opts.worktree != null) {
        val start = java.io.File(opts.dir ?: System.getProperty("user.dir"))
        val wt = com.chelayel.airelay.cli.Worktree.create(start, opts.worktree!!.ifBlank { null }).getOrElse {
            System.err.println(Ansi.red(it.message ?: "Could not create the worktree.")); exitProcess(1)
        }
        opts.dir = wt.dir.path
        worktreeBranch = wt.branch
        if (!opts.json) {
            println(Ansi.dim((if (wt.existed) "Reusing worktree " else "Created worktree ") + tilde(wt.dir.path) + " on branch " + Ansi.bold(wt.branch)))
            println(Ansi.dim("When done:  git -C ${tilde(wt.repo.path)} merge ${wt.branch}   ·   git -C ${tilde(wt.repo.path)} worktree remove ${tilde(wt.dir.path)}"))
        }
    }
    val workspace = Workspace.of(opts.dir, opts.addDirs)
    val prompt = opts.positional.joinToString(" ").trim()
    val oneShot = prompt.isNotEmpty()
    val config = Config.load()

    // Web access and MCP servers are backend-neutral, so they are resolved once
    // here and handed to whichever agent is built. Claude is the exception: its
    // CLI brings its own web search and reads its own MCP config, and giving it
    // a second set would just duplicate every tool.
    val web = buildWeb(config, opts)
    // GitHub Copilot's CLI likewise has its own tools and MCP config.
    val mcp = if (backend in setOf("claude", "github", "codex", "opencode", "demo")) McpManager.EMPTY else buildMcp(workspace, config)
    // Skills are discovered for every backend so the surfaces can list them;
    // Claude's own CLI also loads them natively, which does no harm twice.
    val skills = Skills.discover(workspace.roots)
    val personas = com.chelayel.airelay.agent.Personas.discover(workspace.roots)

    // The sink exists before the agents because their permission question has
    // to move its status row out of the way before asking.
    val jsonSink = if (opts.json) JsonSink() else null
    val consoleSink = if (opts.json) null else ConsoleSink(width = { Stdin.editor?.width ?: System.getenv("COLUMNS")?.toIntOrNull() ?: 80 })
    val sink: InterruptibleSink = jsonSink ?: consoleSink!!
    val confirm = { name: String, summary: String, detail: String ->
        jsonSink?.confirm(name, summary, detail) ?: consoleSink!!.suspended { confirmOnConsole(name, summary, detail) }
    }

    val agent: Agent = when (backend) {
        "claude" -> buildClaude(workspace, opts)
        "demo" -> DemoAgent(confirm)
        "github", "codex", "opencode" -> com.chelayel.airelay.acp.AcpAgent(workspace, opts.model, PermissionMode.from(opts.permissionMode, PermissionMode.ACCEPT_EDITS), confirm,
            com.chelayel.airelay.acp.AcpProfile.of(backend)!!)
        "copilot" -> buildCopilot(workspace, opts, config, oneShot, mcp, web, confirm) ?: exitProcess(1)
        else -> buildGemini(workspace, opts, config, oneShot, mcp, web, confirm) ?: exitProcess(1)
    }
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { mcp.close() } })
    currentModeLabel = PermissionMode.from(opts.permissionMode, if (backend == "claude") PermissionMode.ACCEPT_EDITS else PermissionMode.ACCEPT_EDITS).id

    // --agent NAME: Claude passes it to its CLI itself; the others get the persona file found here.
    if (backend != "claude") opts.claudeAgent?.let { name ->
        val p = personas.firstOrNull { it.name.equals(name, true) }
        if (p == null) System.err.println(Ansi.yellow("No agent persona named \"$name\" (.claude/agents/NAME.md); continuing without."))
        else agent.usePersona(p)
    }

    // Never leak the Claude subprocess.
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { agent.close() } })

    // The editor goes in after the agents are built: their first-run setup
    // wizards are questions too, but they finish before a message is ever read.
    val editor = if (oneShot || opts.json) null else LineEditor.open()
    Stdin.editor = editor
    if (editor != null) Runtime.getRuntime().addShutdownHook(Thread { editor.close() })

    // Every conversation is recorded so it can be listed and resumed.
    val sessions = com.chelayel.airelay.cli.Sessions(workspace.primary)
    // A Petabytes pet, when there is one, reacts to the turn (cli/Pets).
    val petted = com.chelayel.airelay.cli.Pets.from(config.get("pets"))?.let { com.chelayel.airelay.cli.PetSink(sink, it::tell) } ?: sink
    val recorded = com.chelayel.airelay.cli.RecordingSink(petted, sessions, agent, backend)
    val turns = TurnRunner(agent, recorded)
    // After `idle.minutes` without a turn, whatever costs while idle is let go: the claude
    // process, the Copilot browser (when no other airelay uses it), the MCP servers. The
    // conversation is kept; the next turn brings them back.
    val idleMinutes = config.getInt("idle.minutes", 30)
    if (idleMinutes > 0) Thread({
        while (true) {
            runCatching { Thread.sleep(60_000) }
            turns.ifIdle(idleMinutes * 60_000L) {
                runCatching { agent.idle() }
                runCatching { mcp.idle() }
            }
        }
    }, "airelay-idle").apply { isDaemon = true; start() }
    val onInterrupt = {
        when {
            turns.interrupt() -> {
                // One-shot has no prompt to go back to; don't wait on the unwind.
                if (oneShot) exitProcess(130)
            }
            else -> exitProcess(0)
        }
    }
    if (editor != null) {
        // Through JLine, not sun.misc.Signal: its reader swaps the INT handler
        // for the length of each read and restores the one *it* knows about, so
        // a handler registered behind its back is gone after the first prompt.
        editor.handleInterrupt(onInterrupt)
        editor.onInterrupt = { turns.interrupt() }
    } else {
        try {
            sun.misc.Signal.handle(sun.misc.Signal("INT")) { onInterrupt() }
        } catch (e: Throwable) {
            // Fallback for JVMs without sun.misc.Signal
        }
    }

    // The picker opens on the list the backend reported last time, merged over the
    // built-in one; the live list replaces it once discovery answers.
    val startModels = mergeModels(ModelCache.load(backend), agent.modelInfo(), agent.currentModel())
    if (jsonSink != null) {
        jsonSink.event(
            "ready",
            "backend" to backend, "describe" to agent.describe(), "version" to com.chelayel.airelay.cli.Version.current,
            "workspace" to workspace.roots.map { it.path },
            "mcp" to mcp.configured(),
            "skills" to skills.map { mapOf("name" to it.name, "description" to it.description, "source" to it.source) },
            "model" to agent.currentModel(), "models" to startModels.map { it.id }, "modelInfo" to startModels.map { it.toMap() },
            "agents" to personas.map { mapOf("name" to it.name, "description" to it.description, "source" to it.source) },
            "agent" to agent.currentPersona(),
            "efforts" to agent.efforts(), "effort" to agent.currentEffort(),
        )
        refreshInBackground(agent, backend, jsonSink)
        JsonRepl(agent, jsonSink, turns, skills, sessions, recorded, personas, backend, workspace).run()
        return
    }

    printBanner(agent, workspace, mcp, skills, oneShot)

    if (oneShot) {
        try {
            turns.run(prompt)
        } finally {
            agent.close()
        }
        return
    }
    repl(agent, turns, backend, skills, sessions, personas, workspace)
}

/**
 * After `ready`: ask the backend for its live model list and the account's usage,
 * off the command thread so the first message is never held up by either.
 */
private fun refreshInBackground(agent: Agent, backend: String, sink: JsonSink) {
    sink.onQuota = { ModelCache.saveQuota(backend, it) }
    // The last usage seen, at once; a fresh one replaces it when the backend can say.
    ModelCache.loadQuota(backend)?.let { sink.event("quota", "quota" to it.toMap()) }
    Thread({
        runCatching { agent.quota() }.getOrNull()?.let { sink.quota(it) }
        val live = runCatching { agent.discoverModels() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@Thread
        ModelCache.save(backend, live)
        sink.models(mergeModels(live, emptyList(), agent.currentModel()), agent.currentModel())
        sink.effort(agent)
    }, "airelay-discover").apply { isDaemon = true; start() }
}

/** [primary] (discovered or cached) first, then any built-in ones it lacks; the current model is always offered. */
private fun mergeModels(primary: List<ModelInfo>?, builtIn: List<ModelInfo>, current: String?): List<ModelInfo> {
    val out = LinkedHashMap<String, ModelInfo>()
    for (m in primary.orEmpty() + builtIn) out.putIfAbsent(m.id, m)
    if (current != null && current !in out) out[current] = ModelInfo(current)
    return out.values.toList()
}

// ---- backends ---------------------------------------------------------------

private fun buildClaude(workspace: Workspace, opts: Options): ClaudeAgent {
    // Map the shared permission vocabulary onto the claude CLI's flag values.
    val chosen = PermissionMode.from(opts.permissionMode, PermissionMode.ACCEPT_EDITS)
    return ClaudeAgent(
        workspace = workspace,
        model = opts.model,
        permissionMode = ClaudeAgent.cliMode(chosen),
        agent = opts.claudeAgent,
        disallowedTools = opts.disallow,
        readOnly = chosen == PermissionMode.READ_ONLY,
    )
}

/**
 * Web access for the agent, or null when it is switched off. Unconfigured is not
 * the same as off: `fetchUrl` and `mavenSearch` need no provider at all, so the
 * default is on; `webSearch` simply is not advertised until one is configured.
 */
private fun buildWeb(config: Config, opts: Options): Web? {
    if (opts.noWeb) return null
    val web = Web(config)
    return web.takeIf { it.enabled }
}

/**
 * The configured MCP servers. A malformed config file is reported and then
 * ignored — the user asked for an agent, not for a config validator, and losing
 * MCP is not a reason to refuse to start.
 */
private fun buildMcp(workspace: Workspace, config: Config): McpManager =
    runCatching { McpManager(McpConfig.load(workspace.primary, config)) }
        .getOrElse {
            System.err.println(Ansi.yellow("MCP config ignored: ${it.message}"))
            McpManager.EMPTY
        }

/**
 * `airelay web` — what the agent can reach, proven rather than described. Each
 * tool is actually called once: the useful question is not "is a key set" but
 * "does a request from this machine, through whatever proxy is in the way, come
 * back with an answer".
 */
private fun printWeb() {
    val web = Web(Config.load())
    println()
    println(Ansi.bold("Web access"))
    if (!web.enabled) {
        println(Ansi.yellow("  disabled") + Ansi.dim("  (web.enabled=false)"))
        return
    }

    val unavailable = web.searchUnavailable()
    if (unavailable == null) {
        println("  ${Ansi.dim("search  ")} ${Ansi.cyan(web.provider.id)}")
        web.searchNotice()?.let { println("  ${Ansi.dim("        ")} ${Ansi.yellow(it)}") }
    } else {
        println("  ${Ansi.dim("search  ")} ${Ansi.yellow("unavailable")} ${Ansi.dim(unavailable)}")
    }

    fun probe(label: String, tool: String, args: JsonObject) {
        val out = runCatching { web.execute(tool, args) }.getOrElse {
            println("  ${Ansi.red("✗")} $label ${Ansi.dim(it.message.orEmpty())}"); return
        }
        val error = out.get("error")?.asString
        if (error != null) {
            println("  ${Ansi.red("✗")} $label ${Ansi.dim(error.lineSequence().first().take(120))}")
        } else {
            val first = out.get("result")?.asString.orEmpty().lineSequence()
                .firstOrNull { it.isNotBlank() }.orEmpty().take(90)
            println("  ${Ansi.green("✓")} $label ${Ansi.dim(first)}")
        }
    }

    println()
    probe("fetchUrl   ", "fetchUrl", JsonObject().apply { addProperty("url", "https://example.com") })
    probe("mavenSearch", "mavenSearch", JsonObject().apply { addProperty("artifactId", "spring-boot-starter-web") })
    if (unavailable == null) {
        probe("webSearch  ", "webSearch", JsonObject().apply { addProperty("query", "spring boot 4 migration guide") })
    }
}

/** `airelay mcp [list]` — what MCP servers are configured, and do they start. */
private fun printMcp(args: List<String>) {
    val config = Config.load()
    val root = java.io.File(".").canonicalFile
    val files = McpConfig.files(root, config)
    println()
    if (files.isEmpty()) {
        println(Ansi.yellow("No MCP config found."))
        println(Ansi.dim("Searched: " + McpConfig.candidates(root, config).joinToString(", ") { tilde(it.path) }))
        println(Ansi.dim("Create one in the same \"mcpServers\" shape Claude Desktop and Claude Code use."))
        return
    }
    println(Ansi.bold("MCP servers") + Ansi.dim("  " + files.joinToString(" + ") { tilde(it.path) }))
    val servers = runCatching { McpConfig.load(root, config) }.getOrElse {
        System.err.println(Ansi.red(it.message ?: "Could not read the MCP config."))
        return
    }
    if (servers.isEmpty()) {
        println(Ansi.dim("  (none declared)"))
        return
    }
    // `list` alone reads the file; connecting is what proves a server actually works.
    val probe = args.firstOrNull()?.lowercase() != "list"
    for (s in servers) {
        val state = if (!s.enabled) Ansi.dim("disabled") else Ansi.dim("${s.command} ${s.args.joinToString(" ")}".trim())
        println("  ${Ansi.cyan(s.name)}  $state")
    }
    if (!probe) return
    println()
    val manager = McpManager(servers)
    try {
        val specs = manager.specs()
        manager.lastErrors().forEach { println(Ansi.red("  ✗ $it")) }
        if (specs.isEmpty()) println(Ansi.yellow("  no tools available"))
        else specs.forEach { println("  ${Ansi.green("✓")} ${it.name}") }
    } finally {
        manager.close()
    }
}

private fun buildGemini(
    workspace: Workspace,
    opts: Options,
    config: Config,
    oneShot: Boolean,
    mcp: McpManager,
    web: Web?,
    confirm: (String, String, String) -> PermissionDecision,
): GeminiAgent? {
    val modeOverride = opts.geminiMode?.let { ConnectionMode.from(it) }
    var gcfg = GeminiConfig(config, modeOverride, opts.model)
    gcfg.missingCredentials()?.let { missing ->
        // Not configured. Offer the wizard when we have an interactive terminal.
        if (!oneShot && System.console() != null) {
            println(Ansi.yellow("Gemini isn't configured yet") + Ansi.dim(" (${gcfg.connectionMode.label}: $missing)"))
            if (wizard { com.chelayel.airelay.cli.Prompt.confirm("Run setup now?", default = true) } == true) {
                wizard { GeminiSetup.run() }
                gcfg = GeminiConfig(Config.load(), modeOverride, opts.model)
            }
        }
        gcfg.missingCredentials()?.let { still ->
            System.err.println(Ansi.red("Gemini is not configured for ${gcfg.connectionMode.label}: $still"))
            System.err.println(Ansi.dim("Run `airelay gemini setup`, or set env vars (see docs/cli.md)."))
            return null
        }
    }
    // One-shot runs can't prompt for each tool, so default them to bypass.
    val default = if (oneShot) PermissionMode.BYPASS else PermissionMode.ACCEPT_EDITS
    val permission = PermissionMode.from(opts.permissionMode, default)
    return GeminiAgent(
        workspace = workspace,
        config = gcfg,
        permission = permission,
        askMode = opts.ask,
        mcp = mcp,
        web = web?.takeIf { gcfg.webEnabled },
        confirm = confirm,
    )
}

private fun buildCopilot(
    workspace: Workspace,
    opts: Options,
    config: Config,
    oneShot: Boolean,
    mcp: McpManager,
    web: Web?,
    confirm: (String, String, String) -> PermissionDecision,
): CopilotAgent? {
    var ccfg = CopilotConfig(config, opts.model)
    ccfg.missingCredentials()?.let {
        // Not captured yet. Offer the wizard when we have an interactive terminal.
        if (!oneShot && System.console() != null) {
            println(Ansi.yellow("Copilot isn't set up yet") + Ansi.dim(" ($it)"))
            if (wizard { com.chelayel.airelay.cli.Prompt.confirm("Run setup now?", default = true) } == true) {
                wizard { CopilotSetup.run() }
                ccfg = CopilotConfig(Config.load(), opts.model)
            }
        }
        ccfg.missingCredentials()?.let { still ->
            System.err.println(Ansi.red("Copilot is not set up: $still"))
            System.err.println(Ansi.dim("Run `airelay copilot setup` — it walks you through capturing your session."))
            return null
        }
    }
    if (!opts.model.isNullOrBlank() && !ccfg.canChooseModel) {
        System.err.println(Ansi.yellow("--model is ignored: the captured request has no model field."))
        System.err.println(Ansi.dim("Re-capture after choosing a model in the web picker to enable it."))
    }
    // One-shot runs can't prompt for each tool, so default them to bypass.
    val default = if (oneShot) PermissionMode.BYPASS else PermissionMode.ACCEPT_EDITS
    return CopilotAgent(
        workspace = workspace,
        config = ccfg,
        permission = PermissionMode.from(opts.permissionMode, default),
        askMode = opts.ask,
        mcp = mcp,
        web = web,
        confirm = confirm,
    )
}

/** Said once, not per call, when stdin can no longer answer anything. */
private var explainedNoInput = false

/**
 * Ask the user to approve a tool call at the terminal.
 *
 * The answer must be typed *after* the question. Anything queued beforehand is
 * dropped: a line the user sent before seeing the question is not an answer to
 * it, and treating it as one denied the call with no visible prompt-and-reply
 * at all. An unrecognised answer re-asks rather than denying, so a stray blank
 * paste doesn't decide it either.
 *
 * EOF is the one case that cannot be re-asked; it denies, but says so as a
 * closed input rather than as the user's choice.
 */
private fun confirmOnConsole(name: String, summary: String, detail: String = ""): PermissionDecision {
    if (Stdin.closed) return denyUnasked(name)
    Stdin.drain()
    // What would happen, before the question: the command itself, the edit as before/after.
    if (detail.isNotBlank()) detail.lines().take(30).forEach { l ->
        println(when { l.startsWith("+ ") -> Ansi.green("    $l"); l.startsWith("- ") -> Ansi.red("    $l"); else -> Ansi.dim("    $l") })
    }
    while (true) {
        val question = Ansi.yellow("Allow $name") + (if (summary.isNotBlank()) " ${Ansi.dim(summary)}" else "") +
            "? [y]es / [n]o / [a]lways: "
        val answer = Stdin.readLine(question) ?: return denyUnasked(name)
        when (answer.trim().lowercase()) {
            "y", "yes" -> return PermissionDecision.ALLOW_ONCE
            "a", "always" -> return PermissionDecision.ALLOW_ALWAYS
            "n", "no", "" -> return PermissionDecision.DENY
            else -> println(Ansi.dim("  Answer y, n or a."))
        }
    }
}

/** Deny because there is no input left to ask on, and explain that once. */
private fun denyUnasked(name: String): PermissionDecision {
    if (!explainedNoInput) {
        explainedNoInput = true
        println()
        System.err.println(Ansi.red("Standard input is closed — nothing can answer that question."))
        System.err.println(Ansi.dim(
            "Denying $name, and every later prompt, without asking. Run with " +
                "--permission-mode bypass to skip the questions, or give airelay a terminal.",
        ))
    }
    return PermissionDecision.DENY
}

// ---- REPL -------------------------------------------------------------------

private fun repl(agent: Agent, turns: TurnRunner, backend: String, skills: List<com.chelayel.airelay.agent.Skill>, sessions: com.chelayel.airelay.cli.Sessions, personas: List<com.chelayel.airelay.agent.Persona>, workspace: Workspace) {
    val editor = Stdin.editor
    var exitArmed = false
    while (true) {
        println()
        printStatusLine(agent, backend)
        val line = if (editor != null) {
            when (val input = editor.readMessage(Ansi.green("› "))) {
                is LineEditor.Input.Message -> input.text
                LineEditor.Input.Eof -> break
                is LineEditor.Input.Interrupted -> {
                    // Ctrl-C on a line with text on it means "not that"; only on
                    // an empty one, twice, does it mean "I'm done".
                    if (!input.discarded && exitArmed) break
                    exitArmed = !input.discarded
                    if (exitArmed) print(Ansi.dim("Press Ctrl-C again to exit."))
                    continue
                }
            }
        } else {
            runCatching { Stdin.readLine(Ansi.green("› ")) }.getOrNull() ?: break
        }
        exitArmed = false
        val trimmed = line.trim()
        val command = trimmed.substringBefore(' ')
        val argument = trimmed.substringAfter(' ', "").trim()
        when {
            trimmed.isEmpty() -> continue
            command == "/exit" || command == "/quit" -> break
            command == "/help" -> { printReplHelp(backend); continue }
            command == "/model" -> { switchModel(agent, argument); continue }
            command == "/history" -> { printHistory(sessions); continue }
            command == "/agents" -> {
                if (personas.isEmpty()) println(Ansi.dim("No agent personas found. One is a markdown file in .claude/agents/ (or .gemini/agents, .airelay/agents) in the repo, or ~/.claude/agents."))
                else { println(Ansi.bold("Agents")); for (p in personas) println("  ${if (p.name == agent.currentPersona()) Ansi.green("›") else " "} ${Ansi.cyan(p.name)}  ${Ansi.dim(p.description ?: tilde(p.file.path))}"); println(Ansi.dim("Adopt one: /agent NAME   ·   /agent off")) }
                continue
            }
            command == "/agent" -> {
                if (argument.isEmpty()) { println(Ansi.dim(agent.currentPersona()?.let { "Current agent: $it. /agent off to clear." } ?: "No agent persona in use. /agents lists them.")); continue }
                if (argument.equals("off", true) || argument.equals("none", true)) { println(if (agent.usePersona(null)) Ansi.dim("Persona cleared.") else Ansi.yellow("This backend cannot change persona mid-session.")); continue }
                val p = personas.firstOrNull { it.name.equals(argument, true) }
                if (p == null) { println(Ansi.yellow("No agent persona named \"$argument\". /agents lists them.")); continue }
                println(if (agent.usePersona(p)) Ansi.dim("Now acting as \"${p.name}\"" + (if (backend == "claude") " (from the next turn)." else ".")) else Ansi.yellow("This backend cannot change persona mid-session."))
                continue
            }
            command == "/resume" -> {
                val entry = argument.toIntOrNull()?.let { n -> sessions.list().getOrNull(n - 1) } ?: sessions.find(argument)
                if (argument.isEmpty() || entry == null) { println(Ansi.dim("Usage: /resume N or /resume ID   ·   /history lists them")); continue }
                turns.awaitPrevious()
                resumeSession(agent, sessions, entry, backend)
                continue
            }
            command == "/skills" -> { printSkills(skills); continue }
            command == "/mode" -> {
                if (argument.isEmpty()) { println(Ansi.dim("Usage: /mode ${PermissionMode.CHOICES}   (search = readOnly)")); continue }
                val mode = PermissionMode.parse(argument)
                if (mode == null) { println(Ansi.yellow("Unknown mode \"$argument\". One of: ${PermissionMode.CHOICES.replace(" |", ",")}.")); continue }
                println(if (agent.setPermissionMode(mode).also { if (it) currentModeLabel = mode.id }) Ansi.dim("Permission mode: ${mode.id}.") else Ansi.yellow("This agent cannot change its mode mid-session."))
                continue
            }
            command == "/add-dir" -> {
                val dir = java.io.File(argument.let { if (it.startsWith("~")) System.getProperty("user.home") + it.drop(1) else it })
                when {
                    argument.isEmpty() -> println(Ansi.dim("Usage: /add-dir PATH"))
                    !dir.isDirectory -> println(Ansi.yellow("Not a directory: $argument"))
                    agent.addDir(dir) -> println(Ansi.dim("Added ${tilde(dir.canonicalPath)} to the workspace."))
                    else -> println(Ansi.yellow("This agent cannot widen its workspace mid-session."))
                }
                continue
            }
            command == "/diff" -> {
                val patch = com.chelayel.airelay.agent.Edits.sessionPatch()
                if (patch.isBlank()) { println(Ansi.dim("No changes this session.")); continue }
                if (argument.startsWith("--apply") || argument == "apply") {
                    val msg = argument.removePrefix("--apply").removePrefix("apply").trim().ifBlank { "airelay: changes from this session" }
                    val files = com.chelayel.airelay.agent.Edits.touchedFiles().map { it.path }
                    // The workspace, not the launch directory: with --worktree they differ.
                    val repo = workspace.primary
                    val r = com.chelayel.airelay.cli.Worktree.git(repo, *(listOf("add", "--") + files).toTypedArray())
                        .mapCatching { com.chelayel.airelay.cli.Worktree.git(repo, "commit", "-m", msg, "--", *files.toTypedArray()).getOrThrow() }
                    r.onSuccess { println(Ansi.green("✓ ") + Ansi.dim(it.trim().lines().first())) }.onFailure { println(Ansi.red("git: ${it.message}")) }
                    continue
                }
                for (l in patch.lines()) println(when {
                    l.startsWith("+++") || l.startsWith("---") -> Ansi.bold(l)
                    l.startsWith("+") -> Ansi.green(l); l.startsWith("-") -> Ansi.red(l); l.startsWith("@@") -> Ansi.cyan(l); else -> l
                })
                println(Ansi.dim("/diff --apply [MESSAGE] commits these files with git."))
                continue
            }
            command == "/compact" -> {
                turns.awaitPrevious()
                println(Ansi.dim("Summarizing the conversation…"))
                val said = object : com.chelayel.airelay.cli.Sink {
                    override fun assistantText(text: String) {}
                    override fun info(message: String) = println(Ansi.dim(message))
                    override fun error(message: String) = println(Ansi.yellow(message))
                }
                if (!agent.compact(said)) println(Ansi.dim("Nothing to compact here: ${if (backend == "gemini") "the conversation is too short" else "this agent's CLI compacts its own context"}."))
                continue
            }
            command == "/revert" -> {
                com.chelayel.airelay.agent.Edits.revert(argument.ifBlank { null })
                    .onSuccess { c -> println(Ansi.dim("Reverted ${c.path} (now ${c.id}; /revert ${c.id} puts it back).")) }
                    .onFailure { e -> println(Ansi.yellow(e.message ?: "Could not revert.")) }
                continue
            }
            command == "/image" -> {
                val path = argument.substringBefore(' ')
                val message = argument.substringAfter(' ', "").trim()
                if (path.isEmpty() || message.isEmpty()) { println(Ansi.dim("Usage: /image PATH MESSAGE   ·   png, jpg, gif, webp")); continue }
                val file = java.io.File(path.removePrefix("~").let { if (path.startsWith("~")) System.getProperty("user.home") + it else path })
                val image = if (file.isFile) com.chelayel.airelay.cli.Attachment.fromFile(file) else null
                if (image == null) { println(Ansi.yellow(if (file.isFile) "Not an image type this can send: ${file.name}" else "No such file: $path")); continue }
                turns.run(message, listOf(image))
                continue
            }
            command == "/skill" -> {
                val name = argument.substringBefore(' ')
                val message = argument.substringAfter(' ', "").trim()
                if (name.isEmpty() || message.isEmpty()) { println(Ansi.dim("Usage: /skill NAME MESSAGE   ·   /skills lists them")); continue }
                var missing = false
                val text = Skills.attach(message, listOf(name), skills) { println(Ansi.yellow("No skill named \"$it\".")); missing = true }
                if (missing) continue
                turns.run(text)
                continue
            }
            // Only the backend in use: `/reset` in a Claude session used to fall
            // through to Gemini's and delete credentials that were not in play.
            command == "/reset" -> {
                wizard {
                    when (backend) {
                        "copilot" -> CopilotSetup.reset()
                        "gemini" -> GeminiSetup.reset()
                        else -> println(Ansi.dim("Nothing to reset: $backend keeps no credentials here."))
                    }
                }
                continue
            }
            command == "/setup" -> {
                wizard {
                    when (backend) {
                        "copilot" -> { println(Ansi.dim("Changes apply on next launch.")); CopilotSetup.run() }
                        "gemini" -> { println(Ansi.dim("Changes apply on next launch.")); GeminiSetup.run() }
                        else -> println(Ansi.dim("Nothing to set up: $backend needs no configuration here."))
                    }
                }
                continue
            }
        }
        println()
        turns.run(trimmed)
    }
    turns.close()
    agent.close()
    println(Ansi.dim("\nbye"))
}

/**
 * `/model` — switch models mid-session, the way the Copilot web picker does.
 * Only Copilot can do this live: the Claude subprocess and the Gemini client
 * both bind their model when the session starts.
 */
private fun switchModel(agent: Agent, argument: String) {
    val models = agent.models()
    if (argument.isBlank()) {
        println(Ansi.bold("Models"))
        if (models.isEmpty()) println(Ansi.dim("  this agent offers no choice here"))
        for (m in models) println("  ${if (m == agent.currentModel()) Ansi.green("›") else " "} $m")
        println(Ansi.dim("Switch with /model NAME (any id is accepted; the list is only a shortlist)."))
        return
    }
    val chosen = models.firstOrNull { it.equals(argument, true) } ?: argument
    println(if (agent.useModel(chosen)) Ansi.green("✓ ") + Ansi.dim("now using ${agent.currentModel()}") else Ansi.yellow("This agent cannot switch models mid-session."))
}

/** One dim line above the prompt: what a message goes to, and how tools will run. Changes by /model, /mode, /agent show here. */
private fun printStatusLine(agent: Agent, backend: String) {
    if (!Ansi.enabled) return
    val parts = mutableListOf(backend)
    agent.currentModel()?.let { parts.add(it) }
    currentModeLabel?.let { parts.add(it) }
    agent.currentPersona()?.let { parts.add("as $it") }
    worktreeBranch?.let { parts.add("⎇ $it") }
    println(Ansi.dim(parts.joinToString("  ·  ")))
    com.chelayel.airelay.cli.Version.updateHint?.let { println(Ansi.yellow("↑ $it")) }
}
private var currentModeLabel: String? = null
private var worktreeBranch: String? = null

private fun printHistory(sessions: com.chelayel.airelay.cli.Sessions) {
    val list = sessions.list()
    if (list.isEmpty()) { println(Ansi.dim("No conversations kept for this folder yet.")); return }
    println(Ansi.bold("History") + Ansi.dim("  ${tilde(sessions.dir.path)}"))
    val fmt = java.text.SimpleDateFormat("MMM d HH:mm")
    list.take(20).forEachIndexed { i, e ->
        println("  ${Ansi.cyan("%2d".format(i + 1))}  ${Ansi.dim(fmt.format(java.util.Date(e.updatedAt)))}  ${Ansi.dim(e.backend.padEnd(7))} ${e.title.ifBlank { Ansi.dim("(untitled)") }}")
    }
    println(Ansi.dim("Pick one up: /resume N"))
}

/** Replay the transcript compactly, then hand the conversation back to the agent when it can take it. */
private fun resumeSession(agent: Agent, sessions: com.chelayel.airelay.cli.Sessions, entry: com.chelayel.airelay.cli.Sessions.Entry, backend: String) {
    if (entry.backend != backend) { println(Ansi.yellow("That conversation was with ${entry.backend}; start `airelay ${entry.backend}` to resume it.")); return }
    val transcript = sessions.transcript(entry.id)
    println(Ansi.dim("── ${entry.title} ──"))
    for (e in transcript) when (e.get("type")?.asString) {
        "user" -> println(Ansi.green("› ") + e.get("text").asString.lines().first().take(200))
        "text" -> print(e.get("text").asString)
        "tool_use" -> println(Ansi.magenta("⏺ ") + Ansi.bold(e.get("name").asString) + " " + Ansi.dim(e.get("summary")?.asString.orEmpty()))
        "file_changed" -> println(Ansi.dim("  ± " + e.get("path").asString))
        "stopped" -> println(Ansi.yellow("⏹ interrupted"))
    }
    println(); println(Ansi.dim("── end of transcript ──"))
    val state = sessions.stateFile(entry.id).takeIf { it.isFile }?.let { runCatching { com.google.gson.JsonParser.parseString(it.readText()) }.getOrNull() }
    if (runCatching { agent.resume(entry.id, state) }.getOrElse { println(Ansi.yellow("Could not resume: ${it.message}")); false }) println(Ansi.green("✓ ") + Ansi.dim("resumed; the next message continues this conversation"))
    else println(Ansi.dim("Replayed read-only: $backend keeps its conversation elsewhere, so a new message starts fresh."))
}

// ---- option parsing ---------------------------------------------------------

private class Options {
    var model: String? = null
    var dir: String? = null
    val addDirs = mutableListOf<String>()
    var permissionMode: String? = null
    var ask = false
    var geminiMode: String? = null
    var noWeb = false
    var json = false
    var claudeAgent: String? = null
    var worktree: String? = null
    val disallow = mutableListOf<String>()
    val positional = mutableListOf<String>()
}

private fun parseOptions(args: List<String>): Options {
    val o = Options()
    var i = 0
    fun next(flag: String): String {
        if (i + 1 >= args.size) { System.err.println("Missing value for $flag"); exitProcess(2) }
        return args[++i]
    }
    while (i < args.size) {
        when (val a = args[i]) {
            "--model", "-m" -> o.model = next(a)
            "--dir", "-C" -> o.dir = next(a)
            "--add-dir" -> o.addDirs.add(next(a))
            "--permission-mode" -> o.permissionMode = next(a)
            "--yolo" -> o.permissionMode = "bypass"
            "--read-only", "--search" -> o.permissionMode = "readOnly"
            "--ask" -> o.ask = true
            "--mode" -> o.geminiMode = next(a)
            "--no-web" -> o.noWeb = true
            "--json" -> o.json = true
            "--agent" -> o.claudeAgent = next(a)
            "--worktree" -> o.worktree = ""
            "--disallow" -> o.disallow.add(next(a))
            "--" -> { i++; while (i < args.size) { o.positional.add(args[i]); i++ }; return o }
            else -> if (a.startsWith("--worktree=")) o.worktree = a.removePrefix("--worktree=") else o.positional.add(a)
        }
        i++
    }
    return o
}

// ---- help / banner ----------------------------------------------------------

private fun printSkills(skills: List<com.chelayel.airelay.agent.Skill>) {
    if (skills.isEmpty()) {
        println(Ansi.dim("No skills found. A skill is a SKILL.md in .claude/skills/<name>/ (or .gemini/skills, .airelay/skills) in the repo, or ~/.claude/skills."))
        return
    }
    println(Ansi.bold("Skills"))
    for (s in skills) println("  ${Ansi.cyan(s.name)}  ${Ansi.dim(s.description ?: tilde(s.file.path))}")
    println(Ansi.dim("Attach one: /skill NAME your message"))
}

private fun printBanner(agent: Agent, workspace: Workspace, mcp: McpManager, skills: List<com.chelayel.airelay.agent.Skill>, oneShot: Boolean) {
    val bar = Ansi.cyan("▍")
    val ctx = workspace.roots.joinToString(Ansi.dim(", ")) { tilde(it.path) }
    println()
    println("$bar ${Ansi.bold("AI Relay")} ${Ansi.dim(com.chelayel.airelay.cli.Version.current)}   ${agent.describe()}")
    // Answer arrives on its own thread; the status line above the prompt shows it when it has.
    com.chelayel.airelay.cli.Version.checkInBackground()
    println("$bar ${Ansi.dim("context")}   $ctx")
    // Servers are started on the first turn; naming them here costs nothing and
    // answers "is my MCP config being picked up" before a model is spent on it.
    val servers = mcp.configured()
    if (servers.isNotEmpty()) println("$bar ${Ansi.dim("mcp")}       ${servers.joinToString(Ansi.dim(", "))}")
    val trust = com.chelayel.airelay.cli.Trust.sources
    if (trust.isNotEmpty()) println("$bar ${Ansi.dim("tls")}       ${Ansi.dim("also trusting " + trust.joinToString(", "))}")
    if (skills.isNotEmpty()) println("$bar ${Ansi.dim("skills")}    ${skills.joinToString(Ansi.dim(", ")) { it.name }}  ${Ansi.dim("/skills")}")
    if (!oneShot) println("$bar ${Ansi.dim("commands")}  ${Ansi.dim("/help  /exit   ·   Ctrl+J for a new line   ·   Ctrl-C to stop")}")
    println(Ansi.dim(rule()))
}

/** Collapse the home dir to ~ for tidier paths. */
private fun tilde(path: String): String {
    val home = System.getProperty("user.home") ?: return path
    return if (path == home) "~" else if (path.startsWith("$home/")) "~" + path.removePrefix(home) else path
}

private fun rule(): String {
    val width = (Stdin.editor?.width ?: System.getenv("COLUMNS")?.toIntOrNull())?.coerceIn(20, 100) ?: 52
    return "─".repeat(width)
}

private fun printReplHelp(backend: String) {
    val what = if (backend == "copilot") "Copilot capture" else "Gemini connection"
    val cleared = if (backend == "copilot") "captured Copilot session" else "saved Gemini credentials"
    println(
        """
        ${Ansi.bold("Commands")}
          ${Ansi.cyan("/help")}            show this help
          ${Ansi.cyan("/setup")}           reconfigure the $what
          ${Ansi.cyan("/reset")}           clear the $cleared
          ${Ansi.cyan("/model")} [NAME]    show or switch models
          ${Ansi.cyan("/agents")}, ${Ansi.cyan("/agent")} NAME   personas from .claude/agents (system prompt for gemini/copilot; claude's own agents)
          ${Ansi.cyan("/history")}         conversations kept for this folder
          ${Ansi.cyan("/resume")} N|ID     pick one up again (claude, gemini); copilot's replay read-only
          ${Ansi.cyan("/skills")}          list the skills found ${Ansi.dim("(.claude/skills, .gemini/skills, ~/.claude/skills)")}
          ${Ansi.cyan("/skill")} NAME MSG   send MSG with that skill's instructions attached
          ${Ansi.cyan("/image")} PATH MSG   send MSG with that picture attached ${Ansi.dim("(gemini, claude)")}
          ${Ansi.cyan("/mode")} NAME       switch permission mode: readOnly (or search), ask, acceptEdits, bypass
          ${Ansi.cyan("/add-dir")} PATH    let the agent see another folder from now on
          ${Ansi.cyan("/compact")}         summarize the conversation so far to free the context window (Gemini)
          ${Ansi.cyan("/revert")} [ID]     put a file back as it was before the agent's last (or ID'd) change
          ${Ansi.cyan("/diff")} [--apply]   this session's changes as one patch; --apply commits them
          ${Ansi.cyan("/exit")}, ${Ansi.cyan("/quit")}     leave
        Anything else is sent to the agent as a message.

        ${Ansi.bold("Keys")}
          ${Ansi.cyan("Enter")}            send
          ${Ansi.cyan("Ctrl+J")}           new line ${Ansi.dim("— also Alt/Option+Enter, or end the line with \\")}
          ${Ansi.cyan("Ctrl+Enter")}       new line ${Ansi.dim("— where the terminal reports it (see docs/cli.md)")}
          ${Ansi.cyan("↑ ↓")}              earlier messages     ${Ansi.cyan("Ctrl+R")}  search them
          ${Ansi.cyan("Ctrl+C")}           stop the turn; on an empty prompt, twice to exit
        """.trimIndent(),
    )
}

private fun printUsage() {
    println(
        """
        ${Ansi.bold("AI Relay")} ${Ansi.dim(com.chelayel.airelay.cli.Version.current)} — Gemini (Vertex, Apigee) for GitHub Copilot, and Gemini & Microsoft Copilot as coding agents.

        ${Ansi.bold("Usage")}
          airelay gemini [options] [prompt]
          airelay copilot [options] [prompt]  (Microsoft 365 Copilot, your web session)
          airelay github [options] [prompt]   (GitHub Copilot, through GitHub's Copilot CLI)
          airelay codex [options] [prompt]    (OpenAI Codex, through the Codex CLI and its ChatGPT login)
          airelay opencode [options] [prompt] (OpenCode, with its own providers)
          airelay claude [options] [prompt]   (bonus: drives a local Claude Code)
          airelay --version          print the installed version
          airelay gemini setup       configure the Gemini connection (interactive)
          airelay gemini models      list the models this connection can call
          airelay gemini reset       clear saved Gemini credentials
          airelay copilot setup      capture your signed-in Copilot session (opens a browser)
          airelay copilot setup --browser   drive the Copilot page instead of replaying
          airelay copilot login      re-capture it after the browser session expires
          airelay copilot models     list the models the capture can switch between
          airelay copilot diagnose   find which field of the reply holds the answer
          airelay copilot reset      clear the captured Copilot session
          airelay serve              serve the Gemini connection to GitHub Copilot and other clients
          airelay mcp                list the configured MCP servers and their tools
          airelay mcp list           list them without starting the servers
          airelay demo               try the prompt and the renderer with no model behind them

        With a prompt: run it once and exit. Without: start an interactive session.

        ${Ansi.bold("Common options")}
          -C, --dir PATH          working directory / repo root (default: cwd)
              --add-dir PATH      extra directory the agent may read/search (repeatable)
          -m, --model NAME        model id ${Ansi.dim("(gemini default: ${GeminiConfig.DEFAULT_MODEL})")}
              --permission-mode M  readOnly | ask | acceptEdits | bypass
              --read-only         alias for --permission-mode readOnly: read and search, never edit
              --yolo              alias for --permission-mode bypass
              --ask               read-only Q&A, no tools (gemini, copilot)
              --no-web            no webSearch / fetchUrl this run (gemini, copilot)
              --json              JSON lines on stdin/stdout, for IDE plugins (see docs/protocol.md)

        ${Ansi.bold("gemini options")}
              --mode M            gemini-api | vertex | apigee  (default: gemini-api or AIRELAY_GEMINI_MODE)

        ${Ansi.bold("claude options")}
              --worktree[=NAME]      work on a branch in a git worktree of the repo, not the checkout
          --agent NAME        adopt a persona: claude's own agent by that name; for gemini and
                              copilot a markdown file in .claude/agents/NAME.md (its body is the system prompt)
              --disallow TOOL     disallow a tool (repeatable)

        ${Ansi.bold("copilot setup options")}  ${Ansi.dim("(see `airelay copilot setup --help`)")}
              --browser           drive the page instead of replaying a request
              --url URL           page to open      --attach PORT   use your own browser
              --timeout SECONDS   how long to wait  --file PATH     read a saved cURL instead

        ${Ansi.bold("Connection")}
          claude   → local `claude` CLI, using whatever it is already logged in with.
          gemini   → Gemini API key, Vertex AI (gcloud), or Vertex-via-Apigee.
                     Configure via env vars or ~/.airelay/config.properties (see docs/cli.md).
          copilot  → replays one request captured from your own signed-in Copilot
                     web session (SSO and all), so `-m` picks the same models the
                     site's model picker offers. `airelay copilot setup` opens a
                     browser, you sign in, and it captures the request itself.
        """.trimIndent(),
    )
}
