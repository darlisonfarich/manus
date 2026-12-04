package com.wangzan101.mika.core.shell

/**
 * Build 66: the names of the copies the helper keeps as shell under [DIR] (the link's rescue copy, build 65; the adb key
 * copy, build 66). Each is named after the package the helper serves: the owner runs the release package and the '.dev'
 * package side by side, each with its own helper, and with one fixed name for both they overwrote or cleared each
 * other's copy (a '.dev' reinstall could import the release key, or a '.dev' "forget" wipe the release copy).
 */
object HelperStateFiles {
    const val DIR = "/data/local/tmp/muse-manus"

    /** The release package: the only one that wrote the fixed names before, so the only one that reads them back. */
    const val RELEASE_PACKAGE = "com.darlisonfarich.musemanus"

    /** The fixed names of builds 65/66, read once as a fallback for [RELEASE_PACKAGE] so a copy made by them is not lost. */
    const val LEGACY_LINK_RESCUE = "link-rescue.json"
    const val LEGACY_ADB_KEY = "adb-key.bin"

    /**
     * A Java package name (dot-separated identifiers, at least two). It goes into a file path, so anything else (a '/', a
     * "..", an empty or overlong name) is refused before it gets there.
     */
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private const val MAX_PACKAGE = 255

    fun validPackage(name: String?): Boolean = name != null && name.length <= MAX_PACKAGE && PACKAGE.matches(name)

    /** `link-rescue-<package>.json`; null when [pkg] is not a valid package name (no copy at all then). */
    fun linkRescue(pkg: String?): String? = pkg?.takeIf(::validPackage)?.let { "link-rescue-$it.json" }

    /** `adb-key-<package>.bin`; null when [pkg] is not a valid package name (no copy at all then). */
    fun adbKey(pkg: String?): String? = pkg?.takeIf(::validPackage)?.let { "adb-key-$it.bin" }

    /** The fixed-name fallback for [pkg]: [legacyName] for the release package only, null for any other. */
    fun legacy(pkg: String?, legacyName: String): String? = legacyName.takeIf { pkg == RELEASE_PACKAGE }
}
