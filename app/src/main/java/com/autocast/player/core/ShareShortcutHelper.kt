package com.autocast.player.core

import android.content.Context
import android.content.Intent
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.autocast.player.R
import com.autocast.player.ui.ShareReceiverActivity

object ShareShortcutHelper {

    const val SHORTCUT_ID_CAR_CAST = "cast_to_car"
    const val SHARE_CATEGORY = "io.github.sametbsk.arccast.category.CAR_CAST_SHARE"

    fun publishShareShortcut(context: Context) {
        try {
            val intent = Intent(context, ShareReceiverActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
            }

            val shortcut = ShortcutInfoCompat.Builder(context, SHORTCUT_ID_CAR_CAST)
                .setShortLabel(context.getString(R.string.shortcut_short_label))
                .setLongLabel(context.getString(R.string.shortcut_long_label))
                .setLongLived(true)
                .setRank(0)
                .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                .setCategories(setOf(SHARE_CATEGORY))
                .setPerson(
                    Person.Builder()
                        .setName(context.getString(R.string.shortcut_person_name))
                        .setKey("car_display")
                        .build()
                )
                .setIntent(intent)
                .build()

            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        } catch (_: Exception) {
            // Shortcut quota or OEM restrictions should never crash app startup.
        }
    }

    fun reportShareUsed(context: Context) {
        try {
            ShortcutManagerCompat.reportShortcutUsed(context, SHORTCUT_ID_CAR_CAST)
        } catch (_: Exception) {
        }
    }
}
