package com.vidcap.screenrec

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/** فتح البريد أو واتساب بأمان على مختلف الواجهات (سامسونج/هواوي/أوبو وغيرها). */
object ContactLinks {
    const val EMAIL = "hamadacapoo@gmail.com"
    // 01552525709 بصيغة دولية (مصر +20)
    const val WHATSAPP = "201552525709"

    fun openEmail(ctx: Context): Boolean {
        val uri = Uri.parse("mailto:$EMAIL")
        val intents = listOf(
            Intent(Intent.ACTION_SENDTO, uri),
            Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")),
        )
        for (i in intents) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.resolveActivity(ctx.packageManager) != null) {
                try {
                    ctx.startActivity(i)
                    return true
                } catch (_: Exception) {}
            }
        }
        // احتياطي: فتح عميل البريد بالكامل
        return try {
            ctx.startActivity(
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_EMAIL)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun openWhatsApp(ctx: Context): Boolean {
        val text = "مرحبًا Hamada Capoo، لدي سؤال عن تطبيق مسجل الشاشة"
        val encoded = Uri.encode(text)
        val candidates = mutableListOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$WHATSAPP?text=$encoded")),
            Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?phone=$WHATSAPP&text=$encoded")),
        )
        // واتساب الأعمال أولًا إن وُجد
        candidates[1].setPackage("com.whatsapp.w4b")
        candidates.add(Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?phone=$WHATSAPP&text=$encoded")))
        for (i in candidates) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolvable = i.resolveActivity(ctx.packageManager) != null ||
                (i.`package` != null && isInstalled(ctx, i.`package`!!))
            if (!resolvable) continue
            try {
                ctx.startActivity(i)
                return true
            } catch (_: Exception) {}
        }
        // فتح الرابط في المتصفح كخطة أخيرة
        return try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$WHATSAPP"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isInstalled(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: Exception) {
        false
    }
}
