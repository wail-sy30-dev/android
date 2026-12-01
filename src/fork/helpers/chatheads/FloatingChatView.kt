package desu.inugram.helpers.chatheads

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserObject
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.AvatarDrawable
import org.telegram.ui.Components.BackupImageView
import org.telegram.ui.LaunchActivity

@SuppressLint("ViewConstructor")
class FloatingChatView(
    context: Context,
    private val head: ChatHeadsHelper.HeadSpec,
) : FrameLayout(context) {

    var onClose: (() -> Unit)? = null

    private val messagesLayout: LinearLayout
    private val messagesScroll: ScrollView
    private val inputField: EditText

    init {
        isFocusableInTouchMode = true
        requestFocus()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(desu.inugram.InuConfig.CHAT_HEADS_PANEL_RADIUS.value.toFloat()).toFloat()
                setColor(Theme.getColor(Theme.key_windowBackgroundWhite))
                alpha = (desu.inugram.InuConfig.CHAT_HEADS_PANEL_OPACITY.value * 255 / 100)
                setStroke(dp(1f), Theme.getColor(Theme.key_divider))
            }
            elevation = dp(8f).toFloat()
        }
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(8f), dp(8f))
        }
        card.addView(header, LinearLayout.LayoutParams(-1, -2))

        val user = MessagesController.getInstance(head.account).getUser(head.dialogId)

        val avatar = BackupImageView(context).apply {
            setRoundRadius(dp(17f))
            if (user != null) {
                setForUserOrChat(user, AvatarDrawable().apply { setInfo(head.account, user) })
            } else {
                setImageDrawable(AvatarDrawable().apply { setInfo(head.dialogId, null, null) })
            }
        }
        header.addView(avatar, LinearLayout.LayoutParams(dp(34f), dp(34f)))

        val name = TextView(context).apply {
            text = if (user != null) UserObject.getUserName(user) else "…"
            textSize = 16f
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            setPadding(dp(10f), 0, dp(10f), 0)
            maxLines = 1
        }
        header.addView(name, LinearLayout.LayoutParams(0, -2, 1f))

        val openButton = TextView(context).apply {
            text = LocaleController.getString(R.string.InuChatHeadsOpenInApp)
            textSize = 13f
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText))
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            setOnClickListener { openInApp() }
        }
        header.addView(openButton, LinearLayout.LayoutParams(-2, -2))

        val closeButton = CrossView(context).apply {
            setOnClickListener { onClose?.invoke() }
        }
        header.addView(closeButton, LinearLayout.LayoutParams(dp(32f), dp(32f)))

        messagesScroll = ScrollView(context)
        messagesLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(4f), dp(10f), dp(8f))
        }
        messagesScroll.addView(messagesLayout)
        card.addView(messagesScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(6f), dp(10f), dp(10f))
        }
        card.addView(inputRow, LinearLayout.LayoutParams(-1, -2))

        inputField = EditText(context).apply {
            hint = LocaleController.getString(R.string.Message)
            textSize = 15f
            setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText))
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText))
            background = GradientDrawable().apply {
                cornerRadius = dp(18f).toFloat()
                setColor(Theme.getColor(Theme.key_windowBackgroundGray))
            }
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            maxLines = 3
        }
        inputRow.addView(inputField, LinearLayout.LayoutParams(0, -2, 1f))

        val sendButton = TextView(context).apply {
            text = LocaleController.getString(R.string.Send)
            textSize = 15f
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText))
            setPadding(dp(12f), dp(6f), dp(4f), dp(6f))
            setOnClickListener { sendCurrentText() }
        }
        inputRow.addView(sendButton, LinearLayout.LayoutParams(-2, -2))

        for (message in head.messages.takeLast(15)) {
            addMessageBubble(message.messageText?.toString().orEmpty(), message.isOutOwner)
        }
        scrollToBottom()

        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onClose?.invoke()
                true
            } else {
                false
            }
        }
    }

    private fun addMessageBubble(text: String, out: Boolean) {
        val bubble = TextView(context).apply {
            this.text = text
            textSize = 15f
            setTextColor(Theme.getColor(if (out) Theme.key_chat_messageTextOut else Theme.key_chat_messageTextIn))
            background = GradientDrawable().apply {
                cornerRadius = dp(14f).toFloat()
                setColor(Theme.getColor(if (out) Theme.key_chat_outBubble else Theme.key_chat_inBubble))
            }
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            maxWidth = (resources.displayMetrics.widthPixels * 0.62f).toInt()
        }
        val lp = LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(4f)
            gravity = if (out) Gravity.END else Gravity.START
        }
        messagesLayout.addView(bubble, lp)
    }

    private fun scrollToBottom() {
        messagesScroll.post { messagesScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun sendCurrentText() {
        val text = inputField.text.toString().trim()
        if (text.isEmpty()) return
        SendMessagesHelper.getInstance(head.account).sendMessage(SendMessagesHelper.SendMessageParams.of(text, head.dialogId))
        addMessageBubble(text, true)
        scrollToBottom()
        inputField.setText("")
    }

    private fun openInApp() {
        val intent = Intent(context, LaunchActivity::class.java).apply {
            action = "com.tmessages.openchat" + Math.random() + Int.MAX_VALUE
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("userId", head.dialogId)
            putExtra("currentAccount", head.account)
        }
        try {
            context.startActivity(intent)
        } catch (e: Throwable) {
            // entiny: background activity start blocked by the oem
        }
        onClose?.invoke()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_OUTSIDE) {
            if (!desu.inugram.InuConfig.CHAT_HEADS_OUTSIDE_CLOSE.value) return true
            onClose?.invoke()
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    fun showKeyboard() {
        inputField.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
    }

    private class CrossView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText)
            strokeWidth = dp(2f).toFloat()
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val pad = width * 0.30f
            canvas.drawLine(pad, pad, width - pad, height - pad, paint)
            canvas.drawLine(pad, height - pad, width - pad, pad, paint)
        }
    }
}
