package com.perch.cam.viewer

import com.perch.cam.NotificationSlot.BACKUP
import com.perch.cam.NotificationSlot.VIEWER_STATUS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NotificationIdsTest {
    @Test fun backupKeepsItsExistingIdAndViewerUsesASeparateId() {
        assertEquals(3001, BACKUP.id)
        assertEquals(3004, VIEWER_STATUS.id)
        assertEquals(4, setOf(
            BACKUP.id, VIEWER_STATUS.id,
            ViewerAlertPrivacy.ALERT_ID, ViewerAlertPrivacy.OFFLINE_ID
        ).size)
    }

    @Test fun lockingViewerAlertsPreservesBackupAndViewerStatus() {
        assertFalse(ViewerAlertPrivacy.isViewerAlert(BACKUP.id))
        assertFalse(ViewerAlertPrivacy.isViewerAlert(VIEWER_STATUS.id))
    }
}
