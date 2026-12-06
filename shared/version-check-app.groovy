// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Shared block: an app notices a code push on its first event after it. Event, scheduled and endpoint
// handlers call checkVersion(), which schedules updated(); initialize() calls checkVersion(false),
// which records the version. The version is recorded only once the re-init runs, so a lost re-init
// job is scheduled again by a later event, at most once a minute. ARCHITECTURE.md, "Version constants
// and code-push detection", and Shared hub resources, rule 8.
// An app with migration steps on a new version keeps its own checkVersion.
// See shared/README.md.
// block-version: 2
// requires: CODE_VERSION, logVer, updated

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
