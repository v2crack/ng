package com.v2ray.ang.handler

import com.google.gson.JsonParser
import com.v2ray.ang.util.JsonUtil
import java.util.UUID

/** Arguments are passed as argv, never interpreted by a shell. */
object ByeDpiArguments {
    // --ip/--port stay listed so that an abbreviation like --por is still caught by the prefix
    // check; their exact spellings are removed by dropListenerOptions before this list is applied.
    private val reserved = setOf("--ip", "--port", "--daemon", "--pidfile", "--protect-path", "--transparent", "--listen-unix", "--no-udp", "--http-connect", "--connect-to", "--cache-dump", "--cache-file", "--cache-merge")
    private val listenerOptions = setOf("-i", "--ip", "-p", "--port")
    private val reservedShort = setOf('i', 'p', 'P', 'D', 'E', 'w', 'U', 'G', 'C', 'y')
    /**
     * Short options whose value is attached to the same token.
     *
     * Only these can start a cluster: anything after them is an argument, not more flags.
     */
    private val argTakingShort = setOf(
        'i', 'p', 'I', 'b', 'c', 'x', 'g', 'A', 'L', 'u', 'T', 'B', 'y', 'K', 'H', 'j', 'V', 'R',
        's', 'd', 'o', 'q', 'f', 'n', 't', 'O', 'l', 'Q', 'e', 'M', 'r', 'm', 'a', 'W', 'P', 'C', '#', '/'
    )
    /** ByeByeDPI commands are often pasted with the binary name; this app launches it itself. */
    private val executables = setOf("ciadpi", "ciadpi.exe", "byedpi", "byedpi.exe")
    /** Placeholder ByeByeDPI substitutes with the site being tested. */
    const val SNI_PLACEHOLDER = "{sni}"
    /**
     * Decoy name used when a strategy carries [SNI_PLACEHOLDER] but no single site is under test.
     *
     * Upstream has no per-connection templating, so a real connection cannot know which name to
     * put in the fake packet. A plausible host is used instead of the literal placeholder, which
     * would be an obviously bogus name in the decoy.
     */
    const val DEFAULT_SNI = "www.iana.org"

    /**
     * Replaces the SNI placeholder; [host] is the site under test, or null for a real connection.
     *
     * The placeholder is replaced wherever it appears, not only as a whole token: getopt accepts
     * `-n{sni}` and `--fake-sni={sni}` just as readily as `-n {sni}`, and a literal `{sni}` left in
     * a fake ClientHello would be an obviously bogus decoy name.
     */
    fun substituteSni(args: List<String>, host: String?): List<String> =
        args.map { arg ->
            if (SNI_PLACEHOLDER !in arg) return@map arg
            val replaced = arg.replace(SNI_PLACEHOLDER, host ?: DEFAULT_SNI)
            // getopt hands `-n=name` over as the value `=name` for a short option, so the equals
            // sign would end up inside the fake SNI. Long options are unaffected: there the sign is
            // the separator and never reaches the value.
            dropShortOptionEquals(replaced)
        }

    /**
     * Removes the stray equals sign getopt keeps for short options written as `-n=value`.
     *
     * Only a single-dash token is affected, and only when the sign directly follows the option
     * letter. `--fake-sni=value` is a long option and is left untouched.
     */
    private fun dropShortOptionEquals(token: String): String {
        if (!token.startsWith("-") || token.startsWith("--") || token.length < 3) return token
        return if (token[2] == '=') token.substring(0, 2) + token.substring(3) else token
    }

    // The closing brace is escaped on purpose: Android's ICU regex rejects a bare "}" here, while
    // the JVM pattern compiler used by unit tests accepts it. Without the escape the class fails to
    // initialise on device.
    private val listPlaceholder = Regex("""\{list:([^}]+)\}""")

    /**
     * Canonical form of a list name.
     *
     * ByeByeDPI ships a list whose id is `türkiye`, while the file here cannot carry the umlaut in
     * a stable way across build tooling. Folding diacritics makes both spellings resolve to the
     * same list instead of leaving the pasted command pointing at nothing.
     */
    private fun normalizeListName(name: String): String =
        java.text.Normalizer.normalize(name.trim().lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")

    /** Names of the domain lists bundled with the app, for validation and for the editor. */
    fun bundledLists(context: android.content.Context): List<String> = try {
        context.assets.list(LIST_DIR)?.map { it.removeSuffix(".sites") }?.sorted().orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    /** First list name in [args] that the app does not bundle, or null when every name resolves. */
    fun unknownLists(context: android.content.Context, args: List<String>): String? {
        val available = bundledLists(context).map { normalizeListName(it) }.toSet()
        return args.asSequence()
            .flatMap { listPlaceholder.findAll(it) }
            .map { it.groupValues[1] }
            .firstOrNull { normalizeListName(it) !in available }
    }

    /**
     * Expands `{list:name}` into the domains of a bundled list.
     *
     * Upstream's `-H` takes either a file name or an inline `:domains` string, and the expansion
     * happens before argv is built, exactly as ByeByeDPI does it. An unknown list is a hard error
     * rather than a silent empty expansion, because an empty host list would change what the
     * strategy applies to instead of merely failing.
     */
    fun expandLists(context: android.content.Context, args: List<String>): List<String> =
        expandLists(args) { name -> loadList(context, name) }

    /**
     * Pure expansion over a name resolver, so the shape of the result is unit-testable.
     *
     * [resolve] returns the domains of a list, or an empty list when the name is unknown.
     */
    internal fun expandLists(args: List<String>, resolve: (String) -> List<String>): List<String> =
        args.map { arg ->
            val matches = listPlaceholder.findAll(arg).toList()
            if (matches.isEmpty()) return@map arg
            var expanded = arg
            matches.forEach { match ->
                val domains = resolve(match.groupValues[1])
                require(domains.isNotEmpty()) { "unknown_list:${match.groupValues[1]}" }
                expanded = expanded.replace(match.value, domains.joinToString(" "))
            }
            // A lone placeholder is the ByeByeDPI spelling: the option it follows takes the inline
            // form, so the colon must be added or upstream would read a file name.
            if (matches.size == 1 && arg == matches.single().value) ":$expanded"
            else inlineHostString(expanded)
        }

    /**
     * Makes sure an expanded `-H` value starts with the colon that marks an inline host string.
     *
     * Upstream treats anything else as a file name, and a name containing spaces cannot exist, so
     * a placeholder glued straight to the option would otherwise produce a strategy that never
     * starts. getopt hands over `-H=x` as the value `=x`, and no spelling of that form can yield an
     * inline string, so the equals sign is dropped and the colon form is used instead.
     */
    private fun inlineHostString(expanded: String): String {
        if (expanded.startsWith("--hosts=")) {
            val value = expanded.substring(8)
            return if (value.startsWith(":")) expanded else "--hosts=:$value"
        }
        if (expanded.startsWith("-H") && expanded.length > 2) {
            val rest = expanded.substring(2)
            if (rest.startsWith(":")) return expanded
            if (rest.startsWith("=")) return "-H:" + rest.substring(1)
            return "-H:" + rest
        }
        return expanded
    }

    /** Domain names from a list file, dropping blanks and anything that is not a single token. */
    internal fun parseDomains(text: String): List<String> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.none { c -> c.isWhitespace() } }
        .toList()

    private fun loadList(context: android.content.Context, name: String): List<String> {
        // The name reaches the asset loader, so it must not be able to escape the list directory.
        // Folding diacritics first keeps that guarantee: the folded form is ASCII-only by nature.
        val safe = normalizeListName(name)
        if (safe.isEmpty() || !safe.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return emptyList()
        return try {
            context.assets.open("$LIST_DIR/$safe.sites").bufferedReader().use { parseDomains(it.readText()) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private const val LIST_DIR = "byedpi-lists"

    fun parse(input: String): List<String> {
        require(input.length <= 8192) { "too_long" }
        // Line breaks and tabs make pasted multi-line strategies usable as argv separators.
        // Other control characters are never valid command-line input.
        require(input.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) { "control" }
        val tokens = mutableListOf<String>()
        val token = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var started = false
        for (ch in input) {
            if (escaped) { token.append(ch); escaped = false; started = true; continue }
            if (ch == '\\' && quote != '\'') { escaped = true; started = true; continue }
            if (quote != null) {
                if (ch == quote) quote = null else token.append(ch)
                started = true
            } else when {
                ch == '\'' || ch == '"' -> { quote = ch; started = true }
                ch.isWhitespace() -> if (started) { tokens.add(token.toString()); token.setLength(0); started = false }
                else -> { token.append(ch); started = true }
            }
        }
        require(!escaped && quote == null) { "unclosed_quote" }
        if (started) tokens.add(token.toString())
        if (tokens.isNotEmpty() && tokens.first().substringAfterLast('/').lowercase() in executables) tokens.removeAt(0)
        val result = dropListenerOptions(tokens)
        require(result.isNotEmpty() && result.none { it.isEmpty() }) { "empty" }
        require(result.size <= 256) { "too_many" }
        result.forEach { arg ->
            // A list placeholder is expanded at launch time; only its shape is checked here, so a
            // typo is reported while editing rather than silently changing what the strategy hits.
            listPlaceholder.findAll(arg).forEach { match ->
                val name = normalizeListName(match.groupValues[1])
                require(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                    "bad_list:${match.groupValues[1]}"
                }
            }
            val option = arg.substringBefore('=')
            // getopt_long accepts unique prefixes, so --por can mean --port.
            require(option !in reserved && !(option.startsWith("--") && option.length > 2 &&
                reserved.any { it.startsWith(option) })) { "reserved:$option" }
            // Reject short option clusters that hide a service-owned switch. getopt consumes the
            // rest of the token as the value once it meets an option that takes an argument, so the
            // scan stops there: -H:{list:youtube} is one option, while -UE is two.
            if (arg.startsWith("-") && !arg.startsWith("--") && arg.length > 1) {
                for (c in arg.drop(1)) {
                    require(c !in reservedShort) { "reserved:$arg" }
                    if (c in argTakingShort) break
                }
            }
        }
        return result
    }

    /**
     * Removes a listener address the strategy tried to set.
     *
     * The service owns `--ip`/`--port` and always binds loopback, so a pasted ByeByeDPI command
     * that carries its own address stays usable instead of being rejected as a whole. Dropping is
     * strictly safer than honouring it: nothing a strategy says can move the listener off loopback.
     */
    private fun dropListenerOptions(tokens: List<String>): List<String> {
        val result = mutableListOf<String>()
        var index = 0
        while (index < tokens.size) {
            val token = tokens[index]
            val name = token.substringBefore('=')
            val next = tokens.getOrNull(index + 1)
            // getopt also accepts the attached form (-i127.0.0.1, -p1080), which is what
            // ByeByeDPI's own settings screen generates, so both spellings are removed here.
            val attached = token.length > 2 && token.substring(0, 2) in listenerOptions
            when {
                attached -> index += 1
                name in listenerOptions && token == name && next != null && !next.startsWith("-") -> index += 2
                name in listenerOptions -> index += 1
                else -> { result.add(token); index += 1 }
            }
        }
        return result
    }

    /** Round-trip argv through the editor without invoking a shell. */
    fun format(args: List<String>): String = args.joinToString(" ") { arg ->
        "'" + arg.replace("'", "'\\''") + "'"
    }
}

data class ByeDpiStrategy(val id: String, val name: String, val arguments: List<String>)

/** One versioned value keeps selection and list consistent on each MMKV write. */
object ByeDpiStrategyStore {
    private const val KEY = "byedpi.strategies.v1"
    private data class State(val version: Int = 1, val selectedId: String? = null, val strategies: List<ByeDpiStrategy> = emptyList())

    private fun read(): State {
        val raw = MmkvManager.decodeSettingsString(KEY) ?: return State()
        try {
            val root = JsonParser.parseString(raw).asJsonObject
            require(root.get("version").asInt == 1)
            val selected = root.get("selectedId")?.takeUnless { it.isJsonNull }?.asString
            val ids = mutableSetOf<String>()
            val strategies = root.getAsJsonArray("strategies").map { item ->
                val obj = item.asJsonObject
                val id = obj.get("id").asString
                val name = obj.get("name").asString
                val args = obj.getAsJsonArray("arguments").map { it.asString }
                require(id.isNotBlank() && ids.add(id) && name.isNotBlank() && name.length <= 128)
                require(ByeDpiArguments.parse(ByeDpiArguments.format(args)) == args)
                ByeDpiStrategy(id, name, args)
            }
            require(selected == null || strategies.any { it.id == selected })
            return State(selectedId = selected, strategies = strategies)
        } catch (e: Exception) {
            throw IllegalStateException("Invalid ByeDPI strategy storage; refusing to overwrite", e)
        }
    }

    private fun write(state: State) {
        check(MmkvManager.encodeSettings(KEY, JsonUtil.toJson(state))) { "Failed to save ByeDPI strategies" }
    }

    fun list(): List<ByeDpiStrategy> = read().strategies
    fun selectedId(): String? = read().selectedId
    fun selected(): ByeDpiStrategy? = read().let { state -> state.strategies.firstOrNull { it.id == state.selectedId } }
    fun newId(): String = UUID.randomUUID().toString()
    @Synchronized fun save(strategy: ByeDpiStrategy) {
        require(strategy.id.isNotBlank() && strategy.name.isNotBlank() && strategy.name.length <= 128)
        require(ByeDpiArguments.parse(ByeDpiArguments.format(strategy.arguments)) == strategy.arguments)
        val state = read()
        val existing = state.strategies.indexOfFirst { it.id == strategy.id }
        val strategies = state.strategies.toMutableList()
        if (existing < 0) strategies.add(strategy) else strategies[existing] = strategy
        write(state.copy(strategies = strategies))
    }
    @Synchronized fun select(id: String) {
        val state = read()
        require(state.strategies.any { it.id == id })
        write(state.copy(selectedId = id))
    }
    @Synchronized fun delete(id: String) {
        val state = read()
        write(state.copy(selectedId = state.selectedId.takeUnless { it == id }, strategies = state.strategies.filterNot { it.id == id }))
    }

    /**
     * Moves a strategy to another position, for drag-and-drop reordering.
     *
     * The list order is the order the user sees and the order a probe run follows, so the move is
     * persisted rather than kept in the adapter: a reorder must survive leaving the screen.
     */
    @Synchronized fun move(from: Int, to: Int) {
        val state = read()
        if (from == to) return
        if (from !in state.strategies.indices || to !in state.strategies.indices) return
        val strategies = state.strategies.toMutableList()
        strategies.add(to, strategies.removeAt(from))
        write(state.copy(strategies = strategies))
    }

    /** Number of saved strategies, for the tab title. */
    fun count(): Int = list().size

    /**
     * Next free numeric name, used when the user does not type one.
     *
     * Names are a plain running number ("1", "2", ...) so a strategy saved without a name is still
     * identifiable in the list; the lowest free number is reused instead of growing forever after
     * deletions.
     */
    fun nextName(): String {
        val used = list().mapNotNull { it.name.trim().toIntOrNull() }.toSet()
        var candidate = 1
        while (candidate in used) candidate++
        return candidate.toString()
    }
}
