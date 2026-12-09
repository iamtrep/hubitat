// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Log Emitter (Test)

 Logs the line a test asks for, at the level it asks for, so a behavior test of a log
 consumer (Log Monitor) controls exactly what the hub logs. The two characters \n in a message
 become a line break (a Maker API argument can't carry one). logLines writes count lines in
 one execution, each ending in " #<n>", n from 1: a burst, for sim runs (on a hub a
 burst is lossy on the log socket).
*/

import groovy.transform.Field

@Field static final String CODE_VERSION = "0.2.0"
@Field static final List<String> LEVELS = ["trace", "debug", "info", "warn", "error"]

metadata {
    definition(name: "Log Emitter (Test)", namespace: "iamtrep", author: "pj",
               importUrl: "https://raw.githubusercontent.com/iamtrep/hubitat/main/drivers/tests/LogEmitter.groovy") {
        capability "Actuator"
        attribute "emitted", "number"
        command "logLine", [[name: "level*", type: "ENUM", constraints: LEVELS], [name: "message*", type: "STRING"]]
        command "logLines", [[name: "level*", type: "ENUM", constraints: LEVELS], [name: "message*", type: "STRING"],
                             [name: "count*", type: "NUMBER"]]
    }
}

void installed() { sendEvent(name: "emitted", value: 0) }
void updated() { }

void logLine(String level, String message) {
    emit(level, message)
    sendEvent(name: "emitted", value: ((device.currentValue("emitted") ?: 0) as long) + 1)
}

void logLines(String level, String message, Number count) {
    int n = (count ?: 0) as int
    for (int i = 1; i <= n; i++) emit(level, "${message} #${i}".toString())
    sendEvent(name: "emitted", value: ((device.currentValue("emitted") ?: 0) as long) + n)
}

private void emit(String level, String text) {
    String message = text.replace("\\n", "\n")
    switch (level) {
        case "trace": log.trace message; break
        case "debug": log.debug message; break
        case "warn": log.warn message; break
        case "error": log.error message; break
        default: log.info message
    }
}
