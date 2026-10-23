package com.perch.cam.data

import kotlinx.coroutines.flow.Flow

interface AlertDao {
    fun getAllAlerts(): Flow<List<AlertEvent>>

    fun getRecentAlerts(limit: Int = 10): Flow<List<AlertEvent>>

    suspend fun insertAlert(event: AlertEvent): Long

    suspend fun deleteAlert(event: AlertEvent)

    suspend fun pruneOldAlerts(olderThanTimestamp: Long)
}
