// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Shared block: an app with mappings turns OAuth on for its own app type, so nobody has to
// toggle it in the code editor. Needs oauth: true in definition(). Call checkOAuth() from
// installed(), updated(), each mappings handler and any page that shows the token.
// A page that shows the app's URLs puts tokenResetInputs() in a section and passes its buttons
// to tokenResetButton() from appButtonHandler(). See shared/README.md.
// block-version: 2
// requires: logDebug, logError, logCfg

// Creates the access token, turning OAuth on first when the token can't be created yet.
private boolean checkOAuth() {
    if (state.accessToken) return true
    try {
        createAccessToken()
        return state.accessToken != null
    } catch (Exception e) {
        logDebug "OAuth is not enabled yet, turning it on"
        if (!autoEnableOAuth()) return false
        try {
            createAccessToken()
            return state.accessToken != null
        } catch (Exception e2) {
            logError "OAuth is on but token creation failed: ${e2.message}"
            return false
        }
    }
}

// Turns OAuth on for this app type through the hub's loopback API, which needs no login.
// The save needs the code's current version number, read first.
private boolean autoEnableOAuth() {
    String base = "http://127.0.0.1:8080"
    String typeId = app.getAppTypeId()?.toString()
    if (!typeId) { logError "Could not find this app's type id"; return false }
    String internalVer = null
    try {
        httpGet([uri: base, path: "/app/ajax/code", query: [id: typeId], timeout: 15]) { resp ->
            internalVer = resp.data?.version?.toString()
        }
    } catch (Exception e) {
        logError "Could not read the app code version: ${e.message}"
        return false
    }
    if (!internalVer) { logError "Could not determine the app code version"; return false }
    boolean success = false
    try {
        httpPost([uri: base, path: "/app/edit/update", requestContentType: "application/x-www-form-urlencoded",
                  body: [id: typeId, version: internalVer, oauthEnabled: "true", _action_update: "Update"], timeout: 20]) { resp ->
            success = true
        }
    } catch (Exception e) {
        logError "Could not enable OAuth: ${e.message}"
    }
    return success
}

// Replaces the access token, so a leaked one stops working. Every URL that carries the old token
// fails from now on, or within a minute for a token in use (the endpoint filter caches an accepted
// token for 60 s). The log shows the last 4 characters of the new token only.
private boolean resetAccessToken() {
    try {
        revokeAccessToken()
    } catch (Exception e) {
        logDebug "No token to revoke: ${e.message}"
    }
    state.remove("accessToken")
    if (!checkOAuth()) {
        logError "Access token reset: no new token was created"
        return false
    }
    String t = state.accessToken as String
    logCfg "Access token reset, the new one ends …${t.substring(Math.max(0, t.length() - 4))}"
    return true
}

// The reset button for a page section that shows the app's URLs. A page can't show a dialog, so
// the first press shows a warning with the confirm and cancel buttons in its place.
private void tokenResetInputs() {
    if (state.tokenResetAsked) {
        paragraph "<b>Reset the access token?</b> The local and cloud URLs of this app change. " +
            "Every open page, bookmark and client that uses them stops working until it is given a new URL from this page."
        input "btnTokenResetYes", "button", title: "Yes, reset", width: 3
        input "btnTokenResetNo", "button", title: "Cancel", width: 3
    } else {
        input "btnTokenReset", "button", title: "Reset access token"
    }
}

// Handles the buttons of tokenResetInputs(); returns true when the button was one of them.
private boolean tokenResetButton(String btn) {
    if (btn == "btnTokenReset") {
        state.tokenResetAsked = true
    } else if (btn == "btnTokenResetNo") {
        state.remove("tokenResetAsked")
    } else if (btn == "btnTokenResetYes") {
        state.remove("tokenResetAsked")
        resetAccessToken()
    } else {
        return false
    }
    return true
}
