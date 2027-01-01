package com.perch.cam.data

import android.content.Context
import android.content.SharedPreferences
import com.perch.cam.camera.NightMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom
import java.util.UUID

data class PerchSettings(
    val role: PhoneRole = PhoneRole.UNSET,
    /** Random and permanent, so a viewer recognises this camera when its address or name changes. */
    val cameraId: String = "",
    val cameraName: String = "",

    // Viewer
    val viewerMode: ViewerMode = ViewerMode.WALL,
    val remoteAlerts: Boolean = false,
    val viewerAlerts: ViewerAlerts = ViewerAlerts.ALL,

    // The picture
    val zoom: Float = 1f,
    /** In the camera's own steps, 0 is normal. */
    val exposure: Int = 0,
    val frontCamera: Boolean = false,
    val nightMode: NightMode = NightMode.AUTO,
    /** Turn the light on when a person comes into view in the dark. */
    val nightLight: Boolean = false,

    // Recording
    val recordMode: RecordMode = RecordMode.MOTION,
    val continuousRecording: Boolean = true,
    // Off by default: recording sound has consent rules that differ by country (see README).
    val recordAudio: Boolean = false,
    val videoQuality: VideoQuality = VideoQuality.DEFAULT,
    val segmentDurationMinutes: Int = 2, // 1, 2, 5, 10, 15, 30

    // Local storage
    val maxStorageGb: Int = 8,
    // Off: a viewer can only play clips that are still on the phone, and the size limit frees space.
    val deleteAfterUpload: Boolean = false,

    // Cloud Backup (nothing is connected until the user signs in from Settings)
    val googleDriveConnected: Boolean = false,
    val googleDriveAccount: String = "",
    val autoUpload: Boolean = true,
    val uploadIntervalMinutes: Int = 15,
    val wifiOnly: Boolean = true,
    /** Delete Perch's own Drive clips after this many days; 0 keeps them. */
    val driveKeepDays: Int = DEFAULT_KEEP_DAYS,
    /** Most space Perch's clips may take in Drive, all cameras together; 0 is no limit. */
    val driveMaxGb: Int = DEFAULT_MAX_GB,

    // Detection
    val motionDetectionEnabled: Boolean = true,
    val motionSensitivity: Float = 0.70f, // 0.0 to 1.0
    val objectDetectionEnabled: Boolean = true,
    val pushNotificationsEnabled: Boolean = true,
    val alertsPeopleOnly: Boolean = true,

    // Voice
    /** Viewers can listen live. The phone must also allow the microphone. */
    val viewersCanHear: Boolean = true,
    val speakerVolume: Int = 80,
    // Off by default: a phone that suddenly speaks must be a choice.
    val greetingEnabled: Boolean = false,
    val greetingDelaySeconds: Int = 15,
    val greetingMessageId: String = "hello",
    val takeMessages: Boolean = false,

    // Live streaming (WHIP publish to a MediaMTX server)
    val streamingEnabled: Boolean = false,
    val streamWhipUrl: String = "", // e.g. http://192.168.1.100:8889/perch/whip
    /** "user:password" for MediaMTX's built-in users (sent as Basic auth), or a bearer token. */
    val streamCredential: String = "",

    // Remote control API (off by default: it exposes the camera on the local network)
    val controlServerEnabled: Boolean = false,
    val controlPort: Int = 8080,
    val controlToken: String = "",
    val familyCodes: String = "",
    /** Viewers on other networks may find this camera, in builds that have a service for it. */
    val awayEnabled: Boolean = true,

    // System
    val autoStartOnBoot: Boolean = true
) {
    companion object {
        const val DEFAULT_KEEP_DAYS = 14
        const val DEFAULT_MAX_GB = 10
    }
}

/** Where settings are read from and written to: SharedPreferences in the app, a map in tests. */
interface SettingsStore {
    fun getBoolean(key: String, default: Boolean): Boolean
    fun getInt(key: String, default: Int): Int
    fun getFloat(key: String, default: Float): Float
    fun getString(key: String, default: String): String
    fun write(block: SettingsWriter.() -> Unit)
}

interface SettingsWriter {
    fun putBoolean(key: String, value: Boolean)
    fun putInt(key: String, value: Int)
    fun putFloat(key: String, value: Float)
    fun putString(key: String, value: String)
}

/**
 * The single mapping between [PerchSettings] and stored keys. Keeping it pure (no Context) lets
 * a JVM test prove that every field survives a save/load round trip, so a field added to the
 * data class but forgotten here fails a test instead of silently resetting after a restart.
 */
object SettingsCodec {
    const val LEGACY_PLACEHOLDER_ACCOUNT = "perch.backup@gmail.com"

    /** Keys whose values are secrets and are stored encrypted. */
    val SECRET_KEYS = setOf("stream_bearer_token", "control_token", "family_codes")

    /** Nothing has been saved by a build that knows roles: a new install, or one from before roles. */
    fun isFirstRunWithRoles(store: SettingsStore) = store.getString("role", "").isEmpty()

    /** [usedBefore]: an earlier build ran on this phone, even if it never saved a setting. */
    fun decode(store: SettingsStore, cipher: SecretCipher, usedBefore: Boolean = false): PerchSettings {
        val d = PerchSettings()
        // Early builds shipped a placeholder account that was never really signed in.
        val storedAccount = store.getString("drive_account", d.googleDriveAccount)
        val account = if (storedAccount == LEGACY_PLACEHOLDER_ACCOUNT) "" else storedAccount
        fun secret(key: String) = cipher.decrypt(store.getString(key, ""))
        // An install from before roles existed was always a camera. It keeps recording
        // everything, and Perch deletes none of its Drive clips, until the user chooses otherwise.
        // Every build saves all settings at once, so any one key shows that settings were saved.
        val oldInstall = isFirstRunWithRoles(store) &&
            (usedBefore || account.isNotEmpty() || store.getString("video_quality", "").isNotEmpty())
        val oldKeepsAll = account.isNotEmpty() && store.getInt("drive_keep_days", -1) == -1
        return PerchSettings(
            role = enumOrDefault(store.getString("role", ""), if (oldInstall) PhoneRole.CAMERA else d.role),
            cameraId = store.getString("camera_id", d.cameraId),
            cameraName = store.getString("camera_name", d.cameraName),
            viewerMode = enumOrDefault(store.getString("viewer_mode", ""), d.viewerMode),
            remoteAlerts = store.getBoolean("remote_alerts", false),
            viewerAlerts = enumOrDefault(store.getString("viewer_alerts", ""), d.viewerAlerts),
            zoom = store.getFloat("camera_zoom", d.zoom),
            exposure = store.getInt("camera_exposure", d.exposure),
            frontCamera = store.getBoolean("front_camera", d.frontCamera),
            nightMode = enumOrDefault(store.getString("night_mode", ""), d.nightMode),
            nightLight = store.getBoolean("night_light", d.nightLight),
            viewersCanHear = store.getBoolean("viewers_can_hear", d.viewersCanHear),
            speakerVolume = store.getInt("speaker_volume", d.speakerVolume),
            greetingEnabled = store.getBoolean("greeting", d.greetingEnabled),
            greetingDelaySeconds = store.getInt("greeting_delay", d.greetingDelaySeconds),
            greetingMessageId = store.getString("greeting_message", d.greetingMessageId),
            takeMessages = store.getBoolean("take_messages", d.takeMessages),
            recordMode = enumOrDefault(store.getString("record_mode", ""), if (oldInstall) RecordMode.CONTINUOUS else d.recordMode),
            driveKeepDays = store.getInt("drive_keep_days", if (oldKeepsAll) 0 else d.driveKeepDays),
            driveMaxGb = store.getInt("drive_max_gb", if (oldKeepsAll) 0 else d.driveMaxGb),
            alertsPeopleOnly = store.getBoolean("alerts_people_only", d.alertsPeopleOnly),
            continuousRecording = store.getBoolean("continuous_recording", d.continuousRecording),
            recordAudio = store.getBoolean("record_audio", d.recordAudio),
            videoQuality = VideoQuality.fromLabel(store.getString("video_quality", d.videoQuality.label)),
            segmentDurationMinutes = store.getInt("segment_duration", d.segmentDurationMinutes),
            maxStorageGb = store.getInt("max_storage_gb", d.maxStorageGb),
            deleteAfterUpload = store.getBoolean("delete_after_upload", d.deleteAfterUpload),
            googleDriveConnected = store.getBoolean("drive_connected", d.googleDriveConnected) && account.isNotEmpty(),
            googleDriveAccount = account,
            autoUpload = store.getBoolean("auto_upload", d.autoUpload),
            uploadIntervalMinutes = store.getInt("upload_interval", d.uploadIntervalMinutes),
            wifiOnly = store.getBoolean("wifi_only", d.wifiOnly),
            motionDetectionEnabled = store.getBoolean("motion_detection", d.motionDetectionEnabled),
            motionSensitivity = store.getFloat("motion_sensitivity", d.motionSensitivity),
            objectDetectionEnabled = store.getBoolean("face_detection", d.objectDetectionEnabled),
            pushNotificationsEnabled = store.getBoolean("push_notifications", d.pushNotificationsEnabled),
            streamingEnabled = store.getBoolean("streaming_enabled", d.streamingEnabled),
            streamWhipUrl = store.getString("stream_whip_url", d.streamWhipUrl),
            streamCredential = secret("stream_bearer_token"),
            controlServerEnabled = store.getBoolean("control_server_enabled", d.controlServerEnabled),
            controlPort = store.getInt("control_port", d.controlPort),
            familyCodes = secret("family_codes"),
            controlToken = secret("control_token"),
            awayEnabled = store.getBoolean("away_enabled", d.awayEnabled),
            autoStartOnBoot = store.getBoolean("auto_start_on_boot", d.autoStartOnBoot)
        )
    }

    fun encode(s: PerchSettings, store: SettingsStore, cipher: SecretCipher) = store.write {
        putBoolean("continuous_recording", s.continuousRecording)
        putString("role", s.role.name)
        putString("camera_id", s.cameraId)
        putString("camera_name", s.cameraName)
        putString("viewer_mode", s.viewerMode.name)
        putBoolean("remote_alerts", s.remoteAlerts)
        putString("viewer_alerts", s.viewerAlerts.name)
        putFloat("camera_zoom", s.zoom)
        putInt("camera_exposure", s.exposure)
        putBoolean("front_camera", s.frontCamera)
        putString("night_mode", s.nightMode.name)
        putBoolean("night_light", s.nightLight)
        putBoolean("viewers_can_hear", s.viewersCanHear)
        putInt("speaker_volume", s.speakerVolume)
        putBoolean("greeting", s.greetingEnabled)
        putInt("greeting_delay", s.greetingDelaySeconds)
        putString("greeting_message", s.greetingMessageId)
        putBoolean("take_messages", s.takeMessages)
        putString("record_mode", s.recordMode.name)
        putInt("drive_keep_days", s.driveKeepDays)
        putInt("drive_max_gb", s.driveMaxGb)
        putBoolean("alerts_people_only", s.alertsPeopleOnly)
        putBoolean("record_audio", s.recordAudio)
        putString("video_quality", s.videoQuality.label)
        putInt("segment_duration", s.segmentDurationMinutes)
        putInt("max_storage_gb", s.maxStorageGb)
        putBoolean("delete_after_upload", s.deleteAfterUpload)
        putBoolean("drive_connected", s.googleDriveConnected)
        putString("drive_account", s.googleDriveAccount)
        putBoolean("auto_upload", s.autoUpload)
        putInt("upload_interval", s.uploadIntervalMinutes)
        putBoolean("wifi_only", s.wifiOnly)
        putBoolean("motion_detection", s.motionDetectionEnabled)
        putFloat("motion_sensitivity", s.motionSensitivity)
        putBoolean("face_detection", s.objectDetectionEnabled)
        putBoolean("push_notifications", s.pushNotificationsEnabled)
        putBoolean("streaming_enabled", s.streamingEnabled)
        putString("stream_whip_url", s.streamWhipUrl)
        putString("stream_bearer_token", cipher.encrypt(s.streamCredential))
        putBoolean("control_server_enabled", s.controlServerEnabled)
        putInt("control_port", s.controlPort)
        putString("family_codes", cipher.encrypt(s.familyCodes))
        putString("control_token", cipher.encrypt(s.controlToken))
        putBoolean("away_enabled", s.awayEnabled)
        putBoolean("auto_start_on_boot", s.autoStartOnBoot)
    }

    /** True when a secret is still stored in plaintext by an older build and should be re-saved. */
    fun hasPlaintextSecrets(store: SettingsStore, cipher: SecretCipher): Boolean =
        SECRET_KEYS.any { key ->
            val raw = store.getString(key, "")
            raw.isNotEmpty() && !cipher.isEncrypted(raw)
        }
}

private class SharedPrefsStore(private val prefs: SharedPreferences) : SettingsStore {
    override fun getBoolean(key: String, default: Boolean) = prefs.getBoolean(key, default)
    override fun getInt(key: String, default: Int) = prefs.getInt(key, default)
    override fun getFloat(key: String, default: Float) = prefs.getFloat(key, default)
    override fun getString(key: String, default: String) = prefs.getString(key, default) ?: default
    override fun write(block: SettingsWriter.() -> Unit) {
        val editor = prefs.edit()
        object : SettingsWriter {
            override fun putBoolean(key: String, value: Boolean) { editor.putBoolean(key, value) }
            override fun putInt(key: String, value: Int) { editor.putInt(key, value) }
            override fun putFloat(key: String, value: Float) { editor.putFloat(key, value) }
            override fun putString(key: String, value: String) { editor.putString(key, value) }
        }.block()
        editor.apply()
    }
}

class PerchPreferences(context: Context) {

    private val appContext = context.applicationContext

    private val store: SettingsStore = SharedPrefsStore(
        context.applicationContext.getSharedPreferences("perch_settings", Context.MODE_PRIVATE)
    )

    companion object {
        private val lock = Any()
        @Volatile
        private var sharedSettingsFlow: MutableStateFlow<PerchSettings>? = null
        private val cipher: SecretCipher by lazy { KeystoreSecretCipher() }

        private const val TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        private const val TOKEN_LENGTH = 32

        fun generateToken(random: SecureRandom = SecureRandom()): String =
            buildString(TOKEN_LENGTH) {
                repeat(TOKEN_LENGTH) { append(TOKEN_ALPHABET[random.nextInt(TOKEN_ALPHABET.length)]) }
            }
    }

    val settingsFlow: StateFlow<PerchSettings> = getOrCreateFlow()

    private fun getOrCreateFlow(): MutableStateFlow<PerchSettings> {
        return sharedSettingsFlow ?: synchronized(lock) {
            sharedSettingsFlow ?: MutableStateFlow(load()).also { sharedSettingsFlow = it }
        }
    }

    private fun load(): PerchSettings {
        val firstRun = SettingsCodec.isFirstRunWithRoles(store)
        // Saved at once below, so a database made later by this build is not taken for an old one.
        val usedBefore = firstRun && appContext.getDatabasePath(DATABASE_NAME).exists()
        var s = SettingsCodec.decode(store, cipher, usedBefore)
        if (s.role == PhoneRole.CAMERA && s.cameraId.isBlank()) s = s.copy(cameraId = UUID.randomUUID().toString())
        // Tokens saved in plaintext by an older build are encrypted right away.
        if (firstRun || SettingsCodec.hasPlaintextSecrets(store, cipher)) SettingsCodec.encode(s, store, cipher)
        return s
    }

    fun updateSettings(update: (PerchSettings) -> PerchSettings) {
        synchronized(lock) {
            val flow = getOrCreateFlow()
            val updated = update(flow.value)
            val newSettings = if (updated.controlToken != flow.value.controlToken) updated.copy(familyCodes = "") else updated
            SettingsCodec.encode(newSettings, store, cipher)
            flow.value = newSettings
        }
    }

    /** Makes this phone a camera that viewers can pair with. */
    fun becomeCamera(defaultName: String) {
        updateSettings { s ->
            s.copy(
                role = PhoneRole.CAMERA,
                cameraId = s.cameraId.ifBlank { UUID.randomUUID().toString() },
                cameraName = s.cameraName.ifBlank { defaultName },
                controlServerEnabled = true,
                controlToken = s.controlToken.ifBlank { generateToken() }
            )
        }
    }

    /** Returns the control API token, generating and persisting one on first use. */
    fun ensureControlToken(): String {
        settingsFlow.value.controlToken.takeIf { it.isNotBlank() }?.let { return it }
        var token = ""
        updateSettings { current ->
            token = current.controlToken.ifBlank { generateToken() }
            current.copy(controlToken = token)
        }
        return token
    }
}
