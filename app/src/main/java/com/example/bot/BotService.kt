package com.example.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.Locale

class BotService : AccessibilityService() {

    private val TR = Locale("tr", "TR")
    private val dict = HashMap<String, MutableSet<String>>()
    private val h = Handler(Looper.getMainLooper())

    // Hız ayarları (ms). Oyun dokunuşları kaçırıyorsa artır.
    private val TAP_GAP = 350L      // bir çiftin iki dokunuşu arası
    private val AFTER_TAP = 1000L   // dokunuştan sonra ekranı tekrar okuma gecikmesi
    private val IDLE = 600L         // eşleşme bulunamazsa tekrar tarama aralığı
    private val MAX_PAIRS = 1       // her taramada kaç çift (1 = en güvenli)

    private var lastToast = 0L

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
        say("Kelime Bot hazır: ${dict.size} kelime yüklendi", true)
        next(500)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun next(ms: Long) { h.postDelayed({ solve() }, ms) }

    // Teşhis mesajı: en fazla 3 saniyede bir gösterilir
    private fun say(msg: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force || now - lastToast > 3000) {
            lastToast = now
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun solve() {
        val root = rootInActiveWindow
        if (root == null) { say("Ekran okunamadı (root yok)"); next(IDLE); return }
        if (root.packageName == packageName) { next(IDLE); return }

        val items = ArrayList<Pair<String, Rect>>()
        collect(root, items)

        val taps = ArrayList<Rect>()
        val used = HashSet<Int>()
        for (i in items.indices) {
            if (i in used) continue
            val meanings = dict[items[i].first.lowercase(Locale.ENGLISH)] ?: continue
            val j = items.indices.firstOrNull {
                it != i && it !in used && items[it].first.lowercase(TR) in meanings
            } ?: continue
            used.add(i); used.add(j)
            taps.add(items[i].second)
            taps.add(items[j].second)
        }

        say("Okunan yazı: ${items.size}, eşleşen çift: ${taps.size / 2}")
        while (taps.size > MAX_PAIRS * 2) taps.removeAt(taps.size - 1)

        if (taps.isEmpty()) { next(IDLE); return }
        tap(taps)
    }

    private fun collect(n: AccessibilityNodeInfo?, out: MutableList<Pair<String, Rect>>) {
        if (n == null) return
        val t = (n.text ?: n.contentDescription)?.toString()?.trim()
        if (!t.isNullOrEmpty() && n.isEnabled) {
            val r = Rect()
            n.getBoundsInScreen(r)
            val dup = out.any { it.first == t && it.second == r }
            if (!dup && r.width() > 0 && r.height() > 0) out.add(t to r)
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), out)
    }

    // Tüm dokunuşlar tek harekette, sırayla gönderilir (en fazla 10 dokunuş = 5 çift)
    private fun tap(points: List<Rect>) {
        val b = GestureDescription.Builder()
        points.take(MAX_PAIRS * 2).forEachIndexed { i, r ->
            val p = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            b.addStroke(GestureDescription.StrokeDescription(p, i * TAP_GAP, 30L))
        }
        val ok = dispatchGesture(b.build(), object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { next(AFTER_TAP) }
            override fun onCancelled(g: GestureDescription?) { next(IDLE) }
        }, null)
        if (!ok) next(IDLE)
    }
}
