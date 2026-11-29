package com.wangzan101.mika

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager

class Holder(var value: Boolean)
class FakeSettings(val enabled: Holder, val directWritesEnabled: Holder)
class FakeMcp(val settings: FakeSettings)

/** Prefs com memória + "disco" separados: commit() atualiza a memória e grava no disco (ou falha). */
class FakePrefs(val disk: MutableMap<String, Boolean>) : SharedPreferences {
    val mem = HashMap(disk)
    var diskFails = false
    override fun getBoolean(key: String, def: Boolean) = mem[key] ?: def
    override fun contains(key: String) = mem.containsKey(key)
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        val pending = HashMap<String, Boolean>()
        override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
        override fun commit(): Boolean {
            mem.putAll(pending)
            if (diskFails) return false
            disk.putAll(pending)
            return true
        }
    }
}

class MikaApp : Context() {
    val settings = FakeSettings(Holder(false), Holder(false))
    var mcpThrows = false
    var mcpAccesses = 0

    /** Instalação nova: os dois iguais. Update: lastUpdateTime maior. */
    var firstInstallTime = 1_000L
    var lastUpdateTime = 1_000L

    val disk = HashMap<String, Boolean>()
    var prefs = FakePrefs(disk)

    val mcp: FakeMcp
        get() {
            mcpAccesses++
            if (mcpThrows) throw IllegalStateException("McpRuntime init falhou")
            return FakeMcp(settings)
        }

    override val applicationContext: Context get() = this
    override val packageName: String get() = "com.wangzan101.mika"
    override val packageManager: PackageManager
        get() = PackageManager(
            PackageInfo().apply {
                firstInstallTime = this@MikaApp.firstInstallTime
                lastUpdateTime = this@MikaApp.lastUpdateTime
            },
        )

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    fun restartProcess() {
        prefs = FakePrefs(disk)
    }
}
