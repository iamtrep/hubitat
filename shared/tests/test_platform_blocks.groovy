// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit tests for shared/oauth-self-enable.groovy, shared/github-version.groovy and
// shared/version-check-app.groovy, run against
// the shared sources with the hub calls they make stubbed. scripts/shared_sync.groovy --check
// keeps the apps' copies identical to these sources.
//   groovy shared/tests/test_platform_blocks.groovy

here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
passed = 0; failed = 0
void check(String name, Object got, Object want) {
    if (got == want) { passed++; println "[PASS] ${name}" }
    else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}

// Hub calls the blocks make, recorded in `calls`; `hub` holds what each one returns or throws.
STUBS = '''
IMPORT_URL_APP = "https://example.invalid/App.groovy"
void logDebug(m) { calls << "debug: ${m}".toString() }
void logError(m) { calls << "error: ${m}".toString() }
void logNet(m) { calls << "net: ${m}".toString() }
void refreshUpdateLabel() { calls << "label" }
long now() { hub.now }
void createAccessToken() {
    calls << "createAccessToken"
    if (!hub.oauthOn) throw new IllegalStateException("OAuth is not enabled for this App")
    state.accessToken = hub.tokens ? "token-000${hub.tokens}" : "t"
    hub.tokens = (hub.tokens ?: 0) + 1
}
void revokeAccessToken() {
    calls << "revoke"
    if (!hub.oauthOn) throw new IllegalStateException("OAuth is not enabled for this App")
    state.remove("accessToken")
}
void logCfg(m) { calls << "cfg: ${m}".toString() }
void paragraph(String m) { calls << "paragraph" }
void input(Map o = [:], String name, String type) { calls << "input ${name}".toString() }
void httpGet(Map p, Closure c) {
    calls << "GET ${p.path}".toString()
    if (hub.getFails) throw new IOException("Connection refused")
    c([data: [version: hub.codeVersion]])
}
void httpPost(Map p, Closure c) {
    calls << "POST ${p.path} ${p.body.oauthEnabled} v${p.body.version}".toString()
    if (hub.postFails) throw new IOException("Read timed out")
    hub.oauthOn = true
    c([status: 200])
}
void asynchttpGet(String cb, Map p) { calls << "async ${cb} ${p.uri}".toString() }
CODE_VERSION = "2.0.0"
void logVer(m) { calls << "ver: ${m}".toString() }
void runIn(long secs, String h, Map o) { calls << "runIn ${secs} ${h} ${o}".toString() }
'''

Script load(String block, Map hub) {
    Binding b = new Binding([calls: [], hub: hub, state: [:], app: [getAppTypeId: { -> hub.typeId }]])
    Script s = new GroovyShell(b).parse(STUBS + new File(here.parentFile, block).text)
    s.run()
    return s
}

// ── oauth-self-enable ──
Map hub = [oauthOn: true, typeId: 42, codeVersion: 7]
Script s = load('oauth-self-enable.groovy', hub)
check('token created when OAuth is on', s.checkOAuth(), true)
check('no loopback call when OAuth is on', s.binding.calls, ['createAccessToken'])
s.binding.calls.clear()
check('existing token returns at once', s.checkOAuth(), true)
check('existing token makes no call', s.binding.calls, [])

hub = [oauthOn: false, typeId: 42, codeVersion: 7]
s = load('oauth-self-enable.groovy', hub)
check('OAuth off: turned on, token created', s.checkOAuth(), true)
check('OAuth off: reads the version, saves with it, retries',
      s.binding.calls.findAll { !it.startsWith('debug') },
      ['createAccessToken', 'GET /app/ajax/code', 'POST /app/edit/update true v7', 'createAccessToken'])
check('OAuth off: token stored', s.binding.state.accessToken, 't')

hub = [oauthOn: false, typeId: null]
s = load('oauth-self-enable.groovy', hub)
check('no type id: fails', s.checkOAuth(), false)
check('no type id: says so', s.binding.calls.contains("error: Could not find this app's type id"), true)

hub = [oauthOn: false, typeId: 42, getFails: true]
s = load('oauth-self-enable.groovy', hub)
check('version read fails: fails', s.checkOAuth(), false)
check('version read fails: no save', s.binding.calls.any { it.startsWith('POST') }, false)
check('version read fails: logs the reason',
      s.binding.calls.contains('error: Could not read the app code version: Connection refused'), true)

hub = [oauthOn: false, typeId: 42, codeVersion: null]
s = load('oauth-self-enable.groovy', hub)
check('no version: fails without saving', [s.checkOAuth(), s.binding.calls.any { it.startsWith('POST') }], [false, false])

hub = [oauthOn: false, typeId: 42, codeVersion: 7, postFails: true]
s = load('oauth-self-enable.groovy', hub)
check('save fails: fails', s.checkOAuth(), false)
check('save fails: no second token attempt', s.binding.calls.count('createAccessToken'), 1)

// resetAccessToken: each new token differs from the one before (the stub numbers them).
hub = [oauthOn: true, typeId: 42, codeVersion: 7]
s = load('oauth-self-enable.groovy', hub)
s.checkOAuth()
String before = s.binding.state.accessToken
s.binding.calls.clear()
check('reset returns true', s.resetAccessToken(), true)
check('reset: revokes, then creates', s.binding.calls.findAll { it in ['revoke', 'createAccessToken'] }, ['revoke', 'createAccessToken'])
String after = s.binding.state.accessToken
check('reset: the token differs', after != before, true)
check('reset: the old token is gone from state', s.binding.state.values().any { (it.toString().split(',') as List).contains(before) }, false)
List<String> resetLogs = s.binding.calls.findAll { it.startsWith('cfg') }
check('reset: one log line, the last 4 characters only',
      [resetLogs.size(), resetLogs[0]?.endsWith("…${after.substring(after.length() - 4)}".toString()), resetLogs.any { it.contains(after) }],
      [1, true, false])

hub = [oauthOn: false, typeId: 42, codeVersion: 7]
s = load('oauth-self-enable.groovy', hub)
check('reset with OAuth off: revoke failure is not fatal, OAuth turned on', s.resetAccessToken(), true)

hub = [oauthOn: false, typeId: null]
s = load('oauth-self-enable.groovy', hub)
check('reset, no token possible: false', s.resetAccessToken(), false)
check('reset, no token possible: says so', s.binding.calls.contains('error: Access token reset: no new token was created'), true)

// tokenResetInputs / tokenResetButton: a confirm row before the reset.
hub = [oauthOn: true, typeId: 42, codeVersion: 7]
s = load('oauth-self-enable.groovy', hub)
s.checkOAuth()
before = s.binding.state.accessToken
s.binding.calls.clear()
s.tokenResetInputs()
check('page: one reset button', s.binding.calls, ['input btnTokenReset'])
check('first press: handled, no reset', [s.tokenResetButton('btnTokenReset'), s.binding.state.accessToken], [true, before])
s.binding.calls.clear()
s.tokenResetInputs()
check('page after first press: warning, confirm and cancel',
      s.binding.calls, ['paragraph', 'input btnTokenResetYes', 'input btnTokenResetNo'])
check('cancel: handled, no reset, row gone',
      [s.tokenResetButton('btnTokenResetNo'), s.binding.state.accessToken, s.binding.state.containsKey('tokenResetAsked')], [true, before, false])
s.tokenResetButton('btnTokenReset')
check('confirm: handled', s.tokenResetButton('btnTokenResetYes'), true)
check('confirm: new token, row gone', [s.binding.state.accessToken != before, s.binding.state.containsKey('tokenResetAsked')], [true, false])
check('other buttons are not handled', s.tokenResetButton('btnPoll'), false)

// ── github-version ──
hub = [now: 10_000_000L]
s = load('github-version.groovy', hub)
check('first call returns null', s.checkGithubVersion(), null)
check('first call requests', s.binding.calls, ['async githubVersionCallback https://example.invalid/App.groovy'])
check('request time stored', s.binding.state.lastGithubVersionCheck, 10_000_000L)
s.binding.calls.clear()
hub.now += 3_599_999L
s.checkGithubVersion()
check('no request within the hour, even with no reply yet', s.binding.calls, [])
hub.now += 1L
s.checkGithubVersion()
check('request again after an hour', s.binding.calls.size(), 1)

s.binding.calls.clear()
s.githubVersionCallback(new Expando(hasError: { -> false }, status: 200, data: 'x\n@Field static final String CODE_VERSION = "1.2.3"\n'), null)
check('reply stores the version', s.binding.state.lastGithubVersion, '1.2.3')
check('reply refreshes the label', s.binding.calls, ['label'])
check('stored version returned', s.checkGithubVersion(), '1.2.3')

s.binding.calls.clear()
s.githubVersionCallback(new Expando(hasError: { -> false }, status: 200, data: 'no version here'), null)
check('reply without a version changes nothing', [s.binding.state.lastGithubVersion, s.binding.calls], ['1.2.3', []])

s.binding.calls.clear()
s.githubVersionCallback(new Expando(hasError: { -> true }, status: 408), null)
check('failed reply keeps the last version', s.binding.state.lastGithubVersion, '1.2.3')
check('failed reply is logged', s.binding.calls, ['net: GitHub version check failed: HTTP 408'])

// ── version-check-app ──
hub = [now: 1_000_000L]
s = load('version-check-app.groovy', hub)
s.binding.state.version = '1.0.0'
s.checkVersion()
check('push seen: schedules updated with misfire ignore', s.binding.calls, ['runIn 1 updated [misfire:ignore]'])
check('push seen: the version is not recorded yet', s.binding.state.version, '1.0.0')
s.binding.calls.clear()
hub.now += 30_000L
s.checkVersion()
check('a second event within a minute schedules nothing', s.binding.calls, [])
hub.now += 31_000L
s.checkVersion()
check('a minute later, with the version still old (the job was lost), schedules again', s.binding.calls, ['runIn 1 updated [misfire:ignore]'])
s.binding.calls.clear()
s.checkVersion(false)
check('initialize records the version and logs it', [s.binding.state.version, s.binding.calls], ['2.0.0', ['ver: New version: 2.0.0 (was: 1.0.0)']])
check('initialize clears the re-init stamp', s.binding.state.containsKey('reinitArmedAt'), false)
s.binding.calls.clear()
s.checkVersion()
check('same version: nothing', s.binding.calls, [])

println "\n${passed} passed, ${failed} failed"
System.exit(failed ? 1 : 0)
