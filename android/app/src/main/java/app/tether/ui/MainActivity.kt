package app.tether.ui

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import app.tether.R
import app.tether.helper.MicPath
import app.tether.adb.Adb
import app.tether.link.LinkService
import app.tether.update.UpdateUi

/**
 * The app's first screen. Until setup is done (or put off with Later) it walks through the steps one at a time: a
 * progress bar, the next step with its one button at the bottom, the others as a short list. After that it is Home:
 * whether calls work, what is wrong if they do not (with the fix), the paired devices and the call audio, and the way
 * to Pairing, Settings and Help.
 */
class MainActivity : Screen() {
    private var dialerRequestMessage: Int? = null

    /** Runtime permissions this Android version knows: Bluetooth ones from 12, notifications from 13. */
    private val perms = (
        (if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE) else emptyList()) +
        (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()) + listOf(
        Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS,
        Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.CALL_PHONE,
        Manifest.permission.ANSWER_PHONE_CALLS,
    )).toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (missingPerms().isEmpty()) LinkService.start(this) else requestPermissions(missingPerms(), 1)
    }

    override fun onResume() {
        super.onResume()
        updater.maybeCheckDaily()
        scheduleLiveRefresh()
    }

    override fun onPause() {
        liveHandler.removeCallbacks(liveRefresh)
        super.onPause()
    }

    private val liveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val liveRefresh = object : Runnable {
        override fun run() {
            if (app.hub.audio.running) render()
            liveHandler.postDelayed(this, 1000L)
        }
    }

    private fun scheduleLiveRefresh() {
        liveHandler.removeCallbacks(liveRefresh)
        liveHandler.postDelayed(liveRefresh, 1000L)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        LinkService.start(this)
        render()
    }

    private fun missingPerms() = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()

    // ------------------------------------------------------------------ setup steps

    private class Step(val icon: Int, val title: String, val body: String, val action: String, val done: Boolean,
                       val extra: String? = null, val run: () -> Unit)

    private fun steps(): List<Step> {
        val pm = getSystemService(PowerManager::class.java)
        val audioStep = if (Build.VERSION.SDK_INT >= 30)
            Step(R.drawable.ic_ui_wifi, getString(R.string.ui_step_audio_title), getString(R.string.ui_step_audio_body),
                getString(R.string.ui_step_audio_action), wirelessDebuggingDone(), getString(R.string.ui_step_audio_extra)) { startWirelessDebuggingPairing() }
        else
            Step(R.drawable.ic_ui_lan, getString(R.string.ui_step_audio_title), getString(R.string.adb_tcp_howto),
                getString(R.string.action_enable), tcpDebuggingOn() && Adb.hasSecureSettings(this)) { enableTcpAdb() }
        return listOf(
            Step(R.drawable.ic_ui_verified_user, getString(R.string.ui_step_perms_title), getString(R.string.ui_step_perms_body),
                getString(R.string.ui_allow), missingPerms().isEmpty()) { requestPermissions(missingPerms(), 1) },
            Step(R.drawable.ic_ui_call, getString(R.string.ui_step_dialer_title), getString(R.string.ui_step_dialer_body),
                getString(R.string.ui_set_default), app.sims.isDialer()) { requestDialerRole() },
            Step(R.drawable.ic_ui_battery_full, getString(R.string.ui_step_battery_title), getString(R.string.ui_step_battery_body),
                getString(R.string.ui_allow), pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            },
            *(if (Build.VERSION.SDK_INT >= 34) arrayOf(Step(R.drawable.ic_ui_call, getString(R.string.step_full_screen),
                getString(R.string.help_full_screen), getString(R.string.ui_allow),
                getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()) {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))) }
            }) else emptyArray()),
            audioStep,
            Step(R.drawable.ic_ui_qr_code_2, getString(R.string.ui_step_pair_title), getString(R.string.ui_step_pair_body),
                getString(R.string.ui_show_code), app.keys.isPaired) { startActivity(Intent(this, PairActivity::class.java)) },
        )
    }

    private var later: Boolean
        get() = app.prefs.getBoolean(PREF_SETUP_LATER, false)
        set(v) { app.prefs.edit().putBoolean(PREF_SETUP_LATER, v).apply() }

    override fun build() {
        val steps = steps()
        val next = steps.indexOfFirst { !it.done }
        if (next >= 0 && !later) setup(steps, next) else home(steps.count { !it.done })
    }

    private fun setup(steps: List<Step>, next: Int) {
        // Settings from the first step: language and appearance before anything else.
        topBar(getString(R.string.app_name), false,
            R.drawable.ic_ui_dialpad to { startActivity(Intent(this, DialerActivity::class.java)) },
            R.drawable.ic_ui_settings to { startActivity(Intent(this, SettingsActivity::class.java)) })
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            steps.forEachIndexed { i, s ->
                addView(View(this@MainActivity).apply {
                    background = shape(if (s.done) R.color.ok else if (i == next) R.color.accent else R.color.surface, 2)
                }, LinearLayout.LayoutParams(0, dp(4), 1f).apply { if (i > 0) marginStart = dp(4) })
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        content.addView(muted(getString(R.string.ui_step_of, next + 1, steps.size)), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) })

        val s = steps[next]
        content.addView(iconCircle(s.icon, Tone.ACCENT, 56).apply { (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(16) })
        content.addView(text(s.title, 22f, medium = true))
        content.addView(text(s.body, 14f, R.color.muted), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        s.extra?.let { content.addView(muted(it), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }) }
        if (next == 1 && !app.sims.isDialer()) dialerRequestMessage?.let {
            content.addView(text(getString(it), 12f, R.color.warn), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        // Without Wireless debugging (no Wi-Fi), TCP debugging from a computer does the same.
        if (s.icon == R.drawable.ic_ui_wifi) content.addView(link(getString(R.string.ui_use_tcp)) { enableTcpAdb() },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })

        spacer(24)
        val list = card()
        steps.forEachIndexed { i, st ->
            row(list, if (st.done) R.drawable.ic_ui_check else st.icon,
                if (st.done) Tone.OK else if (i == next) Tone.ACCENT else Tone.NEUTRAL, st.title,
                end = if (i == next) value(getString(R.string.ui_now), Tone.ACCENT) else null)
        }
        content.addView(link(getString(R.string.ui_setup_guide)) { openWeb(SETUP_GUIDE) },
            LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })

        primary(s.action) { s.run() }
        secondary(getString(R.string.ui_later)) { later = true; render() }
    }

    private fun home(left: Int) {
        topBar(getString(R.string.app_name), false,
            R.drawable.ic_ui_help to { startActivity(Intent(this, HelpActivity::class.java)) },
            R.drawable.ic_ui_settings to { startActivity(Intent(this, SettingsActivity::class.java)) })

        val svc = LinkService.running
        if (svc?.peripheral?.enabled == false) banner(R.drawable.ic_ui_bluetooth_disabled, getString(R.string.ui_bt_off_title),
            getString(R.string.ui_bt_off_body), getString(R.string.ui_open_settings)) {
            runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
        showProblems()
        // The phone's own dial pad and recent calls, for when no client is near.
        val phone = card()
        row(phone, R.drawable.ic_ui_dialpad, Tone.ACCENT, getString(R.string.main_phone), getString(R.string.ui_main_phone_sub),
            end = chevron()) { startActivity(Intent(this, DialerActivity::class.java)) }
        if (left > 0) {
            val c = card()
            row(c, R.drawable.ic_ui_schedule, Tone.ACCENT, getString(R.string.ui_finish_setup),
                resources.getQuantityString(R.plurals.ui_steps_left, left, left), end = chevron()) { later = false; render() }
        }

        // Status: the one thing to notice first.
        val conn = app.hub.conn
        val linked = conn?.isUp == true
        val ready = linked && helperRunning()
        val status = card()
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(iconCircle(when { ready -> R.drawable.ic_ui_check_circle; linked -> R.drawable.ic_ui_link; else -> R.drawable.ic_ui_smartphone },
            if (linked) Tone.OK else if (app.keys.isPaired) Tone.NEUTRAL else Tone.WARN, 48).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(12)
        })
        val names = app.keys.centrals().filter { c -> app.hub.targets().any { it.peerKey.contentEquals(c.key) } }.joinToString { it.name }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(getString(when {
            ready -> R.string.ui_ready
            linked -> R.string.ui_linked
            app.keys.isPaired -> R.string.ui_waiting
            else -> R.string.state_unpaired
        }), 16f, medium = true))
        texts.addView(muted(when {
            linked -> "${getString(R.string.ui_linked_sub, names.ifEmpty { "–" }, conn!!.transport.label)} · ${app.hub.audioLinkSummary(conn!!)}"
            app.keys.isPaired -> getString(R.string.ui_waiting_sub)
            else -> getString(R.string.ui_unpaired_sub)
        }))
        top.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        status.addView(top)

        // Two numbers worth a glance: the paired devices and whether call audio works.
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val count = app.keys.centrals().size
        tiles.addView(tile(java.text.NumberFormat.getIntegerInstance().format(count), getString(R.string.ui_paired_devices), null) {
            startActivity(Intent(this, PairActivity::class.java))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        val audio = when {
            app.hub.helper.audioLevel() == "unavailable" -> getString(R.string.ui_audio_none) to Tone.WARN
            helperRunning() -> getString(R.string.ui_audio_working) to Tone.OK
            else -> getString(R.string.ui_audio_stopped) to Tone.WARN
        }
        tiles.addView(tile(audio.first, getString(R.string.ui_call_audio), audio.second) {
            startActivity(Intent(this, HelpActivity::class.java))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        content.addView(tiles, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        thisPhone()

        val more = card()
        row(more, R.drawable.ic_ui_mic, Tone.NEUTRAL, getString(R.string.ui_mic_title), getString(when (app.hub.audio.mic) {
            MicPath.Setting.MUTE -> R.string.ui_mic_muted
            MicPath.Setting.OPEN -> R.string.ui_mic_open
            else -> R.string.ui_mic_out
        }), end = chevron()) { startActivity(Intent(this, SettingsActivity::class.java)) }
        row(more, R.drawable.ic_ui_download, Tone.NEUTRAL, getString(R.string.ui_version, versionName()),
            UpdateUi.status(this, updater) ?: getString(R.string.ui_updates_tap), end = chevron()) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        content.addView(muted(getString(R.string.ui_keep_charging)).apply {
            textAlignment = View.TEXT_ALIGNMENT_CENTER; setPadding(dp(16), dp(8), dp(16), 0)
        })
        githubFooter()

        primary(getString(if (app.keys.isPaired) R.string.ui_pair_another else R.string.ui_pair_iphone)) {
            startActivity(Intent(this, PairActivity::class.java))
        }
    }

    /**
     * This phone at a glance, as the iPhone sees it: each SIM's network, type and signal, and the battery. The phone
     * sits in a bag; this is how its owner checks it is still fit to carry the calls.
     */
    private fun thisPhone() {
        val c = card()
        header(c, getString(R.string.ui_this_phone))
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cells = ArrayList<View>()
        for (sim in app.sims.sims()) {
            val service = sim.optString("service", "in") == "in"
            val label = getString(R.string.ui_sim_n, sim.optInt("slot") + 1)
            val sub = if (service) listOfNotNull(sim.optString("net").takeIf { it.isNotEmpty() }).joinToString() else getString(R.string.ui_no_service)
            cells += cell(label, sim.optString("carrier").ifEmpty { sim.optString("name") }, sub, if (service) Tone.OK else Tone.WARN,
                if (service) sim.optInt("signal") else null)
        }
        val bat = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.let { it.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, 0) * 100 / maxOf(1, it.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)) } ?: 0
        val plugged = (bat?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        cells += cell(getString(R.string.ui_battery), java.text.NumberFormat.getPercentInstance().format(level / 100.0),
            getString(if (plugged) R.string.ui_charging else R.string.ui_not_charging), if (plugged || level > 30) Tone.OK else Tone.WARN, null)
        cells.chunked(2).forEach { pair ->
            grid.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                pair.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = dp(8) }) }
                if (pair.size == 1) addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = dp(8) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        c.addView(grid, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
    }

    /** One SIM or the battery: a dot and a small label, the value large, a detail under it, and signal bars for a SIM. */
    private fun cell(label: String, valueText: String, detail: String, tone: Tone, signal: Int?) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12))
        background = shape(R.color.background, 16)
        val head = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(View(this@MainActivity).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(col(if (tone == Tone.OK) R.color.ok else R.color.warn))
            }
        }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        head.addView(muted(label), LinearLayout.LayoutParams(0, -2, 1f))
        if (signal != null) head.addView(bars(signal))
        addView(head)
        addView(text(valueText, 16f, medium = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        if (detail.isNotEmpty()) addView(muted(detail))
    }

    /** Four signal bars, the first [level] (0–4) filled. */
    private fun bars(level: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        contentDescription = "$level/4"
        for (i in 1..4) addView(View(this@MainActivity).apply {
            background = shape(if (i <= level) R.color.ok else R.color.muted, 1, if (i <= level) 255 else 80)
        }, LinearLayout.LayoutParams(dp(3), dp(3 + i * 3)).apply { if (i > 1) marginStart = dp(2) })
    }

    /** A card with a large value over a small label: the value is what matters. */
    private fun tile(valueText: String, label: String, tone: Tone?, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12))
        background = shape(R.color.surface, 20)
        foreground = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let { a -> a.getDrawable(0).also { a.recycle() } }
        addView(text(valueText, 22f, when (tone) { Tone.OK -> R.color.ok; Tone.WARN -> R.color.warn; else -> R.color.text }, medium = true))
        addView(muted(label))
        setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------------ default phone app

    @Suppress("DEPRECATION") // The platform role and legacy Telecom APIs both return an Activity result.
    private fun requestDialerRole() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= 29) {
                val roles = getSystemService(RoleManager::class.java)
                if (roles == null || !roles.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                    dialerRequestMessage = R.string.dialer_role_unavailable
                    Log.w("Tether", "Default dialer role unavailable on SDK ${Build.VERSION.SDK_INT}")
                    render()
                    return
                }
                roles.createRequestRoleIntent(RoleManager.ROLE_DIALER)
            } else {
                Intent(android.telecom.TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(android.telecom.TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
            }
            dialerRequestMessage = null
            startActivityForResult(intent, REQUEST_DIALER_ROLE)
        } catch (e: ActivityNotFoundException) {
            dialerRequestUnavailable(e)
        } catch (e: SecurityException) {
            dialerRequestUnavailable(e)
        }
    }

    private fun dialerRequestUnavailable(e: RuntimeException) {
        Log.w("Tether", "Could not open default dialer request", e)
        dialerRequestMessage = R.string.dialer_role_request_failed
        render()
    }

    @Deprecated("The platform role request uses the Activity result API.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_DIALER_ROLE) return
        val held = app.sims.isDialer()
        Log.i("Tether", "Default dialer request: result=$resultCode held=$held sdk=${Build.VERSION.SDK_INT}")
        dialerRequestMessage = dialerRoleMessage(held, resultCode)
        render()
        if (held) app.hub.refresh()
    }

    private companion object {
        const val REQUEST_DIALER_ROLE = 2
        const val PREF_SETUP_LATER = "ui_setup_later"
    }
}

internal fun dialerRoleMessage(held: Boolean, resultCode: Int): Int? = when {
    held -> null
    resultCode == Activity.RESULT_OK -> R.string.dialer_role_unconfirmed
    else -> R.string.dialer_role_not_granted
}
