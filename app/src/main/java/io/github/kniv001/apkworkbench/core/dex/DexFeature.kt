package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.BuildConfig

internal fun dexPath(path: String) = BuildConfig.DEX_BROWSER && path.endsWith(".dex", ignoreCase = true)
