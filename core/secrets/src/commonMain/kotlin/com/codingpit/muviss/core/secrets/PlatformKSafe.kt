package com.codingpit.muviss.core.secrets

import com.codingpit.muviss.core.common.secrets.SecretStore

/**
 * The platform's [SecretStore] over KSafe. Android cannot make one without a `Context`, so its
 * actual refuses and the host binds the store itself with [androidSecretStore]
 * — the same shape as `DatabaseDriverFactory(context)` and the other
 * Android-only bindings `MuvissApplication` overrides.
 */
internal expect fun createPlatformSecretStore(): SecretStore

/** The one KSafe store Muviss keeps its secrets in; `clearAll` on it wipes exactly these. */
internal const val SECRETS_FILE = "secrets"

internal const val APP_NAMESPACE = "com.codingpit.muviss"
