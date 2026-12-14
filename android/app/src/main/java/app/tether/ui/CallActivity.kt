package app.tether.ui

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telecom.CallAudioState
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.tether.R
import app.tether.TetherApp
import app.tether.core.CallInfo
import app.tether.telecom.CallRegistry
import app.tether.telecom.CallScreen

/**
 * The Android phone's own call screen. A call on the phone itself (answered or dialed here, or with no client linked)
 * gets what a phone app owes: mute, keypad (DTMF), hold / swap, the audio route (earpiece, speaker, Bluetooth), call
 * waiting, the SIM choice and the screen going dark at the ear. A call bridged to a client keeps Speaker and End.
 */
class CallActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var title: TextView
    private lateinit var state: TextView
    private lateinit var second: TextView
    private lateinit var digits: TextView
    private lateinit var buttons: LinearLayout
    private var lookedUp: String? = null
    private var lookedUpName: String? = null
    /** What the buttons were built for; they are rebuilt only when it changes (the keypad must keep its taps). */
    private var shape = ""
    private var shownCid: String? = null
    private var keypad = false
    private var proximity: PowerManager.WakeLock? = null
    private var started = false
    private val tick = Runnable { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The manifest's showWhenLocked / turnScreenOn exist from Android 8.1; on 8.0 the window flags do the same.
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT < 27) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(getColor(R.color.background))
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        title = TextView(this).apply { textSize = 30f; setTextColor(getColor(R.color.text)); gravity = Gravity.CENTER }
        state = TextView(this).apply { textSize = 16f; setTextColor(getColor(R.color.muted)); gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(8)) }
        second = TextView(this).apply { textSize = 14f; setTextColor(getColor(R.color.muted)); gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8)) }
        digits = TextView(this).apply {
            textSize = 22f; setTextColor(getColor(R.color.text)); gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR
        }
        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(0, dp(24), 0, 0) }
        root.addView(title); root.addView(state); root.addView(second); root.addView(digits); root.addView(buttons)
        setContentView(root)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent) {
        val cid = i.getStringExtra("cid")
        when (i.getStringExtra("action")) {
            "answer" -> cid?.let(CallRegistry::answer)
            "decline" -> cid?.let(CallRegistry::reject)
            "end" -> cid?.let(CallRegistry::end)
        }
        if (i.getBooleanExtra("keypad", false)) { keypad = true; shape = "" }
    }

    // The screen keeps itself current from start to stop, not resume to pause: the proximity sensor's dark screen must
    // not end what turns it dark (Android's own in-call screen releases it in onStop too).
    override fun onStart() { super.onStart(); started = true; refresh() }
    override fun onStop() {
        started = false
        main.removeCallbacks(tick)
        proximity(false)
        super.onStop()
    }

    private fun hub() = runCatching { (application as TetherApp).hub }.getOrNull()

    private fun refresh() {
        main.removeCallbacks(tick)
        if (!started) return
        val calls = CallRegistry.list()
        val call = CallScreen.main(calls)
        if (call == null) { proximity(false); finish(); return }
        // Opened by the call pop-up and the call is now with a client: the owner chose not to see the phone's screen.
        if (intent?.getBooleanExtra("auto", false) == true && hub()?.showsCallScreen() == false) { finish(); return }
        val other = CallScreen.other(calls, call)
        val onPhone = hub()?.callOnPhone() ?: true
        val audio = CallRegistry.audioNow()
        if (call.cid != shownCid) { shownCid = call.cid; digits.text = ""; if (call.state == "ringing") keypad = false }
        if (call.name == null && call.num.isNotEmpty() && lookedUp != call.num) {
            lookedUp = call.num; lookedUpName = null
            Thread { val n = (application as TetherApp).contacts.nameFor(call.num); main.post { lookedUpName = n } }.start()
        }
        title.text = nameOf(call, if (lookedUp == call.num) lookedUpName else null)
        state.text = stateLine(call, onPhone)
        second.text = other?.let { getString(R.string.call_second, nameOf(it, null), getString(stateText(it.state))) } ?: ""
        second.visibility = if (other == null) View.GONE else View.VISIBLE
        digits.visibility = if (keypad && digits.text.isNotEmpty()) View.VISIBLE else View.GONE
        val needsSim = CallRegistry.needsAccount(call.cid)
        val now = listOf(call.cid, call.state, call.hold, other?.cid, other?.state, other?.hold, onPhone, keypad, needsSim,
            audio?.route, audio?.mask, audio?.muted).joinToString("|")
        if (now != shape) { shape = now; build(call, other, onPhone, needsSim, audio) }
        proximity(CallScreen.proximity(onPhone, call.state, audio?.route) && !keypad)
        main.postDelayed(tick, 500)
    }

    private fun nameOf(c: CallInfo, looked: String?) =
        c.name ?: looked ?: if (c.num.isEmpty()) getString(R.string.unknown_caller) else displayNumber(c.num)

    private fun stateText(s: String) = when (s) {
        "ringing" -> R.string.call_incoming
        "dialing", "connecting" -> R.string.call_outgoing
        "holding" -> R.string.call_holding
        "ended" -> R.string.call_ended
        else -> R.string.call_active
    }

    /** "On call · 1:23", and for a bridged call where its audio is ("on iPhone"). */
    private fun stateLine(c: CallInfo, onPhone: Boolean): String {
        var s = getString(stateText(c.state))
        val since = c.since
        if (c.state == "active" && since != null && since > 0)
            s += " · " + DateUtils.formatElapsedTime(((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0))
        if (!onPhone && c.state != "ringing") hub()?.callClientName()?.let { s += " · " + getString(R.string.call_on_client, it) }
        return s
    }

    private fun build(call: CallInfo, other: CallInfo?, onPhone: Boolean, needsSim: Boolean, audio: CallRegistry.AudioNow?) {
        buttons.removeAllViews()
        val cid = call.cid
        when {
            needsSim -> {
                buttons.addView(label(getString(R.string.call_choose_sim)))
                val sims = runCatching { (application as TetherApp).sims.sims() }.getOrDefault(emptyList())
                buttons.addView(row(sims.map { s ->
                    round(s.optString("name"), R.color.ok, 84) { CallRegistry.selectAccount(cid, s.optInt("sub")) }
                }))
                buttons.addView(row(listOf(round(getString(R.string.end_call), R.color.bad) { CallRegistry.end(cid) })))
            }
            call.state == "ringing" -> {
                val answers = CallScreen.answers(call, other)
                val size = if (answers.size > 1) 84 else 96
                val row = mutableListOf(round(getString(R.string.decline), R.color.bad, size) { CallRegistry.reject(cid) })
                for (a in answers) row += when (a) {
                    CallScreen.Answer.ANSWER -> round(getString(R.string.answer), R.color.ok, size) { CallRegistry.answer(cid) }
                    CallScreen.Answer.HOLD_AND_ANSWER -> round(getString(R.string.call_hold_answer), R.color.ok, size) { CallRegistry.answer(cid) }
                    CallScreen.Answer.END_AND_ANSWER -> round(getString(R.string.call_end_answer), R.color.warn, size) { CallRegistry.endActiveAndAnswer(cid) }
                }
                buttons.addView(row(row))
            }
            !onPhone -> {
                // Bridged to a client: Speaker, Phone (hand audio back to this device), and End.
                val speaker = audio?.route == CallAudioState.ROUTE_SPEAKER
                buttons.addView(row(listOf(
                    round(getString(R.string.speaker), if (speaker) R.color.accent else R.color.muted) { CallRegistry.speaker(!speaker) },
                    round(getString(R.string.call_route_phone), R.color.warn) { hub()?.handBackToPhone(); refresh() },
                    round(getString(R.string.end_call), R.color.bad) { CallRegistry.end(cid) })))
            }
            keypad -> {
                for (line in listOf("123", "456", "789", "*0#")) buttons.addView(row(line.map { d ->
                    key(d.toString()) {
                        if (CallRegistry.dtmf(cid, d)) { digits.append(d.toString()); digits.visibility = View.VISIBLE }
                    }
                }, gap = 10))
                buttons.addView(row(listOf(
                    toggle(getString(R.string.call_keypad_hide), false) { keypad = false; digits.text = "" },
                    round(getString(R.string.end_call), R.color.bad, 72) { CallRegistry.end(cid) })))
            }
            else -> {
                val muted = audio?.muted == true
                val mask = audio?.mask ?: 0
                val route = audio?.route ?: CallScreen.PHONE
                val routeButton = if (CallScreen.cycles(mask)) {
                    toggle(getString(when (route) {
                        CallAudioState.ROUTE_SPEAKER -> R.string.speaker
                        CallAudioState.ROUTE_BLUETOOTH -> R.string.call_route_bluetooth
                        CallAudioState.ROUTE_WIRED_HEADSET -> R.string.call_route_headset
                        else -> R.string.call_route_phone
                    }), route != CallAudioState.ROUTE_EARPIECE) { CallRegistry.route(CallScreen.nextRoute(route, mask)) }
                } else {
                    val speaker = route == CallAudioState.ROUTE_SPEAKER
                    toggle(getString(R.string.speaker), speaker) { CallRegistry.speaker(!speaker) }
                }
                buttons.addView(row(listOf(
                    toggle(getString(R.string.call_mute), muted) { CallRegistry.mute(!muted) },
                    toggle(getString(R.string.call_keypad), false, enabled = call.state == "active") { keypad = true },
                    routeButton)))
                val more = mutableListOf<View>()
                if (CallScreen.canHold(call, other)) {
                    val held = call.state == "holding"
                    more += toggle(getString(if (held) R.string.call_resume else R.string.call_hold), held) { CallRegistry.hold(cid, !held) }
                }
                if (CallScreen.canSwap(call, other)) more += toggle(getString(R.string.call_swap), false) { CallRegistry.hold(other!!.cid, false) }
                if (more.isNotEmpty()) buttons.addView(row(more))
                buttons.addView(row(listOf(round(getString(R.string.end_call), R.color.bad) { CallRegistry.end(cid) })))
            }
        }
    }

    /** The screen goes dark at the ear ([CallScreen.proximity]); it comes back once the phone leaves the ear. */
    private fun proximity(on: Boolean) {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (on) {
            if (proximity == null && pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Tether:call-proximity").apply { setReferenceCounted(false) }
            // A long call renews it (refresh runs every 500 ms); the timeout only bounds a lock nothing released.
            proximity?.takeIf { !it.isHeld }?.acquire(3 * 60 * 60 * 1000L)
        } else proximity?.takeIf { it.isHeld }?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }

    /** Right after a tap: Telecom's answer takes a moment. */
    private fun soon() { main.removeCallbacks(tick); main.postDelayed(tick, 200) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String) = TextView(this).apply {
        text = t; textSize = 15f; setTextColor(getColor(R.color.text)); gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(12))
    }

    private fun row(views: List<View>, gap: Int = 12) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        setPadding(0, dp(gap / 2), 0, dp(gap / 2))
        for (v in views) addView(v)
    }

    /** A main action: a coloured circle (Answer, Decline, End). */
    private fun round(t: String, colorId: Int, size: Int = 96, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = if (size < 90) 13f else 15f; setTextColor(getColor(R.color.text))
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(getColor(colorId)) }
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginStart = dp(10); marginEnd = dp(10) }
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick(); shape = ""; soon() }
    }

    /** A call control: a dark grey circle, teal while it is on (Mute, Speaker, Hold). */
    private fun toggle(t: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 13f; isEnabled = enabled
        setTextColor(getColor(if (on) R.color.background else if (enabled) R.color.text else R.color.muted))
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(getColor(if (on) R.color.accent else R.color.surface)) }
        layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply { marginStart = dp(10); marginEnd = dp(10) }
        setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { onClick(); shape = ""; soon() }
    }

    /** A keypad key: plays the tone; the buttons stay as they are. */
    private fun key(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 24f; setTextColor(getColor(R.color.text))
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(getColor(R.color.surface)) }
        layoutParams = LinearLayout.LayoutParams(dp(68), dp(68)).apply { marginStart = dp(12); marginEnd = dp(12) }
        setOnClickListener { onClick() }
    }
}

/** The number grouped for display by the SIM / network country ("+98 912 345 6789"); unchanged when Android cannot. */
internal fun Activity.displayNumber(n: String): String {
    val tm = getSystemService(android.telephony.TelephonyManager::class.java)
    val iso = (tm?.simCountryIso?.takeIf { it.isNotBlank() } ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
        ?: java.util.Locale.getDefault().country).uppercase()
    return android.telephony.PhoneNumberUtils.formatNumber(n, iso) ?: n
}
