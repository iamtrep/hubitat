// Copyright (c) 2025-2026 PJ
// SPDX-License-Identifier: MIT
//
// Extraction test: Attribute Logger Child makes one File Manager attempt per event and never pauses,
// so a busy File Manager cannot hold the single-threaded instance. No hub needed.
//
// Run: groovy apps/tests/test-attribute-logger-onetry.groovy
import java.nio.file.NoSuchFileException

@groovy.transform.Field File scriptFile = new File(getClass().protectionDomain.codeSource.location.toURI())
@groovy.transform.Field String src = new File(scriptFile.parentFile.parentFile, 'AttributeLoggerChild.groovy').text

String extract(String signature) {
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

String body = ['byte[] safeDownloadHubFile(String fileName) {', 'boolean safeUploadHubFile(String fileName, byte[] bytes) {',
               'void writeFile(String data) {'].collect { extract(it) }.join("\n")
String stubs = '''
    String logFileName = "log.csv"
    Map settings = [:]
    Map state = [:]
    int downloads = 0, uploads = 0, pauses = 0
    boolean failDownload = false, failUpload = false
    List errors = []
    byte[] downloadHubFile(String n) { downloads++; if (failDownload) throw new IOException("busy"); "timestamp,a\\n".bytes }
    void uploadHubFile(String n, byte[] b) { uploads++; if (failUpload) throw new IOException("busy") }
    void pauseExecution(int ms) { pauses++ }
    void logWarn(String m) {}
    void logError(String m) { errors << m }
    void checkTruncation(int s) {}
    String rotateIfDue(String c) { c }
    String buildHeader() { "timestamp,a\\n" }
    String appendRow(String c, String r) { c + r }
    Long rowSeconds(String c, int s) { null }
    int firstRowIndex(String c) { 0 }
'''
Class C = new GroovyShell().parse("import java.nio.file.NoSuchFileException\nclass C {\n${stubs}\n${body}\n}\nreturn C").run()

@groovy.transform.Field int pass = 0
@groovy.transform.Field int fail = 0
void t(String name, Closure c) { try { c(); pass++; println "  [PASS] ${name}" } catch (Throwable e) { fail++; println "  [FAIL] ${name}: ${e.message}" } }

t('a failed read is one attempt, no pause, and the row is logged as lost') {
    def a = C.newInstance(); a.failDownload = true
    a.writeFile("1,5\n")
    assert a.downloads == 1 && a.pauses == 0 && a.uploads == 0
    assert a.errors.any { it.contains("Row lost: 1,5") }
}
t('a failed write is one attempt, no pause, and the row is logged as lost') {
    def a = C.newInstance(); a.failUpload = true
    a.writeFile("1,5\n")
    assert a.uploads == 1 && a.pauses == 0
    assert a.errors.any { it.contains("Row lost: 1,5") }
}
t('a good write is one download and one upload') {
    def a = C.newInstance()
    a.writeFile("1,5\n")
    assert a.downloads == 1 && a.uploads == 1 && a.errors.isEmpty()
}
println "\n${pass} passed, ${fail} failed"
System.exit(fail ? 1 : 0)
