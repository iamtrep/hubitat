// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit tests for shared/secret-store-app.groovy and shared/secret-store-driver.groovy, run against
// the shared sources with the hub calls they make stubbed. scripts/shared_sync.groovy --check
// keeps the copies identical to these sources.
//   groovy shared/tests/test_secret_store.groovy

import java.util.concurrent.ConcurrentHashMap

here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
passed = 0; failed = 0
void check(String name, Object got, Object want) {
    if (got == want) { passed++; println "[PASS] ${name}" }
    else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}

// encrypt() stub: "E(" + value + ")" under this hub's key; a ciphertext of another hub decrypts to
// null as on the hub. calls counts decrypts, to show the cache at work.
STUBS = '''
void logWarn(m) { calls << "warn: ${m}".toString() }
String encrypt(String v) { "E(${v})".toString() }
String decrypt(String v) {
    calls << "decrypt"
    if (v.startsWith("F(")) return null
    if (v.startsWith("X(")) throw new javax.crypto.BadPaddingException("bad")
    return v.startsWith("E(") ? v.substring(2, v.length() - 1) : ""
}
'''

Script load(String block, Map settings, Map state) {
    List calls = []
    Map owner = [id: 7]
    owner.removeSetting = { String n -> settings.remove(n); calls << "remove ${n}".toString() }
    owner.updateSetting = { String n, Map v -> settings[n] = v.value; calls << "update ${n} ${v.type}".toString() }
    owner.getSetting = { String n -> settings[n] }
    Binding b = new Binding([calls: calls, settings: settings, state: state, app: owner, device: owner,
                             SECRET_CACHE: new ConcurrentHashMap<String, List<String>>()])
    Script s = new GroovyShell(b).parse(STUBS + new File(here.parentFile, block).text)
    s.run()
    return s
}

['secret-store-app.groovy', 'secret-store-driver.groovy'].each { String block ->
    String p = block - '.groovy'
    Map typedOnly = [password: 'pw']

    // ── encrypting (the default) ──
    Map settings = [pw: 'hunter2']; Map state = [refreshToken: 'tok']
    Script s = load(block, settings, state)
    check("${p}: unset setting counts as on", s.secretsEncrypted(), true)
    s.storeSecrets(typedOnly + [refreshToken: null])
    check("${p}: typed secret encrypted into state", state.passwordEnc, 'E(hunter2)')
    check("${p}: typed setting removed", settings.containsKey('pw'), false)
    check("${p}: plain token from an earlier version encrypted", state.refreshTokenEnc, 'E(tok)')
    check("${p}: plain token removed", state.containsKey('refreshToken'), false)
    s.binding.calls.clear()
    check("${p}: read uses the cache filled on store", s.readSecret('password', 'pw'), 'hunter2')
    check("${p}: no decrypt on a cache hit", s.binding.calls.count('decrypt'), 0)
    check("${p}: has a stored secret", s.hasSecret('password', 'pw'), true)

    s.binding.SECRET_CACHE.clear()
    check("${p}: read decrypts on a cold cache", s.readSecret('refreshToken'), 'tok')
    check("${p}: then caches it", s.binding.SECRET_CACHE['7:refreshToken'], ['E(tok)', 'tok'])
    state.refreshTokenEnc = 'E(new)'
    check("${p}: a rewritten ciphertext misses the cache", s.readSecret('refreshToken'), 'new')

    s.writeSecret('accessToken', 'acc')
    check("${p}: write encrypts", state.accessTokenEnc, 'E(acc)')
    s.writeSecret('accessToken', null)
    check("${p}: write null clears", [state.accessTokenEnc, s.binding.SECRET_CACHE['7:accessToken']], [null, null])

    // A ciphertext made on another hub (backup restored onto new hardware)
    state.refreshTokenEnc = 'F(other)'
    s.binding.SECRET_CACHE.clear(); s.binding.calls.clear()
    check("${p}: foreign ciphertext reads null", s.readSecret('refreshToken'), null)
    check("${p}: and is kept", state.containsKey('refreshTokenEnc'), true)
    check("${p}: but counts as not stored", s.hasSecret('refreshToken'), false)
    check("${p}: with a warning naming it", s.binding.calls.any { it.startsWith('warn: the stored refreshToken') }, true)
    s.binding.calls.clear()
    check("${p}: a second read neither decrypts nor warns", [s.readSecret('refreshToken'), s.binding.calls], [null, []])
    s.binding.SECRET_CACHE.clear()   // a reboot or code save
    check("${p}: after a reboot it counts as stored again", s.hasSecret('refreshToken'), true)
    s.readSecret('refreshToken')
    s.binding.calls.clear()
    s.storeSecrets([refreshToken: null])
    check("${p}: a Save with encryption on keeps it", state.containsKey('refreshTokenEnc'), true)
    settings.encryptSecrets = false
    s.storeSecrets([refreshToken: null])
    check("${p}: turning encryption off keeps it too", [state.containsKey('refreshTokenEnc'), state.refreshToken], [true, null])
    settings.remove('encryptSecrets')
    state.refreshTokenEnc = 'X(other)'
    s.binding.SECRET_CACHE.clear()
    check("${p}: a decrypt that throws reads null too", s.readSecret('refreshToken'), null)
    check("${p}: and is tried again at the next read", [s.hasSecret('refreshToken'), s.binding.SECRET_CACHE['7:refreshToken']], [true, null])
    state.refreshTokenEnc = 'garbage'
    check("${p}: a non-ciphertext reads null", s.readSecret('refreshToken'), null)

    // ── turning encryption off ──
    settings = [pw: 'hunter2']; state = [refreshToken: 'tok']
    s = load(block, settings, state)
    s.storeSecrets(typedOnly + [refreshToken: null])
    s.binding.SECRET_CACHE.clear()
    settings.encryptSecrets = false
    check("${p}: off reads false", s.secretsEncrypted(), false)
    s.storeSecrets(typedOnly + [refreshToken: null])
    check("${p}: typed secret written back to its setting", settings.pw, 'hunter2')
    check("${p}: as a password setting", s.binding.calls.contains('update pw password'), true)
    check("${p}: token back in plain state", state.refreshToken, 'tok')
    check("${p}: encrypted copies gone", [state.passwordEnc, state.refreshTokenEnc], [null, null])
    check("${p}: cache emptied", s.binding.SECRET_CACHE.isEmpty(), true)
    s.binding.calls.clear()
    check("${p}: off: read from the setting", s.readSecret('password', 'pw'), 'hunter2')
    check("${p}: off: read token from state", s.readSecret('refreshToken'), 'tok')
    check("${p}: off: no decrypt", s.binding.calls.count('decrypt'), 0)
    s.writeSecret('accessToken', 'acc')
    check("${p}: off: write keeps it plain", [state.accessToken, state.accessTokenEnc], ['acc', null])
    s.storeSecrets(typedOnly + [refreshToken: null])
    check("${p}: off: a second store changes nothing", [settings.pw, state.refreshToken], ['hunter2', 'tok'])

    // A value typed while turning it off wins over the stored one
    settings = [pw: 'old']; state = [:]
    s = load(block, settings, state)
    s.storeSecrets(typedOnly)
    settings.encryptSecrets = false; settings.pw = 'typed'
    s.storeSecrets(typedOnly)
    check("${p}: typed while turning off wins", [settings.pw, state.passwordEnc], ['typed', null])

    // ── turning it back on ──
    s.binding.settings.encryptSecrets = true
    s.storeSecrets(typedOnly)
    check("${p}: back on: encrypted again", [state.passwordEnc, settings.containsKey('pw')], ['E(typed)', false])

    // A typed secret never reads a plain state value of the same name
    settings = [:]; state = [password: 'stray']
    s = load(block, settings, state)
    check("${p}: typed secret ignores state[name]", s.readSecret('password', 'pw'), null)
    check("${p}: and has none", s.hasSecret('password', 'pw'), false)

    s.binding.SECRET_CACHE.put('7:a', ['x', 'y']); s.binding.SECRET_CACHE.put('8:a', ['x', 'y'])
    s.forgetSecrets()
    check("${p}: forget drops only this owner's entries", s.binding.SECRET_CACHE.keySet() as List, ['8:a'])
    check("${p}: help text recommends entering them again", s.encryptSecretsHelp().contains('leave this on and enter them again'), true)
    check("${p}: and still gives the turn-off steps", s.encryptSecretsHelp().contains('turn this off and save, back up'), true)
    check("${p}: a driver's names the driver switch", s.encryptSecretsHelp().contains('another driver erases'), block.contains('driver'))
}

println "\n${passed} passed, ${failed} failed"
if (failed) System.exit(1)
