// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Contact State Setter

 Forces selected contact sensors to "open" or "closed" by injecting a contact
 event onto the device via DeviceWrapper.sendEvent — no radio traffic, no
 physical actuation. Useful for driving automations under test. The selection is
 cleared on Done, so each visit starts with no sensor selected.

 sendEvent here writes directly to the device's event stream, so any app or
 rule subscribed to the sensor's "contact" attribute fires exactly as it would
 for a real open/close.
*/

import groovy.transform.Field

@Field static final String APP_NAME = "Contact State Setter"
@Field static final String CODE_VERSION = "1.0.3"

definition(
    name: APP_NAME,
    namespace: "iamtrep",
    author: "pj",
    description: "Sets selected contact sensors open or closed by injecting a contact event via sendEvent.",
    menu: "Automations",
    category: "Convenience",
    singleInstance: false,
    importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/ContactStateSetter.groovy",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: ""
)

preferences {
    page(name: "mainPage")
}

Map mainPage() {
    dynamicPage(name: "mainPage", title: "${APP_NAME} v${CODE_VERSION}", install: true, uninstall: true) {
        section("Contact sensors") {
            input name: "contacts", type: "capability.contactSensor", title: "Sensors to control",
                  multiple: true, required: false, submitOnChange: true
        }
        section("Set state") {
            input name: "setOpen", type: "button", title: "Set Open"
            input name: "setClosed", type: "button", title: "Set Closed"
            if (settings.contacts) {
                paragraph currentStates()
            }
        }
        section("Options") {
            label title: "App name", required: false
            input name: "txtEnable", type: "bool", title: "Enable info logging", defaultValue: true
            input name: "debugEnable", type: "bool", title: "Enable debug logging", defaultValue: false, submitOnChange: true
            if (settings.debugEnable) {
                input name: "traceEnable", type: "bool", title: "Enable trace logging", defaultValue: false
            }
        }
    }
}

// Labels and driver values reach the admin page as HTML; escape them before they are interpolated.
private static String escapeHtml(Object v) {
    return (v == null ? "" : v.toString()).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace('"', "&quot;").replace("'", "&#39;")
}

private String currentStates() {
    settings.contacts.collect { dev ->
        "${escapeHtml(dev.displayName)}: ${dev.currentValue("contact") ?: "—"}"
    }.join("<br>")
}

void installed() {
    initialize()
}

void updated() {
    migrateDebugSetting()
    app.removeSetting("contacts")
    initialize()
    if (settings.debugEnable || settings.traceEnable) runIn(1800, "logsOff")
}

// The debug setting was named debugLogging before this version; carry a saved value over once.
private void migrateDebugSetting() {
    if (settings.debugLogging == null) return
    app.updateSetting("debugEnable", [value: settings.debugLogging ? "true" : "false", type: "bool"])
    app.removeSetting("debugLogging")
    logWarn "debug logging setting renamed to debugEnable; its value is kept"
}

void initialize() {
    checkVersion(false)
    // Stateless: all work happens on button press. Nothing to subscribe or schedule.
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

void appButtonHandler(String btn) {
    checkVersion()
    switch (btn) {
        case "setOpen":   setContact("open");   break
        case "setClosed": setContact("closed"); break
        default: logWarn "unknown button '${btn}'"
    }
}

private void setContact(String value) {
    settings.contacts?.each { dev ->
        dev.sendEvent(name: "contact", value: value, type: "digital",
                      descriptionText: "${dev.displayName} contact set to ${value} by ${APP_NAME}")
        logDebug "${dev.displayName} contact -> ${value}"
    }
}

void logsOff() {
    checkVersion()
    app.updateSetting("debugEnable", [value: "false", type: "bool"])
    app.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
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
