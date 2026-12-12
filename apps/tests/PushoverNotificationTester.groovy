/*
 *  Pushover Notification Tester
 *
 *  Copyright 2026 Dan Ogorchock
 *
 *  Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 *  in compliance with the License. You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 *  on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License
 *  for the specific language governing permissions and limitations under the License.
 *
 *  Change History:
 *
 *    Version   Date        Who             What
 *    -------   ----        ---             ----
 *     v1.0.0   2026-02-07  @hubitrep       Original Creation - Systematic test app for Pushover driver features
 *     v1.1.0   2026-10-05  @hubitrep       Automated run verifies each test from device events; emergency
 *                                          cases cover ack polling, callback URL and cancel; edge cases;
 *                                          driver-preference cases; acknowledgement run with a callback to the
 *                                          tester's own endpoint (OAuth enabled by the app itself)
 *     v1.2.0   2026-10-07  @hubitrep       Optional Pushover login: the acknowledgement run acknowledges its
 *                                          own message through the Open Client API
 *     v1.3.0   2026-12-06  @hubitrep       Mock mode: with a mock Pushover server's address set, each case also
 *                                          checks the request the mock received, field by field; mock-only
 *                                          cases cover faults, the quota and known driver defects (XFAIL)
 *
 *  Description:
 *      A button-driven test app that exercises every feature of the Pushover Notifications driver.
 *      Each test page targets a specific feature area (priorities, formatting, embedded options, etc.)
 *      and sends crafted messages to verify correct behavior.
 *
 *      The automated run passes a test only when the device records the expected event:
 *      notificationText (Pushover accepted the message), emergencyAck (pending, cancelled, expired)
 *      or limitLastUpdated (getMsgLimits). Each emergency case cancels its message once it is
 *      pending, except the poll cases, which wait for the short expiry. Preference cases set the
 *      driver's settings for one test and restore them afterwards.
 *
 *      The acknowledgement run sends one emergency message whose callback URL is this app's own
 *      cloud endpoint, then expects emergencyAck=acknowledged from the driver's polling and the
 *      callback from Pushover. Someone acknowledges the message in the Pushover app, or, after a
 *      Pushover login on the main page, the app acknowledges it through Pushover's Open Client API.
 *      The login keeps only the Open Client session secret, encrypted with the hub's key; the
 *      password setting is cleared.
 *
 *      Mock mode: with the address of a mock Pushover server set (one that records each request and
 *      answers GET /_requests and POST /_mock control calls), and a device whose driver build sends to
 *      it, each case also checks what the mock received: the fields it expects, and for some cases
 *      the number of requests or device attributes. The mock acknowledges or expires emergency
 *      messages itself, so the acknowledgement case runs unattended. Mock-only cases inject faults
 *      (5xx, quota 429, hung and dropped connections) and cover known driver defects; a known defect
 *      that still fails is XFAIL, and one that passes is XPASS (fixed: make it a plain case).
 */

import groovy.json.JsonOutput
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

// ========================================
// CONSTANTS
// ========================================
// The decrypted session secret by app id, value [ciphertext, plaintext]: decrypt() costs
// ~350 ms on a C-8 Pro and ~830 ms on a C-7, and the main page reads the secret three times.
@Field static final ConcurrentHashMap<String, List<String>> SECRET_CACHE = new ConcurrentHashMap<>()
@Field static final String TEST_URL = "https://hubitat.com"
@Field static final String PUSHOVER_API = "https://api.pushover.net"
@Field static final String TEST_URL_TITLE = "Hubitat Website"
@Field static final String TEST_IMAGE_URL = "https://placehold.co/100x100.png"
@Field static final String TEST_SOUND = "cosmic"
@Field static final String TEST_SOUND_ALT = "magic"
@Field static final String TEST_DEVICE = "ALL"
@Field static final int TEST_SELFDESTRUCT_SHORT = 30
@Field static final int TEST_SELFDESTRUCT_LONG = 60
@Field static final int TEST_EMERGENCY_RETRY = 30
@Field static final int TEST_EMERGENCY_EXPIRE = 60
@Field static final int TEST_EMERGENCY_RETRY_UNDER_MIN = 10
@Field static final int TEST_EMERGENCY_EXPIRE_OVER_MAX = 99999
@Field static final int TEST_EMERGENCY_POLL = 30
@Field static final int TEST_ACK_TIMEOUT_SECONDS = 240
@Field static final int ACK_CHECK_SECONDS = 10
@Field static final int TEST_MANUAL_ACK_TIMEOUT_SECONDS = 600
@Field static final int TEST_LONG_MESSAGE_LENGTH = 1100
@Field static final int TEST_DELAY_SECONDS = 3
// An in-progress run that records no step for this long is treated as dead (stale),
// so the UI doesn't stay locked after a run is interrupted (hub reboot, code save, etc.)
@Field static final long STALE_RUN_MS = 30000

definition(
    name: "Pushover Notification Tester",
    namespace: "ogiewon",
    author: "Dan Ogorchock",
    description: "Systematic test app for the Pushover Notifications driver",
    oauth: true,
    iconUrl: "",
    iconX2Url: "")

mappings {
    path("/pushoverCallback") { action: [POST: "handlePushoverCallback"] }
}

preferences {
    page(name: "mainPage")
    page(name: "priorityTests")
    page(name: "formattingTests")
    page(name: "bracketOptionTests")
    page(name: "legacyOptionTests")
    page(name: "emergencyTests")
    page(name: "combinationTests")
    page(name: "commandTests")
    page(name: "testResults")
}

// ========================================
// MAIN PAGE
// ========================================
Map mainPage() {
    dynamicPage(name: "mainPage", install: true, uninstall: true) {
        section("Device Selection") {
            input "pushoverDevice", "capability.notification", title: "Select Pushover Device", required: true, submitOnChange: true
            input "mockUrl", "text", title: "Mock Pushover server (blank: the real Pushover)", required: false, submitOnChange: true,
                description: "e.g. http://192.0.2.10:18471; the device must use a driver build that sends there"
        }
        if (pushoverDevice) {
            section("Automated Test Run") {
                boolean runStale = isRunStale()
                // An interrupted run can leave a test's preferences on the device, including a
                // callback URL that carries this app's access token; put them back.
                if (state.savedPrefs && (!state.testRunInProgress || runStale)) restorePrefs()
                if (state.testRunInProgress && !runStale) {
                    int total = state.testTotal ?: 0
                    int current = state.currentTestIndex ?: 0
                    paragraph "<b>Completed ${current} of ${total} tests...</b>"
                    if (state.currentTestName) {
                        paragraph "Last started: ${state.currentTestName}"
                    }
                    paragraph "<i>This page does not auto-update — tap Refresh Status to see progress.</i>"
                    input "btnRefreshStatus", "button", title: "Refresh Status"
                    input "btnStopTests", "button", title: "Stop Tests"
                } else {
                    if (state.testRunInProgress && runStale) {
                        paragraph "<b>⚠ Previous run did not finish cleanly</b> (no activity for a while). Start a new run, or Stop to reset."
                        input "btnStopTests", "button", title: "Stop Tests"
                    }
                    input "btnRunAll", "button", title: "Run All Tests (Skip Emergency)"
                    input "btnRunAllWithEmergency", "button", title: "Run All Tests (Include Emergency)"
                    String ackHow = openClientSecret() ? "acknowledged by this app" : "acknowledge the message within ${TEST_MANUAL_ACK_TIMEOUT_SECONDS / 60} min"
                    input "btnRunAckTest", "button", title: "Run Acknowledgement Test (${ackHow})"
                }
                if (state.testResults) {
                    int passed = state.testResults.count { it.status == "pass" }
                    int failed = state.testResults.count { it.status == "fail" }
                    int skipped = state.testResults.count { it.status == "skipped" }
                    int xfail = state.testResults.count { it.status == "xfail" }
                    int xpass = state.testResults.count { it.status == "xpass" }
                    String known = (xfail || xpass) ? ", ${xfail} known defects, ${xpass} XPASS" : ""
                    paragraph "<b>Last Run${state.lastRunMock ? ' (mock)' : ''}:</b> ${passed} passed, ${failed} failed, ${skipped} skipped${known}"
                    href "testResults", title: "View Detailed Results", description: "See pass/fail for each test"
                }
            }
            section("Pushover Login (automatic acknowledgement)", hideable: true, hidden: openClientSecret() != null) {
                if (openClientSecret()) {
                    paragraph "Logged in as <b>${state.openClientEmail}</b>. The acknowledgement run acknowledges its own message."
                    input "btnPushoverLogout", "button", title: "Log Out"
                } else {
                    paragraph "Log in to let the acknowledgement run acknowledge its message through Pushover's Open Client API. Only the session secret is kept; the password is cleared after the login."
                    input "poEmail", "text", title: "Pushover email", required: false, submitOnChange: true
                    input "poPassword", "password", title: "Pushover password", required: false, submitOnChange: true
                    input "poTwofa", "text", title: "Two-factor code (if enabled on the account)", required: false, submitOnChange: true
                    input "btnPushoverLogin", "button", title: "Log In"
                }
                if (state.loginError) paragraph "<b>Login failed:</b> ${state.loginError}"
            }
            section("Test Pages") {
                href "priorityTests", title: "Priority Tests", description: "Test [S], [L], [N], [H], [E], and default priority"
                href "formattingTests", title: "Formatting Tests", description: "Test [HTML], [OPEN]/[CLOSE], newlines, bold/italic/underline/color"
                href "bracketOptionTests", title: "Embedded Options (Bracket Syntax)", description: "Test [TITLE=], [SOUND=], [DEVICE=], [URL=], [URLTITLE=], [IMAGE=], [SELFDESTRUCT=]"
                href "legacyOptionTests", title: "Embedded Options (Legacy Syntax)", description: "Test ^title^, #sound#, *device*, \u00a7url\u00a7, \u00a4urlTitle\u00a4, \u00a8imageUrl\u00a8"
                href "emergencyTests", title: "Emergency Tests", description: "Test [E] with [EM.RETRY=], [EM.EXPIRE=], [EM.POLL=], [EM.CALLBACK=], legacy \u00a9retry\u00a9, \u2122expire\u2122, and cancel"
                href "combinationTests", title: "Combination Tests", description: "Test multiple options combined in one message"
                href "commandTests", title: "Command Tests", description: "Test speak(), getMsgLimits(), view attributes"
            }
            section("Last Test Result") {
                if (state.lastTestName) {
                    paragraph "<b>Test:</b> ${state.lastTestName}"
                    paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
                    paragraph "<b>Time:</b> ${state.lastTestTime}"
                } else {
                    paragraph "<i>No tests run yet</i>"
                }
            }
            section("Device Attributes") {
                def attrs = getDeviceAttributes()
                paragraph "<b>notificationText:</b> ${attrs.notificationText ?: 'n/a'}"
                paragraph "<b>emergencyAck:</b> ${attrs.emergencyAck ?: 'n/a'}"
                paragraph "<b>messageLimit:</b> ${attrs.messageLimit ?: 'n/a'}"
                paragraph "<b>messagesRemaining:</b> ${attrs.messagesRemaining ?: 'n/a'}"
                paragraph "<b>limitResetDate:</b> ${attrs.limitResetDate ?: 'n/a'}"
                paragraph "<b>limitLastUpdated:</b> ${attrs.limitLastUpdated ?: 'n/a'}"
            }
        }
        section("Settings") {
            input "logEnable", "bool", title: "Enable debug logging", defaultValue: true
            label title: "Optionally assign a custom name for this app", required: false
        }
    }
}

// ========================================
// PRIORITY TESTS
// ========================================
Map priorityTests() {
    dynamicPage(name: "priorityTests", title: "Priority Tests", install: false, uninstall: false) {
        section("Send a test message at each priority level") {
            input "btnPriorityDefault", "button", title: "Default Priority (no prefix)"
            input "btnPriorityLowest", "button", title: "Lowest Priority [S]"
            input "btnPriorityLow", "button", title: "Low Priority [L]"
            input "btnPriorityNormal", "button", title: "Normal Priority [N]"
            input "btnPriorityHigh", "button", title: "High Priority [H]"
            input "btnPriorityEmergency", "button", title: "Emergency Priority [E]"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// FORMATTING TESTS
// ========================================
Map formattingTests() {
    dynamicPage(name: "formattingTests", title: "Formatting Tests", install: false, uninstall: false) {
        section("HTML Mode") {
            input "btnHtmlBasic", "button", title: "Basic [HTML] message"
            input "btnHtmlBold", "button", title: "[HTML] Bold text"
            input "btnHtmlItalic", "button", title: "[HTML] Italic text"
            input "btnHtmlUnderline", "button", title: "[HTML] Underline text"
            input "btnHtmlColor", "button", title: "[HTML] Red colored text"
            input "btnHtmlCombined", "button", title: "[HTML] Bold + Italic + Color"
        }
        section("HTML Character Substitution") {
            input "btnHtmlOpenClose", "button", title: "[HTML] with [OPEN]/[CLOSE] tags"
            input "btnHtmlCustomChars", "button", title: "[HTML] with \u2264/\u2265 custom chars"
        }
        section("Newlines") {
            input "btnNewlines", "button", title: "Message with \\n newlines"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// BRACKET OPTION TESTS
// ========================================
Map bracketOptionTests() {
    dynamicPage(name: "bracketOptionTests", title: "Embedded Options (Bracket Syntax)", install: false, uninstall: false) {
        section("Individual Options") {
            input "btnBracketTitle", "button", title: "[TITLE=Test Title]"
            input "btnBracketSound", "button", title: "[SOUND=${TEST_SOUND}]"
            input "btnBracketDevice", "button", title: "[DEVICE=${TEST_DEVICE}]"
            input "btnBracketUrl", "button", title: "[URL=${TEST_URL}]"
            input "btnBracketUrlTitle", "button", title: "[URL=...][URLTITLE=${TEST_URL_TITLE}]"
            input "btnBracketImage", "button", title: "[IMAGE=...] (test image)"
            input "btnBracketSelfDestruct", "button", title: "[SELFDESTRUCT=${TEST_SELFDESTRUCT_SHORT}] (auto-delete in ${TEST_SELFDESTRUCT_SHORT}s)"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// LEGACY OPTION TESTS
// ========================================
Map legacyOptionTests() {
    dynamicPage(name: "legacyOptionTests", title: "Embedded Options (Legacy Syntax)", install: false, uninstall: false) {
        section("Individual Options") {
            input "btnLegacyTitle", "button", title: "^Test Title^ (legacy title)"
            input "btnLegacySound", "button", title: "#${TEST_SOUND}# (legacy sound)"
            input "btnLegacyDevice", "button", title: "*device* (legacy device)"
            input "btnLegacyUrl", "button", title: "\u00a7url\u00a7 (legacy URL)"
            input "btnLegacyUrlTitle", "button", title: "\u00a7url\u00a7 \u00a4title\u00a4 (legacy URL+title)"
            input "btnLegacyImage", "button", title: "\u00a8imageUrl\u00a8 (legacy image)"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// EMERGENCY TESTS
// ========================================
Map emergencyTests() {
    dynamicPage(name: "emergencyTests", title: "Emergency Tests", install: false, uninstall: false) {
        section("<b>WARNING:</b> Emergency messages repeat until acknowledged!") {
            paragraph "These tests send Emergency priority messages. You must acknowledge them in the Pushover app to stop the repeating alerts."
        }
        section("Bracket Syntax") {
            input "btnEmergDefault", "button", title: "[E] Emergency (driver defaults)"
            input "btnEmergRetryExpire", "button", title: "[E] + [EM.RETRY=${TEST_EMERGENCY_RETRY}][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE}]"
            input "btnEmergMinRetry", "button", title: "[E] + [EM.RETRY=${TEST_EMERGENCY_RETRY_UNDER_MIN}] (tests min clamp to 30)"
            input "btnEmergMaxExpire", "button", title: "[E] + [EM.EXPIRE=${TEST_EMERGENCY_EXPIRE_OVER_MAX}] (tests max clamp to 10800)"
        }
        section("Legacy Syntax") {
            input "btnEmergLegacyRetryExpire", "button", title: "[E] + \u00a9${TEST_EMERGENCY_RETRY}\u00a9 + \u2122${TEST_EMERGENCY_EXPIRE}\u2122 (legacy retry/expire)"
        }
        section("Acknowledgement") {
            input "btnEmergPoll", "button", title: "[E] + [EM.POLL=${TEST_EMERGENCY_POLL}] + [EM.EXPIRE=${TEST_EMERGENCY_EXPIRE}] (emergencyAck goes pending, then acknowledged or expired)"
            input "btnEmergCallback", "button", title: "[E] + [EM.CALLBACK=${TEST_URL}] + [EM.POLL=${TEST_EMERGENCY_POLL}]"
            input "btnEmergCancel", "button", title: "Cancel the tracked emergency message"
            paragraph "<b>emergencyAck:</b> ${getDeviceAttributes().emergencyAck ?: 'n/a'}"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// COMBINATION TESTS
// ========================================
Map combinationTests() {
    dynamicPage(name: "combinationTests", title: "Combination Tests", install: false, uninstall: false) {
        section("Multiple options in one message") {
            input "btnComboHighHtmlTitle", "button", title: "[H] + [HTML] + [TITLE=Alert] + bold text"
            input "btnComboUrlImageSound", "button", title: "[TITLE=...] + [URL=...] + [URLTITLE=...] + [SOUND=...] + [IMAGE=...]"
            input "btnComboLowSelfDestruct", "button", title: "[L] + [SELFDESTRUCT=${TEST_SELFDESTRUCT_LONG}] + [TITLE=Temp Msg]"
            input "btnComboEverything", "button", title: "Kitchen Sink: [H][HTML][TITLE=][SOUND=][URL=][URLTITLE=][IMAGE=]"
            input "btnComboNewlineHtml", "button", title: "[HTML] + newlines + bold + color"
        }
        section("Mixed Legacy + Bracket") {
            input "btnComboMixedSyntax", "button", title: "[H] + ^title^ + #sound# (mixed syntax)"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// COMMAND TESTS
// ========================================
Map commandTests() {
    dynamicPage(name: "commandTests", title: "Command Tests", install: false, uninstall: false) {
        section("speak() Command") {
            input "btnSpeak", "button", title: "Send via speak() instead of deviceNotification()"
            input "btnSpeakWithOptions", "button", title: "speak() with [H][TITLE=Speak Test]"
        }
        section("getMsgLimits() Command") {
            input "btnGetLimits", "button", title: "Call getMsgLimits() to refresh attributes"
        }
        section("Current Device Attributes") {
            def attrs = getDeviceAttributes()
            paragraph "<b>notificationText:</b> ${attrs.notificationText ?: 'n/a'}"
            paragraph "<b>messageLimit:</b> ${attrs.messageLimit ?: 'n/a'}"
            paragraph "<b>messagesRemaining:</b> ${attrs.messagesRemaining ?: 'n/a'}"
            paragraph "<b>limitReset:</b> ${attrs.limitReset ?: 'n/a'}"
            paragraph "<b>limitResetDate:</b> ${attrs.limitResetDate ?: 'n/a'}"
            paragraph "<b>limitLastUpdated:</b> ${attrs.limitLastUpdated ?: 'n/a'}"
        }
        section("Last Test Result") {
            if (state.lastTestName) {
                paragraph "<b>Test:</b> ${state.lastTestName}"
                paragraph "<b>Message Sent:</b> <code>${state.lastTestMessage}</code>"
            } else {
                paragraph "<i>No tests run yet</i>"
            }
        }
    }
}

// ========================================
// TEST RESULTS PAGE
// ========================================
Map testResults() {
    dynamicPage(name: "testResults", title: "Test Results", install: false, uninstall: false) {
        if (state.testResults) {
            section("Summary") {
                int passed = state.testResults.count { it.status == "pass" }
                int failed = state.testResults.count { it.status == "fail" }
                int skipped = state.testResults.count { it.status == "skipped" }
                int xfail = state.testResults.count { it.status == "xfail" }
                int xpass = state.testResults.count { it.status == "xpass" }
                int total = state.testResults.size()
                paragraph "<b>${passed}</b> passed / <b>${failed}</b> failed / <b>${skipped}</b> skipped / <b>${xfail}</b> known defects / <b>${xpass}</b> XPASS (${total} total)"
                if (state.testRunStartTime) paragraph "<b>Started:</b> ${state.testRunStartTime}"
                if (state.testRunEndTime) paragraph "<b>Finished:</b> ${state.testRunEndTime}"
            }
            section("Details") {
                state.testResults.each { result ->
                    String statusLabel
                    if (result.status == "pass") {
                        statusLabel = '<font color="green"><b>PASS</b></font>'
                    } else if (result.status == "fail") {
                        statusLabel = '<font color="red"><b>FAIL</b></font>'
                    } else if (result.status == "xfail") {
                        statusLabel = '<font color="darkorange"><b>XFAIL</b></font>'
                    } else if (result.status == "xpass") {
                        statusLabel = '<font color="blue"><b>XPASS</b></font>'
                    } else {
                        statusLabel = '<font color="gray"><b>SKIP</b></font>'
                    }
                    String line = "${statusLabel} - ${result.name}"
                    if (result.error) line += " <i>(${result.error})</i>"
                    paragraph line
                }
            }
        } else {
            section {
                paragraph "<i>No test results yet. Run tests from the main page.</i>"
            }
        }
    }
}

// ========================================
// BUTTON HANDLER
// ========================================
void appButtonHandler(String buttonName) {
    if (logEnable) log.debug "appButtonHandler: ${buttonName}"

    switch (buttonName) {
        // Priority tests
        case "btnPriorityDefault":
            sendTest("Default Priority", "Test: default priority (no prefix)")
            break
        case "btnPriorityLowest":
            sendTest("Lowest Priority [S]", "[S]Test: lowest priority (-2)")
            break
        case "btnPriorityLow":
            sendTest("Low Priority [L]", "[L]Test: low priority (-1)")
            break
        case "btnPriorityNormal":
            sendTest("Normal Priority [N]", "[N]Test: normal priority (0)")
            break
        case "btnPriorityHigh":
            sendTest("High Priority [H]", "[H]Test: high priority (1)")
            break
        case "btnPriorityEmergency":
            sendTest("Emergency Priority [E]", "[E]Test: emergency priority (2) - ACK to stop")
            break

        // Formatting tests
        case "btnHtmlBasic":
            sendTest("Basic HTML", "[HTML]Test: <b>HTML mode</b> is active")
            break
        case "btnHtmlBold":
            sendTest("HTML Bold", "[HTML]Test: this is <b>bold text</b>")
            break
        case "btnHtmlItalic":
            sendTest("HTML Italic", "[HTML]Test: this is <i>italic text</i>")
            break
        case "btnHtmlUnderline":
            sendTest("HTML Underline", "[HTML]Test: this is <u>underlined text</u>")
            break
        case "btnHtmlColor":
            sendTest("HTML Color", '[HTML]Test: this is <font color="#FF0000">red text</font>')
            break
        case "btnHtmlCombined":
            sendTest("HTML Combined", '[HTML]Test: <b>bold</b> and <i>italic</i> and <font color="#0000FF">blue</font>')
            break
        case "btnHtmlOpenClose":
            sendTest("HTML [OPEN]/[CLOSE]", "[HTML]Test: [OPEN]b[CLOSE]bold via OPEN/CLOSE[OPEN]/b[CLOSE]")
            break
        case "btnHtmlCustomChars":
            sendTest("HTML \u2264/\u2265 chars", "[HTML]Test: \u2264b\u2265bold via custom chars\u2264/b\u2265")
            break
        case "btnNewlines":
            sendTest("Newlines", "Test: line one\\nline two\\nline three")
            break

        // Bracket option tests
        case "btnBracketTitle":
            sendTest("Bracket [TITLE]", "[TITLE=Test Title]Test: message with custom title")
            break
        case "btnBracketSound":
            sendTest("Bracket [SOUND]", "[SOUND=${TEST_SOUND}]Test: message with ${TEST_SOUND} sound")
            break
        case "btnBracketDevice":
            sendTest("Bracket [DEVICE]", "[DEVICE=${TEST_DEVICE}]Test: message sent to ${TEST_DEVICE}")
            break
        case "btnBracketUrl":
            sendTest("Bracket [URL]", "[URL=${TEST_URL}]Test: message with clickable URL")
            break
        case "btnBracketUrlTitle":
            sendTest("Bracket [URL]+[URLTITLE]", "[URL=${TEST_URL}][URLTITLE=${TEST_URL_TITLE}]Test: URL with display title")
            break
        case "btnBracketImage":
            sendTest("Bracket [IMAGE]", "[IMAGE=${TEST_IMAGE_URL}]Test: message with custom icon")
            break
        case "btnBracketSelfDestruct":
            sendTest("Bracket [SELFDESTRUCT]", "[SELFDESTRUCT=${TEST_SELFDESTRUCT_SHORT}]Test: this message auto-deletes in ${TEST_SELFDESTRUCT_SHORT} seconds")
            break

        // Legacy option tests
        case "btnLegacyTitle":
            sendTest("Legacy ^title^", "^Test Title^Test: message with legacy title syntax")
            break
        case "btnLegacySound":
            sendTest("Legacy #sound#", "#${TEST_SOUND}#Test: message with legacy sound syntax")
            break
        case "btnLegacyDevice":
            sendTest("Legacy *device*", "*${TEST_DEVICE}*Test: message with legacy device syntax")
            break
        case "btnLegacyUrl":
            sendTest("Legacy \u00a7url\u00a7", "\u00a7${TEST_URL}\u00a7Test: message with legacy URL syntax")
            break
        case "btnLegacyUrlTitle":
            sendTest("Legacy \u00a7url\u00a7+\u00a4title\u00a4", "\u00a7${TEST_URL}\u00a7\u00a4${TEST_URL_TITLE}\u00a4Test: legacy URL with title")
            break
        case "btnLegacyImage":
            sendTest("Legacy \u00a8image\u00a8", "\u00a8${TEST_IMAGE_URL}\u00a8Test: legacy image syntax")
            break

        // Emergency tests
        case "btnEmergDefault":
            sendTest("Emergency Default", "[E]Test: emergency with driver defaults - ACK to stop")
            break
        case "btnEmergRetryExpire":
            sendTest("Emergency Retry+Expire", "[E][EM.RETRY=${TEST_EMERGENCY_RETRY}][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE}]Test: retry ${TEST_EMERGENCY_RETRY}s, expire ${TEST_EMERGENCY_EXPIRE}s - ACK to stop")
            break
        case "btnEmergMinRetry":
            sendTest("Emergency Min Retry", "[E][EM.RETRY=${TEST_EMERGENCY_RETRY_UNDER_MIN}]Test: retry=${TEST_EMERGENCY_RETRY_UNDER_MIN} should clamp to 30 - ACK to stop")
            break
        case "btnEmergMaxExpire":
            sendTest("Emergency Max Expire", "[E][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE_OVER_MAX}]Test: expire=${TEST_EMERGENCY_EXPIRE_OVER_MAX} should clamp to 10800 - ACK to stop")
            break
        case "btnEmergLegacyRetryExpire":
            sendTest("Emergency Legacy Retry+Expire", "[E]\u00a9${TEST_EMERGENCY_RETRY}\u00a9\u2122${TEST_EMERGENCY_EXPIRE}\u2122Test: legacy retry ${TEST_EMERGENCY_RETRY}s, expire ${TEST_EMERGENCY_EXPIRE}s - ACK to stop")
            break
        case "btnEmergPoll":
            sendTest("Emergency Poll", emergencyPollMessage())
            break
        case "btnEmergCallback":
            sendTest("Emergency Callback URL", emergencyCallbackMessage())
            break
        case "btnEmergCancel":
            runCancelEmergency()
            break

        // Combination tests
        case "btnComboHighHtmlTitle":
            sendTest("Combo: High+HTML+Title", "[H][HTML][TITLE=Alert]Test: <b>high priority HTML</b> with custom title")
            break
        case "btnComboUrlImageSound":
            sendTest("Combo: URL+Image+Sound", "[TITLE=Link Test][URL=${TEST_URL}][URLTITLE=${TEST_URL_TITLE}][SOUND=${TEST_SOUND_ALT}][IMAGE=${TEST_IMAGE_URL}]Test: title, URL, sound, and image combined")
            break
        case "btnComboLowSelfDestruct":
            sendTest("Combo: Low+SelfDestruct+Title", "[L][SELFDESTRUCT=${TEST_SELFDESTRUCT_LONG}][TITLE=Temp Msg]Test: low priority, auto-deletes in ${TEST_SELFDESTRUCT_LONG}s")
            break
        case "btnComboEverything":
            sendTest("Combo: Kitchen Sink", "[H][HTML][TITLE=Kitchen Sink][SOUND=${TEST_SOUND}][URL=${TEST_URL}][URLTITLE=${TEST_URL_TITLE}][IMAGE=${TEST_IMAGE_URL}]Test: <b>all options</b> at once")
            break
        case "btnComboNewlineHtml":
            sendTest("Combo: Newline+HTML+Bold+Color", '[HTML]Test: line one\\n[OPEN]b[CLOSE]bold on line two[OPEN]/b[CLOSE]\\n\u2264font color="#FF0000"\u2265red on line three\u2264/font\u2265')
            break
        case "btnComboMixedSyntax":
            sendTest("Combo: Mixed Syntax", "[H]^Mixed Syntax^#${TEST_SOUND}#Test: high priority with legacy title and sound")
            break

        // Command tests
        case "btnSpeak":
            sendSpeakTest("speak() Command", "Test: sent via speak() command")
            break
        case "btnSpeakWithOptions":
            sendSpeakTest("speak() with Options", "[H][TITLE=Speak Test]Test: speak() with high priority and title")
            break
        case "btnGetLimits":
            runGetLimits()
            break

        // Automated test run
        case "btnRunAll":
            runTests("standard")
            break
        case "btnRunAllWithEmergency":
            runTests("emergency")
            break
        case "btnRunAckTest":
            runTests("ack")
            break
        case "btnStopTests":
            stopTests()
            break
        case "btnPushoverLogin":
            pushoverLogin()
            break
        case "btnPushoverLogout":
            state.remove("openClientSecretEnc")
            state.remove("openClientEmail")
            state.remove("loginError")
            break
        case "btnRefreshStatus":
            // No-op: pressing any button re-renders the page, refreshing the progress display
            break

        default:
            log.warn "Unknown button: ${buttonName}"
    }
}

// ========================================
// TEST HELPERS
// ========================================
private void sendTest(String testName, String message) {
    if (logEnable) log.debug "sendTest(${testName}): ${message}"

    state.lastTestName = testName
    state.lastTestMessage = message
    state.lastTestTime = new Date().format("yyyy-MM-dd HH:mm:ss")

    try {
        pushoverDevice.deviceNotification(message)
        if (logEnable) log.debug "sendTest(${testName}): sent successfully"
    } catch (e) {
        log.error "sendTest(${testName}): error = ${e}"
        state.lastTestName = "${testName} - ERROR"
    }
}

private void sendSpeakTest(String testName, String message) {
    if (logEnable) log.debug "sendSpeakTest(${testName}): ${message}"

    state.lastTestName = testName
    state.lastTestMessage = message
    state.lastTestTime = new Date().format("yyyy-MM-dd HH:mm:ss")

    try {
        pushoverDevice.speak(message)
        if (logEnable) log.debug "sendSpeakTest(${testName}): sent successfully"
    } catch (e) {
        log.error "sendSpeakTest(${testName}): error = ${e}"
        state.lastTestName = "${testName} - ERROR"
    }
}

private void runGetLimits() {
    if (logEnable) log.debug "runGetLimits(): calling getMsgLimits()"

    state.lastTestName = "getMsgLimits()"
    state.lastTestMessage = "Called getMsgLimits() - check attributes"
    state.lastTestTime = new Date().format("yyyy-MM-dd HH:mm:ss")

    try {
        pushoverDevice.getMsgLimits()
        if (logEnable) log.debug "runGetLimits(): called successfully"
    } catch (e) {
        log.error "runGetLimits(): error = ${e}"
        state.lastTestName = "getMsgLimits() - ERROR"
    }
}

private void runCancelEmergency() {
    state.lastTestName = "cancelEmergencyMessage()"
    state.lastTestMessage = "Called cancelEmergencyMessage() - check emergencyAck"
    state.lastTestTime = new Date().format("yyyy-MM-dd HH:mm:ss")

    try {
        pushoverDevice.cancelEmergencyMessage()
    } catch (e) {
        log.error "runCancelEmergency(): error = ${e}"
        state.lastTestName = "cancelEmergencyMessage() - ERROR"
    }
}

private String emergencyPollMessage() {
    return "[E][EM.RETRY=${TEST_EMERGENCY_RETRY}][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE}][EM.POLL=${TEST_EMERGENCY_POLL}]Test: ack polling, expires in ${TEST_EMERGENCY_EXPIRE}s"
}

private String longMessage() {
    String head = "Test: long message "
    return head + ("x" * (TEST_LONG_MESSAGE_LENGTH - head.length()))
}

private String callbackUrl() {
    // The mock calls back from the LAN; Pushover from the internet, through the cloud endpoint.
    String base = mockMode() ? getFullLocalApiServerUrl() : getFullApiServerUrl()
    return "${base}/pushoverCallback?access_token=${state.accessToken}"
}

private String imageUrl() {
    return mockMode() ? "${mockBase()}/img/test.jpg" : TEST_IMAGE_URL
}

private String emergencyCallbackMessage() {
    return "[E][EM.CALLBACK=${TEST_URL}][EM.POLL=${TEST_EMERGENCY_POLL}]Test: callback URL - cancelled by the tester"
}

private Map getDeviceAttributes() {
    Map attrs = [:]
    if (pushoverDevice) {
        try {
            attrs.notificationText = pushoverDevice.currentValue("notificationText")
            attrs.emergencyAck = pushoverDevice.currentValue("emergencyAck")
            attrs.messageLimit = pushoverDevice.currentValue("messageLimit")
            attrs.messagesRemaining = pushoverDevice.currentValue("messagesRemaining")
            attrs.limitReset = pushoverDevice.currentValue("limitReset")
            attrs.limitResetDate = pushoverDevice.currentValue("limitResetDate")
            attrs.limitLastUpdated = pushoverDevice.currentValue("limitLastUpdated")
        } catch (e) {
            if (logEnable) log.debug "getDeviceAttributes(): ${e}"
        }
    }
    return attrs
}

// ========================================
// AUTOMATED TEST RUN
// ========================================
// expect: fields the mock must receive in the last messages.json request (mock mode only):
// a String must match, null means the field is absent, a List lists the accepted values, and
// "attachment" is true when a JPEG is attached. Other mock-mode keys: mockCtl (a control call
// before the case), mockOnly, mockRequests (messages.json requests the case makes), expectAttr
// (device attributes afterwards), maxLen (field lengths), noWarnings (the mock's parser had no
// complaint), expectSent: false (no notificationText event), knownDefect (XFAIL until fixed),
// needsAttr (runs only when the driver declares that attribute). An expectAttr the driver does
// not declare is not checked: a build with the quota hold alone has no quotaStatus.
private List getTestCases() {
    String img = imageUrl()
    String mock = mockBase()
    Map em60 = [priority: "2", retry: "60", expire: "900"]
    return [
        // Priority tests
        [name: "Default Priority", message: "Test: default priority (no prefix)",
         expect: [priority: ["0", null], message: "Test: default priority (no prefix)", title: null, html: null]],
        [name: "Lowest Priority [S]", message: "[S]Test: lowest priority (-2)", expect: [priority: "-2", message: "Test: lowest priority (-2)"]],
        [name: "Low Priority [L]", message: "[L]Test: low priority (-1)", expect: [priority: "-1", message: "Test: low priority (-1)"]],
        [name: "Normal Priority [N]", message: "[N]Test: normal priority (0)", expect: [priority: "0", message: "Test: normal priority (0)"]],
        [name: "High Priority [H]", message: "[H]Test: high priority (1)", expect: [priority: "1", message: "Test: high priority (1)"]],
        [name: "Emergency Priority [E]", message: "[E]Test: emergency priority (2) - ACK to stop", emergency: true, after: "cancel", expect: em60],

        // Formatting tests
        [name: "Basic HTML", message: "[HTML]Test: <b>HTML mode</b> is active", expect: [html: "1", message: "Test: <b>HTML mode</b> is active"]],
        [name: "HTML Bold", message: "[HTML]Test: this is <b>bold text</b>", expect: [html: "1", message: "Test: this is <b>bold text</b>"]],
        [name: "HTML Italic", message: "[HTML]Test: this is <i>italic text</i>", expect: [html: "1", message: "Test: this is <i>italic text</i>"]],
        [name: "HTML Underline", message: "[HTML]Test: this is <u>underlined text</u>", expect: [html: "1", message: "Test: this is <u>underlined text</u>"]],
        [name: "HTML Color", message: '[HTML]Test: this is <font color="#FF0000">red text</font>', expect: [html: "1", message: 'Test: this is <font color="#FF0000">red text</font>']],
        [name: "HTML Combined", message: '[HTML]Test: <b>bold</b> and <i>italic</i> and <font color="#0000FF">blue</font>',
         expect: [html: "1", message: 'Test: <b>bold</b> and <i>italic</i> and <font color="#0000FF">blue</font>']],
        [name: "HTML [OPEN]/[CLOSE]", message: "[HTML]Test: [OPEN]b[CLOSE]bold via OPEN/CLOSE[OPEN]/b[CLOSE]", expect: [html: "1", message: "Test: <b>bold via OPEN/CLOSE</b>"]],
        [name: "HTML ≤/≥ chars", message: "[HTML]Test: ≤b≥bold via custom chars≤/b≥", expect: [html: "1", message: "Test: <b>bold via custom chars</b>"]],
        [name: "Newlines", message: "Test: line one\\nline two\\nline three", expect: [html: "1", message: "Test: line one<br>line two<br>line three"]],

        // Bracket option tests
        [name: "Bracket [TITLE]", message: "[TITLE=Test Title]Test: message with custom title", expect: [title: "Test Title", message: "Test: message with custom title"]],
        [name: "Bracket [SOUND]", message: "[SOUND=${TEST_SOUND}]Test: message with ${TEST_SOUND} sound", expect: [sound: TEST_SOUND, message: "Test: message with ${TEST_SOUND} sound".toString()]],
        [name: "Bracket [DEVICE]", message: "[DEVICE=${TEST_DEVICE}]Test: message sent to ${TEST_DEVICE}", expect: [device: null]],
        [name: "Bracket [URL]", message: "[URL=${TEST_URL}]Test: message with clickable URL", expect: [url: TEST_URL, url_title: null]],
        [name: "Bracket [URL]+[URLTITLE]", message: "[URL=${TEST_URL}][URLTITLE=${TEST_URL_TITLE}]Test: URL with display title", expect: [url: TEST_URL, url_title: TEST_URL_TITLE]],
        [name: "Bracket [IMAGE]", message: "[IMAGE=${img}]Test: message with custom icon", expect: [attachment: true, message: "Test: message with custom icon"]],
        [name: "Bracket [SELFDESTRUCT]", message: "[SELFDESTRUCT=${TEST_SELFDESTRUCT_SHORT}]Test: this message auto-deletes in ${TEST_SELFDESTRUCT_SHORT} seconds",
         expect: [ttl: "${TEST_SELFDESTRUCT_SHORT}".toString()]],

        // Legacy option tests
        [name: "Legacy ^title^", message: "^Test Title^Test: message with legacy title syntax", expect: [title: "Test Title", message: "Test: message with legacy title syntax"]],
        [name: "Legacy #sound#", message: "#${TEST_SOUND}#Test: message with legacy sound syntax", expect: [sound: TEST_SOUND]],
        [name: "Legacy *device*", message: "*${TEST_DEVICE}*Test: message with legacy device syntax", expect: [device: null]],
        [name: "Legacy §url§", message: "§${TEST_URL}§Test: message with legacy URL syntax", expect: [url: TEST_URL]],
        [name: "Legacy §url§+¤title¤", message: "§${TEST_URL}§¤${TEST_URL_TITLE}¤Test: legacy URL with title", expect: [url: TEST_URL, url_title: TEST_URL_TITLE]],
        [name: "Legacy ¨image¨", message: "¨${img}¨Test: legacy image syntax", expect: [attachment: true]],

        // Emergency tests
        [name: "Emergency Default", message: "[E]Test: emergency with driver defaults - ACK to stop", emergency: true, after: "cancel", expect: em60],
        [name: "Emergency Retry+Expire", message: "[E][EM.RETRY=${TEST_EMERGENCY_RETRY}][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE}]Test: retry ${TEST_EMERGENCY_RETRY}s, expire ${TEST_EMERGENCY_EXPIRE}s - ACK to stop", emergency: true, after: "cancel",
         expect: [priority: "2", retry: "30", expire: "60"]],
        [name: "Emergency Min Retry", message: "[E][EM.RETRY=${TEST_EMERGENCY_RETRY_UNDER_MIN}]Test: retry=${TEST_EMERGENCY_RETRY_UNDER_MIN} should clamp to 30 - ACK to stop", emergency: true, after: "cancel",
         expect: [retry: "30"]],
        [name: "Emergency Max Expire", message: "[E][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE_OVER_MAX}]Test: expire=${TEST_EMERGENCY_EXPIRE_OVER_MAX} should clamp to 10800 - ACK to stop", emergency: true, after: "cancel",
         expect: [expire: "10800"]],
        [name: "Emergency Legacy Retry+Expire", message: "[E]©${TEST_EMERGENCY_RETRY}©™${TEST_EMERGENCY_EXPIRE}™Test: legacy retry ${TEST_EMERGENCY_RETRY}s, expire ${TEST_EMERGENCY_EXPIRE}s - ACK to stop", emergency: true, after: "cancel",
         expect: [retry: "30", expire: "60"]],
        [name: "Emergency Callback URL", message: emergencyCallbackMessage(), emergency: true, after: "cancel", expect: [priority: "2", callback: TEST_URL]],
        [name: "Emergency Poll -> Expired", message: emergencyPollMessage(), emergency: true, expectAck: "expired", expect: [retry: "30", expire: "60"]],
        [name: "Pref: emergency poll, retry, expire -> Expired", message: "[E]Test: polling from preferences, expires in ${TEST_EMERGENCY_EXPIRE}s", emergency: true, expectAck: "expired",
         prefs: [emPollInterval: [TEST_EMERGENCY_POLL, "number"], retry: [TEST_EMERGENCY_RETRY, "number"], expire: [TEST_EMERGENCY_EXPIRE, "number"]],
         expect: [retry: "30", expire: "60"]],
        [name: "Pref: emergency callback URL", message: "[E]Test: callback URL from preferences - cancelled by the tester", emergency: true, after: "cancel",
         prefs: [emCallbackUrl: [TEST_URL, "text"]], expect: [callback: TEST_URL]],
        [name: "Second emergency replaces the first", emergency: true, after: "cancel", pendingCount: 2, mockRequests: 2,
         messages: ["[E][EM.RETRY=${TEST_EMERGENCY_RETRY}][EM.EXPIRE=${TEST_EMERGENCY_EXPIRE}]Test: first of two, expires in ${TEST_EMERGENCY_EXPIRE}s",
                    "[E][EM.POLL=${TEST_EMERGENCY_POLL}]Test: second of two - cancelled by the tester"],
         expect: [priority: "2", message: "Test: second of two - cancelled by the tester"]],
        [name: "Cancel with nothing pending", type: "cancel", emergency: true],

        // Manual against Pushover, acknowledged by the mock in mock mode
        [name: "Emergency acknowledged + callback", message: "[E][EM.POLL=${TEST_EMERGENCY_POLL}][EM.EXPIRE=${TEST_MANUAL_ACK_TIMEOUT_SECONDS}]Test: ACKNOWLEDGE this message",
         emergency: true, manual: true, callback: true, expectAck: "acknowledged", timeoutSec: TEST_MANUAL_ACK_TIMEOUT_SECONDS],

        // Combination tests
        [name: "Combo: High+HTML+Title", message: "[H][HTML][TITLE=Alert]Test: <b>high priority HTML</b> with custom title",
         expect: [priority: "1", html: "1", title: "Alert", message: "Test: <b>high priority HTML</b> with custom title"]],
        [name: "Combo: URL+Image+Sound", message: "[TITLE=Link Test][URL=${TEST_URL}][URLTITLE=${TEST_URL_TITLE}][SOUND=${TEST_SOUND_ALT}][IMAGE=${img}]Test: title, URL, sound, and image combined",
         expect: [title: "Link Test", url: TEST_URL, url_title: TEST_URL_TITLE, sound: TEST_SOUND_ALT, attachment: true, message: "Test: title, URL, sound, and image combined"]],
        [name: "Combo: Low+SelfDestruct+Title", message: "[L][SELFDESTRUCT=${TEST_SELFDESTRUCT_LONG}][TITLE=Temp Msg]Test: low priority, auto-deletes in ${TEST_SELFDESTRUCT_LONG}s",
         expect: [priority: "-1", ttl: "${TEST_SELFDESTRUCT_LONG}".toString(), title: "Temp Msg"]],
        [name: "Combo: Kitchen Sink", message: "[H][HTML][TITLE=Kitchen Sink][SOUND=${TEST_SOUND}][URL=${TEST_URL}][URLTITLE=${TEST_URL_TITLE}][IMAGE=${img}]Test: <b>all options</b> at once",
         expect: [priority: "1", html: "1", title: "Kitchen Sink", sound: TEST_SOUND, url: TEST_URL, url_title: TEST_URL_TITLE, attachment: true, message: "Test: <b>all options</b> at once"]],
        [name: "Combo: Newline+HTML+Bold+Color", message: '[HTML]Test: line one\\n[OPEN]b[CLOSE]bold on line two[OPEN]/b[CLOSE]\\n≤font color="#FF0000"≥red on line three≤/font≥',
         expect: [html: "1", message: 'Test: line one<br><b>bold on line two</b><br><font color="#FF0000">red on line three</font>']],
        [name: "Combo: Mixed Syntax", message: "[H]^Mixed Syntax^#${TEST_SOUND}#Test: high priority with legacy title and sound",
         expect: [priority: "1", title: "Mixed Syntax", sound: TEST_SOUND, message: "Test: high priority with legacy title and sound"]],

        // Edge cases: Pushover accepts these, so each expects notificationText
        [name: "Edge: title only (empty text is sent as a placeholder)", message: "[TITLE=Test: title only, no text]",
         expect: [title: "Test: title only, no text", message: Character.toString((char) 128)]],
        [name: "Edge: ${TEST_LONG_MESSAGE_LENGTH}-character message", message: longMessage()],
        [name: "Edge: unknown device name", message: "[DEVICE=nosuchdevice123]Test: unknown device name", expect: [device: "nosuchdevice123"]],
        [name: "Edge: unknown sound name", message: "[SOUND=nosuchsound]Test: unknown sound name", expect: [sound: "nosuchsound"]],
        [name: "Edge: image URL that does not resolve", message: "[IMAGE=https://invalid.invalid/x.png]Test: image URL that does not resolve",
         expect: [attachment: false, message: "Test: image URL that does not resolve"]],

        // Driver preferences: set on the device for the one test, then restored
        [name: "Pref: priority, sound, URL, self-destruct", message: "Test: defaults from preferences (high, ${TEST_SOUND_ALT}, URL, auto-deletes in ${TEST_SELFDESTRUCT_LONG}s)",
         prefs: [priority: ["1", "enum"], sound: [TEST_SOUND_ALT, "enum"], url: [TEST_URL, "text"], urlTitle: [TEST_URL_TITLE, "text"], ttl: [TEST_SELFDESTRUCT_LONG, "number"]],
         expect: [priority: "1", sound: TEST_SOUND_ALT, url: TEST_URL, url_title: TEST_URL_TITLE, ttl: "${TEST_SELFDESTRUCT_LONG}".toString()]],
        [name: "Pref: device ALL", message: "Test: device preference ALL", prefs: [deviceName: ["ALL", "enum"]], expect: [device: null]],
        [name: "Pref: custom HTML characters", message: "[HTML]Test: {{b}}bold via custom characters{{/b}}", prefs: [htmlOpen: ["{{", "text"], htmlClose: ["}}", "text"]],
         expect: [html: "1", message: "Test: <b>bold via custom characters</b>"]],
        [name: "Pref: testing mode (HTML sent as text)", message: "[HTML]Test: <b>these tags show as text</b>", prefs: [testingEnable: [true, "bool"]],
         expect: [html: [null, "0"], message: "Test: <b>these tags show as text</b>"]],

        // Command tests
        [name: "speak() Command", message: "Test: sent via speak() command", type: "speak", expect: [message: "Test: sent via speak() command"]],
        [name: "speak() with Options", message: "[H][TITLE=Speak Test]Test: speak() with high priority and title", type: "speak",
         expect: [priority: "1", title: "Speak Test", message: "Test: speak() with high priority and title"]],
        [name: "getMsgLimits()", type: "command", mockCtl: [quota: [remaining: 1234]], expectAttr: [messageLimit: "10000", messagesRemaining: "1234"]],

        // Mock only: faults and known defects. Whether the driver catches a network error (D9) does
        // not show here: a device command's exception stays on the device, so the caller sees no
        // event either way. That check reads the hub log, outside this app.
        // The hub resent a 429 or 503 once by itself up to 2.5.3.146; from 2.5.3.147 it doesn't
        [name: "Mock: a 503, the message is not sent", mockOnly: true, message: "Test: after a 503", expectSent: false,
         mockCtl: [faults: [[path: "messages", kind: "status", status: 503, count: 1]]], mockRequests: 1],
        [name: "Mock: a hung connection: the message is not sent", mockOnly: true, message: "Test: hung connection", expectSent: false,
         mockCtl: [faults: [[path: "messages", kind: "hang", seconds: 15, count: 1]]]],
        [name: "Mock: a dropped connection: the message is not sent", mockOnly: true, message: "Test: dropped connection", expectSent: false,
         mockCtl: [faults: [[path: "messages", kind: "close", count: 2]]]],
        [name: "Mock: an image URL answering JSON still sends the text", mockOnly: true, message: "[IMAGE=${mock}/img/json]Test: image URL answering JSON",
         expect: [attachment: false, message: "Test: image URL answering JSON"]],
        [name: "Mock: the body has no part without headers", mockOnly: true, message: "Test: body shape", noWarnings: true],
        [name: "Mock: an over-long URL and URL title still send the message", mockOnly: true,
         message: "[URL=https://example.com/?p=${'x' * 600}][URLTITLE=${'u' * 150}]Test: over-long URL and URL title",
         maxLen: [url: 512, url_title: 100]],
        [name: "Mock: messagesRemaining follows the reply headers", mockOnly: true, message: "Test: quota headers",
         mockCtl: [quota: [remaining: 4321]], expectAttr: [messagesRemaining: "4320"]],
        [name: "Mock: after a quota 429 the next send is held back", mockOnly: true, expectSent: false, mockRequests: 1,
         messages: ["Test: refused, quota used up", "Test: must not be sent until the reset"],
         mockCtl: [faults: [[path: "messages", kind: "quota", count: 1]]], expectAttr: [quotaStatus: "blocked"]],
        [name: "Mock: after a 429 without limit headers the next send is held back", mockOnly: true, expectSent: false, mockRequests: 1,
         messages: ["Test: refused, 429 without limit headers", "Test: must not be sent until the reset"],
         mockCtl: [faults: [[path: "messages", kind: "quota", count: 1, headers: false]]], expectAttr: [quotaStatus: "blocked"]],
        [name: "Mock: below the warning level quotaStatus is low", mockOnly: true, needsAttr: "quotaStatus", message: "Test: quota below the warning level",
         prefs: [quotaWarnAt: [1000, "number"]], mockCtl: [quota: [remaining: 501]], expectAttr: [messagesRemaining: "500", quotaStatus: "low"]],
        [name: "Mock: within the reserve High goes out and Normal is held back", mockOnly: true, needsAttr: "quotaStatus", mockRequests: 1, expectSent: false,
         messages: ["[H]Test: high priority, brings the count to the reserve", "Test: normal priority, held back within the reserve"],
         prefs: [quotaReserve: [50, "number"]], mockCtl: [quota: [remaining: 51]],
         expect: [priority: "1"], expectAttr: [messagesRemaining: "50", quotaStatus: "reserve"]],
        [name: "Mock: a 404 on the receipt poll ends in emergencyAck=error", mockOnly: true, emergency: true, expectAck: "error",
         message: "[E][EM.POLL=${TEST_EMERGENCY_POLL}]Test: receipt poll answered 404", mockCtl: [faults: [[path: "receipts", kind: "status", status: 404]]]],
    ]
}

// Returns true when a run is flagged in-progress but appears dead (no recent step) —
// e.g. a hub reboot or code save interrupted the runIn chain. Lets the UI recover.
private boolean isRunStale() {
    return computeRunStale(state.testRunInProgress == true, state.lastStepEpoch as Long, now(), STALE_RUN_MS)
}
private static boolean computeRunStale(boolean inProgress, Long lastStepEpoch, long nowMs, long thresholdMs) {
    if (!inProgress) return false
    if (lastStepEpoch == null) return true
    return (nowMs - lastStepEpoch) > thresholdMs
}

// mode: "standard" (no emergency), "emergency" (all automated cases), "ack" (the manual case)
private void runTests(String mode) {
    // Defensive: clear any stale schedule left by a prior run that didn't finish cleanly
    unschedule("executeNextTest")
    unschedule("verifyTest")
    restorePrefs()

    state.runMode = mode
    state.lastRunMock = mockMode()
    if (mockMode()) {
        try {
            mockCall("POST", "/_mock", [reset: true])
        } catch (e) {
            state.testResults = [[name: "Mock server", status: "fail", error: "${mockBase()} did not answer: ${e.message}"]]
            state.testRunInProgress = false
            state.testRunEndTime = new Date().format("yyyy-MM-dd HH:mm:ss")
            return
        }
    }
    List testCases = getActiveTestCases()

    state.testResults = []
    state.currentTestIndex = 0
    state.testTotal = testCases.size()
    state.testRunInProgress = true
    state.testRunStartTime = new Date().format("yyyy-MM-dd HH:mm:ss")
    state.testRunEndTime = null
    state.currentTestName = null
    state.lastStepEpoch = now()

    if (logEnable) log.debug "runTests(): starting ${testCases.size()} tests (mode=${mode})"

    executeNextTest()
}

private void stopTests() {
    if (logEnable) log.debug "stopTests(): aborting test run"
    unschedule("executeNextTest")
    unschedule("verifyTest")
    if (state.stepPhase in ["cancelling", "awaitAck"] || (state.stepPhase == "sent" && currentTestCase()?.emergency)) {
        cancelQuietly()
    }
    restorePrefs()
    finishRun()
}

// In mock mode the mock acknowledges the manual case itself, so the emergency run includes it.
private List getActiveTestCases() {
    boolean mock = mockMode()
    List testCases = getTestCases().findAll { (mock || !it.mockOnly) && (!it.needsAttr || pushoverDevice.hasAttribute(it.needsAttr)) }
    switch (state.runMode) {
        case "ack":
            return testCases.findAll { it.manual }
        case "emergency":
            return testCases.findAll { mock || !it.manual }
        default:
            return testCases.findAll { !it.emergency }
    }
}

private Map currentTestCase() {
    List testCases = getActiveTestCases()
    int idx = (state.currentTestIndex ?: 0) as int
    return idx < testCases.size() ? testCases[idx] : null
}

private void finishRun() {
    state.testRunInProgress = false
    state.testRunEndTime = new Date().format("yyyy-MM-dd HH:mm:ss")
    state.currentTestName = null
    state.stepPhase = null
}

// Sets a test's driver preferences, remembering the old values for restorePrefs().
private void applyPrefs(Map prefs) {
    Map saved = [:]
    prefs.each { String name, List valueType ->
        saved[name] = [value: pushoverDevice.getSetting(name), type: valueType[1]]
        pushoverDevice.updateSetting(name, [value: valueType[0], type: valueType[1]])
    }
    state.savedPrefs = saved
}

private void restorePrefs() {
    Map saved = state.savedPrefs
    if (!saved) return
    saved.each { String name, Map old ->
        if (old.value == null) {
            pushoverDevice.removeSetting(name)
        } else {
            pushoverDevice.updateSetting(name, [value: old.value, type: old.type])
        }
    }
    state.savedPrefs = null
}

// Sends the current test, then hands off to verifyTest(), which checks the device's events.
void executeNextTest() {
    if (!state.testRunInProgress) return

    Map testCase = currentTestCase()
    if (testCase == null) {
        finishRun()
        if (logEnable) log.debug "executeNextTest(): all tests complete"
        return
    }

    state.currentTestName = testCase.name
    state.lastStepEpoch = now()
    state.stepStartEpoch = now()
    state.stepPhase = "sent"
    state.autoAckSent = false
    String type = testCase.type ?: "notification"

    if (logEnable) log.debug "executeNextTest(): [${state.currentTestIndex + 1}/${state.testTotal}] ${testCase.name}"

    if (testCase.callback && !checkOAuth()) {
        recordResult(testCase, "fail", "OAuth could not be enabled, so there is no callback endpoint")
        return
    }

    if (mockMode()) {
        String err = mockPrepare(testCase)
        if (err) {
            recordResult(testCase, "fail", err)
            return
        }
    }

    try {
        Map prefs = (testCase.prefs ?: [:]) + (testCase.callback ? [emCallbackUrl: [callbackUrl(), "text"]] : [:])
        if (prefs) applyPrefs(prefs)
        switch (type) {
            case "notification":
                (testCase.messages ?: [testCase.message]).each { pushoverDevice.deviceNotification(it) }
                break
            case "speak":
                pushoverDevice.speak(testCase.message)
                break
            case "command":
                pushoverDevice.getMsgLimits()
                break
            case "cancel":
                pushoverDevice.cancelEmergencyMessage()
                break
        }
    } catch (e) {
        recordResult(testCase, "fail", "exception: ${e.message}")
        return
    }
    runIn(TEST_DELAY_SECONDS, "verifyTest")
}

void verifyTest() {
    if (!state.testRunInProgress) return

    Map testCase = currentTestCase()
    if (testCase == null) {
        finishRun()
        return
    }
    state.lastStepEpoch = now()
    long since = state.stepStartEpoch as long
    String type = testCase.type ?: "notification"

    switch (state.stepPhase) {
        case "sent":
            if (type == "command") {
                boolean ok = sawEvent("limitLastUpdated", null, since)
                String err = ok ? mockChecks(testCase) : "no limitLastUpdated event"
                recordResult(testCase, err ? "fail" : "pass", err)
                return
            }
            if (type == "cancel") {
                boolean quiet = !sawEvent("emergencyAck", null, since)
                recordResult(testCase, quiet ? "pass" : "fail", quiet ? null : "emergencyAck event with nothing pending")
                return
            }
            String lastMessage = (testCase.messages ? testCase.messages[-1] : testCase.message).toString()
            boolean sent = sawEvent("notificationText", lastMessage, since)
            boolean wantSent = testCase.expectSent != false
            if (sent != wantSent) {
                if (testCase.emergency) cancelQuietly()
                recordResult(testCase, "fail", sent ? "notificationText event, but the message should not have been sent" :
                        "no notificationText event (Pushover did not accept the message)")
                return
            }
            String mockErr = mockChecks(testCase)
            if (mockErr) {
                if (testCase.emergency) cancelQuietly()
                recordResult(testCase, "fail", mockErr)
                return
            }
            if (!testCase.emergency || !wantSent) {
                recordResult(testCase, "pass", null)
                return
            }
            int pendingWanted = (testCase.pendingCount ?: 1) as int
            int pendingSeen = countEvents("emergencyAck", "pending", since)
            if (pendingSeen < pendingWanted) {
                cancelQuietly()
                recordResult(testCase, "fail", "${pendingSeen} emergencyAck=pending event(s), expected ${pendingWanted}")
                return
            }
            if (testCase.after == "cancel") {
                state.stepPhase = "cancelling"
                state.stepStartEpoch = now()
                try {
                    pushoverDevice.cancelEmergencyMessage()
                } catch (e) {
                    recordResult(testCase, "fail", "cancel exception: ${e.message}")
                    return
                }
                runIn(TEST_DELAY_SECONDS, "verifyTest")
                return
            }
            if (testCase.expectAck) {
                state.stepPhase = "awaitAck"
                int timeoutSec = (testCase.timeoutSec ?: TEST_ACK_TIMEOUT_SECONDS) as int
                state.ackDeadlineEpoch = since + timeoutSec * 1000L
                runIn(ACK_CHECK_SECONDS, "verifyTest")
                return
            }
            recordResult(testCase, "pass", null)
            break

        case "cancelling":
            boolean cancelled = sawEvent("emergencyAck", "cancelled", since)
            recordResult(testCase, cancelled ? "pass" : "fail", cancelled ? null : "no emergencyAck=cancelled event after cancelEmergencyMessage()")
            break

        case "awaitAck":
            if (testCase.manual && !mockMode() && openClientSecret() && !state.autoAckSent) {
                state.autoAckSent = true
                String err = acknowledgeReceipt()
                if (err) {
                    cancelQuietly()
                    recordResult(testCase, "fail", "automatic acknowledgement failed: ${err}")
                    return
                }
            }
            boolean acked = sawEvent("emergencyAck", testCase.expectAck, since)
            String otherEnd = ["acknowledged", "expired", "cancelled"].find { it != testCase.expectAck && sawEvent("emergencyAck", it, since) }
            if (!acked && otherEnd) {
                recordResult(testCase, "fail", "emergencyAck=${otherEnd}, expected ${testCase.expectAck}")
                return
            }
            boolean callbackDone = !testCase.callback || sawCallback(since)
            boolean timedOut = now() > (state.ackDeadlineEpoch as long)
            if (acked && callbackDone) {
                recordResult(testCase, "pass", null)
            } else if (sawEvent("emergencyAck", "error", since)) {
                recordResult(testCase, "fail", "emergencyAck=error (ack polling gave up)")
            } else if (timedOut) {
                if (!acked) cancelQuietly()
                String why = acked ? "acknowledged, but Pushover did not call the callback URL" : "no emergencyAck=${testCase.expectAck} in time"
                recordResult(testCase, "fail", why)
            } else {
                runIn(ACK_CHECK_SECONDS, "verifyTest")
            }
            break
    }
}

// ========================================
// MOCK MODE
// ========================================
private boolean mockMode() {
    return settings.mockUrl ? true : false
}

private String mockBase() {
    return settings.mockUrl ? settings.mockUrl.toString().trim().replaceAll('/+$', '') : ""
}

private mockCall(String method, String path, Map body = null, Map query = null) {
    def result = null
    Map p = [uri: mockBase(), path: path, contentType: "application/json", timeout: 10]
    if (query) p.query = query
    if (method == "POST") {
        p.requestContentType = "application/json"
        p.body = JsonOutput.toJson(body ?: [:])
        httpPost(p) { resp -> result = resp.data }
    } else {
        httpGet(p) { resp -> result = resp.data }
    }
    return result
}

// Puts the mock in the case's state (no faults, full quota, unless the case says otherwise) and
// notes the request counter, so mockChecks() reads only this case's requests.
private String mockPrepare(Map testCase) {
    String emergencyMode = testCase.expectAck == "expired" ? "expire:5" : (testCase.manual ? "ack:3" : "manual")
    Map ctl = [faults: [], over_limit: "truncate", strict_parts: false, emergency: emergencyMode,
               quota: [limit: 10000, remaining: 10000]] + (testCase.mockCtl ?: [:])
    try {
        Map st = mockCall("POST", "/_mock", ctl) as Map
        // A quota hold left by an earlier case would hold this one's sends too: the driver lifts
        // it when getMsgLimits reads the mock's quota. A build without quotaStatus can't show the
        // hold, so after any case with a quota fault the call is made anyway
        boolean held = pushoverDevice.currentValue("quotaStatus") == "blocked"
        if (held || state.remove("quotaFaultCase")) {
            pushoverDevice.getMsgLimits()
            st = mockCall("GET", "/_mock", null) as Map
        }
        if (testCase.mockCtl?.faults?.any { it.kind == "quota" }) state.quotaFaultCase = true
        state.mockSeq = st.requests
    } catch (e) {
        return "mock control call failed: ${e.message}"
    }
    return null
}

// Checks what the mock received for this case; returns null, or what differed.
private String mockChecks(Map testCase) {
    if (!mockMode()) return null
    String type = testCase.type ?: "notification"
    if (type in ["notification", "speak"]) {
        List rows
        try {
            rows = mockCall("GET", "/_requests", null, [since: state.mockSeq, path: "messages", n: 100]) as List
        } catch (e) {
            return "could not read the mock's requests: ${e.message}"
        }
        if (testCase.mockRequests != null && rows.size() != (testCase.mockRequests as int)) {
            return "the mock received ${rows.size()} messages.json request(s), expected ${testCase.mockRequests}"
        }
        if (!rows) return "the mock received no message: does the device's driver send to ${mockBase()}?"
        Map last = rows[-1] as Map
        Map fields = (last.get("fields") ?: [:]) as Map
        if (last.parse_error && testCase.expectSent != false) return "the mock could not read the request: ${last.parse_error}"
        String diff = (testCase.expect ?: [:]).findResult { String key, want ->
            if (key == "attachment") {
                boolean has = (last.attachments ?: []).any { it.jpeg }
                return has == want ? null : (want ? "no JPEG attachment" : "an attachment was sent")
            }
            def got = fields[key]
            boolean ok = want == null ? got == null : (want instanceof List ? (got in want) : got == want.toString())
            return ok ? null : "${key}: sent ${got == null ? 'nothing' : "'${got}'"}, expected ${want == null ? 'nothing' : want instanceof List ? want : "'${want}'"}"
        }
        if (diff) return diff
        String tooLong = (testCase.maxLen ?: [:]).findResult { String key, max ->
            int len = (fields[key] ?: "").toString().length()
            return len > (max as int) ? "${key}: ${len} characters sent, the limit is ${max}" : null
        }
        if (tooLong) return tooLong
        if (testCase.noWarnings && last.warnings) return "the mock's parser: ${last.warnings[0]}"
    }
    return (testCase.expectAttr ?: [:]).findResult { String name, want ->
        if (!pushoverDevice.hasAttribute(name)) return null
        String got = pushoverDevice.currentValue(name)?.toString()
        return got == want.toString() ? null : "attribute ${name} is ${got}, expected ${want}"
    }
}

private int countEvents(String name, value, long sinceEpoch) {
    List events = pushoverDevice.eventsSince(new Date(sinceEpoch), [max: 50]) ?: []
    return events.count { it.name == name && (value == null || it.value == value.toString()) }
}

private boolean sawCallback(long sinceEpoch) {
    return (state.callbackHits ?: []).any { (it.at as long) >= sinceEpoch }
}

// ========================================
// CALLBACK ENDPOINT
// ========================================
// Pushover POSTs here when the emergency message is acknowledged.
def handlePushoverCallback() {
    if (!checkOAuth()) {
        return render(status: 403, contentType: "text/plain", data: "OAuth not enabled.")
    }
    List hits = state.callbackHits ?: []
    hits << [at: now(), receipt: params?.receipt, by: params?.acknowledged_by_device]
    state.callbackHits = hits.size() > 10 ? hits[-10..-1] : hits
    if (logEnable) log.debug "handlePushoverCallback(): receipt=${params?.receipt}"
    render(status: 200, contentType: "text/plain", data: "ok")
}

// ========================================
// PUSHOVER OPEN CLIENT
// ========================================
void uninstalled() {
    SECRET_CACHE.remove(app.id.toString())
}

// The session secret, decrypted; null when not logged in or unreadable (e.g. after a hub migration,
// since the encryption key stays with the hub). A plain-text secret from v1.2.0 is encrypted here.
private String openClientSecret() {
    if (state.openClientSecret) {
        state.openClientSecretEnc = encrypt(state.openClientSecret.toString())
        state.remove("openClientSecret")
    }
    String enc = state.openClientSecretEnc?.toString()
    if (!enc) return null
    List<String> hit = SECRET_CACHE.get(app.id.toString())
    if (hit && hit[0] == enc) return hit[1]
    try {
        String plain = decrypt(enc) ?: null
        if (plain) SECRET_CACHE.put(app.id.toString(), [enc, plain])
        return plain
    } catch (e) {
        SECRET_CACHE.remove(app.id.toString())
        log.warn "openClientSecret(): could not decrypt the stored secret, log in again (${e.message})"
        state.remove("openClientSecretEnc")
        return null
    }
}

// Logs in with the email/password settings and keeps only the session secret.
private void pushoverLogin() {
    state.remove("loginError")
    if (!settings.poEmail || !settings.poPassword) {
        state.loginError = "enter the email and password"
        // A password typed without an email must not stay in settings either.
        app.removeSetting("poPassword")
        app.removeSetting("poTwofa")
        return
    }
    Map body = [email: settings.poEmail, password: settings.poPassword]
    if (settings.poTwofa) body.twofa = settings.poTwofa.toString().trim()
    try {
        httpPost([uri: PUSHOVER_API, path: "/1/users/login.json", requestContentType: "application/x-www-form-urlencoded",
                  contentType: "application/json", body: body, timeout: 20]) { resp ->
            if (resp.data?.secret) {
                state.openClientSecretEnc = encrypt(resp.data.secret.toString())
                state.openClientEmail = settings.poEmail
            } else {
                state.loginError = "no secret in Pushover's reply"
            }
        }
    } catch (groovyx.net.http.HttpResponseException e) {
        state.loginError = e.statusCode == 412 ? "the account uses two-factor authentication: enter the current code and log in again" :
                "HTTP ${e.statusCode}: ${e.response?.data?.errors ?: e.message}"
    } catch (e) {
        state.loginError = e.message
    }
    app.removeSetting("poPassword")
    app.removeSetting("poTwofa")
}

// Acknowledges the device's tracked emergency receipt; returns null on success, else the error.
private String acknowledgeReceipt() {
    String receipt = null
    try {
        httpGet([uri: "http://127.0.0.1:8080", path: "/device/fullJson/${pushoverDevice.id}", timeout: 15]) { resp ->
            receipt = resp.data?.deviceState?.emergencyReceipt
        }
    } catch (e) {
        return "could not read the device's receipt: ${e.message}"
    }
    if (!receipt) return "the device tracks no emergency receipt"
    try {
        httpPost([uri: PUSHOVER_API, path: "/1/receipts/${receipt}/acknowledge.json", requestContentType: "application/x-www-form-urlencoded",
                  contentType: "application/json", body: [secret: openClientSecret()], timeout: 20]) { resp -> }
    } catch (groovyx.net.http.HttpResponseException e) {
        if (e.statusCode == 403) state.remove("openClientSecretEnc")
        return "HTTP ${e.statusCode}: ${e.response?.data?.errors ?: e.message}"
    } catch (e) {
        return e.message
    }
    if (logEnable) log.debug "acknowledgeReceipt(): acknowledged ${receipt}"
    return null
}

// ========================================
// OAUTH (self-enabling)
// ========================================
private boolean autoEnableOAuth() {
    String typeId = app.getAppTypeId()?.toString()
    if (!typeId) { log.error "Could not find app type ID."; return false }

    String internalVer = null
    try {
        httpGet([uri: "http://127.0.0.1:8080", path: "/app/ajax/code", query: [id: typeId], timeout: 15]) { resp ->
            internalVer = resp.data?.version?.toString()
        }
    } catch (e) {
        log.error "Failed to fetch app code version: ${e.message}"
        return false
    }
    if (!internalVer) { log.error "Could not determine app code version."; return false }

    boolean success = false
    try {
        httpPost([
            uri: "http://127.0.0.1:8080",
            path: "/app/edit/update",
            requestContentType: "application/x-www-form-urlencoded",
            body: [
                id: typeId,
                version: internalVer,
                oauthEnabled: "true",
                _action_update: "Update"
            ],
            timeout: 20
        ]) { resp ->
            success = true
        }
    } catch (e) {
        log.error "Failed to enable OAuth: ${e.message}"
    }
    return success
}

private boolean checkOAuth() {
    if (state.accessToken) return true
    try {
        createAccessToken()
        return (state.accessToken != null)
    } catch (e) {
        log.debug "OAuth not enabled yet, attempting auto-enable..."
        if (autoEnableOAuth()) {
            try {
                createAccessToken()
                return (state.accessToken != null)
            } catch (e2) {
                log.error "OAuth enabled but token creation failed: ${e2.message}"
                return false
            }
        }
        return false
    }
}

private boolean sawEvent(String name, value, long sinceEpoch) {
    List events = pushoverDevice.eventsSince(new Date(sinceEpoch), [max: 50]) ?: []
    return events.any { it.name == name && (value == null || it.value == value.toString()) }
}

// Best effort: an emergency message left running repeats until its expiry.
private void cancelQuietly() {
    try {
        pushoverDevice.cancelEmergencyMessage()
    } catch (e) {
        log.warn "cancelQuietly(): ${e.message}"
    }
}

private void recordResult(Map testCase, String status, String error) {
    List results = state.testResults ?: []
    if (testCase.knownDefect && mockMode()) {
        if (status == "fail") {
            status = "xfail"
            error = "${testCase.knownDefect}: ${error}"
        } else if (status == "pass") {
            status = "xpass"
            error = "${testCase.knownDefect}: fixed? make it a plain case"
        }
    }
    Map result = [name: testCase.name, status: status]
    if (error) result.error = error
    results << result
    state.testResults = results
    if (status == "fail") {
        log.error "executeNextTest(): ${testCase.name} - FAIL: ${error}"
    } else if (status == "xpass") {
        log.warn "executeNextTest(): ${testCase.name} - XPASS: ${error}"
    } else if (logEnable) {
        log.debug "executeNextTest(): ${testCase.name} - ${status.toUpperCase()}${error ? ': ' + error : ''}"
    }

    restorePrefs()
    state.currentTestIndex = (state.currentTestIndex ?: 0) + 1
    state.stepPhase = null
    if (state.currentTestIndex < (state.testTotal ?: 0)) {
        runIn(1, "executeNextTest")
    } else {
        finishRun()
        if (logEnable) log.debug "executeNextTest(): all tests complete"
    }
}

// ========================================
// LIFECYCLE
// ========================================
void installed() {
    log.debug "'installed()' called"
    checkOAuth()
    initialize()
}

void updated() {
    log.debug "'updated()' called"
    unsubscribe()
    unschedule()
    checkOAuth()
    initialize()
}

void initialize() {
    if (logEnable) {
        log.info "Debug logging enabled"
        runIn(1800, logsOff)
    } else {
        unschedule(logsOff)
    }
}

void logsOff() {
    log.warn "Debug logging disabled"
    app.updateSetting("logEnable", [value: "false", type: "bool"])
}
