package com.wangzan101.mika.about

/**
 * Production update check/download is only for the production package.
 * The side-by-side Manus Dev variant (BuildConfig.DEV_VARIANT, package
 * suffix ".dev") must never check production releases nor auto-download a
 * production APK: it would point at releases it can never install.
 */
object UpdatePolicy {
    fun updatesEnabled(devVariant: Boolean, packageName: String): Boolean =
        !devVariant && !packageName.endsWith(".dev")
}
