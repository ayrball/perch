package com.perch.cam.data

import kotlinx.coroutines.flow.Flow

interface AlertDao {
    fun getAllAlerts(): Flow<List<AlertEvent>>

    fun getRecentAlerts(limit: Int = 10): Flow<List<AlertEvent>>

    /** Newest first; [from] is inclusive and [to] exclusive. */
    suspend fun alertsBetween(from: Long, to: Long, limit: Int): List<AlertEvent>

    suspend fun getAlertById(id: Long): AlertEvent?

    suspend fun insertAlert(event: AlertEvent): Long

    suspend fun deleteAlert(event: AlertEvent)

    suspend fun pruneOldAlerts(olderThanTimestamp: Long)
}
