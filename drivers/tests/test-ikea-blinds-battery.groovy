// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test (TESTING.md Mode 4, extraction variant): IKEA blinds battery scale from the firmware build.
// ZCL reports battery in half-percent steps (0-200); IKEA blind firmware before 24.4.13 sends 0-100.
// Run: groovy drivers/tests/test-ikea-blinds-battery.groovy   (no hub)

File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
String extract(String text, String signature) {
    int start = text.indexOf(signature)
    assert start >= 0 : "signature not found in shipped source: ${signature}"
    int open = text.indexOf("{", start)
    int depth = 0
    for (int i = open; i < text.length(); i++) {
        if (text[i] == "{") depth++
        else if (text[i] == "}") { depth--; if (depth == 0) return text.substring(start, i + 1) }
    }
    throw new IllegalStateException("unbalanced braces for: ${signature}")
}
int pass = 0, fail = 0
def check = { String name, boolean cond ->
    if (cond) { pass++; println "  [PASS] ${name}" } else { fail++; println "  [FAIL] ${name}" }
}

File src = System.getenv("SRC_OVERRIDE") ? new File(System.getenv("SRC_OVERRIDE")) : new File(scriptFile.parentFile.parentFile, "IKEA-Blinds.groovy")
def h = new GroovyShell().parse(extract(src.text, "static double batteryDivisorFor(") + "\nreturn this\n").run()

println "8-digit file versions (24040013 = 24.4.13): 0-100 before 24.4.13"
check "24040013 is half-percent", h.batteryDivisorFor("24040013") == 2.0d
check "24040014 is half-percent", h.batteryDivisorFor("24040014") == 2.0d
check "24040012 is percent", h.batteryDivisorFor("24040012") == 1.0d
check "23079631 is percent", h.batteryDivisorFor("23079631") == 1.0d
check "22010631 is percent", h.batteryDivisorFor("22010631") == 1.0d
check "25010001 is half-percent", h.batteryDivisorFor("25010001") == 2.0d

println "\nDotted versions: the same cut-over"
check "24.4.13 is half-percent", h.batteryDivisorFor("24.4.13") == 2.0d
check "24.4.14 is half-percent", h.batteryDivisorFor("24.4.14") == 2.0d
check "24.5.0 is half-percent", h.batteryDivisorFor("24.5.0") == 2.0d
check "24.4.12 is percent", h.batteryDivisorFor("24.4.12") == 1.0d
check "24.4.5 is percent", h.batteryDivisorFor("24.4.5") == 1.0d
check "23.7.9631 is percent", h.batteryDivisorFor("23.7.9631") == 1.0d
check "2.3.086 is percent", h.batteryDivisorFor("2.3.086") == 1.0d
check "two parts, 24.5, is half-percent", h.batteryDivisorFor("24.5") == 2.0d
check "the same firmware in both formats agrees", h.batteryDivisorFor("24040013") == h.batteryDivisorFor("24.4.13")

println "\nUnknown builds take the ZCL scale"
check "null is half-percent", h.batteryDivisorFor(null) == 2.0d
check "empty is half-percent", h.batteryDivisorFor("") == 2.0d
check "blank is half-percent", h.batteryDivisorFor("  ") == 2.0d
check "unparseable is half-percent", h.batteryDivisorFor("garbage") == 2.0d
check "digits of another length are unknown", h.batteryDivisorFor("2307963") == 2.0d
check "a 20-digit value is unknown", h.batteryDivisorFor("99999999999999999999") == 2.0d
check "a dotted value with trailing text is unknown", h.batteryDivisorFor("24.4.13-beta") == 2.0d
check "surrounding spaces are ignored", h.batteryDivisorFor(" 23079631 ") == 1.0d

println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
