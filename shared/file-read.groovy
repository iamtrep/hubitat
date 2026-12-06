// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Shared block: tell a missing file from a failed read, so a writer never replaces a file it could
// not read. See shared/README.md.
// block-version: 1

// Reads a file result as content, absent (nothing to lose, start a new file) or failed (the
// file may exist, so nothing may be written over it). errorClass is the exception's toString() (class name first),
// null when the call returned. A missing file throws NoSuchFileException or returns null
// depending on firmware; a busy file throws AccessDeniedException.
static String classifyFileRead(String errorClass, byte[] bytes) {
    if (errorClass == null) return (bytes == null || bytes.length == 0) ? "absent" : "content"
    return errorClass.startsWith("java.nio.file.NoSuchFileException") ? "absent" : "failed"
}
