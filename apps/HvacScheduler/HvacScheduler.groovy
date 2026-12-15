// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 HVAC Scheduler

 Parent of HVAC Scheduler programs. Lists them, creates them, imports built-in
 Thermostat Schedulers, and serves the read, command and configuration API (OAuth,
 local by default).
*/

import com.hubitat.app.InstalledAppWrapper
import groovy.transform.Field

@Field static final String CODE_VERSION = "0.3.2"
@Field static final String CHILD_NAME = "HVAC Scheduler Program"
@Field static final String BUILTIN_TYPE = "Thermostat Scheduler 2.0"

definition(
    name: "HVAC Scheduler",
    namespace: "iamtrep",
    author: "pj",
    description: "Thermostat schedules with profiles, holds and an API",
    menu: "Automations", // new in platform 2.5.0
    category: "Convenience",
    singleInstance: true,
    installOnOpen: true,
    oauth: true,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/apps/HvacScheduler/HvacScheduler.groovy",
    documentationLink: "https://github.com/iamtrep/hubitat/tree/main/apps/HvacScheduler",
    iconUrl: "", iconX2Url: ""
)

preferences {
    page(name: "mainPage")
    page(name: "apiPage")
    page(name: "importPage")
}

mappings {
    path("/programs")             { action: [GET: "apiList", POST: "apiCreate"] }
    path("/programs/:id")         { action: [GET: "apiGet", PUT: "apiPut"] }
    path("/programs/:id/command") { action: [POST: "apiCommand"] }
    path("/import")               { action: [POST: "apiImport"] }
}

Map mainPage() {
    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        section {
            app(name: "programs", appName: CHILD_NAME, namespace: "iamtrep", title: "Create New Program", multiple: true)
        }
        section {
            href "importPage", title: "Import from Thermostat Scheduler", description: "Create a program from a built-in scheduler"
        }
        section {
            href "apiPage", title: "API and access",
                 description: "Local access ${allowLocal != false ? 'on' : 'off'} · cloud access ${allowCloud ? 'on' : 'off'}"
        }
        section("Logging") {
            input "txtEnable", "bool", title: "Enable info logging", defaultValue: true
            input "debugEnable", "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (debugEnable) input "traceEnable", "bool", title: "Enable trace logging", defaultValue: false
        }
        section { paragraph "<span style='font-size:9px'>Version ${CODE_VERSION}</span>" }
    }
}

Map apiPage() {
    dynamicPage(name: "apiPage", title: "API and access") {
        section("Access") {
            input "allowLocal", "bool", title: "Allow requests from the local network", defaultValue: true
            input "allowCloud", "bool", title: "Allow requests through the Hubitat cloud", defaultValue: false
            paragraph "<div class='p-message p-message-warn' style='padding:12px'>Anyone with the token can control every program. Cloud access makes the API reachable from the internet.</div>"
            if (checkOAuth()) {
                paragraph "<code>${getFullLocalApiServerUrl()}/programs?access_token=${state.accessToken}</code>"
                tokenResetInputs()
            } else paragraph "OAuth could not be enabled; see the logs."
        }
        section("Routes") {
            paragraph "<table><tr><td><code>GET /programs</code></td><td>All programs with status</td></tr>" +
                      "<tr><td><code>GET /programs/{id}</code></td><td>Configuration and status, with a revision</td></tr>" +
                      "<tr><td><code>PUT /programs/{id}</code></td><td>Replace the configuration; send the revision from GET</td></tr>" +
                      "<tr><td><code>POST /programs/{id}/command</code></td><td>Any program device command</td></tr>" +
                      "<tr><td><code>POST /import</code></td><td>Create a paused program from a built-in scheduler: <code>{\"from\": id}</code></td></tr></table>"
        }
    }
}

void installed() { checkOAuth(); initialize() }
void updated() { unsubscribe(); unschedule(); checkOAuth(); initialize() }
void initialize() {
    checkVersion(false)
    if (debugEnable || traceEnable) runIn(1800, "logsOff")
}

Map importPage() {
    dynamicPage(name: "importPage", title: "Import from Thermostat Scheduler") {
        section {
            paragraph "Creates a paused program from a built-in Thermostat Scheduler, which is left as it is. Open the new program, check it, press Done, disable the built-in scheduler, then turn the program on."
            if (state.importResult) { paragraph state.importResult as String; state.remove('importResult') }
            List<Map> list = null
            try { list = builtinSchedulers() } catch (Exception e) { paragraph "Could not list the schedulers: ${e.message}" }
            if (list != null && !list) paragraph "This hub has no Thermostat Scheduler."
            list?.each { Map b ->
                String done = getChildApps().find { it.importedFrom() == b.id }?.label
                paragraph "${b.name}${done ? " <span style='color:var(--text-color-secondary)'>(imported as ${done})</span>" : ''}", width: 9
                input "imp~${b.id}", "button", title: "Import", width: 3
            }
        }
    }
}

void appButtonHandler(String btn) {
    checkVersion()
    if (btn.startsWith("imp~")) {
        Map r = importScheduler(btn.substring(4) as Long, null)
        state.importResult = r.httpStatus == 201 ? "Created <a href='/installedapp/configure/${r.id}'>${r.name}</a>${r.warnings ? " with ${(r.warnings as List).size()} warning(s), shown on its page" : ''}."
                                                 : "Import failed: ${r.error}${r.errors ? ': ' + (r.errors as List).join('; ') : ''}"
        return
    }
    tokenResetButton(btn)
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── API ───────────────────────────────────────────────────────────────

private Map denied() {
    String src = request?.requestSource as String
    if (src == "cloud" && !allowCloud) return [status: 403, error: "cloud access is off"]
    if (src != "cloud" && allowLocal == false) return [status: 403, error: "local access is off"]
    return null
}

private InstalledAppWrapper findProgram() {
    Long id = null
    try { id = params.id?.toString()?.toLong() } catch (Throwable t) { id = null }
    return id == null ? null : getChildAppById(id)
}

private Map parseBody() {
    try {
        Object o = parseJson(request.body ?: "{}")
        return (o instanceof Map) ? (Map) o : null
    } catch (Throwable t) { return null }
}

private Object reply(int status, Map body) { return render(status: status, contentType: "application/json", data: groovy.json.JsonOutput.toJson(body)) }

def apiList() {
    checkVersion()
    Map d = denied(); if (d) { return reply(d.status as int, [error: d.error]) }
    // A disabled program returns nothing to its parent.
    return reply(200, [programs: getChildApps().collect { it.apiStatus() ?: [id: it.id, name: it.label, status: 'disabled'] }])
}

def apiGet() {
    checkVersion()
    Map d = denied(); if (d) { return reply(d.status as int, [error: d.error]) }
    InstalledAppWrapper child = findProgram()
    if (!child) { return reply(404, [error: "no program ${params.id}"]) }
    Map doc = child.apiDocument() as Map
    if (doc == null) return reply(409, [error: "program ${params.id} is disabled"])
    return reply(200, doc)
}

def apiPut() {
    checkVersion()
    Map d = denied(); if (d) { return reply(d.status as int, [error: d.error]) }
    InstalledAppWrapper child = findProgram()
    if (!child) { return reply(404, [error: "no program ${params.id}"]) }
    Map req
    req = parseBody()
    if (req == null) return reply(400, [error: "body is not JSON"])
    Map res = child.apiPut(req) as Map
    if (res == null) return reply(409, [error: "program ${params.id} is disabled"])
    return reply(res.httpStatus as int, res.findAll { k, v -> k != 'httpStatus' })
}

def apiCommand() {
    checkVersion()
    Map d = denied(); if (d) { return reply(d.status as int, [error: d.error]) }
    InstalledAppWrapper child = findProgram()
    if (!child) { return reply(404, [error: "no program ${params.id}"]) }
    Map req
    req = parseBody()
    if (req == null) return reply(400, [error: "body is not JSON"])
    Map res = child.apiCommand(req) as Map
    if (res == null) return reply(409, [error: "program ${params.id} is disabled"])
    return reply(res?.ok == false ? 400 : 200, res)
}

// ── Import from the built-in Thermostat Scheduler ──

// Same-hub reads go to the loopback, which hub security does not gate.
private Map loopGet(String path) {
    Map out = null
    httpGet([uri: "http://127.0.0.1:8080", path: path, contentType: "application/json", timeout: 20]) { resp -> out = resp.data as Map }
    return out
}

private void collectBuiltins(List entries, List<Map> out) {
    entries?.each { Map e ->
        Map d = e.data as Map
        if (d?.type == BUILTIN_TYPE) out << [id: d.id as Long, name: stripBadge(d.name as String)]
        collectBuiltins(e.children as List, out)
    }
}

// The built-in appends its state to the label as a coloured span ("Restricted", "Hold").
String stripBadge(String label) { return (label ?: '').replaceAll(/<span[^>]*>.*?<\/span>/, '').replaceAll(/<[^>]*>/, '').trim() }

List<Map> builtinSchedulers() {
    List<Map> out = []
    collectBuiltins((loopGet("/hub2/appsList")?.apps ?: []) as List, out)
    return out
}

String importLabel(String orig, Long from) {
    String l = stripBadge(orig).replaceFirst(/^\s*Thermostat Scheduler\s*:?\s*/, '').trim()
    if (!l) l = "Imported ${from}".toString()
    String n = l
    int i = 2
    while (getChildApps().any { it.label == n }) n = "${l} ${i++}".toString()
    return n
}

// Reply body plus httpStatus.
Map importScheduler(Long from, String label) {
    Map b
    try { b = builtinSchedulers().find { it.id == from } } catch (Exception e) { return [httpStatus: 502, error: "could not list schedulers: ${e.message}".toString()] }
    if (!b) return [httpStatus: 404, error: "no Thermostat Scheduler ${from}".toString()]
    Map raw
    try {
        Map s = (loopGet("/installedapp/configure/json/${from}")?.settings ?: [:]) as Map
        Map st = ((loopGet("/installedapp/statusJson/${from}")?.appState ?: []) as List).collectEntries { Map x -> [(x.name): x.value] }
        raw = [settings: s, appState: st, fromId: from, fromLabel: b.name]
    } catch (Exception e) { return [httpStatus: 502, error: "could not read scheduler ${from}: ${e.message}".toString()] }
    String name = importLabel(label?.trim() ?: ((raw.settings as Map).origLabel as String ?: b.name as String), from)
    InstalledAppWrapper child = addChildApp("iamtrep", CHILD_NAME, name)
    Map r = child.importBuiltin(raw) as Map
    // A program that throws hands back null; the half-made program is removed either way.
    if (!r?.ok) { deleteChildApp(child.id); return [httpStatus: 400, error: "import failed", errors: r?.errors ?: ["the program raised an error; see the logs"]] }
    logCfg "imported ${b.name} as ${name}"
    return [httpStatus: 201, id: child.id, name: name, warnings: r.warnings]
}

def apiImport() {
    checkVersion()
    Map d = denied(); if (d) { return reply(d.status as int, [error: d.error]) }
    Map req
    req = parseBody()
    if (req == null) return reply(400, [error: "body is not JSON"])
    Long from = req.from?.toString()?.isLong() ? (req.from.toString() as Long) : null
    if (from == null) return reply(400, [error: "from is required"])
    Map res = importScheduler(from, req.label?.toString())
    return reply(res.httpStatus as int, res.findAll { k, v -> k != 'httpStatus' })
}

// Debug only: lets test tooling create a program the way the UI does.
def apiCreate() {
    checkVersion()
    if (!debugEnable) { return reply(404, [error: "not found"]) }
    Map d = denied(); if (d) { return reply(d.status as int, [error: d.error]) }
    Map req
    req = parseBody()
    if (req == null) return reply(400, [error: "body is not JSON"])
    String label = req.label?.toString()?.trim()
    if (!label) { return reply(400, [error: "label is required"]) }
    InstalledAppWrapper existing = getChildApps().find { it.label == label }
    if (existing) { return reply(200, [id: existing.id, created: false]) }
    InstalledAppWrapper child = addChildApp("iamtrep", CHILD_NAME, label)
    logCfg "created program ${label} (debug)"
    return reply(201, [id: child.id, created: true])
}

// ── OAuth ─────────────────────────────────────────────────────────────

// Turns OAuth on for this app type through the hub's loopback API, which needs no login.
// The save needs the code's current version number, read first.
private boolean autoEnableOAuth() {
    String base = "http://127.0.0.1:8080"
    String typeId = app.getAppTypeId()?.toString()
    if (!typeId) { logError "Could not find this app's type id"; return false }
    String internalVer = null
    try {
        httpGet([uri: base, path: "/app/ajax/code", query: [id: typeId], timeout: 15]) { resp ->
            internalVer = resp.data?.version?.toString()
        }
    } catch (Exception e) {
        logError "Could not read the app code version: ${e.message}"
        return false
    }
    if (!internalVer) { logError "Could not determine the app code version"; return false }
    boolean success = false
    try {
        httpPost([uri: base, path: "/app/edit/update", requestContentType: "application/x-www-form-urlencoded",
                  body: [id: typeId, version: internalVer, oauthEnabled: "true", _action_update: "Update"], timeout: 20]) { resp ->
            success = true
        }
    } catch (Exception e) {
        logError "Could not enable OAuth: ${e.message}"
    }
    return success
}

// Creates the access token, turning OAuth on first when the token can't be created yet.
private boolean checkOAuth() {
    if (state.accessToken) return true
    try {
        createAccessToken()
        return state.accessToken != null
    } catch (Exception e) {
        logDebug "OAuth is not enabled yet, turning it on"
        if (!autoEnableOAuth()) return false
        try {
            createAccessToken()
            return state.accessToken != null
        } catch (Exception e2) {
            logError "OAuth is on but token creation failed: ${e2.message}"
            return false
        }
    }
}

// Replaces the access token, so a leaked one stops working. Every URL that carries the old token
// fails from now on, or within a minute for a token in use (the endpoint filter caches an accepted
// token for 60 s). The log shows the last 4 characters of the new token only.
private boolean resetAccessToken() {
    try {
        revokeAccessToken()
    } catch (Exception e) {
        logDebug "No token to revoke: ${e.message}"
    }
    state.remove("accessToken")
    if (!checkOAuth()) {
        logError "Access token reset: no new token was created"
        return false
    }
    String t = state.accessToken as String
    logCfg "Access token reset, the new one ends …${t.substring(Math.max(0, t.length() - 4))}"
    return true
}

// The reset button for a page section that shows the app's URLs. A page can't show a dialog, so
// the first press shows a warning with the confirm and cancel buttons in its place.
private void tokenResetInputs() {
    if (state.tokenResetAsked) {
        paragraph "<b>Reset the access token?</b> The local and cloud URLs of this app change. " +
            "Every open page, bookmark and client that uses them stops working until it is given a new URL from this page."
        input "btnTokenResetYes", "button", title: "Yes, reset", width: 3
        input "btnTokenResetNo", "button", title: "Cancel", width: 3
    } else {
        input "btnTokenReset", "button", title: "Reset access token"
    }
}

// Handles the buttons of tokenResetInputs(); returns true when the button was one of them.
private boolean tokenResetButton(String btn) {
    if (btn == "btnTokenReset") {
        state.tokenResetAsked = true
    } else if (btn == "btnTokenResetNo") {
        state.remove("tokenResetAsked")
    } else if (btn == "btnTokenResetYes") {
        state.remove("tokenResetAsked")
        resetAccessToken()
    } else {
        return false
    }
    return true
}

void checkVersion(boolean reinit = true) {
    if (state.version == CODE_VERSION) return
    if (!reinit) {
        logVer "New version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        state.remove("reinitArmedAt")
        return
    }
    if (now() - ((state.reinitArmedAt ?: 0L) as long) < 60000L) return
    state.reinitArmedAt = now()
    runIn(1, "updated", [misfire: "ignore"])
}

// ── Logging (app) ─────────────────────────────────────────────────────
//   ⬇️ Evt  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${app.getLabel()}: " }

void logEvt  (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${app.getLabel()}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${app.getLabel()}: ${m}" }
