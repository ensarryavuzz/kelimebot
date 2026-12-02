package com.example.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

class BotService : AccessibilityService() {

    private val TR = Locale("tr", "TR")
    private val dict = HashMap<String, MutableSet<String>>()
    private val h = Handler(Looper.getMainLooper())

    // Hız ayarları (ms). Oyun dokunuşları kaçırıyorsa artır.
    private val TAP_GAP = 40L      // iki dokunuş arası
    private val AFTER_TAP = 250L   // dokunuştan sonra ekranı tekrar okuma gecikmesi
    private val IDLE = 150L        // eşleşme bulunamazsa tekrar tarama aralığı

    override fun onServiceConnected() {
        resources.openRawResource(R.raw.words).bufferedReader().useLines { lines ->
            lines.forEach { l ->
                val p = l.split(" - ", limit = 2)
                if (p.size == 2) {
                    dict.getOrPut(p[0].trim().lowercase(Locale.ENGLISH)) { HashSet() }
                        .add(p[1].trim().lowercase(TR))
                }
            }
        }
        next(500)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun next(ms: Long) { h.postDelayed({ solve() }, ms) }

    private fun solve() {
        val root = rootInActiveWindow
        if (root == null || root.packageName == packageName) { next(IDLE); return }

        val w = resources.displayMetrics.widthPixels
        val left = ArrayList<Pair<String, Rect>>()
        val right = ArrayList<Pair<String, Rect>>()
        collect(root, w, left, right)

        val taps = ArrayList<Rect>()
        val used = HashSet<Int>()
        for ((en, rl) in left) {
            val meanings = dict[en.lowercase(Locale.ENGLISH)] ?: continue
            val i = right.indices.firstOrNull {
                it !in used && right[it].first.lowercase(TR) in meanings
            } ?: continue
            used.add(i)
            taps.add(rl)
            taps.add(right[i].second)
        }

        if (taps.isEmpty()) { next(IDLE); return }
        tap(taps)
    }

    private fun collect(
        n: AccessibilityNodeInfo?, w: Int,
        left: MutableList<Pair<String, Rect>>,
        right: MutableList<Pair<String, Rect>>
    ) {
        if (n == null) return
        val t = (n.text ?: n.contentDescription)?.toString()?.trim()
        if (!t.isNullOrEmpty() && n.isVisibleToUser) {
            val r = Rect()
            n.getBoundsInScreen(r)
            if (r.centerX() < w / 2) left.add(t to r) else right.add(t to r)
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), w, left, right)
    }

    // Tüm dokunuşlar tek harekette, sırayla gönderilir (en fazla 10 dokunuş = 5 çift)
    private fun tap(points: List<Rect>) {
        val b = GestureDescription.Builder()
        points.take(10).forEachIndexed { i, r ->
            val p = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            b.addStroke(GestureDescription.StrokeDescription(p, i * TAP_GAP, 20L))
        }
        val ok = dispatchGesture(b.build(), object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { next(AFTER_TAP) }
            override fun onCancelled(g: GestureDescription?) { next(IDLE) }
        }, null)
        if (!ok) next(IDLE)
    }
}
