package android.content.pm

/** Stub mínimo de android.content.pm: só os tempos de instalação que a evidência de atualização lê. */
class PackageInfo {
    var firstInstallTime: Long = 0
    var lastUpdateTime: Long = 0
}

class PackageManager(private val info: PackageInfo) {
    fun getPackageInfo(packageName: String, flags: Int): PackageInfo = info
}
