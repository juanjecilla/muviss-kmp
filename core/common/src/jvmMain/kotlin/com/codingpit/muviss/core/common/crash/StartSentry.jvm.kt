package com.codingpit.muviss.core.common.crash

import io.sentry.kotlin.multiplatform.Sentry
import io.sentry.kotlin.multiplatform.SentryOptions

internal actual fun startSentry(options: SentryOptions) = Sentry.initWithPlatformOptions { it.applyFrom(options) }
