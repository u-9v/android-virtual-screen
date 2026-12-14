package io.github.lejw0925.virtualscreen.core

import android.content.Context
import io.github.lejw0925.virtualscreen.BuildConfig
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.Function
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined

data class HotfixToolSpec(val name: String, val description: String, val schemaJson: String)
data class HotfixStatus(
    val available: Boolean = false,
    val active: Boolean = false,
    val name: String? = null,
    val description: String? = null,
    val appliedAt: Long = 0,
    val sha256: String? = null,
    val tools: List<String> = emptyList(),
    val hooks: List<String> = emptyList(),
    val error: String? = null,
)

/**
 * A deliberately small JavaScript repair layer. It cannot touch privileged APIs
 * directly; it can add MCP tools, wrap built-in MCP calls, and change bounded
 * runtime policies. Native/Kotlin defects still require a CI build.
 *
 * Scripts are persisted under filesDir/hotfix, applied atomically and guarded by
 * a two-boot crash loop breaker.
 */
class HotfixManager(
    private val context: Context,
    private val log: ActivityLogger = ActivityLogger.NONE,
    private val screenSnapshot: () -> String = { "[]" },
) {
    companion object {
        private const val MAX_SCRIPT_BYTES = 65_536
        private const val INSTRUCTION_LIMIT = 3_000_000
        private const val PREFS = "hotfix"
    }

    private val directory = File(context.filesDir, "hotfix")
    private val currentFile = File(directory, "current.js")
    private val previousFile = File(directory, "previous.js")
    private val metaFile = File(directory, "meta.json")
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()
    private var loaded: Loaded? = null
    private val mutableStatus = MutableStateFlow(HotfixStatus())
    val status: StateFlow<HotfixStatus> = mutableStatus.asStateFlow()

    private class Loaded(
        val scope: Scriptable,
        val source: String,
        val tools: LinkedHashMap<String, HotfixTool>,
        val hooks: MutableMap<String, Function>,
    )

    class HotfixTool(val spec: HotfixToolSpec, val handler: Function)

    private inner class GuardedFactory : ContextFactory() {
        override fun makeContext(): RhinoContext = object : RhinoContext() {
            override fun observeInstructionCount(instructionCount: Int) {
                used += instructionCount
                if (used > INSTRUCTION_LIMIT) throw EvaluatorException("HOTFIX_INSTRUCTION_LIMIT")
            }
        }
    }

    private val factory = GuardedFactory()
    private var used = 0L
    @Volatile private var runtimeError: String? = null

    /**
     * Functions are bound as native Rhino objects instead of wrapping a Kotlin object.
     * This avoids Android's missing java.beans introspection on every ABI/ROM.
     */
    private fun bindHost(cx: RhinoContext, scope: Scriptable, tools: MutableMap<String, HotfixTool>, hooks: MutableMap<String, Function>): Scriptable {
        val avs = cx.newObject(scope)
        fun put(name: String, arity: Int, body: (Array<Any?>) -> Any?) {
            val function = object : BaseFunction() {
                override fun getFunctionName(): String = name
                override fun getArity(): Int = arity
                override fun call(cx: RhinoContext, scope: Scriptable, thisObj: Scriptable, args: Array<Any?>): Any? = body(args)
            }
            ScriptableObject.putProperty(avs, name, function)
        }
        put("log", 1) { args ->
            log.runtime("hotfix", "script_log", RhinoContext.toString(args.getOrNull(0)).take(500))
            Undefined.instance
        }
        put("version", 0) { BuildConfig.VERSION_NAME }
        put("screens", 0) { runCatching { screenSnapshot() }.getOrDefault("[]") }
        put("setPolicy", 2) { args ->
            RuntimePolicies.set(RhinoContext.toString(args.getOrNull(0)), RhinoContext.toNumber(args.getOrNull(1)).toLong())
        }
        put("registerTool", 4) { args ->
            val name = RhinoContext.toString(args.getOrNull(0)).trim().lowercase()
            require(name.matches(Regex("[a-z][a-z0-9_]{1,63}"))) { "INVALID_HOTFIX_TOOL_NAME" }
            val schemaJson = RhinoContext.toString(args.getOrNull(2))
            require(schemaJson.toByteArray().size <= 16_384) { "HOTFIX_SCHEMA_TOO_LARGE" }
            JSONObject(schemaJson)
            val handler = args.getOrNull(3) as? Function ?: error("HOTFIX_HANDLER_REQUIRED")
            tools[name] = HotfixTool(HotfixToolSpec(name, RhinoContext.toString(args.getOrNull(1)).take(500), schemaJson), handler)
            Undefined.instance
        }
        put("hook", 2) { args ->
            val name = RhinoContext.toString(args.getOrNull(0))
            require(name in setOf("before_tool", "after_tool")) { "UNKNOWN_HOTFIX_HOOK" }
            hooks[name] = args.getOrNull(1) as? Function ?: error("HOTFIX_HANDLER_REQUIRED")
            Undefined.instance
        }
        put("storageGet", 1) { args -> prefs.getString("kv_" + RhinoContext.toString(args.getOrNull(0)).take(80), null) }
        put("storageSet", 2) { args ->
            prefs.edit().putString("kv_" + RhinoContext.toString(args.getOrNull(0)).take(80),
                RhinoContext.toString(args.getOrNull(1)).take(8_192)).apply()
            Undefined.instance
        }
        ScriptableObject.putProperty(scope, "avs", avs)
        return avs
    }

    fun initialize() {
        synchronized(lock) {
            runCatching {
                directory.mkdirs()
                val attempts = prefs.getInt("boot_attempts", 0)
                if (attempts >= 2) {
                    quarantine("HOTFIX_BOOT_LOOP")
                    return@synchronized
                }
                if (!currentFile.isFile) {
                    mutableStatus.value = HotfixStatus(available = runtimeAvailable(), error = runtimeError)
                    return@synchronized
                }
                prefs.edit().putInt("boot_attempts", attempts + 1).apply()
                val source = currentFile.readText()
                val next = load(source)
                loaded = next
                mutableStatus.value = statusFor(next, null)
                log.runtime("hotfix", "loaded", "tools=${next.tools.keys.joinToString(",")}")
            }.onFailure { failure ->
                quarantine(failure.message ?: "HOTFIX_LOAD_FAILED")
            }
        }
    }

    fun markBootSuccessful() {
        prefs.edit().putInt("boot_attempts", 0).apply()
    }

    fun tools(): List<HotfixToolSpec> = synchronized(lock) {
        loaded?.tools?.values?.map { it.spec } ?: emptyList()
    }

    fun isCustomTool(name: String): Boolean = synchronized(lock) { loaded?.tools?.containsKey(name) == true }

    fun callCustom(name: String, args: JSONObject): OperationEnvelope? = synchronized(lock) {
        val runtime = loaded ?: return null
        val tool = runtime.tools[name] ?: return null
        runScript("tool:$name") { cx ->
            val value = tool.handler.call(cx, runtime.scope, runtime.scope, arrayOf(args.toString()))
            parseEnvelope(RhinoContext.toString(value))
        }.getOrElse { failure ->
            log.runtime("hotfix", "tool_failed", "$name: ${failure.message}")
            OperationEnvelope(false, "HOTFIX_TOOL_FAILED", values = mapOf("message" to (failure.message ?: "").take(300)))
        }
    }

    /** A before hook may return {handled:true, ok, code, values} to replace the built-in call. */
    fun beforeTool(name: String, args: JSONObject): OperationEnvelope? = synchronized(lock) {
        val runtime = loaded ?: return null
        val hook = runtime.hooks["before_tool"] ?: return null
        if (name in hotfixAdminTools) return null
        runScript("before:$name") { cx ->
            val value = hook.call(cx, runtime.scope, runtime.scope, arrayOf(name, args.toString()))
            val text = RhinoContext.toString(value).trim()
            if (text.isEmpty() || text == "null" || text == "undefined") return@runScript null
            val json = JSONObject(text)
            if (!json.optBoolean("handled", false)) null else parseEnvelope(json.toString())
        }.getOrElse { failure ->
            log.runtime("hotfix", "before_failed", "$name: ${failure.message}")
            null
        }
    }

    /** An after hook receives the original result and may return a replacement envelope. */
    fun afterTool(name: String, args: JSONObject, result: OperationEnvelope): OperationEnvelope = synchronized(lock) {
        val runtime = loaded ?: return result
        val hook = runtime.hooks["after_tool"] ?: return result
        if (name in hotfixAdminTools) return result
        runScript("after:$name") { cx ->
            val payload = JSONObject().put("ok", result.ok).put("code", result.code ?: JSONObject.NULL)
                .put("values", JSONObject.wrap(result.values.filterKeys { it != "frame" }))
            val value = hook.call(cx, runtime.scope, runtime.scope, arrayOf(name, args.toString(), payload.toString()))
            val text = RhinoContext.toString(value).trim()
            if (text.isEmpty() || text == "null" || text == "undefined") result else parseEnvelope(text)
        }.getOrElse { failure ->
            log.runtime("hotfix", "after_failed", "$name: ${failure.message}")
            result
        }
    }

    fun apply(script: String, name: String?, description: String?, dryRun: Boolean): Result<HotfixStatus> = synchronized(lock) {
        runCatching {
            require(script.toByteArray().size in 1..MAX_SCRIPT_BYTES) { "HOTFIX_SCRIPT_SIZE" }
            directory.mkdirs()
            val next = load(script)
            if (!dryRun) {
                if (currentFile.isFile) currentFile.copyTo(previousFile, overwrite = true)
                val temp = File(directory, "next.js").apply { writeText(script) }
                require(temp.renameTo(currentFile)) { "HOTFIX_WRITE_FAILED" }
                metaFile.writeText(JSONObject().put("name", name.orEmpty()).put("description", description.orEmpty())
                    .put("appliedAt", System.currentTimeMillis()).put("sha256", sha256(script))
                    .put("tools", JSONArray(next.tools.keys.toList())).toString())
                loaded = next
                prefs.edit().putInt("boot_attempts", 1).apply()
                mutableStatus.value = statusFor(next, null)
                log.runtime("hotfix", "applied", "tools=${next.tools.keys.joinToString(",")}")
            }
            statusFor(next, null).copy(active = !dryRun && loaded === next)
        }
    }

    fun rollback(): Result<HotfixStatus> = synchronized(lock) {
        runCatching {
            if (previousFile.isFile) {
                previousFile.copyTo(currentFile, overwrite = true)
                val next = load(currentFile.readText())
                loaded = next
                mutableStatus.value = statusFor(next, null)
                log.runtime("hotfix", "rolled_back")
                statusFor(next, null)
            } else {
                disableLocked()
            }
        }
    }

    fun disable(): HotfixStatus = synchronized(lock) { disableLocked() }

    private fun disableLocked(): HotfixStatus {
        runCatching { if (currentFile.isFile) currentFile.copyTo(File(directory, "disabled.js"), overwrite = true) }
        runCatching { currentFile.delete() }
        runCatching { previousFile.delete() }
        loaded = null
        mutableStatus.value = HotfixStatus(available = runtimeAvailable())
        log.runtime("hotfix", "disabled")
        return mutableStatus.value
    }

    private fun quarantine(error: String) {
        runCatching { if (currentFile.isFile) currentFile.copyTo(File(directory, "failed.js"), overwrite = true) }
        runCatching { currentFile.delete() }
        loaded = null
        mutableStatus.value = HotfixStatus(available = runtimeAvailable(), error = error)
        log.runtime("hotfix", "quarantined", error)
    }

    fun statusMap(): Map<String, Any?> = mutableStatus.value.let {
        mapOf("available" to it.available, "active" to it.active, "name" to it.name,
            "description" to it.description, "applied_at" to it.appliedAt, "sha256" to it.sha256,
            "tools" to it.tools, "hooks" to it.hooks, "error" to it.error)
    }

    private fun statusFor(runtime: Loaded, error: String?): HotfixStatus {
        val meta = runCatching { JSONObject(metaFile.readText()) }.getOrNull()
        return HotfixStatus(
            available = runtimeAvailable(), active = true,
            name = meta?.optString("name")?.takeIf { it.isNotBlank() },
            description = meta?.optString("description")?.takeIf { it.isNotBlank() },
            appliedAt = meta?.optLong("appliedAt", 0) ?: 0,
            sha256 = sha256(runtime.source),
            tools = runtime.tools.keys.toList(),
            hooks = runtime.hooks.keys.toList(),
            error = error,
        )
    }

    private fun load(source: String): Loaded {
        val tools = LinkedHashMap<String, HotfixTool>()
        val hooks = mutableMapOf<String, Function>()
        val cx = factory.enterContext()
        try {
            cx.optimizationLevel = -1
            cx.instructionObserverThreshold = 20_000
            used = 0
            val scope = cx.initStandardObjects()
            bindHost(cx, scope, tools, hooks)
            cx.evaluateString(scope, source, "hotfix.js", 1, null)
            val onLoad = ScriptableObject.getProperty(scope, "onLoad")
            if (onLoad is Function) onLoad.call(cx, scope, scope, emptyArray())
            return Loaded(scope, source, tools, hooks)
        } finally {
            RhinoContext.exit()
        }
    }

    private fun <T> runScript(label: String, block: (RhinoContext) -> T): Result<T> = runCatching {
        val cx = factory.enterContext()
        try {
            cx.optimizationLevel = -1
            cx.instructionObserverThreshold = 20_000
            used = 0
            block(cx)
        } finally {
            RhinoContext.exit()
        }
    }.onFailure { if (it.message != "HOTFIX_INSTRUCTION_LIMIT") log.runtime("hotfix", "script_error", "$label: ${it.message}") }

    private fun parseEnvelope(raw: String?): OperationEnvelope {
        if (raw.isNullOrBlank()) return OperationEnvelope.failure("HOTFIX_EMPTY_RESULT")
        val json = JSONObject(raw)
        val values = json.optJSONObject("values")?.let { objectToMap(it) } ?: emptyMap()
        return OperationEnvelope(json.optBoolean("ok", true), json.optString("code").takeIf { it.isNotBlank() && it != "null" }, values = values)
    }

    private fun objectToMap(json: JSONObject): Map<String, Any?> = json.keys().asSequence().associateWith { key ->
        when (val value = json.opt(key)) {
            is JSONObject -> objectToMap(value)
            is JSONArray -> List(value.length()) { index -> value.opt(index) }
            JSONObject.NULL -> null
            else -> value
        }
    }

    private fun runtimeAvailable(): Boolean = runCatching {
        Class.forName("org.mozilla.javascript.Context")
        true
    }.onFailure { runtimeError = it.toString().take(300) }.getOrDefault(false)

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private val hotfixAdminTools = setOf("apply_hotfix", "rollback_hotfix", "get_hotfix_status", "read_logs", "get_runtime_diagnostics")
}
