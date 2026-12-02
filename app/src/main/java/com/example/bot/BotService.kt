package com.example.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.Locale

class BotService : AccessibilityService() {

    // ---------------- AYARLAR (ms) ----------------
    private val TARGET_PKG: String? = "com.duolingo" // null yaparsan her uygulamada çalışır
    private val TAP_GAP = 60L        // bir dokunuştan diğerine
    private val TAP_DUR = 30L        // dokunuş süresi
    private val POLL = 40L           // ekranın oturmasını beklerken tarama aralığı
    private val IDLE = 150L          // yapılacak iş yokken tarama aralığı
    private val SETTLE_MAX = 700L    // dokunuş sonrası kelimelerin gitmesi için en çok bekleme
    private val BTN_WAIT = 600L      // buton tıklaması sonrası bekleme
    private val GUESS_AFTER = 1200L  // gerçekten belirsiz çift için tahmin süresi
    private val WATCHDOG = 3000L     // jest geri dönmezse döngüyü canlandır
    private val MAX_PAIRS = 5
    private val DEBUG_TOAST = true
    // -----------------------------------------------

    private class Item(val text: String, val key: String, val rect: Rect, val col: Int)
    private class Resolution(val pairs: List<Pair<Int, Int>>, val guess: Pair<Int, Int>?)

    private val TR = Locale("tr", "TR")
    private val rel = HashMap<String, MutableSet<String>>() // iki yönlü sözlük
    private val h = Handler(Looper.getMainLooper())
    private val tick = Runnable { solve() }

    private var prevSig: String? = null
    private var pending: List<Item>? = null
    private var pendingKeys: List<String> = emptyList()
    private var tapAt = 0L
    private var ambSince = 0L
    private val tries = HashMap<String, Int>()
    private var lastToast = 0L

    override fun onServiceConnected() {
        if (rel.isEmpty()) {
            resources.openRawResource(R.raw.words).bufferedReader().useLines { lines ->
                lines.forEach { l ->
                    val p = l.split(" - ", limit = 2)
                    if (p.size == 2) {
                        val a = fold(p[0])
                        val b = fold(p[1])
                        if (a.isNotEmpty() && b.isNotEmpty()) {
                            rel.getOrPut(a) { HashSet() }.add(b)
                            rel.getOrPut(b) { HashSet() }.add(a)
                        }
                    }
                }
            }
        }
        say("Kelime Bot hazır: ${rel.size} kelime yüklendi", true)
        next(500)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // Tek bir zamanlayıcı: aynı anda iki döngü çalışamaz (çift dokunuşu önler)
    private fun next(ms: Long) {
        h.removeCallbacks(tick)
        h.postDelayed(tick, ms)
    }

    private fun say(msg: String, force: Boolean = false) {
        if (!DEBUG_TOAST && !force) return
        val now = SystemClock.uptimeMillis()
        if (force || now - lastToast > 3000) {
            lastToast = now
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // i/ı/İ/I farkını ortadan kaldırıp küçük harfe çevirir, kenardaki rakam/noktalamayı atar
    private fun fold(s: String): String =
        s.replace('İ', 'i').replace('I', 'i').replace('ı', 'i')
            .lowercase(Locale.ROOT)
            .trim { !it.isLetter() }
            .replace(Regex("\\s+"), " ")

    private fun isButtonText(t: String): Boolean =
        t == "devam et" || t.endsWith("düzeye devam et") || t.startsWith("başlat")

    private fun pk(a: Item, b: Item) =
        "${a.key}|${b.key}|${a.rect.flattenToString()}|${b.rect.flattenToString()}"

    private fun solve() {
        try {
            solveInner()
        } catch (e: Exception) {
            Log.e("KelimeBot", "solve hatası", e)
            pending = null
            next(IDLE)
        }
    }

    private fun solveInner() {
        val now = SystemClock.uptimeMillis()
        val root = rootInActiveWindow
        if (root == null) { next(IDLE); return }
        val pkg = root.packageName?.toString()
        if (pkg == packageName || (TARGET_PKG != null && pkg != TARGET_PKG)) { next(400); return }

        val rootRect = Rect()
        root.getBoundsInScreen(rootRect)
        val items = ArrayList<Item>()
        val btns = ArrayList<Rect>()
        collect(root, items, btns, rootRect)

        val known = items.count { rel.containsKey(it.key) }

        // 1) Ekranda oyun yokken buton varsa hemen tıkla
        if (btns.isNotEmpty() && known < 2) { pressButton(btns[0]); return }

        if (known == 0) { next(IDLE); return }

        // 2) Dokunuş sonrası: tıklanan kelimeler ekrandan gidene kadar bekle
        val sig = items.filter { rel.containsKey(it.key) }
            .map { "${it.key}@${it.rect.left},${it.rect.top},${it.rect.right},${it.rect.bottom}" }
            .sorted().joinToString("|")

        val p = pending
        if (p != null) {
            val gone = p.all { t -> items.none { it.key == t.key && Rect.intersects(it.rect, t.rect) } }
            if (!gone && now - tapAt < SETTLE_MAX) { prevSig = sig; next(POLL); return }
            if (gone) pendingKeys.forEach { tries.remove(it) }
            pending = null
        }

        // 3) Ekran oturmuş mu? (animasyon sırasında asla dokunma)
        if (sig != prevSig) { prevSig = sig; ambSince = 0; next(POLL); return }

        // 4) Eşleştir
        val res = resolve(items)
        var pairs = res.pairs.filter { (a, b) -> (tries[pk(items[a], items[b])] ?: 0) < 2 }

        if (pairs.isEmpty() && res.guess != null) {
            if (ambSince == 0L) ambSince = now
            if (now - ambSince >= GUESS_AFTER) { pairs = listOf(res.guess); ambSince = 0 }
        }

        if (pairs.isEmpty()) {
            if (btns.isNotEmpty()) { pressButton(btns[0]); return }
            val unknown = items.filter { !rel.containsKey(it.key) && it.rect.width() < rootRect.width() * 0.48 }
                .take(4).joinToString(", ") { it.text }
            if (unknown.isNotEmpty()) say("Sözlükte yok: $unknown")
            next(IDLE)
            return
        }

        // 5) Dokun
        if (tries.size > 50) tries.clear()
        val maxPairs = minOf(MAX_PAIRS, GestureDescription.getMaxStrokeCount() / 2)
        val chosen = pairs.sortedBy { items[it.first].rect.top }.take(maxPairs)
        val rects = ArrayList<Rect>()
        val tapped = ArrayList<Item>()
        val keys = ArrayList<String>()
        for ((a, b) in chosen) {
            rects.add(items[a].rect); rects.add(items[b].rect)
            tapped.add(items[a]); tapped.add(items[b])
            val k = pk(items[a], items[b])
            tries[k] = (tries[k] ?: 0) + 1
            keys.add(k)
        }
        pending = tapped
        pendingKeys = keys
        tapAt = now
        prevSig = null
        say("Okunan: ${items.size}, eşleşen çift: ${chosen.size}")
        gesture(rects) { next(POLL) }
    }

    private fun pressButton(r: Rect) {
        pending = null
        prevSig = null
        tries.clear()
        say("Butona tıklanıyor")
        gesture(listOf(r)) { next(BTN_WAIT) }
    }

    private fun resolve(items: List<Item>): Resolution {
        val n = items.size
        val adj = Array(n) { ArrayList<Int>() }
        for (i in 0 until n) {
            val partners = rel[items[i].key] ?: continue
            for (j in 0 until n) {
                // sadece karşı sütundaki kelimelerle eşleşebilir
                if (items[j].col != items[i].col && partners.contains(items[j].key)) adj[i].add(j)
            }
        }
        val alive = BooleanArray(n) { true }
        val pairs = ArrayList<Pair<Int, Int>>()

        // Tek adayı olan kelime kesin eşleşir; çıkar, tekrarla
        var changed = true
        while (changed) {
            changed = false
            for (i in 0 until n) {
                if (!alive[i]) continue
                var only = -1
                var cnt = 0
                for (j in adj[i]) if (alive[j]) { cnt++; only = j }
                if (cnt == 1) {
                    pairs.add(i to only)
                    alive[i] = false
                    alive[only] = false
                    changed = true
                }
            }
        }

        // Geriye kalan çok adaylı kelimeler: en az adaylı olandan tahmin önerisi
        var guess: Pair<Int, Int>? = null
        var best = Int.MAX_VALUE
        for (i in 0 until n) {
            if (!alive[i]) continue
            val c = adj[i].filter { alive[it] }
            if (c.size >= 2 && c.size < best) { best = c.size; guess = i to c[0] }
        }
        return Resolution(pairs, guess)
    }

    private fun collect(
        n: AccessibilityNodeInfo?, items: MutableList<Item>, btns: MutableList<Rect>, rootRect: Rect
    ) {
        if (n == null) return
        if (n.isVisibleToUser && n.isEnabled) {
            val raw = n.text?.toString()?.takeIf { it.isNotBlank() } ?: n.contentDescription?.toString()
            if (!raw.isNullOrBlank() && raw.length <= 60) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val norm = raw.trim().lowercase(TR).replace(Regex("\\s+"), " ")
                    if (isButtonText(norm)) {
                        btns.add(r)
                    } else {
                        val key = fold(raw)
                        // aynı kelime iç içe iki düğümde görünürse tek say
                        if (key.isNotEmpty() && items.none { it.key == key && Rect.intersects(it.rect, r) }) {
                            val col = if (r.centerX() < rootRect.centerX()) 0 else 1
                            items.add(Item(raw.trim(), key, r, col))
                        }
                    }
                }
            }
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), items, btns, rootRect)
    }

    // Dokunuşları tek jestte sırayla gönderir
    private fun gesture(rects: List<Rect>, onDone: () -> Unit) {
        val b = GestureDescription.Builder()
        rects.forEachIndexed { i, r ->
            val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            b.addStroke(GestureDescription.StrokeDescription(path, i * TAP_GAP, TAP_DUR))
        }
        val cb = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { onDone() }
            override fun onCancelled(g: GestureDescription?) { pending = null; next(IDLE) }
        }
        val ok = try { dispatchGesture(b.build(), cb, null) } catch (e: Exception) { false }
        if (!ok) { pending = null; next(IDLE) } else next(WATCHDOG)
    }
}
