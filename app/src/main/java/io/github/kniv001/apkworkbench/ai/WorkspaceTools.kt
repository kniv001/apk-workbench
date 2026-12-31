package io.github.kniv001.apkworkbench.ai

import org.json.JSONArray
import org.json.JSONObject

/** A single bounded batch of function calls, assembled from interleaved SSE deltas. */
internal class WorkspaceTools {
    private class Call {
        var id: String? = null
        val name = StringBuilder()
        val args = StringBuilder()
    }

    private val calls = sortedMapOf<Int, Call>()
    val count get() = calls.size

    fun append(rows: JSONArray) {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val index = row.opt("index") as? Int ?: throw GoDenied()
            if (index !in 0..3 || row.optString("type", "function") != "function") throw GoDenied()
            val call = calls.getOrPut(index) { Call() }
            val id = row.opt("id") as? String
            if (id != null) {
                if (id.length !in 1..160 || call.id != null && call.id != id) throw GoDenied()
                call.id = id
            }
            val fn = row.optJSONObject("function") ?: continue
            (fn.opt("name") as? String)?.let(call.name::append)
            (fn.opt("arguments") as? String)?.let(call.args::append)
            if (call.name.length > 64 || call.args.length > 6144) throw GoDenied()
        }
    }

    fun results(messages: JSONArray, context: WorkspaceContext, cancelled: () -> Boolean) {
        val batch = JSONArray()
        val ids = mutableSetOf<String>()
        for ((i, call) in calls) {
            val id = call.id ?: throw GoDenied()
            if (i != batch.length() || !ids.add(id) || call.name.isBlank()) throw GoDenied()
            batch.put(JSONObject().put("id", id).put("type", "function").put("function",
                JSONObject().put("name", call.name.toString()).put("arguments", call.args.toString())))
        }
        messages.put(JSONObject().put("role", "assistant").put("tool_calls", batch).put("content", JSONObject.NULL))
        for (call in calls.values) {
            if (cancelled()) throw GoDenied()
            val arguments = call.args.toString()
            // All arguments are scalars. Reject recursive JSON before invoking the Android parser.
            if (arguments.count { it == '{' || it == '[' } > 12) throw GoDenied()
            val result = context.call(call.name.toString(), JSONObject(arguments), cancelled)
            messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result.toString()))
        }
    }

    companion object {
        fun schema(files: Boolean, dex: Boolean = false, so: Boolean = false, jni: Boolean = false): JSONArray {
            val tools = JSONArray()
            fun add(name: String, description: String, required: String? = null, vararg params: String) {
                val properties = JSONObject()
                for (param in params) {
                    val integer = param == "offset" || param == "length" || param == "class_index" || param == "file_index" || param == "resolve_id" || param == "usages_id"
                    properties.put(param, JSONObject().put("type", if (integer) "integer" else "string"))
                }
                val schema = JSONObject().put("type", "object").put("properties", properties)
                    .put("additionalProperties", false)
                if (required != null) schema.put("required", JSONArray().put(required))
                val fn = JSONObject().put("name", name).put("description", description).put("parameters", schema)
                tools.put(JSONObject().put("type", "function").put("function", fn))
            }
            add("get_project_structure", "Summarize this workspace, groups, references and top-level entries.")
            add("list_directory", "List direct children of ./ or a relative path. Continue with next_offset.",
                null, "path", "offset")
            add("search_files", "Find paths containing query (case insensitive). Continue with next_offset.",
                "query", "query", "offset")
            if (files) add("read_file", "Read a relative file path. Byte offset from 0 and length 1..1536. UTF-8 or hex.",
                "path", "path", "offset", "length")
            if (files) add("inspect_objects",
                "Search the committed static object graph by address or substring. Modes: search, changes, outgoing, incoming, impact, closure. Impact follows reverse uses and owners across segments. Closure follows dependencies forward. Each includes direct and indirect counts and a shortest hop via a nearer object. Counts cover scanned static evidence only. For edges use a unique query, e.g. base:xml/AndroidManifest.xml. Optional path disambiguates definitions and expands deferred large files. Individual variants have a base:variant/ address. Continue using cursor=next_cursor with the same arguments, even on empty windows. Partial results and JNI names cannot establish runtime behavior.",
                null, "query", "mode", "path", "offset", "cursor")
            if (files && jni && dex && so) add("inspect_jni",
                "Compare DEX native declarations with ELF function exports. Optional path focuses one DEX or SO. Optional query filters names. Use next_offset. Static names cannot prove runtime binding.",
                null, "path", "query", "offset")
            if (files && so) add("inspect_so",
                "Read ELF architecture and declared dependencies (section needed) or dynamic export names (section exports). Optional query filters names. Continue with next_offset. An issue means the result is incomplete.",
                "path", "path", "section", "query", "offset")
            if (files && dex) add("inspect_dex",
                "Read classes by path, or add class_index for declared members. Section methods or fields lists symbol IDs instead. For multi-DEX search omit path, send query and file_index=0. Continue with next_file_index and next_offset even on empty pages. Resolve a symbol with path, section and resolve_id only. IDs are file-local. Only FOUND confirms a unique static declaration in scope. To find original direct calls or field reads/writes use declaration path, section and usages_id. Continue with usage_cursor from next_usage_cursor even on empty pages. PC is in 16-bit units within the caller.",
                null, "path", "class_index", "query", "offset", "section", "file_index", "resolve_id", "usages_id", "usage_cursor")
            return tools
        }
    }
}
