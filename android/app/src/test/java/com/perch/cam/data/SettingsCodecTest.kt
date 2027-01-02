package com.perch.cam.data

import com.perch.cam.camera.NightMode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A SharedPreferences stand-in backed by a map, so the codec can be tested on the JVM. */
class MapStore(val values: MutableMap<String, Any> = mutableMapOf()) : SettingsStore {
    override fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
    override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
    override fun getFloat(key: String, default: Float) = values[key] as? Float ?: default
    override fun getString(key: String, default: String) = values[key] as? String ?: default
    override fun write(block: SettingsWriter.() -> Unit) {
        object : SettingsWriter {
            override fun putBoolean(key: String, value: Boolean) { values[key] = value }
            override fun putInt(key: String, value: Int) { values[key] = value }
            override fun putFloat(key: String, value: Float) { values[key] = value }
            override fun putString(key: String, value: String) { values[key] = value }
        }.block()
    }
}

/** Reversible stand-in for the Keystore cipher: obviously not plaintext once "encrypted". */
class FakeCipher : SecretCipher {
    override fun encrypt(plain: String) = if (plain.isEmpty()) "" else "enc:" + plain.reversed()
    override fun decrypt(stored: String) = if (isEncrypted(stored)) stored.removePrefix("enc:").reversed() else stored
    override fun isEncrypted(stored: String) = stored.startsWith("enc:")
}

class SettingsCodecTest {

    private val cipher = FakeCipher()

    /** Every field differs from its default, so a field the codec forgets cannot round-trip. */
    private val everythingChanged = PerchSettings(
        role = PhoneRole.VIEWER,
        cameraId = "cam-1",
        cameraName = "Porch",
        viewerMode = ViewerMode.DAY,
        recordMode = RecordMode.CONTINUOUS,
        driveKeepDays = 30,
        driveMaxGb = 50,
        alertsPeopleOnly = false,
        continuousRecording = false,
        recordAudio = true,
        videoQuality = VideoQuality.UHD,
        segmentDurationMinutes = 10,
        maxStorageGb = 32,
        deleteAfterUpload = true,
        googleDriveConnected = true,
        googleDriveAccount = "me@example.com",
        autoUpload = false,
        uploadIntervalMinutes = 60,
        wifiOnly = false,
        motionDetectionEnabled = false,
        motionSensitivity = 0.25f,
        objectDetectionEnabled = false,
        remoteAlerts = true,
        viewerAlerts = ViewerAlerts.PEOPLE,
        zoom = 2.5f,
        exposure = -3,
        frontCamera = true,
        nightMode = NightMode.ON,
        nightLight = true,
        viewersCanHear = false,
        speakerVolume = 40,
        greetingEnabled = true,
        greetingDelaySeconds = 60,
        greetingMessageId = "package",
        takeMessages = true,
        pushNotificationsEnabled = false,
        streamingEnabled = true,
        streamWhipUrl = "http://10.0.0.2:8889/perch/whip",
        streamCredential = "publisher:pw",
        controlServerEnabled = true,
        controlPort = 9090,
        controlToken = "tok-123",
        familyCodes = "private-family-code",
        awayEnabled = false,
        autoStartOnBoot = false
    )

    @Test
    fun theFixtureReallyChangesEveryField() {
        // If someone adds a field to PerchSettings, this fails until the fixture (and therefore
        // the round-trip test below) covers it.
        val defaults = PerchSettings()
        val unchanged = PerchSettings::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }
            .filter { it.get(defaults) == it.get(everythingChanged) }
            .map { it.name }
        assertTrue("fields still at their default in the fixture: $unchanged", unchanged.isEmpty())
    }

    @Test
    fun everyFieldSurvivesASaveAndLoad() {
        val store = MapStore()
        SettingsCodec.encode(everythingChanged, store, cipher)
        assertEquals(everythingChanged, SettingsCodec.decode(store, cipher))
    }

    @Test
    fun anEmptyStoreGivesTheDefaults() {
        assertEquals(PerchSettings(), SettingsCodec.decode(MapStore(), cipher))
    }

    @Test
    fun anInstallFromBeforeRolesStaysACameraAndLosesNothing() {
        val s = SettingsCodec.decode(MapStore(mutableMapOf("drive_account" to "me@example.com")), cipher)
        assertEquals(PhoneRole.CAMERA, s.role)
        assertEquals(RecordMode.CONTINUOUS, s.recordMode)
        assertEquals("no Drive clip may be deleted without a choice", 0, s.driveKeepDays)
        assertEquals(0, s.driveMaxGb)
    }

    @Test
    fun anOldInstallWithoutDriveStaysACameraToo() {
        val saved = SettingsCodec.decode(MapStore(mutableMapOf("video_quality" to "720p", "continuous_recording" to true)), cipher)
        assertEquals(PhoneRole.CAMERA, saved.role)
        assertEquals("a phone that never saved a setting", PhoneRole.CAMERA, SettingsCodec.decode(MapStore(), cipher, usedBefore = true).role)
        assertEquals("a new install asks first", PhoneRole.UNSET, SettingsCodec.decode(MapStore(), cipher).role)
    }

    @Test
    fun aNewInstallThatWasOpenedButNotSetUpDoesNotBecomeACamera() {
        val store = MapStore()
        SettingsCodec.encode(SettingsCodec.decode(store, cipher), store, cipher)
        assertEquals(PhoneRole.UNSET, SettingsCodec.decode(store, cipher, usedBefore = true).role)
    }

    @Test
    fun audioIsOffByDefault() {
        assertFalse(PerchSettings().recordAudio)
    }

    @Test
    fun secretsAreNeverStoredInPlaintext() {
        val store = MapStore()
        SettingsCodec.encode(everythingChanged, store, cipher)
        for (key in SettingsCodec.SECRET_KEYS) {
            val raw = store.values[key] as String
            assertTrue("$key stored as '$raw'", cipher.isEncrypted(raw))
        }
        assertFalse(store.values.values.any { it == "tok-123" || it == "publisher:pw" })
    }

    @Test
    fun plaintextSecretsFromOlderBuildsAreReadAndFlaggedForReencryption() {
        val store = MapStore(mutableMapOf("control_token" to "legacy-plain"))
        assertEquals("legacy-plain", SettingsCodec.decode(store, cipher).controlToken)
        assertTrue(SettingsCodec.hasPlaintextSecrets(store, cipher))

        SettingsCodec.encode(SettingsCodec.decode(store, cipher), store, cipher)
        assertFalse(SettingsCodec.hasPlaintextSecrets(store, cipher))
    }

    @Test
    fun theLegacyPlaceholderAccountIsNeverTreatedAsConnected() {
        val store = MapStore(
            mutableMapOf("drive_account" to SettingsCodec.LEGACY_PLACEHOLDER_ACCOUNT, "drive_connected" to true)
        )
        val s = SettingsCodec.decode(store, cipher)
        assertEquals("", s.googleDriveAccount)
        assertFalse(s.googleDriveConnected)
    }

    @Test
    fun anUnknownQualityFallsBackInsteadOfCrashing() {
        val store = MapStore(mutableMapOf("video_quality" to "8K"))
        assertEquals(VideoQuality.DEFAULT, SettingsCodec.decode(store, cipher).videoQuality)
    }
}

class VideoQualityTest {

    @Test
    fun `a picture size gives its quality in both orientations`() {
        assertEquals(VideoQuality.HD, VideoQuality.ofSize(720, 1280))
        assertEquals(VideoQuality.HD, VideoQuality.ofSize(1280, 720))
        assertEquals(VideoQuality.FHD, VideoQuality.ofSize(1080, 1920))
        assertEquals(VideoQuality.FHD, VideoQuality.ofSize(1920, 1088))
        assertEquals(VideoQuality.QHD, VideoQuality.ofSize(2560, 1440))
        assertEquals(VideoQuality.UHD, VideoQuality.ofSize(2160, 3840))
        assertEquals(VideoQuality.HD, VideoQuality.ofSize(640, 480))
    }

    @Test
    fun `each supported quality is asked for alone, best first, before anything goes`() {
        assertEquals(
            listOf(BindStep(VideoQuality.FHD, exact = true), BindStep(VideoQuality.HD, exact = true), BindStep(VideoQuality.HD, exact = false)),
            VideoQuality.bindSteps(VideoQuality.FHD, listOf(VideoQuality.HD, VideoQuality.FHD, VideoQuality.UHD))
        )
    }

    @Test
    fun `a phone with none of the wanted qualities still gets a request that takes anything`() {
        assertEquals(listOf(BindStep(VideoQuality.HD, exact = false)), VideoQuality.bindSteps(VideoQuality.FHD, listOf(VideoQuality.UHD)))
        assertEquals(listOf(BindStep(VideoQuality.HD, exact = false)), VideoQuality.bindSteps(VideoQuality.UHD, emptyList()))
    }

    @Test
    fun labelsRoundTrip() {
        for (q in VideoQuality.entries) assertEquals(q, VideoQuality.fromLabel(q.label))
        assertEquals(listOf("720p", "1080p", "1440p", "4K"), VideoQuality.labels)
    }

    @Test
    fun parsingIsStrictButFromLabelIsForgiving() {
        assertEquals(null, VideoQuality.parseOrNull("1080"))
        assertEquals(VideoQuality.DEFAULT, VideoQuality.fromLabel(null))
    }

    @Test
    fun segmentSizesFollowTheBitrate() {
        // 6 Mbps for 5 minutes is 225 MB.
        assertEquals(225_000_000L, VideoQuality.FHD.bytesPerSegment(5))
        assertNotEquals(VideoQuality.HD.bytesPerSegment(5), VideoQuality.UHD.bytesPerSegment(5))
    }

    @Test
    fun enumOrDefaultNeverThrows() {
        assertEquals(UploadStatus.UPLOADED, enumOrDefault("UPLOADED", UploadStatus.PENDING))
        assertEquals(UploadStatus.PENDING, enumOrDefault("QUEUED", UploadStatus.PENDING))
        assertEquals(AlertType.MOTION, enumOrDefault(null, AlertType.MOTION))
    }
}
