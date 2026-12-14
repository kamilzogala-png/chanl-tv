package pl.kamil.chanltv

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var api: Api
    private val prefs by lazy { getSharedPreferences("chanl", Context.MODE_PRIVATE) }
    private val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault())

    // views
    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var card: LinearLayout
    private lateinit var cardBig: TextView
    private lateinit var cardSmall: TextView
    private lateinit var info: LinearLayout
    private lateinit var infoNum: TextView
    private lateinit var infoTitle: TextView
    private lateinit var infoSub: TextView
    private lateinit var infoProg: ProgressBar
    private lateinit var panel: LinearLayout
    private lateinit var list: ListView
    private lateinit var numEntry: TextView

    private var player: ExoPlayer? = null

    // state
    private var channels: List<Channel> = emptyList()
    private val guides = HashMap<String, Pair<Long, List<Entry>>>()
    private val nowLabels = HashMap<String, String>()
    private var cur: Channel? = null
    private var curEntry: Entry? = null
    private var token = 0
    private var playJob: Job? = null
    private var attempt: Attempt? = null
    private val failed = HashSet<String>()
    private var subs: List<Sub> = emptyList()
    private var subLang: String
        get() = prefs.getString("subLang", "off") ?: "off"
        set(v) { prefs.edit().putString("subLang", v).apply() }
    private var subIndex = -1

    private class Attempt(val tok: Int, val ch: Channel, val entry: Entry, val list: List<Source>, var idx: Int, var key: String = "")

    // ---------------------------------------------------------------- lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        api = Api(this)
        buildUi()
        if (api.loggedIn) start() else showLogin()
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onStart() {
        super.onStart()
        if (player != null && cur != null) tune(cur!!)
    }

    override fun onDestroy() {
        scope.cancel()
        ui.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI building
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun text(size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        setTextColor(color); textSize = size
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun rounded(color: Int, r: Int = 12) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setKeepContentOnPlayerReset(false)
            subtitleView?.setStyle(CaptionStyleCompat(Color.WHITE, 0x99000000.toInt(), Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            subtitleView?.setFractionalTextSize(0.055f)
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        cardBig = text(30f, bold = true).apply { gravity = Gravity.CENTER }
        cardSmall = text(18f, 0xCCFFFFFF.toInt()).apply { gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0) }
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(60), dp(40), dp(60), dp(40))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF1C2140.toInt(), 0xFF05060A.toInt()))
            addView(cardBig); addView(cardSmall)
        }
        root.addView(card, FrameLayout.LayoutParams(-1, -1))

        infoNum = text(22f, Color.BLACK, true).apply { background = rounded(0xFFFFE600.toInt(), 8); setPadding(dp(12), dp(4), dp(12), dp(4)) }
        infoTitle = text(22f, bold = true).apply { maxLines = 1 }
        infoSub = text(16f, 0xB3FFFFFF.toInt()).apply { maxLines = 1 }
        infoProg = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        val infoText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0)
            addView(infoTitle); addView(infoSub); addView(infoProg, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })
        }
        info = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(18), dp(28), dp(18))
            background = rounded(0xE6121520.toInt(), 16)
            addView(infoNum); addView(infoText, LinearLayout.LayoutParams(0, -2, 1f))
            visibility = View.GONE
        }
        root.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(40), 0, dp(40), dp(28)) })

        list = ListView(this).apply {
            divider = null
            selector = rounded(0xFF2E3450.toInt(), 10)
            isFocusable = true
            itemsCanFocus = false
            choiceMode = ListView.CHOICE_MODE_SINGLE
            adapter = ChannelAdapter()
            onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ -> hidePanel(); channels.getOrNull(pos)?.let { tune(it) } }
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
            setBackgroundColor(0xF00F121A.toInt())
            addView(text(14f, 0x99FFFFFF.toInt()).apply { text = "KANAŁY  ·  OK wybierz  ·  ◀ ▶ napisy  ·  Wstecz zamknij"; setPadding(dp(8), 0, 0, dp(12)) })
            addView(list, LinearLayout.LayoutParams(-1, -1))
            visibility = View.GONE
        }
        root.addView(panel, FrameLayout.LayoutParams(dp(460), -1, Gravity.START))

        numEntry = text(48f, 0xFFFFE600.toInt(), true).apply {
            background = rounded(0xE6121520.toInt(), 12); setPadding(dp(24), dp(8), dp(24), dp(8)); visibility = View.GONE
        }
        root.addView(numEntry, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(30), dp(40), 0) })

        setContentView(root)
        showCard("chanl tv", "Uruchamianie…")
    }

    private fun showCard(big: String, small: String = "") {
        cardBig.text = big; cardSmall.text = small; card.visibility = View.VISIBLE
    }
    private fun hideCard() { card.visibility = View.GONE }

    private val hideInfo = Runnable { info.visibility = View.GONE }
    private fun showInfo(ms: Long = 6000) {
        updateInfo()
        info.visibility = View.VISIBLE
        ui.removeCallbacks(hideInfo)
        ui.postDelayed(hideInfo, ms)
    }
    private fun updateInfo() {
        val ch = cur ?: return
        val e = curEntry
        infoNum.text = ch.num.toString()
        infoTitle.text = when {
            e == null -> ch.name
            e.show != null -> "${e.show}" + if (e.season > 0) " · S${e.season} E${e.episode}" else ""
            else -> e.label
        }
        infoSub.text = if (e == null) "" else
            listOfNotNull(e.title.takeIf { e.show != null }, "${hhmm.format(Date(e.s))}–${hhmm.format(Date(e.e))}", ch.name,
                if (subIndex >= 0) "napisy: ${langName(subs[subIndex].lang)}" else null).joinToString("  ·  ")
        infoProg.progress = if (e == null) 0 else (((System.currentTimeMillis() - e.s).toDouble() / (e.e - e.s)) * 1000).toInt().coerceIn(0, 1000)
    }

    // ---------------------------------------------------------------- login
    private fun showLogin() {
        hideCard()
        val email = EditText(this).apply {
            hint = "E-mail konta chanl"; setSingleLine(); inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            imeOptions = EditorInfo.IME_ACTION_NEXT; setTextColor(Color.WHITE); setHintTextColor(0x80FFFFFF.toInt())
        }
        val pass = EditText(this).apply {
            hint = "Hasło chanl"; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE; setTextColor(Color.WHITE); setHintTextColor(0x80FFFFFF.toInt())
        }
        val err = text(16f, 0xFFFF7A7A.toInt())
        val btn = Button(this).apply { text = "Zaloguj" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(30), dp(36), dp(30))
            background = rounded(0xFF12151F.toInt(), 18)
            addView(text(30f, bold = true).apply { text = "chanl tv" })
            addView(text(16f, 0xB3FFFFFF.toInt()).apply { text = "Zaloguj się kontem chanl. Sesja zostaje tylko na tym telewizorze."; setPadding(0, dp(6), 0, dp(18)) })
            addView(email, LinearLayout.LayoutParams(-1, -2)); addView(pass, LinearLayout.LayoutParams(-1, -2))
            addView(btn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }); addView(err)
        }
        val wrap = FrameLayout(this).apply { setBackgroundColor(0xFF0B0D14.toInt()); addView(box, FrameLayout.LayoutParams(dp(520), -2, Gravity.CENTER)) }
        root.addView(wrap, FrameLayout.LayoutParams(-1, -1))
        pass.setOnEditorActionListener { _, _, _ -> btn.performClick(); true }
        btn.setOnClickListener {
            err.text = ""; btn.isEnabled = false; btn.text = "Loguję…"
            scope.launch {
                val r = withContext(Dispatchers.IO) { runCatching { api.login(email.text.toString().trim(), pass.text.toString()) } }
                if (r.isSuccess) { root.removeView(wrap); start() }
                else { err.text = r.exceptionOrNull()?.message ?: "Nie udało się zalogować"; btn.isEnabled = true; btn.text = "Zaloguj" }
            }
        }
        email.requestFocus()
    }

    // ---------------------------------------------------------------- start
    private fun start() {
        showCard("chanl tv", "Wczytuję kanały…")
        initPlayer()
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { api.channels() } }
            if (r.isFailure) { handleError(r.exceptionOrNull()); return@launch }
            channels = r.getOrDefault(emptyList())
            if (channels.isEmpty()) { showCard("Brak kanałów", "Na koncie chanl nie ma włączonych kanałów."); return@launch }
            (list.adapter as BaseAdapter).notifyDataSetChanged()
            val last = prefs.getString("last", null)
            tune(channels.firstOrNull { it.id == last } ?: channels[0])
            refreshLabelsLoop()
        }
    }

    private fun handleError(t: Throwable?) {
        if (t is kotlinx.coroutines.CancellationException) return // switching channels cancels the previous load
        if (t is AuthError) { player?.stop(); showLogin(); return }
        showCard("Błąd", t?.message ?: "Nieznany błąd")
    }

    private fun initPlayer() {
        if (player != null) return
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(this, renderers).build()
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage("pl")
            .setPreferredTextLanguage(if (subLang == "off") null else subLang.take(2))
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subLang == "off")
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { nextSource("błąd: ${error.errorCodeName}") }
            override fun onPlaybackStateChanged(state: Int) {
                val a = attempt ?: return
                if (a.tok != token) return
                when (state) {
                    Player.STATE_READY -> { hideCard(); ui.removeCallbacks(loadTimeout) }
                    Player.STATE_ENDED -> {
                        val e = curEntry
                        if (e != null && System.currentTimeMillis() < e.e - 2000) showCard("Za chwilę", "Następny program o ${hhmm.format(Date(e.e))}")
                    }
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (audio.isNotEmpty() && audio.none { it.isSupported }) nextSource("nieobsługiwany dźwięk")
            }
        })
        player = p
        playerView.player = p
    }

    // ---------------------------------------------------------------- guide & tuning
    private suspend fun guide(ch: Channel, force: Boolean = false): List<Entry> {
        val g = guides[ch.id]
        if (!force && g != null && System.currentTimeMillis() - g.first < 20 * 60_000) return g.second
        val entries = withContext(Dispatchers.IO) { api.guide(ch) }
        guides[ch.id] = System.currentTimeMillis() to entries
        return entries
    }
    private fun entryAt(list: List<Entry>, t: Long) = list.firstOrNull { it.s <= t && t < it.e }
    private fun nextProgram(list: List<Entry>, t: Long) = list.firstOrNull { it.s >= t && it.kind == "program" }

    private fun tune(ch: Channel, freshSources: Boolean = false) {
        cur = ch
        token++
        prefs.edit().putString("last", ch.id).apply()
        (list.adapter as BaseAdapter).notifyDataSetChanged()
        ui.removeCallbacks(scheduled)
        playJob?.cancel()
        playJob = scope.launch { playNow(ch, token, freshSources) }
    }

    private val scheduled = Runnable { cur?.let { c -> playJob?.cancel(); playJob = scope.launch { playNow(c, token, false) } } }
    private fun scheduleAt(t: Long) {
        ui.removeCallbacks(scheduled)
        ui.postDelayed(scheduled, (t - System.currentTimeMillis() + 300).coerceAtLeast(500))
    }

    private suspend fun playNow(ch: Channel, tok: Int, fresh: Boolean) {
        val p = player ?: return
        var entries = try { guide(ch) } catch (t: Throwable) { handleError(t); return }
        if (tok != token) return
        val now = System.currentTimeMillis()
        var e = entryAt(entries, now)
        if (e == null) runCatching { entries = guide(ch, true); e = entryAt(entries, now) }
        curEntry = e
        val entry = e
        if (entry == null) {
            p.stop(); p.clearMediaItems(); attempt = null
            val nx = nextProgram(entries, now)
            showCard("Poza anteną", if (nx != null) "Następnie o ${hhmm.format(Date(nx.s))}: ${nx.label}" else "Brak programu w harmonogramie.")
            showInfo()
            if (nx != null) scheduleAt(nx.s)
            return
        }
        showInfo()
        if (entry.kind != "program") {
            p.pause(); attempt = null
            val nx = nextProgram(entries, entry.e - 1000)
            showCard("Za chwilę", if (nx != null) "${hhmm.format(Date(nx.s))} · ${nx.label}" else "")
            scheduleAt(entry.e)
            return
        }
        scheduleAt(entry.e)
        showCard(entry.label, "Szukam źródła…")
        val srcs = try { withContext(Dispatchers.IO) { api.sources(ch, entry, fresh) } } catch (t: Throwable) { handleError(t); return }
        if (tok != token) return
        subs = withTimeoutOrNull(6000) { withContext(Dispatchers.IO) { api.subtitles(entry) } } ?: emptyList()
        subIndex = if (subLang == "off") -1 else subs.indexOfFirst { it.lang == subLang }
        if (tok != token) return
        val ranked = rank(srcs).filter { "${entry.id}|${it.key}" !in failed }
        attempt = Attempt(tok, ch, entry, ranked, -1)
        nextSource(null)
    }

    private fun rank(list: List<Source>): List<Source> = list
        .filter { it.direct && it.cached && it.codec != "av1" }
        .sortedByDescending { s ->
            var sc = 0
            if ("Polish" in s.languages) sc += 100
            if (s.pick) sc += 40
            if (s.codec == null || s.codec == "h264") sc += 10
            if (s.quality == 1080) sc += 5
            if (s.quality >= 2160) sc -= 5
            if (s.foreign) sc -= 20
            if (s.sizeBytes > 8_000_000_000L) sc -= 15
            sc
        }.take(10)

    private val loadTimeout = Runnable { nextSource("przekroczony czas") }

    /** Tries the next source of the current attempt. */
    private fun nextSource(reason: String?) {
        val a = attempt ?: return
        if (a.tok != token) return
        if (reason != null && a.key.isNotEmpty()) failed.add("${a.entry.id}|${a.key}")
        ui.removeCallbacks(loadTimeout)
        a.idx++
        val s = a.list.getOrNull(a.idx)
        if (s == null) {
            player?.stop()
            showCard(a.entry.label, "Żadne źródło tego odcinka nie zadziałało na tym telewizorze.")
            return
        }
        showCard(a.entry.label, "Próbuję: ${s.release.ifBlank { s.key.substringAfter('|').substringBefore('|') }}")
        scope.launch {
            val url = withContext(Dispatchers.IO) { runCatching { api.link(a.ch, a.entry, s) }.getOrNull() }
            if (a.tok != token || attempt !== a) return@launch
            if (url == null) { nextSource(null); return@launch }
            a.key = s.key
            play(url, a.entry, (System.currentTimeMillis() - a.entry.s).coerceAtLeast(0))
            ui.postDelayed(loadTimeout, 30_000)
        }
    }

    private fun mediaItem(url: String): MediaItem {
        val b = MediaItem.Builder().setUri(Uri.parse(url))
        val sub = subs.getOrNull(subIndex)
        if (sub != null) {
            b.setSubtitleConfigurations(listOf(
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage(sub.lang.take(2))
                    .setLabel(langName(sub.lang))
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build()
            ))
        }
        return b.build()
    }

    private var currentUrl: String? = null
    private fun play(url: String, entry: Entry, offsetMs: Long) {
        val p = player ?: return
        currentUrl = url
        p.setMediaItem(mediaItem(url), offsetMs)
        p.prepare()
        p.playWhenReady = true
    }

    // ---------------------------------------------------------------- subtitles
    private val langNames = mapOf(
        "pol" to "polski", "eng" to "angielski", "ger" to "niemiecki", "fre" to "francuski", "spa" to "hiszpański",
        "ita" to "włoski", "jpn" to "japoński", "rus" to "rosyjski", "ukr" to "ukraiński", "cze" to "czeski",
        "por" to "portugalski", "pob" to "portugalski (BR)", "dut" to "holenderski", "swe" to "szwedzki",
        "tur" to "turecki", "hun" to "węgierski", "rum" to "rumuński", "kor" to "koreański", "chi" to "chiński",
    )
    private fun langName(l: String) = langNames[l] ?: l

    private fun showSubtitleMenu() {
        val order = listOf("pol", "eng")
        val sorted = subs.withIndex().sortedWith(compareBy({ order.indexOf(it.value.lang).let { i -> if (i < 0) 99 else i } }, { langName(it.value.lang) }))
        val counters = HashMap<String, Int>()
        val labels = mutableListOf("Wyłączone")
        val indices = mutableListOf(-1)
        for ((i, s) in sorted) {
            val n = (counters[s.lang] ?: 0) + 1
            counters[s.lang] = n
            labels += "${langName(s.lang)} $n"
            indices += i
        }
        val checked = indices.indexOf(subIndex).coerceAtLeast(0)
        val title = if (subs.isEmpty()) "Napisy (brak w OpenSubtitles)" else "Napisy"
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                d.dismiss()
                selectSubtitle(indices[which])
            }
            .show()
    }

    private fun selectSubtitle(i: Int) {
        val p = player ?: return
        subIndex = i
        subLang = if (i < 0) "off" else subs[i].lang
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, i < 0)
            .setPreferredTextLanguage(if (i < 0) null else subs[i].lang.take(2))
            .build()
        val url = currentUrl
        if (url != null && attempt?.tok == token) {
            val pos = p.currentPosition
            p.setMediaItem(mediaItem(url), pos)
            p.prepare()
            p.playWhenReady = true
        }
        showInfo(3000)
    }

    // ---------------------------------------------------------------- channel panel
    private fun showPanel() {
        panel.visibility = View.VISIBLE
        val i = channels.indexOf(cur).coerceAtLeast(0)
        list.requestFocus()
        list.setSelection(i)
        list.setItemChecked(i, true)
    }
    private fun hidePanel() { panel.visibility = View.GONE; playerView.requestFocus() }

    private inner class ChannelAdapter : BaseAdapter() {
        override fun getCount() = channels.size
        override fun getItem(position: Int) = channels[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val ch = channels[position]
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                addView(text(20f, 0xFFFFE600.toInt(), true).apply { minWidth = dp(64) })
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(18f, bold = true).apply { maxLines = 1 })
                    addView(text(14f, 0xA6FFFFFF.toInt()).apply { maxLines = 1 })
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            (row.getChildAt(0) as TextView).text = ch.num.toString()
            val texts = row.getChildAt(1) as LinearLayout
            (texts.getChildAt(0) as TextView).text = if (ch == cur) "▶ ${ch.name}" else ch.name
            (texts.getChildAt(1) as TextView).text = nowLabels[ch.id] ?: "…"
            return row
        }
    }

    private fun refreshLabelsLoop() {
        scope.launch {
            while (true) {
                for (ch in channels) {
                    val e = runCatching { entryAt(guide(ch), System.currentTimeMillis()) }.getOrNull()
                    nowLabels[ch.id] = if (e != null) "${hhmm.format(Date(e.s))}  ${e.label}" else "Poza anteną"
                    (list.adapter as BaseAdapter).notifyDataSetChanged()
                }
                if (info.visibility == View.VISIBLE) updateInfo()
                delay(5 * 60_000L)
            }
        }
    }

    // ---------------------------------------------------------------- remote control
    private fun zap(d: Int) {
        if (channels.isEmpty()) return
        val i = channels.indexOf(cur)
        tune(channels[((if (i < 0) 0 else i) + d + channels.size) % channels.size])
    }

    private var typed = ""
    private val commitNumber = Runnable {
        val n = typed.toIntOrNull()
        typed = ""
        numEntry.visibility = View.GONE
        val ch = channels.firstOrNull { it.num == n }
        if (ch != null) tune(ch) else if (n != null) Toast.makeText(this, "Brak kanału $n", Toast.LENGTH_SHORT).show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (channels.isEmpty() || currentFocus is EditText) return super.dispatchKeyEvent(event)
        val panelOpen = panel.visibility == View.VISIBLE
        val code = event.keyCode
        if (panelOpen) {
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_RIGHT -> { hidePanel(); return true }
            }
            return super.dispatchKeyEvent(event)
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { zap(1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { zap(-1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_GUIDE -> { showPanel(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_CAPTIONS, KeyEvent.KEYCODE_MENU -> { showSubtitleMenu(); return true }
            KeyEvent.KEYCODE_INFO -> { showInfo(); return true }
            KeyEvent.KEYCODE_PROG_RED -> { cur?.let { a -> failed.add("${curEntry?.id}|${attempt?.key}"); tune(a, true) }; return true }
            KeyEvent.KEYCODE_BACK -> if (info.visibility == View.VISIBLE) { info.visibility = View.GONE; return true }
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            typed = (typed + (code - KeyEvent.KEYCODE_0)).takeLast(3)
            numEntry.text = typed
            numEntry.visibility = View.VISIBLE
            ui.removeCallbacks(commitNumber)
            ui.postDelayed(commitNumber, if (typed.length >= 3) 300 else 1500)
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
