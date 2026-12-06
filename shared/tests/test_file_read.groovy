// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Unit tests for shared/file-read.groovy, run against the shared source.
//   groovy shared/tests/test_file_read.groovy

here = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
passed = 0; failed = 0
void check(String name, Object got, Object want) {
    if (got == want) { passed++; println "[PASS] ${name}" }
    else { failed++; println "[FAIL] ${name}: expected ${want}, got ${got}" }
}
Script s = new GroovyShell().parse(new File(here.parentFile, "file-read.groovy").text)

check("a read with bytes is content", s.classifyFileRead(null, "a".bytes), "content")
check("null bytes are absent (2.5.3.102)", s.classifyFileRead(null, null), "absent")
check("an empty file is absent", s.classifyFileRead(null, new byte[0]), "absent")
check("NoSuchFileException is absent", s.classifyFileRead("java.nio.file.NoSuchFileException: x.csv", null), "absent")
check("a busy file is failed", s.classifyFileRead("java.nio.file.AccessDeniedException: x.csv", null), "failed")
check("any other error is failed", s.classifyFileRead("java.io.IOException: boom", null), "failed")

println "${passed} passed, ${failed} failed"
if (failed) System.exit(1)
