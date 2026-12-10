package desu.inugram.helpers.privatenet

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import org.telegram.messenger.AndroidUtilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import java.io.ByteArrayOutputStream

/** Settings entries for stickers on the private network: import a Telegram pack by link, and make a pack from images. */
object PnStickerUi {
    const val REQ_PICK = 7731
    private var pendingTitle = ""
    private var pendingShort = ""
    private var dlg: AlertDialog? = null

    private fun ar() = java.util.Locale.getDefault().language == "ar"
    private fun t(en: String, a: String) = if (ar()) a else en
    /** Make stock re-ask for the installed sticker sets, so a new pack shows in the list and the panel at once. */
    fun reloadStock() {
        AndroidUtilities.runOnUIThread {
            try {
                val slot = PnVirtualAccount.virtualSlot().let { if (it >= 0) it else org.telegram.messenger.UserConfig.selectedAccount }
                val mdc = org.telegram.messenger.MediaDataController.getInstance(slot)
                mdc.loadStickers(org.telegram.messenger.MediaDataController.TYPE_IMAGE, false, true)
            } catch (_: Throwable) { }
        }
    }

    fun importTitle() = t("Import sticker pack by link", "استيراد حزمة ملصقات بالرابط")
    fun emojiTitle() = t("Transfer custom emoji", "نقل ايموجيات مميزة")
    fun createTitle() = t("Create sticker pack", "إنشاء حزمة ملصقات")

    private fun field(ctx: Context, hint: String): EditText {
        val e = EditText(ctx)
        e.hint = hint
        e.setSingleLine(true)
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        e.textSize = 16f
        e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
        e.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint))
        e.background = Theme.createEditTextDrawable(ctx, true)
        e.gravity = if (ar()) Gravity.RIGHT else Gravity.LEFT
        return e
    }

    private fun toast(msg: String) = AndroidUtilities.runOnUIThread {
        try { Toast.makeText(AndroidUtilities.findActivity(null as Context?) ?: org.telegram.messenger.ApplicationLoader.applicationContext, msg, Toast.LENGTH_LONG).show() } catch (_: Throwable) { }
    }

    fun showImport(ctx: Context) {
        val e = field(ctx, "t.me/addstickers/...")
        val box = LinearLayout(ctx)
        box.setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
        box.addView(e, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48f)))
        val d = AlertDialog.Builder(ctx)
            .setTitle(importTitle())
            .setMessage(t("Paste a t.me/addstickers link. The pack is copied to this server and added to your stickers.", "الصق رابط t.me/addstickers. تُنسخ الحزمة إلى هذا الخادم وتُضاف إلى ملصقاتك."))
            .setView(box)
            .setPositiveButton(t("Import", "استيراد"), null)
            .setNegativeButton(t("Close", "إغلاق"), null)
            .create()
        d.show()
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val link = e.text.toString().trim()
            if (link.isEmpty()) return@setOnClickListener
            d.setMessage(t("Importing... this can take a minute for big packs.", "جارٍ الاستيراد... قد يستغرق دقيقة للحزم الكبيرة."))
            PnStickers.importFrom(link) { pack ->
                AndroidUtilities.runOnUIThread {
                    if (pack != null) {
                        PnClient.requestWhenReady("sticker.install", mapOf("pack" to pack.get("id").asLong.toString())) { _ ->
                            reloadStock(); AndroidUtilities.runOnUIThread { d.setMessage(t("Done: ", "تم: ") + (pack.get("title")?.asString ?: "")) }
                        }
                    } else d.setMessage(t("Could not import this pack.", "تعذّر استيراد هذه الحزمة."))
                }
            }
        }
    }

    /** Settings row "Transfer custom emoji": paste a t.me/addemoji link; the server copies the pack (free for everyone on this server) and installs it for the user. */
    fun showEmojiImport(ctx: Context) {
        val e = field(ctx, "t.me/addemoji/...")
        val box = LinearLayout(ctx)
        box.setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
        box.addView(e, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48f)))
        val d = AlertDialog.Builder(ctx)
            .setTitle(emojiTitle())
            .setMessage(t("Paste a t.me/addemoji link. The emoji pack is copied to this server and added to your emoji, free for everyone here. Up to 200 emoji per pack. Make sure you may copy the pack.", "الصق رابط t.me/addemoji. تُنسخ حزمة الايموجي إلى هذا الخادم وتُضاف إلى ايموجياتك، ومجانية للجميع هنا. حتى 200 ايموجي للحزمة. تأكد أنك مخوّل بنسخ الحزمة."))
            .setView(box)
            .setPositiveButton(t("Transfer", "نقل"), null)
            .setNegativeButton(t("Close", "إغلاق"), null)
            .create()
        d.show()
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val link = e.text.toString().trim()
            if (link.isEmpty()) return@setOnClickListener
            d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = false
            d.setMessage(t("Copying... this can take a minute for big packs.", "جارٍ النسخ... قد يستغرق دقيقة للحزم الكبيرة."))
            PnStickers.importFrom(link) { pack ->
                AndroidUtilities.runOnUIThread {
                    if (!d.isShowing) return@runOnUIThread
                    d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).isEnabled = true
                    if (pack == null) {
                        d.setMessage(t("Could not copy this pack. Check the link and try again.", "تعذّر نسخ هذه الحزمة. تحقق من الرابط وحاول مجددًا."))
                        return@runOnUIThread
                    }
                    val n = pack.get("count")?.asInt ?: 0
                    val name = pack.get("title")?.asString.orEmpty()
                    if (pack.get("emoji")?.asBoolean == true) {
                        reloadEmoji()
                        d.setMessage(t("Added to your emoji: ", "أُضيفت إلى رموزك التعبيرية: ") + "$name ($n)")
                    } else {
                        reloadStock()
                        d.setMessage(t("This is a sticker pack. It was added to your stickers: ", "هذه حزمة ملصقات. أُضيفت إلى ملصقاتك: ") + name)
                    }
                }
            }
        }
    }

    fun reloadEmoji() {
        AndroidUtilities.runOnUIThread {
            try {
                val slot = PnVirtualAccount.virtualSlot().let { if (it >= 0) it else org.telegram.messenger.UserConfig.selectedAccount }
                org.telegram.messenger.MediaDataController.getInstance(slot).loadStickers(org.telegram.messenger.MediaDataController.TYPE_EMOJIPACKS, false, true)
            } catch (_: Throwable) { }
        }
    }

    fun showCreate(ctx: Context, startPicker: (Intent) -> Unit) {
        val title = field(ctx, t("Pack title", "اسم الحزمة"))
        val short = field(ctx, t("Short link name (letters, digits, _)", "اسم الرابط (حروف وأرقام و _)"))
        val box = LinearLayout(ctx)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(AndroidUtilities.dp(24f), 0, AndroidUtilities.dp(24f), 0)
        box.addView(title, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48f)))
        box.addView(short, LinearLayout.LayoutParams(-1, AndroidUtilities.dp(48f)))
        val d = AlertDialog.Builder(ctx)
            .setTitle(createTitle())
            .setMessage(t("Pick the images. Each becomes a 512 px sticker, and the pack is published.", "اختر الصور. تصبح كل صورة ملصقًا بحجم 512 بكسل وتُنشر الحزمة."))
            .setView(box)
            .setPositiveButton(t("Choose images", "اختيار الصور"), null)
            .setNegativeButton(t("Close", "إغلاق"), null)
            .create()
        d.show()
        dlg = d
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val ti = title.text.toString().trim()
            var sh = short.text.toString().trim()
            if (sh.isEmpty()) sh = "pack" + (System.currentTimeMillis() % 100000000)
            if (ti.isEmpty() || !Regex("[A-Za-z0-9_]{3,32}").matches(sh)) {
                d.setMessage(t("Enter a title and a short name of 3 to 32 letters, digits or _.", "أدخل اسمًا واسم رابط من 3 إلى 32 حرفًا أو رقمًا أو _."))
                return@setOnClickListener
            }
            pendingTitle = ti; pendingShort = sh
            val i = Intent(Intent.ACTION_GET_CONTENT)
            i.type = "image/*"
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            startPicker(i)
        }
    }

    private fun toSticker(ctx: Context, uri: Uri): ByteArray? {
        val src = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return null
        val sc = 512f / maxOf(src.width, src.height)
        val w = maxOf(1, (src.width * sc).toInt()); val h = maxOf(1, (src.height * sc).toInt())
        val out = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        c.drawBitmap(scaled, (512 - w) / 2f, (512 - h) / 2f, null)
        val bo = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.PNG, 100, bo)
        return bo.toByteArray()
    }

    fun onPicked(ctx: Context, requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_PICK || resultCode != Activity.RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) else data.data?.let { uris.add(it) }
        if (uris.isEmpty()) return
        val d = dlg
        val title = pendingTitle; val short = pendingShort
        fun say(m: String) = AndroidUtilities.runOnUIThread { try { d?.setMessage(m) } catch (_: Throwable) { } }
        say(t("Creating pack...", "جارٍ إنشاء الحزمة..."))
        Thread {
            run {
                val lock = java.util.concurrent.CountDownLatch(1)
                var pack: com.google.gson.JsonObject? = null
                PnClient.requestWhenReady("sticker.create_pack", mapOf("title" to title, "short" to short, "publish" to true)) { r ->
                    if (PnClient.ok(r)) pack = r.getAsJsonObject("pack") else say(t("Could not create: ", "تعذّر الإنشاء: ") + (r.getAsJsonObject("error")?.get("code")?.asString ?: ""))
                    lock.countDown()
                }
                lock.await(30, java.util.concurrent.TimeUnit.SECONDS)
                val p = pack ?: return@run
                val pid = p.get("id").asLong.toString()
                var n = 0
                for ((i, u) in uris.withIndex()) {
                    say(t("Uploading ", "رفع ") + (i + 1) + "/" + uris.size)
                    val bytes = try { toSticker(ctx, u) } catch (_: Throwable) { null } ?: continue
                    val mid = PnMedia.uploadSticker(bytes, "image/png", 512, 512) ?: continue
                    val l2 = java.util.concurrent.CountDownLatch(1)
                    PnClient.requestWhenReady("sticker.add", mapOf("pack" to pid, "media_id" to mid, "emoji" to "\uD83D\uDE00")) { r -> if (PnClient.ok(r)) n++; l2.countDown() }
                    l2.await(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                reloadStock()
                say(t("Done: ", "تم: ") + title + " (" + n + "/" + uris.size + ")")
            }
        }.start()
    }
}
