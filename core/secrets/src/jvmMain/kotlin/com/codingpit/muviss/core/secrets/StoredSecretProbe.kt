package com.codingpit.muviss.core.secrets

import java.io.File

private const val STORE_FILE_PREFIX = "eu_anifantakis_ksafe_datastore_$SECRETS_FILE"
private val VALUE_ENTRY_PREFIXES = listOf("__ksafe_value_", "encrypted_")
private val STORE_FILE_SUFFIXES = listOf(".preferences_pb", ".ksafe.json")

/**
 * Whether the desktop secret store holds [name], answered by reading KSafe's file and never by building
 * KSafe: building it tests the OS key store by writing, reading and deleting an item there (ADR 0042).
 * Entry names are stored unencrypted. Only the entries that hold a value count: the bare name can outlive a
 * cleared secret elsewhere in the file. A file that cannot be read counts as holding it.
 */
fun desktopSecretStored(name: String, userHome: File = File(System.getProperty("user.home"))): Boolean {
    val entries = VALUE_ENTRY_PREFIXES.map { (it + name).encodeToByteArray().toString(Charsets.ISO_8859_1) }
    return File(userHome, ".eu_anifantakis_ksafe/$APP_NAMESPACE")
        .listFiles { file -> file.name.startsWith(STORE_FILE_PREFIX) && STORE_FILE_SUFFIXES.any(file.name::endsWith) }
        .orEmpty()
        .any { file -> runCatching { file.readText(Charsets.ISO_8859_1).let { text -> entries.any(text::contains) } }.getOrDefault(true) }
}
