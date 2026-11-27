package com.eink.screensaver

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

class AlbumCoverView(context: Context, attrs: AttributeSet) : AppCompatImageView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val halfScreen = resources.displayMetrics.widthPixels / 2
        val side = minOf(resolveSize(halfScreen, widthMeasureSpec), resolveSize(halfScreen, heightMeasureSpec))
        setMeasuredDimension(side, side)
    }
}
