// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Shared block: secrets stored encrypted with the hub's key (encrypt()) unless the user turns the
// app's encryptSecrets setting off. Encrypted secrets can't be read on another hub, so a backup
// restored onto new hardware loses them; turning encryption off before the backup keeps them.
// A secret named n lives in state["nEnc"] (encrypted), in state["n"] (plain, a service's token) or
// in the setting the user types it in (plain, a typed secret). decrypt() costs 350-830 ms, so the
// plaintext is cached in SECRET_CACHE by "<app id>:<name>" as [ciphertext, plaintext], a
// @Field static ConcurrentHashMap<String, List<String>> the app defines. See shared/README.md.
// block-version: 1
// requires: SECRET_CACHE, logWarn

// Unset counts as on: an install saved before the setting existed keeps encrypting
boolean secretsEncrypted() {
    return settings?.encryptSecrets != false
}

// The description for the app's encryptSecrets input
String encryptSecretsHelp() {
    return "Encrypted secrets can be read only on this hub. Before moving to another hub, turn this off and save, " +
        "back up, restore the backup on the new hub, then turn it back on. With it off, the secrets show in this " +
        "app's settings and state and in hub backups."
}

// Moves each secret to where the current mode keeps it. names maps a secret's name to the setting
// the user types it in, or to null for a secret received from a service. Encrypting: a typed or a
// plain stored value goes to state["<name>Enc"] and the plain copy is removed. Not encrypting: the
// stored value is decrypted back into its setting, or into state[name], and the encrypted copy removed
void storeSecrets(Map<String, String> names) {
    boolean encrypting = secretsEncrypted()
    names.each { String name, String setting ->
        String encName = "${name}Enc".toString()
        String typed = setting ? settings?."${setting}"?.toString() : null
        if (encrypting) {
            String plain = typed ?: (setting ? null : state[name] as String)
            if (plain) writeSecret(name, plain)
            if (typed) app.removeSetting(setting)
            return
        }
        if (state[encName] == null) return
        String plain = typed ?: readSecret(name)
        if (setting) {
            if (plain && !typed) app.updateSetting(setting, [value: plain, type: "password"])
        } else if (plain) {
            state[name] = plain
        }
        state.remove(encName)
        SECRET_CACHE.remove("${app.id}:${name}".toString())
    }
}

// The secret in clear: a value typed in its setting, else the stored one, else null. A ciphertext
// this hub can't decrypt (made on another hub) is removed with a warning, so the caller sees null
String readSecret(String name, String setting = null) {
    String typed = setting ? settings?."${setting}"?.toString() : null
    if (typed) return typed
    if (!setting && state[name] != null) return state[name] as String
    String encName = "${name}Enc".toString()
    String enc = state[encName] as String
    if (!enc) return null
    String key = "${app.id}:${name}".toString()
    List<String> hit = SECRET_CACHE.get(key)
    if (hit != null && hit[0] == enc) return hit[1]
    String plain = null
    try {
        plain = decrypt(enc)
    } catch (Exception ignored) {
        // The hub returns null for another hub's ciphertext; a JDK cipher throws instead
    }
    if (!plain) {
        logWarn "the stored ${name} can't be decrypted on this hub (restored from another hub?); it is cleared"
        state.remove(encName)
        SECRET_CACHE.remove(key)
        return null
    }
    SECRET_CACHE.put(key, [enc, plain])
    return plain
}

// Whether a secret is typed or stored, without decrypting it
boolean hasSecret(String name, String setting = null) {
    if (setting && settings?."${setting}") return true
    return (!setting && state[name] != null) || state["${name}Enc".toString()] != null
}

// Stores a secret received from a service the way the current mode keeps it; null or empty clears it
void writeSecret(String name, String plain) {
    String key = "${app.id}:${name}".toString()
    String encName = "${name}Enc".toString()
    if (!plain) {
        state.remove(name)
        state.remove(encName)
        SECRET_CACHE.remove(key)
        return
    }
    if (secretsEncrypted()) {
        String enc = encrypt(plain)
        state[encName] = enc
        state.remove(name)
        SECRET_CACHE.put(key, [enc, plain])
    } else {
        state[name] = plain
        state.remove(encName)
        SECRET_CACHE.remove(key)
    }
}

// For uninstalled(): drops every cached plaintext of this app
void forgetSecrets() {
    SECRET_CACHE.keySet().removeIf { String k -> k.startsWith("${app.id}:".toString()) }
}
