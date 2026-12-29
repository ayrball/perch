package com.perch.cam.detection

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertCancellationTest {
    @Test fun insertCancellationPropagates() = runBlocking {
        val cancellation = CancellationException("released")
        val failure = runCatching {
            AlertManager.saveAlert({ throw cancellation }) { error("Unexpected delivery") }
        }.exceptionOrNull()
        assertSame(cancellation, failure)
    }

    @Test fun cancellationDuringInsertStopsDeliveryEvenWhenInsertReturnsAnId() = runBlocking {
        var insertReturned = false
        var reachedDelivery = false
        launch {
            AlertManager.saveAlert({
                cancel()
                insertReturned = true
                42L
            }) { reachedDelivery = true }
        }.join()
        assertTrue(insertReturned)
        assertFalse(reachedDelivery)
    }
}
