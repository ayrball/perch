package com.perch.cam

import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.detection.SoundModel
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundModelTest {
    @Test fun classifiesSilentBufferWithoutAMicrophone() = repeat(8) {
        SoundModel(InstrumentationRegistry.getInstrumentation().targetContext).use { model ->
            val result = model.classify(ShortArray(model.sampleCount))
            assertTrue(result.getValue("Silence") > 0.5f)
        }
    }
}
