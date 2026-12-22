package com.codingpit.muviss.core.secrets

import com.codingpit.muviss.core.common.secrets.SecretStore
import eu.anifantakis.lib.ksafe.KSafe

// Keychain items are scoped to the app by the OS.
internal actual fun createPlatformSecretStore(): SecretStore = KSafeSecretStore(KSafe(fileName = SECRETS_FILE))
