package com.wangzan101.mika.mcp

/**
 * Build 68 (owner, 06/12): which version of an app the agent uses when the app exists twice on the phone (dual apps,
 * work profile): the owner's own one ([Normal], user 0) or the other copy ([Copy], e.g. user 999). Chosen per app by the
 * owner in the app's settings ("Qual versão o agente usa"), never by the Muse. An app with no copy simply opens.
 *
 * Replaces the single switch "o agente usa só a cópia" of the first build 68, which applied one rule to every app.
 */
internal enum class AgentAppVersion(val key: String) {
    Normal("normal"), Copy("copy");

    companion object {
        fun ofKey(key: String): AgentAppVersion? = entries.firstOrNull { it.key == key }
    }
}

/** Pure logic of the per-app choice: stored as "package=normal|copy" strings, with defaults. */
internal object AgentAppVersions {
    /**
     * Apps that start on the copy until the owner says otherwise: WhatsApp is used by the agent on its copy (owner,
     * 06/12), and so is Muse itself (owner, 15/12: the normal Muse on his phone is Sam's, the copy is Shaun's —
     * agentUses marked the normal one and "voltar pro chat" opened Sam's Muse). A default only: a choice the
     * owner saved for the app always wins over it (see [versionFor]).
     */
    val DEFAULT_COPY: Set<String> = setOf("com.whatsapp", "com.facebook.aura")

    fun parse(stored: Set<String>?): Map<String, AgentAppVersion> = stored.orEmpty().mapNotNull { entry ->
        val pkg = entry.substringBefore('=', "").trim()
        val version = AgentAppVersion.ofKey(entry.substringAfter('=', "").trim())
        if (pkg.isEmpty() || version == null) null else pkg to version
    }.toMap()

    fun encode(choices: Map<String, AgentAppVersion>): Set<String> = choices.map { (pkg, v) -> "$pkg=${v.key}" }.toSet()

    /**
     * The version the agent uses for [pkg]: the owner's choice, or else the default. [legacyCopyOnly] is the first build
     * 68's global switch: someone who had it on keeps every app already seen with a copy ([known]) on its copy.
     */
    fun versionFor(pkg: String, choices: Map<String, AgentAppVersion>, legacyCopyOnly: Boolean = false, known: Set<String> = emptySet()): AgentAppVersion =
        choices[pkg] ?: if (pkg in DEFAULT_COPY || (legacyCopyOnly && pkg in known)) AgentAppVersion.Copy else AgentAppVersion.Normal
}
