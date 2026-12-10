package com.rescuesos

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ScrollView(context, attrs, defStyleAttr) {

    private val maxHeightPx: Int

    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.MaxHeightScrollView)
        maxHeightPx = typed.getDimensionPixelSize(
            R.styleable.MaxHeightScrollView_android_maxHeight,
            Int.MAX_VALUE
        )
        typed.recycle()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val heightSpec = if (maxHeightPx < Int.MAX_VALUE) {
            MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, heightSpec)
    }
}
