package android.content

/**
 * Stub mínimo de android.content para o harness JVM do GadgetPhoneAccess.
 * Imita a semântica documentada do SharedPreferences real: o commit() atualiza a
 * memória na hora e devolve false se a gravação em disco falhar.
 */
interface SharedPreferences {
    fun getBoolean(key: String, def: Boolean): Boolean
    fun contains(key: String): Boolean
    fun edit(): Editor

    interface Editor {
        fun putBoolean(key: String, value: Boolean): Editor
        fun commit(): Boolean
    }
}

open class Context {
    open val applicationContext: Context get() = this
    open val packageName: String get() = "com.wangzan101.mika"
    open val packageManager: android.content.pm.PackageManager
        get() = throw NotImplementedError()
    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        throw NotImplementedError()

    companion object {
        const val MODE_PRIVATE = 0
    }
}
