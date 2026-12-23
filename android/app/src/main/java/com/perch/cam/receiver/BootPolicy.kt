package com.perch.cam.receiver

/** What to do when the phone boots or the app is updated. */
enum class BootDecision {
    /** Not a boot event, or the user turned auto-start off. */
    IGNORE,

    /** Android allows starting the camera service directly (Android 11 and older). */
    START_SERVICE,

    /** Android forbids starting the camera from the background: ask the user with one tap. */
    ASK_TO_RESUME,

    /** The camera permission was revoked: the user has to open the app to grant it again. */
    ASK_FOR_PERMISSION
}

/**
 * The boot decision as a pure function, so every combination of Android version, settings and
 * permissions is covered by a unit test instead of being found out after a power cut.
 */
object BootPolicy {
    const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"
    const val ACTION_QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON"
    const val ACTION_QUICKBOOT_HTC = "com.htc.intent.action.QUICKBOOT_POWERON"

    /** Only these actions may trigger anything; the receiver is exported, so everything else is ignored. */
    val TRIGGER_ACTIONS = setOf(ACTION_BOOT_COMPLETED, ACTION_MY_PACKAGE_REPLACED, ACTION_QUICKBOOT, ACTION_QUICKBOOT_HTC)

    /** Android 12: background starts of camera foreground services are blocked. */
    private const val SDK_BACKGROUND_FGS_RESTRICTED = 31

    fun decide(
        action: String?,
        autoStartOnBoot: Boolean,
        isCamera: Boolean,
        continuousRecording: Boolean,
        hasCameraPermission: Boolean,
        sdkInt: Int
    ): BootDecision = when {
        action !in TRIGGER_ACTIONS -> BootDecision.IGNORE
        !isCamera || !autoStartOnBoot || !continuousRecording -> BootDecision.IGNORE
        !hasCameraPermission -> BootDecision.ASK_FOR_PERMISSION
        sdkInt < SDK_BACKGROUND_FGS_RESTRICTED -> BootDecision.START_SERVICE
        else -> BootDecision.ASK_TO_RESUME
    }
}
