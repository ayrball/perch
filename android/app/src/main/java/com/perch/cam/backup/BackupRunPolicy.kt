package com.perch.cam.backup

import com.perch.cam.data.PerchSettings

internal object BackupRunPolicy {
    fun enabled(settings: PerchSettings): Boolean =
        settings.autoUpload && settings.googleDriveConnected && settings.googleDriveAccount.isNotBlank()

    fun matches(start: PerchSettings, latest: PerchSettings): Boolean =
        enabled(latest) &&
            latest.googleDriveAccount == start.googleDriveAccount &&
            latest.cameraId == start.cameraId && latest.cameraName == start.cameraName &&
            latest.driveKeepDays == start.driveKeepDays && latest.driveMaxGb == start.driveMaxGb

    // The queued job's constraint can be older than the owner's network preference.
    fun allows(start: PerchSettings, latest: PerchSettings, unmetered: Boolean?): Boolean =
        matches(start, latest) && (!latest.wifiOnly || unmetered == true)
}
