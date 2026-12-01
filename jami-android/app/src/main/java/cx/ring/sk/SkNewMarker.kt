package cx.ring.sk

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import cx.ring.R
import cx.ring.adapters.ConversationAdapter
import cx.ring.utils.ColorPrefs

/**
 * A thin line with the word “New” above the first message that arrived while the conversation
 * was not on screen, in the colour of the unread border of the conversation list
 * (白い熊, 2026-12-01). [isMarked] says whether a message id carries the line.
 */
class SkNewMarker(private val isMarked: (String) -> Boolean) : RecyclerView.ItemDecoration() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun marked(parent: RecyclerView, child: View): Boolean {
        val position = parent.getChildAdapterPosition(child)
        if (position == RecyclerView.NO_POSITION) return false
        val id = (parent.adapter as? ConversationAdapter)
            ?.getMessageFromPosition(position)?.messageId ?: return false
        return isMarked(id)
    }

    private fun height(parent: RecyclerView): Int =
        (HEIGHT_DP * parent.resources.displayMetrics.density).toInt()

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        if (marked(parent, view)) outRect.top = height(parent)
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val metrics = parent.resources.displayMetrics
        val density = metrics.density
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (!marked(parent, child)) continue
            val label = parent.context.getString(R.string.sk_conv_new_marker)
            paint.color = ColorPrefs.getColor(parent.context, ColorPrefs.UNREAD_BORDER)
            paint.textSize = TEXT_SP * density * parent.resources.configuration.fontScale
            paint.textAlign = Paint.Align.CENTER
            val y = child.top + child.translationY - height(parent) / 2f
            val left = parent.paddingLeft + 16 * density
            val right = parent.width - parent.paddingRight - 16 * density
            val centre = (left + right) / 2f
            val gap = paint.measureText(label) / 2f + 8 * density
            val thickness = density.coerceAtLeast(1f)
            c.drawRect(left, y - thickness / 2, centre - gap, y + thickness / 2, paint)
            c.drawRect(centre + gap, y - thickness / 2, right, y + thickness / 2, paint)
            c.drawText(label, centre, y - (paint.ascent() + paint.descent()) / 2f, paint)
        }
    }

    companion object {
        private const val HEIGHT_DP = 28
        private const val TEXT_SP = 12
    }
}
