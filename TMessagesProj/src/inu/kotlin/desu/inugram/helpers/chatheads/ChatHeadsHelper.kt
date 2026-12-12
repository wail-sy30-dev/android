package desu.inugram.helpers.chatheads

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import desu.inugram.InuConfig
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.NotificationsController
import org.telegram.messenger.UserConfig

object ChatHeadsHelper {
    private const val SYNC_DELAY_MS = 350L

    private val handler = Handler(Looper.getMainLooper())
    private val syncToken = Any()

    // entiny: muted state per dialog, collected from inu_computeDialogNotificationSettings calls
    private val notifyDisabledByDialog = HashMap<Long, Boolean>()

    // entiny: heads the user swiped away stay down until a newer message arrives
    private val dismissedMessageByDialog = HashMap<Long, Int>()

    data class HeadSpec(
        val account: Int,
        val dialogId: Long,
        val lastMessageId: Int,
        val messages: List<MessageObject>,
    ) {
        val key: String get() = "$account:$dialogId"
    }

    var lastHeads: List<HeadSpec> = emptyList()
        private set

    fun init() {
        NotificationCenter.getGlobalInstance().addObserver({ _, _, _ -> scheduleSync() }, NotificationCenter.pushMessagesUpdated)
    }

    @JvmStatic
    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(ApplicationLoader.applicationContext)

    @JvmStatic
    fun setEnabled(enabled: Boolean) {
        InuConfig.CHAT_HEADS.value = enabled
        if (!enabled) {
            dismissedMessageByDialog.clear()
            notifyDisabledByDialog.clear()
            lastHeads = emptyList()
            ChatHeadService.instance?.shutdown()
        } else {
            InuConfig.CHAT_HEADS_ENABLED_AT.value = (System.currentTimeMillis() / 1000).toInt()
            scheduleSync()
        }
    }

    // entiny: called from NotificationsController.inu_computeDialogNotificationSettings on the notifications queue
    @JvmStatic
    fun onDialogNotification(account: Int, dialogId: Long, topicId: Long, story: Boolean, notifyDisabled: Boolean) {
        if (!InuConfig.CHAT_HEADS.value) return
        if (story || topicId != 0L || dialogId <= 0) return
        if (dialogId == UserConfig.getInstance(account).getClientUserId()) return
        synchronized(notifyDisabledByDialog) {
            notifyDisabledByDialog[dialogId] = notifyDisabled
        }
        scheduleSync()
    }

    fun dismissHead(account: Int, dialogId: Long) {
        val head = lastHeads.firstOrNull { it.account == account && it.dialogId == dialogId } ?: return
        synchronized(dismissedMessageByDialog) {
            dismissedMessageByDialog[dialogId] = head.lastMessageId
        }
        scheduleSync()
    }

    private fun scheduleSync() {
        handler.removeCallbacksAndMessages(syncToken)
        handler.postAtTime({ syncAll() }, syncToken, android.os.SystemClock.uptimeMillis() + SYNC_DELAY_MS)
    }

    private fun syncAll() {
        if (!InuConfig.CHAT_HEADS.value) return
        // entiny: no bubbles while the app itself is in the foreground, like messenger
        if (!ApplicationLoader.mainInterfacePaused && !InuConfig.CHAT_HEADS_SHOW_IN_APP.value) return
        val context = ApplicationLoader.applicationContext
        val heads = ArrayList<HeadSpec>()
        var enabledAt = InuConfig.CHAT_HEADS_ENABLED_AT.value
        if (enabledAt == 0) {
            enabledAt = (System.currentTimeMillis() / 1000).toInt()
            InuConfig.CHAT_HEADS_ENABLED_AT.value = enabledAt
        }
        val accounts = UserConfig.getActivatedAccountsCount()
        for (account in 0 until accounts) {
            if (!UserConfig.getInstance(account).isClientActivated()) continue
            val snapshot = try {
                NotificationsController.getInstance(account).getPushMessagesSnapshot()
            } catch (e: Throwable) {
                continue
            }
            val selfId = UserConfig.getInstance(account).getClientUserId()
            val byDialog = LinkedHashMap<Long, ArrayList<MessageObject>>()
            for (message in snapshot) {
                val dialogId = message.dialogId
                if (dialogId <= 0 || dialogId == selfId) continue
                if (message.isOutOwner) continue
                if ((message.messageOwner?.date ?: 0) <= enabledAt) continue
                byDialog.getOrPut(dialogId) { ArrayList() }.add(message)
            }
            for ((dialogId, messages) in byDialog) {
                val muted = synchronized(notifyDisabledByDialog) { notifyDisabledByDialog[dialogId] } ?: false
                if (muted) continue
                val lastId = messages.maxOf { it.id }
                val dismissedId = synchronized(dismissedMessageByDialog) { dismissedMessageByDialog[dialogId] }
                if (dismissedId != null && dismissedId >= lastId) continue
                messages.sortBy { it.id }
                heads.add(HeadSpec(account, dialogId, lastId, messages.toList()))
            }
        }
        // entiny: only the sender who wrote last gets a bubble
        val newest = heads.sortedByDescending { h -> h.messages.maxOf { it.messageOwner?.date ?: 0 } }
            .take(InuConfig.CHAT_HEADS_MAX_BUBBLES.value.coerceIn(1, 5))
        heads.clear()
        heads.addAll(newest)
        lastHeads = heads
        val service = ChatHeadService.instance
        if (heads.isEmpty()) {
            service?.shutdown()
            return
        }
        if (!canDrawOverlays()) return
        if (service == null) {
            val intent = Intent(context, ChatHeadService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (e: Throwable) {
                @Suppress("DEPRECATION")
                context.startService(intent)
            }
        } else {
            service.applyState()
        }
    }
}
