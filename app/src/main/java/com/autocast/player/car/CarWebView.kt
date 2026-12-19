package com.autocast.player.car

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * WebView tailored for rendering onto a VirtualDisplay/Presentation attached to Android Auto.
 * Keeps window visibility reported as VISIBLE so Chromium does not pause video frames when
 * the phone screen is locked or turned off.
 */
class CarWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    var keepAliveWhenScreenOff: Boolean = true

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepAliveWhenScreenOff) {
            super.onWindowVisibilityChanged(View.VISIBLE)
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }
}
