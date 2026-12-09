// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Notification Capture (Test)

 Records the last notification or spoken text as an attribute, so a behavior test can
 assert on what an app sent. setFailing("true") makes the next notifications throw, to test
 that an app survives a failing notification device; setFailing("log") makes them log a warning
 naming the text and return, as a driver that reports its own failure does (a log consumer must
 not notify that line again).
*/

import groovy.transform.Field

@Field static final String CODE_VERSION = "0.3.0"

metadata {
    definition(name: "Notification Capture (Test)", namespace: "iamtrep", author: "pj",
               importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/tests/NotificationCapture.groovy") {
        capability "Actuator"
        capability "Notification"
        capability "SpeechSynthesis"
        attribute "lastMessage", "string"
        attribute "messageCount", "number"
        attribute "failing", "enum", ["true", "false", "log"]
        command "setFailing", [[name: "failing*", type: "ENUM", constraints: ["true", "false", "log"]]]
    }
}

void installed() { sendEvent(name: "messageCount", value: 0) }
void updated() { }

void setFailing(String failing) { sendEvent(name: "failing", value: failing in ["true", "log"] ? failing : "false") }

void deviceNotification(String text) { record(text) }
void speak(String text, Number volume = null, String voice = null) { record(text) }

private void record(String text) {
    String failing = device.currentValue("failing")
    if (failing == "true") throw new IllegalStateException("notification capture set to fail")
    if (failing == "log") {
        log.warn "notification not delivered: ${text}"
        return
    }
    sendEvent(name: "lastMessage", value: text, isStateChange: true)
    sendEvent(name: "messageCount", value: ((device.currentValue("messageCount") ?: 0) as int) + 1)
}
