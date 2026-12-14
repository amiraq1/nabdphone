package com.amnabd.nabdphone.commands

import android.content.Context

/** Loads the maps bundled in assets/maps. A map that fails to parse is skipped (and reported by [problems]). */
object CommandStore {
    @Volatile private var cached: Pair<List<CommandMap>, List<String>>? = null

    private fun load(ctx: Context): Pair<List<CommandMap>, List<String>> {
        cached?.let { return it }
        val maps = ArrayList<CommandMap>()
        val problems = ArrayList<String>()
        val am = ctx.applicationContext.assets
        for (name in am.list("maps").orEmpty().filter { it.endsWith(".json") }) {
            val text = try { am.open("maps/$name").use { it.readBytes().toString(Charsets.UTF_8) } } catch (_: Exception) { continue }
            when (val r = CommandMapParser.parse(text)) {
                is ParseResult.Ok -> maps.add(r.map)
                is ParseResult.Failure -> problems.add("$name: ${r.code}")
            }
        }
        return (maps to problems).also { cached = it }
    }

    fun maps(ctx: Context): List<CommandMap> = load(ctx).first
    fun problems(ctx: Context): List<String> = load(ctx).second
}