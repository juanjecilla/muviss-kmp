package com.codingpit.muviss.core.common.notifications

import android.os.Build

/** The first Android API level the AppFunctions service runs on (`MuvissAppFunctionService` is `@RequiresApi(36)`). */
private const val APP_FUNCTIONS_MIN_SDK = 36

/**
 * Whether this platform exposes Muviss to an on-device assistant (AppFunctions, #1459): Android 16 (API 36) and later.
 * The app runs on API 24 and up, but below 36 there is no service for the assistant to call, so Settings must not offer
 * a switch that cannot do anything.
 */
actual val platformHasAppFunctions: Boolean = Build.VERSION.SDK_INT >= APP_FUNCTIONS_MIN_SDK
