package desu.inugram.helpers.chat

import android.os.SystemClock
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.ActionBar
import org.telegram.ui.Components.ChatAttachAlert
import org.telegram.ui.Components.ChatAttachAlertPhotoLayout

class AttachCameraParker(
    private val alert: ChatAttachAlert,
    private val layout: ChatAttachAlertPhotoLayout,
) {
    private var parked = false
    private var parkPending = false
    private var parkedAt = 0L

    private val park = Runnable {
        parkPending = false
        if (!enabled() || layout.cameraOpened || !isInFront()) return@Runnable
        parked = true
        parkedAt = SystemClock.uptimeMillis()
        layout.pauseCamera(true)
    }

    private val restore = Runnable {
        if (isInFront()) layout.checkCamera(false)
    }

    fun isParked(): Boolean = parked && enabled()

    fun onTileBottom(bottom: Float) {
        if (!enabled()) return
        val statusBar = if (alert.inBubbleMode) 0 else AndroidUtilities.statusBarHeight
        if (bottom > statusBar + ActionBar.getCurrentActionBarHeight()) {
            if (parkPending) {
                AndroidUtilities.cancelRunOnUIThread(park)
                parkPending = false
            }
            if (parked) {
                parked = false
                // entiny: hideCamera drops the old view 300 ms later and showCamera does nothing until then
                val delay = parkedAt + RESTORE_AFTER_MS - SystemClock.uptimeMillis()
                AndroidUtilities.runOnUIThread(restore, delay.coerceAtLeast(0L))
            }
        } else if (!parked && !parkPending) {
            AndroidUtilities.cancelRunOnUIThread(restore)
            parkPending = true
            AndroidUtilities.runOnUIThread(park, PARK_DELAY_MS)
        }
    }

    private fun isInFront(): Boolean = !alert.isDismissed && alert.currentAttachLayout === layout

    private fun enabled(): Boolean =
        InuConfig.OPTIMIZED_ATTACHMENT_MENU.value && AttachCameraHelper.isInstant()

    private companion object {
        const val PARK_DELAY_MS = 400L
        const val RESTORE_AFTER_MS = 350L
    }
}
