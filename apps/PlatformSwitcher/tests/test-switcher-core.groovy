// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
// Mode 4 extraction test for the pure helpers of PlatformSwitcher.groovy: version order, version
// lines, the back catalogue offered for download, the Diagnostic Tool's "already installed" message, the banner standing and the build history.
// Run: groovy apps/PlatformSwitcher/tests/test-switcher-core.groovy      (no hub; ~2 s)
import groovy.transform.Field
@Field int pass = 0
@Field int fail = 0
@Field String src = new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, '../PlatformSwitcher.groovy').text

String extract(String name) {
    java.util.regex.Matcher m = src =~ /(?m)^static\s+[^\n(]*\b${name}\(/
    assert m.find() : "method not found: ${name}"
    int start = m.start()
    int open = src.indexOf('{', start); int depth = 0; int i = open
    for (; i < src.length(); i++) { char c = src.charAt(i); if (c == '{') depth++; else if (c == '}') { depth--; if (depth == 0) { i++; break } } }
    return src.substring(start, i)
}
String code = ['cmpVersion', 'lineOf', 'isLineDowngrade', 'lineDigits', 'knownLines', 'backCatalogue', 'parseAlreadyInstalled', 'esc', 'standingOf', 'isBuild', 'eventMs', 'buildPeriods', 'formatDuration'].collect { extract(it) }.join('\n')
def H = new GroovyShell().parse("class H {\n${code}\n}\nreturn H").run()

void t(String name, Closure c) { try { c(); pass++; println "  ok   ${name}" } catch (Throwable e) { fail++; println "  FAIL ${name}\n         ${e.message}" } }

List<String> HISTORY = ["2.3.4", "2.3.5", "2.3.6", "2.3.7", "2.3.8", "2.3.9", "2.4.0", "2.4.1", "2.4.2", "2.4.3", "2.4.4", "2.5.0", "2.5.1", "2.5.2", "2.5.3"]

// --- cmpVersion: integer order, not text order ---
t('2.4.10 is newer than 2.4.9') { assert H.cmpVersion('2.4.10', '2.4.9') > 0 }
t('a newer build of the same line') { assert H.cmpVersion('2.5.3.158', '2.5.3.152') > 0 }
t('equal builds') { assert H.cmpVersion('2.5.3.152', '2.5.3.152') == 0 }
t('a line sorts before its builds') { assert H.cmpVersion('2.5.3', '2.5.3.152') < 0 }
t('null is oldest') { assert H.cmpVersion(null, '2.3.4') < 0 }

// --- standingOf: the banner is green only when nothing newer is known ---
t('a newer public release is an update') { assert H.standingOf('2.5.3.152', '2.5.3.160', null) == 'update' }
t('a beta offer is an update') { assert H.standingOf('2.5.3.158', '2.5.3.152', '2.5.3.159') == 'update' }
t('running the latest public release is current') { assert H.standingOf('2.5.3.152', '2.5.3.152', null) == 'current' }
t('a beta ahead of public with no offer is current') { assert H.standingOf('2.5.3.158', '2.5.3.152', null) == 'current' }
t('an older line than public is an update') { assert H.standingOf('2.5.2.139', '2.5.3.152', null) == 'update' }
t('no public check is unknown') { assert H.standingOf('2.5.3.158', null, null) == 'unknown' }

// --- lineOf, lineDigits ---
t('the line of a build') { assert H.lineOf('2.5.3.158') == '2.5.3' }
t('no line for a short or missing version') { assert H.lineOf('2.5') == null && H.lineOf(null) == null }
t('line digits as downloadPlatform takes them') { assert H.lineDigits('2.4.4') == '244' }

// --- knownLines: history plus the lines of known builds, gaps filled within a minor release ---
t('a beta hub on 2.5.3 knows 2.5.0 to 2.5.3') {
    List<String> l = H.knownLines(HISTORY, ['2.5.3.158', '2.5.3.152', '2.5.2.139'])
    assert l.takeRight(4) == ['2.5.0', '2.5.1', '2.5.2', '2.5.3']
    assert l.first() == '2.3.4' && l.size() == 15
}
t('a later 2.5 line comes from a known build') {
    assert H.knownLines(HISTORY, ['2.5.4.10']).last() == '2.5.4'
}
t('a stored build from before the history list is ignored') {
    assert !H.knownLines(HISTORY, ['2.3.3.140', '2.5.3.152']).contains('2.3.3')
}
t('a new minor release starts its own lines') {
    List<String> l = H.knownLines(HISTORY, ['2.6.0.120'])
    assert l.takeRight(5) == ['2.5.0', '2.5.1', '2.5.2', '2.5.3', '2.6.0']
}

// --- backCatalogue: lines older than the Diagnostic Tool's stable line, newest first ---
List<String> lines253 = H.knownLines(HISTORY, ['2.5.3.158', '2.5.2.139'])
t('with 2.5.2.139 stable, 2.5.1 is the newest offered and 2.3.4 the oldest') {
    List<String> b = H.backCatalogue(lines253, '2.5.2')
    assert b.first() == '2.5.1' && b.last() == '2.3.4'
    assert !b.contains('2.5.2') && !b.contains('2.5.3')
}
t('once 2.5.3 is stable, 2.5.2 is offered') {
    List<String> b = H.backCatalogue(H.knownLines(HISTORY, ['2.6.0.120', '2.5.3.170']), '2.5.3')
    assert b.first() == '2.5.2' && !b.contains('2.5.3') && !b.contains('2.6.0')
}
t('the line before 2.5.0 is 2.4.4') { assert H.backCatalogue(lines253, '2.5.0').first() == '2.4.4' }
t('no stable release reported offers nothing') { assert H.backCatalogue(lines253, null) == [] }
t('the oldest line offers nothing') { assert H.backCatalogue(lines253, '2.3.4') == [] }

// --- isLineDowngrade: the switches that need the backup box ---
t('an older line is a line downgrade') { assert H.isLineDowngrade('2.5.3.158', '2.4.4.156') }
t('an older build of the same line is not') { assert !H.isLineDowngrade('2.5.3.158', '2.5.3.152') }
t('a newer line is not') { assert !H.isLineDowngrade('2.5.2.139', '2.5.3.152') }
t('an unreadable build is not') { assert !H.isLineDowngrade(null, '2.4.4.156') && !H.isLineDowngrade('2.5.3.158', 'x') }

// --- parseAlreadyInstalled: the only place the Diagnostic Tool names the latest public build ---
t('the version is read from the message') { assert H.parseAlreadyInstalled('Latest version 2.5.3.152 is already installed') == '2.5.3.152' }
t('other messages name nothing') { assert H.parseAlreadyInstalled('Downloading 45%') == null && H.parseAlreadyInstalled(null) == null }

// --- esc ---
t('HTML is escaped') { assert H.esc("<a href='x'>&") == '&lt;a href=&#39;x&#39;&gt;&amp;' }

// --- buildPeriods: build changes from systemStart and update events (fixture: a C-8 Pro's eventsJson) ---
List<Map> FIX = new groovy.json.JsonSlurper().parse(new File(new File(getClass().protectionDomain.codeSource.location.path).parentFile, 'fixtures/eventsJson-2026-12-22.json')) as List<Map>
Closure ev = { String name, String build, String date -> [name: name, value: build, date: date, source: 'HUB'] }
Closure ms = { String d -> H.eventMs(d) }

t('the fixture gives the builds newest first') {
    List<Map> p = H.buildPeriods(FIX, '2.5.3.158')
    assert p*.build == ['2.5.3.158', '2.5.3.157', '2.5.3.158', '2.5.3.157', '2.5.3.158', '2.5.3.152', '2.5.3.158', '2.5.3.156',
                        '2.5.3.158', '2.5.3.152', '2.5.3.158', '2.5.3.158', '2.5.3.157', '2.5.3.156', '2.5.3.155', '2.5.3.153', '2.5.3.152']
}
t('the newest period is open, the running build') {
    Map p = H.buildPeriods(FIX, '2.5.3.158')[0]
    assert p.open && p.to == null && p.how == 'switch' && p.from == ms('2026-12-22T09:50:20.745-0500')
}
t('an update row starts its period, before the systemStart that follows') {
    Map p = H.buildPeriods(FIX, '2.5.3.158').find { it.from == ms('2026-12-22T09:14:58.682-0500') }
    assert p.build == '2.5.3.158' && p.how == 'update' && p.to == ms('2026-12-22T09:44:05.831-0500')
}
t('restarts on the same build are not periods') {
    assert !H.buildPeriods(FIX, '2.5.3.158').any { it.from == ms('2026-12-22T09:17:54.631-0500') || it.from == ms('2026-12-21T17:06:30.140-0500') }
}
t('a repeated update before the oldest systemStart ends the period as unrecorded') {
    List<Map> p = H.buildPeriods(FIX, '2.5.3.158')
    Map a = p.find { it.from == ms('2026-12-21T14:08:01.310-0500') }
    assert a.unrecorded && a.to == ms('2026-12-21T17:02:56.641-0500')
    assert p.find { it.from == ms('2026-12-21T17:02:56.641-0500') }.how == 'update'
}
t('the oldest period starts at the oldest row') {
    Map p = H.buildPeriods(FIX, '2.5.3.158')[-1]
    assert p.build == '2.5.3.152' && p.how == 'update' && p.from == ms('2026-12-14T15:30:48.678-0500')
}
t('a running build no row names is added with an unknown start') {
    List<Map> p = H.buildPeriods([ev('systemStart', '2.5.3.157', '2026-12-22T09:44:05.831-0500')], '2.5.3.158')
    assert p[0].build == '2.5.3.158' && p[0].from == null && p[0].open && p[0].how == 'unknown'
    assert p[1].build == '2.5.3.157' && !p[1].open && p[1].to == null
}
t('no rows give the running build alone') {
    assert H.buildPeriods([], '2.5.3.158')*.build == ['2.5.3.158']
}
t('other events and short values are ignored') {
    List<Map> p = H.buildPeriods([ev('systemStart', '2.5.3', '2026-12-22T09:44:05.831-0500'), ev('localBackup', '2.5.3.1', '2026-12-22T09:45:05.831-0500'),
                                  ev('systemStart', '2.5.3.158', '2026-12-22T09:50:20.745-0500')], '2.5.3.158')
    assert p*.build == ['2.5.3.158']
}
t('an unreadable date is skipped') { assert H.eventMs('yesterday') == null && H.eventMs(null) == null }

// --- formatDuration ---
t('minutes') { assert H.formatDuration(7 * 60000L + 59000L) == '7 min' }
t('hours and minutes') { assert H.formatDuration((3 * 60 + 12) * 60000L) == '3 h 12 min' }
t('days and hours') { assert H.formatDuration(((2 * 24 + 4) * 60 + 30) * 60000L) == '2 d 4 h' }
t('a negative span is zero') { assert H.formatDuration(-5000L) == '0 min' }

println "${pass} passed, ${fail} failed"
if (fail) System.exit(1)
