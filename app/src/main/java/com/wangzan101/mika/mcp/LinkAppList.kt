package com.wangzan101.mika.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Build 68 (owner, 06/12): the app list the Muse reads over the link tells the two versions of an app apart. The phone
 * shows both as "WhatsApp", told apart only by a badge on the icon, so for every app that exists twice each entry carries
 * its user (the owner's normal one, 0; the copy, e.g. 999), its profile ("normal" or "copy"), a label that says which
 * ("WhatsApp (normal, u0)" / "WhatsApp (cópia, u999)") and whether the owner set the agent to use it (agentUses).
 * An app with a single version keeps its plain entry: no user means the normal version, as before.
 */
internal object LinkAppList {
    const val PROFILE_NORMAL = "normal"
    const val PROFILE_COPY = "copy"

    fun annotate(content: JsonObject, ownUser: Int, versionFor: (String) -> AgentAppVersion): JsonObject {
        if (content["ok"] != JsonPrimitive(true)) return content
        val apps = content["apps"] as? JsonArray ?: return content
        val entries = apps.map { it as? JsonObject }
        fun pkgOf(o: JsonObject?) = (o?.get("package") as? JsonPrimitive)?.contentOrNull
        fun userOf(o: JsonObject?) = (o?.get("user") as? JsonPrimitive)?.intOrNull
        val withCopy = entries.filter { userOf(it) != null }.mapNotNull(::pkgOf).toSet()
        if (withCopy.isEmpty()) return content
        val mainLabel = entries.filter { userOf(it) == null }.mapNotNull { o -> pkgOf(o)?.let { p -> p to (o?.get("label") as? JsonPrimitive)?.contentOrNull } }
            .filter { it.second != null }.toMap()
        val annotated = entries.mapIndexed { i, o ->
            val pkg = pkgOf(o)
            if (o == null || pkg == null || pkg !in withCopy) return@mapIndexed apps[i]
            val user = userOf(o)
            val copy = user != null && user != ownUser
            val base = mainLabel[pkg] ?: pkg
            val agentUses = (versionFor(pkg) == AgentAppVersion.Copy) == copy
            buildJsonObject {
                o.forEach { (k, v) -> if (k != "label" && k != "user") put(k, v) }
                put("label", if (copy) "$base (cópia, u$user)" else "$base (normal, u$ownUser)")
                put("user", user ?: ownUser)
                put("profile", if (copy) PROFILE_COPY else PROFILE_NORMAL)
                put("agentUses", agentUses)
            }
        }
        return JsonObject(content + ("apps" to JsonArray(annotated)))
    }
}
