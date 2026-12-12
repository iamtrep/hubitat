// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT
//
// Shared block: add one row to a CSV file in File Manager, which has no append. The file is read
// first and written back whole, so a file that cannot be read is never replaced: the row is
// dropped and an error logged. Taken from Well Monitor. See shared/README.md.
// block-version: 1
// requires-import: java.nio.file.AccessDeniedException
// requires: classifyFileRead, logWarn, logError

// Adds one row to a CSV file (the hub has no append). Never throws and stays within the 3 x 500 ms
// retry of safeDownloadHubFile. When the file cannot be read the row is dropped and an error
// logged, because uploading a header and one row would replace the history.
private void appendCsvRow(String fileName, String header, String csvLine) {
    String errorClass = null
    String errorMsg = null
    byte[] bytes = null
    for (int i = 1; i <= 3; i++) {
        errorClass = null
        try {
            bytes = downloadHubFile(fileName)
            break
        } catch (AccessDeniedException ex) {
            errorClass = ex.toString()
            errorMsg = ex.message
            logWarn("Failed to download ${fileName}: ${ex.message}. Retrying (${i} / 3) ...")
            if (i < 3) pauseExecution(500)
        } catch (Exception ex) {
            errorClass = ex.toString()
            errorMsg = ex.message
            break
        }
    }
    String status = classifyFileRead(errorClass, bytes)
    if (status == "failed") {
        logError("Skipping write to ${fileName}, could not read it (${errorMsg ?: errorClass}). Row lost: ${csvLine.trim()}")
        return
    }
    String existingData = (status == "content") ? new String(bytes, 'UTF-8') : header
    safeUploadHubFile(fileName, (existingData + csvLine).getBytes('UTF-8'))
}

private void safeUploadHubFile(String fileName, byte[] bytes) {
    for (int i = 1; i <= 3; i++) {
        try {
            uploadHubFile(fileName, bytes)
            return
        } catch (AccessDeniedException ex) {
            logWarn("Failed to upload ${fileName}: ${ex.message}. Retrying (${i} / 3) ...")
            pauseExecution(500)
        } catch (Exception ex) {
            // A rejected file name and other permanent failures: a retry would not help.
            logError("Failed to upload ${fileName}: ${ex.message}")
            return
        }
    }
    logError("Failed to upload ${fileName} after 3 attempts - possible data loss")
}
