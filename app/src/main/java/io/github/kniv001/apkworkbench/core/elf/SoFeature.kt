package io.github.kniv001.apkworkbench.core.elf

import io.github.kniv001.apkworkbench.BuildConfig

internal fun soPath(path: String) = BuildConfig.SO_BROWSER && path.endsWith(".so", ignoreCase = true)
