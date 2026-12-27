package com.chizurumatch.game

import android.content.*
import android.graphics.*
import android.media.*
import android.net.Uri
import android.os.Bundle
import android.view.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.*
import kotlin.math.*
import kotlin.random.Random

const val APP_NAME = "Chizuru Match Saga"
const val PREFS_NAME = "ChizuruMatchSagaData"
const val PRIVACY_URL = "https://YOUR-PRIVACY-POLICY-URL"
const val DEVELOPER_NAME = "YourName"
const val totalLevels = 1000
const val TRAY_SIZE = 7
const val matchCount = 3
const val KIND_MAX = 40
const val KINDS_PER_LEVEL_MAX = 11
const val POWER_REFILL_COST = 100
const val LOSE_UNDO_COST = 100
const val USE_TILE_PICTURES = true

class MainActivity : AppCompatActivity() {
    private lateinit var engine: UltimateSagaEngine
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        engine = UltimateSagaEngine(this)
        setContentView(engine)
        ViewCompat.setOnApplyWindowInsetsListener(engine) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            engine.safeAreaTop = b.top.toFloat()
            engine.safeAreaBottom = b.bottom.toFloat()
            insets
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = engine.handleBackButton()
        })
    }
    override fun onPause() { super.onPause(); engine.pauseAudio() }
    override fun onResume() { super.onResume(); engine.resumeAudio() }
}

class UltimateSagaEngine(val mainActivity: MainActivity) : View(mainActivity) {
    class Tile(var kind: Int, val x: Float, val y: Float, val z: Int) {
        var gone = false; var t = 1f; var fx = 0f; var fy = 0f; var clear = -1f
    }
    class Particle(var x: Float, var y: Float, val vx: Float, var vy: Float, val color: Int, var life: Float)
    class FloatText(val text: String, var y: Float, var life: Float)
    enum class S { SPLASH, WELCOME, HOME, LEVELS, STORE, SETTINGS, PLAY, PAUSE, WIN, LOSE }

    var safeAreaTop = 0f
    var safeAreaBottom = 0f
    private val prefs = mainActivity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var coins = prefs.getInt("coins", 500)
    private var unlocked = prefs.getInt("unlockedLevel", 1)
    private val powers = IntArray(3) { prefs.getInt("power$it", 3) }
    private var music = prefs.getBoolean("music", true)
    private var sound = prefs.getBoolean("sound", true)

    private var screen = S.SPLASH
    private var level = 1
    private var page = 0
    private val board = mutableListOf<Tile>()
    private val tray = mutableListOf<Tile>()
    private val history = mutableListOf<Tile>()
    private val particles = mutableListOf<Particle>()
    private val texts = mutableListOf<FloatText>()
    private val hits = mutableListOf<Pair<RectF, () -> Unit>>()
    private var last = System.nanoTime()
    private var clock = 0f
    private var elapsed = 0f
    private var idle = 0f
    private var full = 0f
    private var sinceMatch = 9f
    private var combo = 0
    private var stars = 0
    private var reward = 0
    private var doubled = false

    private var u = 1f
    private var h = 1920f
    private var size = 150f
    private var cy = 800f
    private val trayY get() = h - safeAreaBottom / u - 380f

    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val font = try { Typeface.createFromAsset(mainActivity.assets, "changa_one.ttf") } catch (e: Throwable) { Typeface.DEFAULT_BOLD }

    private fun image(name: String): Bitmap? {
        for (ext in listOf("png", "webp", "jpg", "jpeg")) try {
            val file = "$name.$ext"
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            mainActivity.assets.open(file).use { BitmapFactory.decodeStream(it, null, o) }
            o.inSampleSize = 1
            val limit = if (name.startsWith("bg")) 2000 else 640
            while (max(o.outWidth, o.outHeight) / o.inSampleSize > limit) o.inSampleSize *= 2
            o.inJustDecodeBounds = false
            return mainActivity.assets.open(file).use { BitmapFactory.decodeStream(it, null, o) }
        } catch (e: Throwable) { }
        return null
    }

    private val bg = image("bg")
    private val playBg = List(3) { image("bg_play${it + 1}") }
    private val logo = image("logo")
    private val coin = image("coin")
    private val star = image("star")
    private val hand = image("hand")
    private val pics: List<Bitmap> = try {
        val rx = Regex("^(?:tile|fruit|item|icon)?[_\\- ]?(\\d+)\\.(png|webp|jpg|jpeg)$")
        (mainActivity.assets.list("") ?: emptyArray())
            .mapNotNull { rx.find(it) }
            .sortedBy { it.groupValues[1].toInt() }
            .take(KIND_MAX)
            .mapNotNull { image(it.value.substringBeforeLast('.')) }
    } catch (e: Throwable) { emptyList() }
    private val useImages = USE_TILE_PICTURES && pics.size >= 6

    private val pool = SoundPool.Builder().setMaxStreams(4).build()
    private val sfx = listOf("click", "merge", "pop", "win", "lose").associateWith { n ->
        listOf("ogg", "mp3", "wav").firstNotNullOfOrNull { e ->
            try { mainActivity.assets.openFd("$n.$e").use { pool.load(it, 1) } } catch (t: Throwable) { null }
        }
    }
    private var bgm: MediaPlayer? = listOf("mp3", "ogg").firstNotNullOfOrNull { e ->
        try {
            mainActivity.assets.openFd("bgm.$e").use { f ->
                MediaPlayer().apply {
                    setDataSource(f.fileDescriptor, f.startOffset, f.length)
                    isLooping = true
                    prepare()
                }
            }
        } catch (t: Throwable) { null }
    }

    private fun beep(n: String) { if (sound) sfx[n]?.let { pool.play(it, 1f, 1f, 1, 0, 1f) } }
    fun pauseAudio() { bgm?.pause(); if (screen == S.PLAY) screen = S.PAUSE; persist() }
    fun resumeAudio() { if (music) bgm?.start(); last = System.nanoTime() }

    private fun persist() {
        prefs.edit().putInt("coins", coins).putInt("unlockedLevel", unlocked)
            .putInt("power0", powers[0]).putInt("power1", powers[1]).putInt("power2", powers[2])
            .putBoolean("music", music).putBoolean("sound", sound).apply()
    }

    fun handleBackButton() {
        screen = when (screen) {
            S.HOME, S.SPLASH, S.WELCOME -> { mainActivity.finish(); screen }
            S.PLAY -> S.PAUSE
            S.PAUSE -> S.PLAY
            else -> S.HOME
        }
    }

    private fun load(l: Int) {
        level = l.coerceIn(1, totalLevels)
        val r = Random(level * 7919)
        val n = min(30 + (level - 1) * 3, 105)
        val spots = mutableListOf<Tile>()
        val used = hashSetOf<String>()
        for (pass in 0..1) for (z in 0..4) {
            val w = 6 - z
            val rows = 7 - z
            var quota = if (pass == 0) (n * listOf(.4f, .27f, .18f, .1f, .05f)[z]).roundToInt() else n
            val cells = (0 until rows).flatMap { row -> (0 until (w + 1) / 2).map { it to row } }.shuffled(r)
            for ((c, row) in cells) {
                val cols = setOf(c, w - 1 - c)
                if (cols.size <= quota && spots.size + cols.size <= n && used.add("$z,$c,$row")) {
                    cols.forEach { spots += Tile(0, it - (w - 1) / 2f, row - (rows - 1) / 2f, z) }
                    quota -= cols.size
                }
            }
        }
        while (spots.size % matchCount != 0) spots.removeAt(spots.lastIndex)
        // Kinds are dealt along a legal removal order, so every level is solvable
        val total = if (useImages) pics.size else KIND_MAX
        val kinds = (0 until total).shuffled(r).take(minOf(KINDS_PER_LEVEL_MAX, 3 + level / 5, spots.size / 3))
        board.clear(); board.addAll(spots)
        val order = mutableListOf<Tile>()
        repeat(spots.size) {
            val t = board.filter { !it.gone && isFree(it) }.random(r)
            t.gone = true
            order += t
        }
        order.chunked(matchCount).forEachIndexed { i, g -> g.forEach { it.kind = kinds[i % kinds.size]; it.gone = false } }
        board.sortWith(compareBy<Tile>({ it.z }, { it.y }, { it.x }))
        tray.clear(); history.clear(); particles.clear(); texts.clear()
        elapsed = 0f; idle = 0f; full = 0f; combo = 0; doubled = false
        screen = S.PLAY
    }

    private fun isFree(t: Tile) = board.none { !it.gone && it.z > t.z && abs(it.x - t.x) < 1f && abs(it.y - t.y) < 1f }
    private fun bx(t: Tile) = 540f + t.x * size
    private fun by(t: Tile) = cy + t.y * size * 1.06f - t.z * 8f
    private fun slotX(i: Int) = 120f + i * 140f

    private fun pick(t: Tile) {
        if (tray.size >= TRAY_SIZE || t.gone) return
        t.gone = true; t.t = 0f; t.fx = bx(t); t.fy = by(t); idle = 0f
        val i = tray.indexOfLast { it.kind == t.kind }
        tray.add(if (i < 0) tray.size else i + 1, t)
        history += t
        beep("click")
    }

    private fun undo(): Boolean {
        val t = history.lastOrNull { it in tray && it.clear < 0f } ?: return false
        history.remove(t); tray.remove(t); t.gone = false; full = 0f
        return true
    }

    private fun power(i: Int) {
        if (powers[i] <= 0) {
            if (coins >= POWER_REFILL_COST) { coins -= POWER_REFILL_COST; powers[i] += 2; persist() }
            else texts += FloatText("Not enough coins", h / 2, 1f)
            return
        }
        val left = board.filter { !it.gone }
        val ok = when (i) {
            0 -> undo()
            1 -> {
                left.zip(left.map { it.kind }.shuffled()).forEach { (t, k) -> t.kind = k }
                left.isNotEmpty()
            }
            else -> {
                val space = TRAY_SIZE - tray.size
                val k = tray.filter { it.clear < 0f }.groupBy { it.kind }
                    .filter { matchCount - it.value.size <= space }
                    .maxByOrNull { it.value.size }?.key
                    ?: if (space >= matchCount) left.firstOrNull()?.kind else null
                if (k != null) {
                    val need = matchCount - tray.count { it.kind == k && it.clear < 0f }
                    left.filter { it.kind == k }.take(need).forEach { pick(it) }
                }
                k != null
            }
        }
        if (ok) { powers[i]--; beep("pop"); persist() }
    }

    private fun update(dt: Float) {
        clock += dt
        if (screen == S.SPLASH && clock > 2.2f) screen = if (prefs.getBoolean("termsAccepted", false)) S.HOME else S.WELCOME
        particles.forEach { it.x += it.vx * dt; it.y += it.vy * dt; it.vy += 900 * dt; it.life -= dt }
        particles.removeAll { it.life <= 0 }
        texts.forEach { it.y -= 90 * dt; it.life -= dt }
        texts.removeAll { it.life <= 0 }
        if (screen != S.PLAY) return
        elapsed += dt; idle += dt; sinceMatch += dt
        tray.forEach { it.t = min(1f, it.t + dt / .28f) }
        tray.filter { it.clear < 0f && it.t >= 1f }.groupBy { it.kind }.values
            .filter { it.size >= matchCount }.forEach { g ->
                g.take(matchCount).forEach { it.clear = .32f }
                combo = if (sinceMatch < 3f) combo + 1 else 1
                sinceMatch = 0f
                if (combo > 1) texts += FloatText("COMBO x$combo", trayY - 130, 1f)
                beep("merge")
            }
        tray.forEachIndexed { i, t ->
            if (t.clear >= 0f) {
                t.clear -= dt
                if (t.clear < 0f) { burst(slotX(i), trayY, 12); t.clear = -2f }
            }
        }
        tray.removeAll { it.clear == -2f }
        if (board.all { it.gone } && tray.isEmpty()) win()
        full = if (tray.size >= TRAY_SIZE && tray.all { it.clear < 0f && it.t >= 1f }) full + dt else 0f
        if (full >= .7f) { screen = S.LOSE; beep("lose") }
    }

    private fun burst(x: Float, y: Float, n: Int) {
        val colors = intArrayOf(Color.MAGENTA, Color.YELLOW, Color.CYAN, Color.WHITE)
        repeat(n) {
            particles += Particle(x, y, Random.nextFloat() * 600 - 300, -Random.nextFloat() * 600, colors.random(), 1f)
        }
    }

    private fun win() {
        stars = if (elapsed < board.size * 1.5f) 3 else if (elapsed < board.size * 3f) 2 else 1
        reward = 20 + stars * 10
        coins += reward
        unlocked = max(unlocked, min(totalLevels, level + 1))
        prefs.edit().putInt("star_$level", max(stars, prefs.getInt("star_$level", 0))).apply()
        persist()
        screen = S.WIN
        burst(300f, h / 3, 60); burst(780f, h / 3, 60)
        beep("win")
    }

    private fun box(c: Canvas, r: RectF, color: Int) { p.color = color; c.drawRoundRect(r, 30f, 30f, p) }
    private fun text(c: Canvas, s: String, x: Float, y: Float, sz: Float, color: Int = Color.rgb(90, 35, 80)) {
        p.color = color; p.textSize = sz; p.typeface = font; p.textAlign = Paint.Align.CENTER
        c.drawText(s, x, y, p)
    }
    private fun button(c: Canvas, label: String, x: Float, y: Float, w: Float = 620f, action: () -> Unit) {
        val r = RectF(x - w / 2, y - 60, x + w / 2, y + 60)
        box(c, r, Color.rgb(232, 76, 136))
        text(c, label, x, y + 17, 48f, Color.WHITE)
        hits += r to { beep("click"); action() }
    }
    private fun icon(c: Canvas, b: Bitmap?, x: Float, y: Float, s: Float, fallback: String) {
        if (b != null) {
            val k = s / max(b.width, b.height)
            p.color = Color.WHITE
            c.drawBitmap(b, null, RectF(x - b.width * k / 2, y - b.height * k / 2, x + b.width * k / 2, y + b.height * k / 2), p)
        } else text(c, fallback, x, y + s * .35f, s, Color.rgb(245, 170, 20))
    }

    private fun tile(c: Canvas, kind: Int, x: Float, y: Float, s: Float, dim: Boolean = false) {
        val r = RectF(x - s / 2 + 3, y - s * .53f + 3, x + s / 2 - 3, y + s * .53f - 3)
        box(c, RectF(r.left, r.top + 9, r.right, r.bottom + 9), Color.rgb(170, 100, 135))
        box(c, r, Color.rgb(255, 250, 238))
        val pic = if (useImages) pics[kind % pics.size] else null
        if (pic != null) icon(c, pic, x, y, s * .84f, "")
        else {
            p.color = Color.HSVToColor(floatArrayOf(kind * 47f % 360, .55f, .85f))
            c.drawCircle(x, y, s * .34f, p)
            text(c, "${'A' + kind % 26}${kind + 1}", x, y + s * .1f, s * .28f, Color.WHITE)
        }
        if (dim) box(c, r, Color.argb(120, 50, 20, 50))
    }

    private fun background(c: Canvas) {
        val playing = screen >= S.PLAY
        val b = if (playing) playBg[level % 3] else bg
        if (b != null) {
            val k = max(1080f / b.width, h / b.height)
            p.color = Color.WHITE
            c.drawBitmap(b, null, RectF(540 - b.width * k / 2, h / 2 - b.height * k / 2, 540 + b.width * k / 2, h / 2 + b.height * k / 2), p)
        } else {
            p.shader = LinearGradient(0f, 0f, 0f, h, Color.rgb(180, 220, 255), Color.rgb(255, 195, 220), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, 1080f, h, p)
            p.shader = null
        }
    }

    override fun onDraw(c: Canvas) {
        u = width / 1080f
        h = height / u
        val now = System.nanoTime()
        update(min(.05f, (now - last) / 1e9f))
        last = now
        hits.clear()
        c.save(); c.scale(u, u)
        background(c)
        val top = safeAreaTop / u
        val mid = h / 2
        val title = { y: Float ->
            if (logo != null) icon(c, logo, 540f, y, 650f, "")
            else { text(c, "CHIZURU", 540f, y - 40, 130f); text(c, "MATCH SAGA", 540f, y + 90, 100f) }
        }
        val header = { name: String ->
            text(c, name, 540f, top + 120, 80f)
            button(c, "<", 90f, top + 90, 130f) { screen = S.HOME }
            icon(c, coin, 850f, top + 230, 60f, "¥")
            text(c, "$coins", 950f, top + 250, 50f)
        }
        when (screen) {
            S.SPLASH -> drawLoading(c)
            S.WELCOME -> {
                title(mid - 450)
                text(c, "Welcome to $APP_NAME", 540f, mid, 60f)
                button(c, "PRIVACY POLICY", 540f, mid + 150) { privacy() }
                button(c, "ACCEPT & PLAY", 540f, mid + 320) {
                    prefs.edit().putBoolean("termsAccepted", true).apply(); screen = S.HOME
                }
            }
            S.HOME -> {
                title(mid - 600)
                val bob = sin(clock * 2) * 15
                tile(c, 1, 170f, mid - 40 - bob, 260f)
                tile(c, 2, 910f, mid - 40 - bob, 260f)
                tile(c, 0, 540f, mid - 80 + bob, 420f)
                button(c, "PLAY", 540f, mid + 420, 700f) { load(unlocked) }
            }
            S.LEVELS -> {
                header("LEVELS")
                for (i in 0 until 20) {
                    val l = page * 20 + i + 1
                    val x = 165f + i % 4 * 250
                    val y = top + 380 + i / 4 * 200
                    button(c, if (l <= unlocked) "$l" else "LOCK", x, y, 200f) { if (l <= unlocked) load(l) }
                    repeat(prefs.getInt("star_$l", 0)) { icon(c, star, x - 50 + it * 50, y + 70, 48f, "★") }
                }
                button(c, "PREV", 270f, top + 1430, 360f) { page = max(0, page - 1) }
                button(c, "NEXT", 810f, top + 1430, 360f) { page = min((totalLevels - 1) / 20, page + 1) }
            }
            S.STORE -> {
                header("STORE")
                val names = listOf("Free Coins +500", "Undo x3 - 150", "Shuffle x3 - 150", "Magic x3 - 200",
                    "Free Undo +1", "Free Shuffle +1", "Free Magic +1")
                names.forEachIndexed { i, n ->
                    button(c, n, 540f, top + 380 + i * 170, 800f) {
                        val cost = listOf(0, 150, 150, 200, 0, 0, 0)[i]
                        if (coins >= cost) {
                            coins -= cost
                            if (i == 0) coins += 500
                            else powers[(i - 1) % 3] += if (i <= 3) 3 else 1
                            texts += FloatText("Got it!", mid, 1f)
                        } else texts += FloatText("Not enough coins", mid, 1f)
                        persist()
                    }
                }
            }
            S.SETTINGS -> {
                header("SETTINGS")
                button(c, "MUSIC: ${if (music) "ON" else "OFF"}", 540f, mid - 300) {
                    music = !music; if (music) bgm?.start() else bgm?.pause(); persist()
                }
                button(c, "SOUND: ${if (sound) "ON" else "OFF"}", 540f, mid - 130) { sound = !sound; persist() }
                button(c, "PRIVACY POLICY", 540f, mid + 40) { privacy() }
                button(c, "More Games by $DEVELOPER_NAME", 540f, mid + 210, 900f) {
                    open("https://play.google.com/store/search?q=pub:$DEVELOPER_NAME")
                }
            }
            else -> drawPlay(c, top)
        }
        particles.forEach { p.color = it.color; c.drawCircle(it.x, it.y, 10f, p) }
        texts.forEach { text(c, it.text, 540f, it.y, 64f) }
        c.restore()
        postInvalidateOnAnimation()
    }

        private fun fade(c: Canvas, x: Float, y: Float) {
        p.color = Color.BLACK
        p.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        p.shader = LinearGradient(if (x > 0) 0f else 0f, 0f, x, y,
            intArrayOf(0, Color.BLACK, Color.BLACK, 0), floatArrayOf(0f, .25f, .7f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 1080f, h, p)
        p.shader = null; p.xfermode = null
    }

    private val hero by lazy { image("bg_hero") ?: pics.getOrNull(0) }

    private fun night(c: Canvas, alpha: Int) {
        p.color = Color.BLACK
        p.shader = LinearGradient(0f, 0f, 0f, h, Color.argb(alpha, 35, 15, 80), Color.argb(alpha, 150, 35, 100), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 1080f, h, p)
        p.shader = null
        for (i in 0..17) text(c, if (i % 3 == 0) "♥" else "✦", (i * 263 % 1080).toFloat(),
            h - (clock * (40 + i * 4) + i * 397) % h, 24f + i % 4 * 10, Color.argb(120, 255, 190, 225))
    }

    private fun art(c: Canvas) {
        night(c, 255)
        val b = hero ?: return
        val k = max(1080f / b.width, h * .72f / b.height)
        c.saveLayer(0f, 0f, 1080f, h, null)
        p.color = Color.WHITE
        c.drawBitmap(b, null, RectF(540 - b.width * k / 2, h * .1f, 540 + b.width * k / 2, h * .1f + b.height * k), p)
        fade(c, 0f, h * .9f)
        fade(c, 1080f, 0f)
        c.restore()
    }

    private fun drawLoading(c: Canvas) {
        art(c)
        val k = min(1f, clock / 2.2f)
        text(c, "CHIZURU", 540f, h - 480, 150f, Color.WHITE)
        box(c, RectF(140f, h - 340, 940f, h - 290), Color.argb(100, 255, 255, 255))
        box(c, RectF(140f, h - 340, 140 + 800 * k, h - 290), Color.rgb(255, 80, 160))
        text(c, "Loading ${(k * 100).toInt()}%", 540f, h - 210, 48f, Color.WHITE)
    }

    private fun drawMenu(c: Canvas) {
        art(c)
        val top = safeAreaTop / u
        text(c, "CHIZURU", 546f, top + 186, 160f, Color.rgb(255, 60, 150))
        text(c, "CHIZURU", 540f, top + 180, 160f, Color.WHITE)
        text(c, "✦ MATCH SAGA ✦", 540f, top + 280, 72f, Color.rgb(255, 220, 90))
        val s = 1 + sin(clock * 3) * .04f
        c.save(); c.scale(s, s, 540f, h - 320)
        button(c, "▶  PLAY", 540f, h - 320, 640f) { load(unlocked) }
        c.restore()
        text(c, "Level $unlocked", 540f, h - 170, 48f, Color.WHITE)
    }

    private fun drawPlay(c: Canvas, top: Float) {
        size = min(150f, (trayY - top - 370) / 7.5f)
        cy = (top + 270 + trayY - 110) / 2
        night(c, 185)
        val cleared = board.count { it.gone } - tray.size
        val rating = if (elapsed < board.size * 1.5f) 3 else if (elapsed < board.size * 3f) 2 else 1
        box(c, RectF(30f, top + 20, 1050f, top + 220), Color.argb(190, 40, 15, 70))
        text(c, "LEVEL $level", 190f, top + 105, 56f, Color.WHITE)
        text(c, "${elapsed.toInt()}s", 190f, top + 180, 44f, Color.LTGRAY)
        text(c, "SCORE ${cleared * 100}", 540f, top + 105, 56f, Color.rgb(255, 220, 90))
        text(c, "★".repeat(rating) + "☆".repeat(3 - rating), 540f, top + 185, 68f, Color.rgb(255, 200, 40))
        box(c, RectF(60f, top + 232, 60 + 960f * cleared / max(1, board.size), top + 252), Color.rgb(255, 80, 160))
        button(c, "II", 950f, top + 120, 130f) { screen = S.PAUSE }
        for (t in board) if (!t.gone) {
            val free = isFree(t)
            val k = (elapsed * 2.5f - t.z * .25f).coerceIn(0f, 1f)
            tile(c, t.kind, bx(t), by(t) - (1 - k) * (1 - k) * 700, size, !free)
            if (free) hits += RectF(bx(t) - size / 2, by(t) - size / 2, bx(t) + size / 2, by(t) + size / 2) to {
                burst(bx(t), by(t), 8); pick(t)
            }
        }
        box(c, RectF(30f, trayY - 95, 1050f, trayY + 95), Color.argb(220, 110, 45, 120))
        tray.forEachIndexed { i, t ->
            val x = t.fx + (slotX(i) - t.fx) * t.t
            val y = t.fy + (trayY - t.fy) * t.t - sin(t.t * PI.toFloat()) * 150
            tile(c, t.kind, x, y, if (t.clear >= 0f) 132f + sin(t.clear * 30) * 25 else 132f + sin(t.t * PI.toFloat()) * 40)
        }
        val icons = listOf("↶", "⇄", "✦")
        val colors = listOf(Color.rgb(50, 140, 255), Color.rgb(20, 185, 140), Color.rgb(165, 80, 235))
        listOf("UNDO", "SHUFFLE", "MAGIC").forEachIndexed { i, n ->
            val x = 200f + i * 340
            val y = trayY + 205
            p.color = colors[i]
            c.drawCircle(x, y, 85f, p)
            text(c, icons[i], x, y + 30, 90f, Color.WHITE)
            text(c, "$n ${if (powers[i] > 0) powers[i].toString() else "+2"}", x, y + 135, 38f, Color.WHITE)
            hits += RectF(x - 100, y - 90, x + 100, y + 150) to { beep("click"); power(i) }
        }
        if (combo > 1 && sinceMatch < 1.2f) {
            val grow = 1 + max(0f, .25f - sinceMatch) * 4
            text(c, "x$combo", 540f, h / 2, 220f * grow, Color.rgb(255, 220, 60))
            text(c, "COMBO!", 540f, h / 2 + 110, 90f * grow, Color.WHITE)
        }
        val free = board.filter { !it.gone && isFree(it) }
        if (screen == S.PLAY && (level <= 2 || idle > 6f)) {
            val t = free.firstOrNull { o -> tray.any { it.kind == o.kind } } ?: free.firstOrNull()
            if (t != null) icon(c, hand, bx(t) + 35, by(t) + 60 + sin(clock * 6) * 12, 110f, "●")
        }
        if (screen == S.PLAY) return
        hits.clear()
        box(c, RectF(90f, h / 2 - 450, 990f, h / 2 + 500), Color.rgb(255, 228, 240))
        val y = h / 2
        when (screen) {
            S.PAUSE -> {
                text(c, "PAUSED", 540f, y - 280, 90f)
                button(c, "RESUME", 540f, y - 100) { screen = S.PLAY }
                button(c, "RESTART", 540f, y + 80) { load(level) }
            }
            S.WIN -> {
                text(c, "LEVEL CLEAR!", 540f, y - 300, 90f)
                repeat(stars) { icon(c, star, 380f + it * 160, y - 180, 140f, "★") }
                text(c, "+$reward coins", 540f, y - 40, 56f)
                if (!doubled) button(c, "DOUBLE COINS (FREE)", 540f, y + 80) { coins += reward; reward *= 2; doubled = true; persist() }
                button(c, if (level < totalLevels) "NEXT LEVEL" else "PLAY AGAIN", 540f, y + 230) {
                    load(if (level < totalLevels) level + 1 else 1)
                }
            }
            else -> {
                text(c, "TRAY FULL", 540f, y - 280, 90f)
                button(c, "UNDO 3 TILES - $LOSE_UNDO_COST", 540f, y - 100, 760f) {
                    if (coins >= LOSE_UNDO_COST) {
                        coins -= LOSE_UNDO_COST; repeat(3) { undo() }; screen = S.PLAY; persist()
                    } else texts += FloatText("Not enough coins", y + 450, 1f)
                }
                button(c, "RETRY", 540f, y + 80) { load(level) }
            }
        }
        button(c, "HOME", 540f, y + 380) { screen = S.HOME }
    }

    private fun open(url: String) {
        try { mainActivity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Throwable) { }
    }
    private fun privacy() = open(PRIVACY_URL)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) hits.lastOrNull { it.first.contains(e.x / u, e.y / u) }?.second?.invoke()
        return true
    }
}
