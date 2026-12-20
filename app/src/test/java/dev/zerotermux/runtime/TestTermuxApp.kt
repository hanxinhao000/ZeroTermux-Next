package dev.zerotermux.runtime

/** The app identity launch tests give [RuntimePaths]; the values are plausible, not read from a device. */
internal val TEST_TERMUX_APP = TermuxAppInfo(
    packageName = "dev.zerotermux",
    versionName = "1.0.0",
    versionCode = 100L,
    pid = 4242,
    uid = 10214,
    userId = 0,
    targetSdk = 35,
    isDebuggable = false,
    apkPath = "/data/app/~~abc==/dev.zerotermux-xyz==/base.apk",
    installedOnExternalStorage = false,
    apkRelease = null,
    seProcessContext = null,
    seFileContext = null,
    seInfo = null,
    profileOwner = null,
    amSocketServerEnabled = true,
    apiVersionName = null,
)
