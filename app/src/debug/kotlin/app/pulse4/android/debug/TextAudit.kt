package app.pulse4.android.debug

import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.MainActivity
import app.pulse4.android.ui.navRequestFlow
import app.pulse4.domain.AppLanguage
import app.pulse4.domain.MetricType
import app.pulse4.ui.SettingsPage
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Projde obrazovky běžící aplikace a zapíše každý text, který je uříznutý, zkrácený třemi tečkami, rozdělený uprostřed
 * slova, data nebo hodnoty, nebo zúžený do sloupečku. Čte rozložení textů přímo z Compose, takže vidí i stránky, které
 * blokují snímky obrazovky. V anglické verzi hlásí i texty, které zůstaly česky. Velikost displeje, písma a jazyk mění `tools/text-audit/run.sh`.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class TextAudit(private val context: Context, private val sl: ServiceLocator, label: String, private val deep: Boolean) {
    private val out = File(context.filesDir, "text-audit").apply { mkdirs() }.resolve("$label.txt")
    private val seen = HashSet<String>()
    private val measured = HashSet<String>()

    suspend fun run(only: Regex?) = withContext(Dispatchers.Main) {
        out.writeText("")
        for (route in withContext(Dispatchers.IO) { routes() }.filter { only == null || only.containsMatchIn(it) }) {
            runCatching {
                open(route)
                expandAll()
                val texts = sweep(route)
                // Obrazovka bez jediného textu znamená, že aplikace není vidět, ne že je v pořádku.
                check(texts.isNotEmpty()) { "na obrazovce není žádný text" }
                write("SCREEN", route, "${texts.size} textů")
                if (deep) clickThrough(route)
                // Zpět z Dnes by aplikaci zavřelo.
                if (route != "today") back()
            }.onFailure { write("ERROR", route, it.toString()) }
        }
        write("DONE", "", "")
    }

    private fun routes(): List<String> {
        val measured = MetricType.entries.filter { sl.db.observations().countForType(it.name) > 0 }
        val activities = sl.db.activities().since(0)
        val perSport = activities.distinctBy { it.sport }.map { "activity/${it.id}" }
        return listOf("today", "metrics", "activities", "training", "groups", "sharing_overview", "guardian_requests", "morning_hrv", "resting_measurements", "breathing") +
            SettingsPage.entries.map { it.route } + measured.map { "today_metric/${it.name}" } + measured.map { "metrics/${it.name}" } +
            perSport + listOfNotNull(activities.take(2).takeIf { it.size == 2 }?.let { "compare/${it[0].id},${it[1].id}" })
    }

    private suspend fun open(route: String) {
        // Tlačítko mohlo otevřít jinou aplikaci nebo tuhle zavřít.
        if (roots().isEmpty()) {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            delay(RESTART_MS)
        }
        navRequestFlow.value = route
        delay(OPEN_MS)
        settle()
    }

    // ── Procházení ──

    private suspend fun settle() {
        var last: List<String>? = null
        var same = 0
        repeat(SETTLE_TRIES) {
            delay(SETTLE_MS)
            val now = nodes().mapNotNull { textOf(it) }
            same = if (now == last) same + 1 else 0
            // Samotná spodní lišta je obrazovka, která se ještě načítá.
            // Právě otevřené okno má texty ještě s nulovou šířkou.
            val laidOut = nodes().none { textOf(it) != null && it.size.width == 0 }
            if (same >= 2 && laidOut && now.size > BOTTOM_BAR_TEXTS && now.none { LOADING.containsMatchIn(it) }) return
            last = now
        }
    }

    /** Přečte všechno, co jde na obrazovku dorolovat, a vrátí texty, které na ní byly. */
    private suspend fun sweep(where: String): Set<String> {
        val texts = LinkedHashSet<String>()
        check(where, texts)
        for (vertical in listOf(false, true)) {
            var steps = 0
            while (steps++ < MAX_SCROLLS && scrollOnce(vertical)) {
                delay(SCROLL_MS)
                check(where, texts)
            }
        }
        return texts
    }

    private fun scrollOnce(vertical: Boolean): Boolean {
        val key = if (vertical) SemanticsProperties.VerticalScrollAxisRange else SemanticsProperties.HorizontalScrollAxisRange
        var moved = false
        nodes().forEach { node ->
            val range = node.config.getOrNull(key) ?: return@forEach
            if (range.value() >= range.maxValue()) return@forEach
            val by = (if (vertical) node.size.height else node.size.width) * SCROLL_PART
            node.config.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(if (vertical) 0f else by, if (vertical) by else 0f)
            moved = true
        }
        return moved
    }

    private suspend fun expandAll() {
        val done = HashSet<String>()
        repeat(MAX_EXPANDS) {
            val next = clickable().firstOrNull { (_, label) -> EXPAND.containsMatchIn(label) && done.add(label) } ?: return
            click(next.first)
            settle()
        }
    }

    /** Klepne na každé tlačítko jednou a zkontroluje dialog nebo obrazovku, kterou otevře. */
    private suspend fun clickThrough(route: String) {
        val done = HashSet<String>()
        var scrolled = 0
        while (scrolled <= MAX_SCROLLS) {
            val next = clickable().firstOrNull { (_, label) -> label.isNotBlank() && !SKIP.containsMatchIn(label) && done.add(label) }
            if (next == null) {
                if (!scrollOnce(vertical = true)) return
                scrolled++
                delay(SCROLL_MS)
                continue
            }
            val windows = roots().size
            val before = nodes().mapNotNull { textOf(it) }.toSet()
            click(next.first)
            settle()
            val after = nodes().mapNotNull { textOf(it) }.toSet()
            if (roots().size > windows) {
                write("DIALOG", route, next.second.take(LABEL))
                sweep("$route > ${next.second.take(LABEL)}")
                while (roots().size > windows) {
                    val count = roots().size
                    back()
                    if (roots().size >= count) break
                }
            } else if (after.count { it !in before } > after.size / 2) {
                sweep("$route > ${next.second.take(LABEL)}")
                // Ne zpět: u změny uvnitř obrazovky by to zavřelo aplikaci.
                open("today")
                open(route)
                expandAll()
                repeat(scrolled) { scrollOnce(vertical = true); delay(SCROLL_MS) }
            }
        }
    }

    private suspend fun back() {
        val top = roots().lastOrNull() ?: return
        top.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        top.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        settle()
    }

    // ── Kontrola textu ──

    private fun check(where: String, texts: MutableSet<String>) {
        nodes().forEach { node ->
            val text = textOf(node) ?: return@forEach
            texts += text
            if (AppLanguage.english && CZECH.containsMatchIn(text)) finding("CZECH", where, text)
            if (!measured.add("$where ${node.id} ${node.size} $text")) return@forEach
            val layout = ArrayList<TextLayoutResult>().also { node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(it) }.firstOrNull()
                ?: return@forEach
            if (layout.layoutInput.text.text != text) return@forEach
            val ends = (0 until layout.lineCount).map { layout.getLineEnd(it) }
            if (layout.isLineEllipsized(layout.lineCount - 1)) finding("ELLIPSIS", where, text)
            else if (overflows(layout, node)) finding("CUT", where, text)
            val broken = TextBreaks.find(text, ends)
            if (broken.isNotEmpty()) {
                val lines = (listOf(0) + ends).zipWithNext { from, to -> text.substring(from, minOf(to, text.length)) }.joinToString("|")
                broken.forEach { finding(it.name, where, lines) }
            }
            if (clippedSideways(node)) finding("CLIPPED", where, "$text (vidět ${node.boundsInRoot.width.toInt()} z ${node.size.width} px)")
        }
    }

    /** `hasVisualOverflow` tu nejde použít: dodatečně vyžádané rozložení má šířku omezení, ne šířku textu. */
    private fun overflows(layout: TextLayoutResult, node: SemanticsNode): Boolean {
        val widest = (0 until layout.lineCount).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        return layout.multiParagraph.didExceedMaxLines || widest > node.size.width + CLIP_TOLERANCE_PX ||
            layout.getLineBottom(layout.lineCount - 1) > node.size.height + CLIP_TOLERANCE_PX
    }

    /** Text přesahuje z rodiče do strany, a nejde o řádek, který se dá do strany posunout. */
    private fun clippedSideways(node: SemanticsNode): Boolean {
        val visible = node.boundsInRoot
        if (visible.isEmpty || abs(visible.width - node.size.width) <= CLIP_TOLERANCE_PX) return false
        return generateSequence(node.parent) { it.parent }.none { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
    }

    private fun finding(kind: String, where: String, text: String) {
        if (seen.add("$kind$where$text")) write(kind, where, text)
    }

    private fun write(kind: String, where: String, text: String) = out.appendText("$kind\t$where\t${text.replace('\n', '⏎')}\n")

    // ── Přístup ke stromu Compose ──

    private fun roots(): List<View> = WindowInspector.getGlobalWindowViews().filter { it.isShown && compose(it) != null }

    private fun compose(view: View): RootForTest? = view as? RootForTest
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { compose(group.getChildAt(it)) } }

    /** Uzly horního okna; pod otevřeným dialogem se obrazovka znovu nekontroluje. */
    private fun nodes(): List<SemanticsNode> {
        val root = roots().lastOrNull()?.let { compose(it) }?.semanticsOwner?.unmergedRootSemanticsNode ?: return emptyList()
        return ArrayList<SemanticsNode>().also { collect(root, it) }
    }

    private fun collect(node: SemanticsNode, into: MutableList<SemanticsNode>) {
        into += node
        node.children.forEach { collect(it, into) }
    }

    private fun textOf(node: SemanticsNode): String? =
        node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.takeIf { it.isNotBlank() }

    private fun clickable(): List<Pair<SemanticsNode, String>> = nodes()
        .filter { it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.Disabled) && !it.boundsInRoot.isEmpty }
        .map { node ->
            val inside = ArrayList<SemanticsNode>().also { collect(node, it) }
            node to inside.flatMap { listOfNotNull(textOf(it)) + it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.joinToString(" ")
        }

    private fun click(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    }

    private companion object {
        const val OPEN_MS = 600L
        const val RESTART_MS = 8_000L
        const val SETTLE_MS = 250L
        const val BOTTOM_BAR_TEXTS = 8
        const val SETTLE_TRIES = 24
        const val SCROLL_MS = 250L
        const val SCROLL_PART = 0.7f
        const val MAX_SCROLLS = 40
        const val MAX_EXPANDS = 12
        const val LABEL = 40
        const val CLIP_TOLERANCE_PX = 2f
        val CZECH = Regex("[ěščřžýáíéúůťďňĚŠČŘŽÝÁÍÉÚŮŤĎŇ]")
        val LOADING = Regex("^(Načít|Loading)")
        val EXPAND = Regex("▼|\\b(Zobrazit|Show)$")

        /** Spodní lišta, šipka zpět a tlačítka, která otevírají jinou aplikaci nebo systémové okno. */
        val SKIP = Regex(
            "^(Dnes|Metriky|Aktivity|Tréninky|Kruhy|Nastavení|Today|Metrics|Activities|Training|Circles|Settings)( \\1)?$|Zpět|Back|" +
                "▲|©|Google Play|účtů v telefonu|accounts on|Zásady|Privacy policy|nastavení aplikace|app settings|Otevřít Garmin|Portal|" +
                "QR|CSV|FIT|ZIP|Povolit|Allow|Soubor|file|Demo|Smazat všechna|Delete all",
        )
    }
}
