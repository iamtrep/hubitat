// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit test for the Device Usage Audit's per-device apps and dashboards.
//
// /device/fullJson's `dashboards` field is not the device's dashboards: it lists every classic
// Hubitat Dashboard on the hub for every device and never an Easy Dashboard. `appsUsing` holds the
// dashboards that picked the device, with app type name "Dashboard" or "Easy Dashboard". The audit
// takes dashboards from appsUsing and keeps them out of the apps list.
//
// BRACE-EXTRACTS auditAppsAndDashboards from the shipped HubInspector.groovy.
//
// Run: groovy apps/HubInspector/tests/test-audit-dashboards.groovy

import groovy.transform.Field

File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
File groovySrc = new File(scriptFile.parentFile.parentFile, 'HubInspector.groovy')
String src = groovySrc.text

String extract(String src, String signature) {
    int start = src.indexOf(signature)
    assert start >= 0 : "signature not found: ${signature}"
    int open = src.indexOf('{', start)
    int depth = 0
    for (int i = open; i < src.length(); i++) {
        if (src[i] == '{') depth++
        else if (src[i] == '}') { depth--; if (depth == 0) return src.substring(start, i + 1) }
    }
    throw new IllegalStateException("unbalanced braces for: ${signature}")
}

java.util.regex.Matcher fm = (src =~ /(?m)^@Field static final Set<String> DASHBOARD_APP_TYPES = .*$/)
assert fm.find() : "DASHBOARD_APP_TYPES not found"
String code = fm.group(0).replace('@Field static final ', '') + '\n' +
    extract(src, 'private Map auditAppsAndDashboards(Map fj) {').replace('private Map', 'Map') +
    '\nreturn this'
def h = new GroovyShell().evaluate("import groovy.transform.Field\n" + code.replace('Set<String> DASHBOARD_APP_TYPES', '@Field Set<String> DASHBOARD_APP_TYPES'))

int pass = 0, fail = 0
def t = { String name, Closure c ->
    try { c(); pass++; println "  ok   ${name}" }
    catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" }
}

println 'audit dashboards'

// A device picked by one classic and one Easy Dashboard, used by one rule; fullJson's
// `dashboards` lists an unrelated classic dashboard, as the hub does for every device.
Map fj = [
    appsUsing: [
        [id: 177, name: 'Dashboard', label: 'Kitchen', disabled: false],
        [id: 227, name: 'Easy Dashboard', label: 'Phone', disabled: false],
        [id: 300, name: 'Rule-5.1', label: 'Night lights', disabled: true],
    ],
    appsUsingCount: 3,
    dashboards: [[id: 999, name: 'Every device lists me']],
]

t('dashboards come from appsUsing, not the fullJson dashboards field') {
    Map r = h.auditAppsAndDashboards(fj)
    assert r.dashboards == [[id: 177L, name: 'Kitchen'], [id: 227L, name: 'Phone']]
}

t('dashboards are left out of the apps list and its count') {
    Map r = h.auditAppsAndDashboards(fj)
    assert r.appsUsing == [[id: 300L, label: 'Night lights', name: 'Rule-5.1', disabled: true]]
    assert r.appsUsingCount == 1
}

t('a device on no dashboard has none, whatever the dashboards field says') {
    Map r = h.auditAppsAndDashboards([appsUsing: [[id: 5, name: 'Rule-5.1', label: 'x']], dashboards: [[id: 999, name: 'd']]])
    assert r.dashboards == []
    assert r.appsUsingCount == 1
}

t('a missing appsUsing gives empty lists') {
    Map r = h.auditAppsAndDashboards([:])
    assert r.appsUsing == [] && r.dashboards == [] && r.appsUsingCount == 0
}

t('an unlabelled dashboard falls back to its type name') {
    Map r = h.auditAppsAndDashboards([appsUsing: [[id: 8, name: 'Easy Dashboard', label: null]]])
    assert r.dashboards == [[id: 8L, name: 'Easy Dashboard']]
}

println "\n${pass} passed, ${fail} failed"
if (fail) System.exit(1)
