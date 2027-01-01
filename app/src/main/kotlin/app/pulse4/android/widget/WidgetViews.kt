package app.pulse4.android.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.LayoutRes
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import app.pulse4.android.R
import app.pulse4.android.notify.openScreenIntent
import app.pulse4.ui.TextFit

/** Podoba widgetu podle místa, které mu plocha dala (v dp). Písmo se do části vždy zmenší, text se neuřízne. */
internal enum class WidgetForm(val width: Int, val height: Int, @param:LayoutRes val layout: Int, val titles: Boolean, val details: Int) {
    /** Sem se vejde jen jedna zpráva, a to ta, podle které jde něco udělat: trénink. */
    TINY(0, 0, R.layout.widget_stacked, titles = false, details = 0),
    STRIP(250, 40, R.layout.widget_side, titles = true, details = 0),
    NARROW(110, 100, R.layout.widget_stacked, titles = true, details = 0),
    WIDE(250, 100, R.layout.widget_side, titles = true, details = 1),
    NARROW_TALL(110, 200, R.layout.widget_stacked, titles = true, details = 1),
    TALL(250, 180, R.layout.widget_stacked, titles = true, details = 2);

    companion object {
        /** Největší podoba, která se do místa vejde. */
        fun of(width: Int, height: Int): WidgetForm = entries.last { it.width <= width && it.height <= height }
    }
}

internal object WidgetViews {
    private const val TITLE_SIZE = 0.8f
    private const val DETAIL_SIZE = 0.88f
    private val DETAIL = Color(0xFFCBD5E1)

    /** Od Androidu 12 dostane plocha všechny podoby a přepíná je sama, starší jen dvě: na výšku a na šířku. */
    fun of(context: Context, sections: List<WidgetSection>, options: Bundle): RemoteViews {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return RemoteViews(WidgetForm.entries.associate { SizeF(it.width.toFloat(), it.height.toFloat()) to build(context, sections, it) })
        }
        fun form(width: String, height: String) = build(context, sections, WidgetForm.of(options.getInt(width), options.getInt(height)))
        return RemoteViews(
            form(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT),
            form(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT),
        )
    }

    fun build(context: Context, all: List<WidgetSection>, form: WidgetForm): RemoteViews {
        val sections = if (form == WidgetForm.TINY) all.takeLast(1) else all
        // Jediná část má celé místo pro sebe, takže unese i podrobnost navíc.
        val single = sections.size == 1
        val views = RemoteViews(context.packageName, if (single) R.layout.widget_stacked else form.layout)
        return views.apply { fill(context, sections, form.titles, if (single && form.titles) form.details + 1 else form.details) }
    }

    private fun RemoteViews.fill(context: Context, sections: List<WidgetSection>, titles: Boolean, details: Int) {
        listOf(R.id.widget_first, R.id.widget_second).forEachIndexed { i, id ->
            val section = sections.getOrNull(i)
            setViewVisibility(id, if (section == null) View.GONE else View.VISIBLE)
            if (section != null) {
                setTextViewText(id, text(section, titles, details))
                setOnClickPendingIntent(id, openScreenIntent(context, section.route))
            }
        }
        setViewVisibility(R.id.widget_line, if (sections.size > 1) View.VISIBLE else View.GONE)
    }

    private fun text(s: WidgetSection, title: Boolean, details: Int): CharSequence = SpannableStringBuilder().apply {
        if (title) line(s.title, s.accent, TITLE_SIZE, bold = true)
        line(s.headline, if (title) Color.White else s.accent, 1f, bold = true)
        s.details.take(details).forEach { line(it, DETAIL, DETAIL_SIZE, bold = false) }
    }

    private fun SpannableStringBuilder.line(text: String, color: Color, size: Float, bold: Boolean) {
        if (isNotEmpty()) append('\n')
        val from = length
        append(TextFit.keepTogether(text))
        listOfNotNull(ForegroundColorSpan(color.toArgb()), RelativeSizeSpan(size), if (bold) StyleSpan(Typeface.BOLD) else null)
            .forEach { setSpan(it, from, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
    }
}
