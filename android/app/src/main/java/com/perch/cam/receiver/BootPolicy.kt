package com.perch.cam.receiver

/** What to do when the phone boots or the app is updated. */
enum class BootDecision {
    /** Not a boot event, or the user turned auto-start off. */
    IGNORE,

    /** The owner lets Perch open itself: no tap is needed. */
    OPEN_PERCH,

    /** Android allows starting the camera service directly (Android 10 and older). */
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

    /** Android 11: a service that starts in the background gets no camera. Android 12 does not even start it. */
    private const val SDK_BACKGROUND_FGS_RESTRICTED = 30

    fun decide(
        action: String?,
        autoStartOnBoot: Boolean,
        isCamera: Boolean,
        hasCameraPermission: Boolean,
        canOpenItself: Boolean,
        stoppedByOwner: Boolean,
        sdkInt: Int
    ): BootDecision = when {
        action !in TRIGGER_ACTIONS -> BootDecision.IGNORE
        !isCamera || !autoStartOnBoot -> BootDecision.IGNORE
        !hasCameraPermission -> BootDecision.ASK_FOR_PERMISSION
        sdkInt < SDK_BACKGROUND_FGS_RESTRICTED -> BootDecision.START_SERVICE
        canOpenItself && !stoppedByOwner -> BootDecision.OPEN_PERCH
        else -> BootDecision.ASK_TO_RESUME
    }
}
