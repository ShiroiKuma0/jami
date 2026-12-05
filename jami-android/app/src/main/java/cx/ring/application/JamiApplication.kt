/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.application

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.*
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.bumptech.glide.Glide
import cx.ring.BuildConfig
import cx.ring.service.ActiveServiceMonitor
import cx.ring.backup.AccountDataBackup
import cx.ring.backup.JamiBackupAgent
import cx.ring.backup.PortableSettingsBackup
import cx.ring.service.ConnectionService
import cx.ring.R
import cx.ring.service.DRingService
import cx.ring.service.JamiJobService
import cx.ring.service.PeerTunnelForegroundService
import cx.ring.linkpreview.LinkPreview
import cx.ring.services.AndroidExposedServicesService
import cx.ring.services.CallServiceImpl.Companion.CONNECTION_SERVICE_TELECOM_API_SDK_COMPATIBILITY
import cx.ring.services.DaemonNetworkMonitor
import cx.ring.utils.AndroidFileUtils
import cx.ring.views.AvatarFactory
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.BehaviorSubject
import net.jami.daemon.JamiService
import net.jami.services.*
import java.io.File
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named


abstract class JamiApplication : Application() {
    companion object {
        private val TAG = JamiApplication::class.java.simpleName
        const val DRING_CONNECTION_CHANGED = BuildConfig.APPLICATION_ID + ".event.DRING_CONNECTION_CHANGE"
        const val PERMISSIONS_REQUEST = 57
        /** See startNetworkMonitoring(): the fork keeps connectivity handling in DRingService. */
        private const val FORK_MONITORS_NETWORK_IN_SERVICE = true
        private val RINGER_FILTER = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION)
        var instance: JamiApplication? = null

        // ---- Background battery optimization timings ------------------------------------------
        private const val BACKGROUND_DEACTIVATION_DELAY_MS = 5_000L
        // Recheck interval while a call is active (less aggressive than the base delay).
        private const val CALL_ACTIVE_RECHECK_MS = 30_000L
        // Grace windows keeping accounts active after a background push; calls get longer.
        private const val PUSH_GRACE_MS = 30_000L
        private const val CALL_PUSH_GRACE_MS = 60_000L
        // Upper bound for one continuous background-active episode under sustained pushes.
        private const val MAX_BACKGROUND_ACTIVE_MS = 10 * 60_000L
        // SK-WAKE: how long after invoking the restore to read back how many accounts are still
        // asleep. Long enough for the account executor to have run it, short enough to sit inside
        // the grace window.
        private const val RESTORE_OBSERVE_MS = 4_000L
        // SK-DEFERWAKE: how far past the cooldown's end the deferred wake fires, and how long it
        // keeps the CPU awake for the restore and the answer.
        private const val DEFERRED_WAKE_MARGIN_MS = 2_000L
        private const val DEFERRED_WAKE_AWAKE_MS = 40_000L
        // Floor between two expiry-triggered wakes. Matched to NONCALL_RESTORE_COOLDOWN_MS so the
        // new path can never cost more restores than the noise path it sits beside: trial 6's 62
        // expirations in ten minutes buy exactly one.
        private const val EXPIRY_WAKE_MIN_INTERVAL_MS = 10 * 60_000L
        // Minimum time deactivated before a non-call push may restore accounts again. This is the
        // SLEEP FLOOR, and the net saving grows monotonically with it: restore costs a fixed
        // ~1-2.5 MiB per cycle while staying awake costs 11-83 MiB/h, so break-even is a 1-7 min
        // sleep and everything past that is profit. Raised 3 -> 10 min on 2026-07-31.
        private const val NONCALL_RESTORE_COOLDOWN_MS = 10 * 60_000L
        // Recheck cadence while the watchdog says the push leg is not proven — long enough that a
        // standing outage costs nothing, short enough to sleep soon after the leg comes back.
        private const val SLEEP_UNSAFE_RECHECK_MS = 60_000L
        // SK-SENDHOLD: how long a message that nobody has received yet keeps the accounts awake
        // after the app left the screen — three of dhtnet's 30 s waits for a device in doze, and
        // room for the late answer — and how often the hold looks whether it was delivered.
        private const val OUTGOING_HOLD_MS = 120_000L
        private const val OUTGOING_HOLD_RECHECK_MS = 10_000L
        // Longest single hold an automation caller may ask for (bridge_wake minutes are clamped).
        private const val MAX_AUTOMATION_HOLD_MS = 30 * 60_000L

        /**
         * Background account deactivation. The figures this comment carried until 2026-07-31
         * ("~13 MiB per sleep/wake round", "133 MiB/h") were NOT measurements and must not be
         * quoted again. What was observed on 2026-07-29 was a whole-app rate of ~133 MiB/h in a
         * window where deactivation happened to be on; the per-cycle 13 MiB was 133 / 10, a
         * division. That window ran on `+148`, which also carried the unbounded 68-listener
         * presence set (bounded to <=24/account by `e6f32c7be`), the pre-veto watchdog
         * false-wedging and re-subscribing everything several times an hour, and the trust-request
         * confirmation storm (49% of CPU samples, fixed in `+156`). None of those exist now.
         *
         * What IS established, from the code and the 2026-07-30/31 SK-PROXYDIAG windows:
         *
         *  - Deactivation is INVISIBLE TO THE NETWORK. `doUnregister` sends the proxy nothing: no
         *    UNSUBSCRIBE, no put cancellation. The proxy keeps re-announcing our DeviceAnnouncement
         *    and keeps its own DHT listen and push subscription alive for OP_TIMEOUT = 24 h. That
         *    is why wake-on-push works — and equally why sleeping cannot make peers stop dialling
         *    us. Deactivation DEFERS inbound cost; it does not reduce it.
         *  - The dominant cost is not subscription restore. Each account's own
         *    SHA1("peer:"+deviceId) holds ~60 PeerConnectionRequest values (10-min TTL, ~5.5
         *    inbound dials/min), and a push carries only value ids, so the client re-GETs the WHOLE
         *    key each time. Measured 2026-07-31: 148, 128 and 80 KiB per get on three of the four
         *    accounts, 81% of all inbound bytes. That cost is proportional to time spent AWAKE.
         *  - A restore re-downloads each of the ~48 listeners' full value set once (a first
         *    SUBSCRIBE omits `refresh`, so the server answers with a whole `dht_->get`). Estimated
         *    1-2.5 MiB including ICE/TLS re-establishment — NOT yet measured directly.
         *  - Break-even sleep is therefore roughly 1-7 min against an awake burn of 11-83 MiB/h.
         *  - One genuine reduction rather than deferral: ~35% of ICE transports are this phone's
         *    own four accounts dialling each other (997/2861 device-id occurrences), and since all
         *    proxy accounts sleep together, that whole component stops on both sides.
         *
         * Enabled 2026-07-31 together with the two changes that make it pay: noise pushes no longer
         * refresh [lastPushTime] (they were holding the awake window open, giving 77% awake), and
         * [NONCALL_RESTORE_COOLDOWN_MS] raised 3 -> 10 min. Do NOT restore the
         * `connectivityChanged(true)` that used to accompany the restore: `doRegister()` already
         * rebuilds the ConnectionManager and every swarm, and the beacon would put a 3 s kill
         * deadline on sockets a moment old.
         *
         * REVERT CRITERIA, measurable in one window now that the diag byte threshold is 0:
         *  - sum `listen req ... ENDED ... bytes=` across the burst after an "accounts awake again"
         *    line. That is the restore cost. If it exceeds ~4 MiB, set this back to false.
         *  - histogram `push key=... pt=`. If more than ~20% of pushes classify as call/message/sync
         *    the cooldown never governs, the duty cycle stays high and the win evaporates.
         *  - if the observed awake fraction does not fall below ~20%, something else is refreshing
         *    the grace window and this model is wrong.
         *
         * Deliberately a plain `val`, not a `const val`: a compile-time constant would fold the
         * guards below into dead code and draw "condition is always false" warnings on a file that
         * is in the built variant's lintVital scope.
         *
         * Briefly set false on 2026-09-12 and put back the same day (白い熊): the delivery failures
         * that prompted it surfaced only in the week of 2026-09-08, so a flag that has been true
         * since 2026-07-31 cannot be assumed to be their cause. Left ON so the SK-WAKE trace below
         * observes the duty cycle actually running. Measured that day, and still unexplained: with
         * the receiver backgrounded, a message from the other phone was not fetched for two minutes
         * while a push DID arrive; the foreground woke it and the message landed seconds later.
         */
        private val BACKGROUND_DEACTIVATION_ENABLED = true
    }

    @Inject
    @Named("DaemonExecutor") lateinit
    var mExecutor: ScheduledExecutorService

    @Inject lateinit
    var daemon: DaemonService

    @Inject lateinit
    var mAccountService: AccountService

    @Inject lateinit
    var mNotificationService: NotificationService

    @Inject lateinit
    var mCallService: CallService

    @Inject lateinit
    var hardwareService: HardwareService

    @Inject lateinit
    var mPreferencesService: PreferencesService

    @Inject lateinit
    var mDeviceRuntimeService: DeviceRuntimeService

    @Inject lateinit
    var mContactService: ContactService

    @Inject lateinit
    var mConversationFacade: ConversationFacade

    @Inject lateinit
    var peerServicesService: PeerServicesService

    @Inject lateinit
    var mExposedServicesService: ExposedServicesService

    private val ringerModeListener: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            ringerModeChanged(intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, AudioManager.RINGER_MODE_NORMAL))
        }
    }
    abstract val pushToken: Pair<String, String>?
    abstract val pushPlatform: String

    /** The push backend selection changed (dual-backend flavor) — re-register the selected token.
     *  No-op in single-backend flavors. Kept in the base so main-source callers stay flavor-safe. */
    open fun onPushBackendChanged() {}

    /** Rotate the push registration token (watchdog, repeat-wedge path): stale dhtproxy
     *  subscription generations keep pushing to the old token indefinitely — a fresh token
     *  orphans them upstream instead of at our battery/quota (2026-07-25). No-op unless the
     *  flavor's active backend supports rotation (FCM does). */
    open fun rotatePushToken() {}

    /** Ask for the push token again when none is held (SK-TOKENRETRY). Called at a network change.
     *  No-op unless the flavor's active backend fetches a token itself (FCM does). */
    open fun retryPushTokenIfMissing() {}

    /** Re-announce the token we already hold to the daemon, without deleting anything. The cheap,
     *  safe half of a push-leg repair: it fixes the case where the app's token is perfectly good
     *  but the daemon never registered it (e.g. a rotation that landed while every account was
     *  unregistered), and it costs nothing when the registration was fine all along. Only when
     *  this cannot be the explanation is the destructive [rotatePushToken] worth reaching for. */
    open fun refreshPushRegistration() {}

    var androidPhoneAccountHandle: PhoneAccountHandle? = null

    open fun activityInit(activityContext: Context) {}

    // ---- Background battery optimization -----------------------------------------------------
    // Hoisted out of the withFirebase flavor (2026-07-29). The shipped withUnifiedPush flavor never
    // carried it, so every account stayed fully active for as long as the process lived — measured
    // 145 pkt/s, 94 MB/h and a WiFi radio that slept 289 ms in two hours. Living in the base means
    // every flavor gets the same behaviour; it is inherently a no-op unless push is usable AND the
    // accounts ride the DHT proxy, since deactivateProxyAccountsForBackground() only touches
    // proxy-enabled accounts (full DHT has no push leg to be woken by).

    private val backgroundHandler = Handler(Looper.getMainLooper())

    /** True while an activity is visible. Must be read on the main thread. */
    private fun isAppVisible(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    /** Cached foreground state, readable from any thread (set on the main thread by the
     *  lifecycle observer). Push receivers use it to decide whether to escalate. */
    @Volatile var isForeground: Boolean = false
        private set

    // elapsedRealtime of the last background push or token refresh / last call push, used as grace
    // windows that keep accounts active long enough for the daemon to reconnect and deliver the
    // incoming call or message. Written from the push thread, read from the main thread.
    private val lastPushTime = AtomicLong(0L)
    private val lastCallPushTime = AtomicLong(0L)
    private val lastMessagePushTime = AtomicLong(0L)

    // SK-BRIDGEWAKE (2026-11-01): elapsedRealtime until which an automation caller (the SMS bridge)
    // asked the accounts to stay awake. Bridge traffic has no push of its own to wake us: a
    // bridge_send_text while every proxy account was asleep committed locally and then waited for
    // the next unrelated wake — 13 min measured for a message between two accounts on one phone.
    private val automationHoldUntil = AtomicLong(0L)

    /**
     * Wake every background-deactivated account now and keep them awake for [holdMs]. Called by
     * the bridge before it sends, and by `bridge_wake`. Returns how many accounts were asleep.
     * Holds only extend, never shorten, a window another caller already opened.
     */
    fun automationWake(holdMs: Long, reason: String): Int {
        val now = SystemClock.elapsedRealtime()
        val until = now + holdMs.coerceIn(0L, MAX_AUTOMATION_HOLD_MS)
        automationHoldUntil.accumulateAndGet(until) { a, b -> maxOf(a, b) }
        val asleep = asleepCount()
        if (!BACKGROUND_DEACTIVATION_ENABLED) return asleep
        wakeLog("automation wake ($reason) hold=${holdMs / 1000}s asleep=$asleep")
        backgroundHandler.post {
            backgroundHandler.removeCallbacks(deactivateRunnable)
            if (asleepCount() > 0) mAccountService.restoreProxyAccountsAfterBackground()
            // SK-EXECDIAG: does the daemon executor get past the restore it was just handed?
            if (cx.ring.utils.DiagPrefs.isOn(cx.ring.utils.DiagPrefs.Group.EXEC)) {
                val queued = SystemClock.elapsedRealtime()
                mExecutor.execute { diagLog("SK-EXECDIAG executor passed the restore (${SystemClock.elapsedRealtime() - queued} ms)") }
            }
            backgroundHandler.postDelayed(deactivateRunnable, BACKGROUND_DEACTIVATION_DELAY_MS)
        }
        return asleep
    }

    // Start of the current continuous background-active episode (0 when none). Bounds how long
    // sustained pushes can keep accounts active; only the first event records it.
    private val backgroundActiveSince = AtomicLong(0L)

    // elapsedRealtime of the last background deactivation (0 if none). Gates how soon a non-call
    // push may restore accounts again, breaking the restore/deactivate churn.
    private val lastBackgroundDeactivation = AtomicLong(0L)

    // elapsedRealtime of the last expiry-triggered wake (0 if none). Rate-limits the EXPIRY WAKE
    // path in onBackgroundPushReceived.
    private val lastExpiryWake = AtomicLong(0L)
    // SK-DEFERWAKE: when the first noise push was dropped inside the current cooldown (elapsed
    // realtime; 0 = none waits). See armDeferredWake.
    private val deferredNoiseAt = AtomicLong(0L)

    // SK-SENDHOLD: keeps the CPU up while an undelivered message holds the accounts awake. With
    // the screen off the phone would otherwise suspend and the accounts would be awake in name
    // only. Not reference-counted and always taken with a timeout, so it cannot outlive the hold.
    private val outgoingHoldLock: android.os.PowerManager.WakeLock? by lazy {
        try {
            (getSystemService(POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "shiroikuma:send-hold")
                .apply { setReferenceCounted(false) }
        } catch (e: Exception) {
            Log.w(TAG, "send hold: wake lock", e)
            null
        }
    }
    private var outgoingHoldActive = false

    /** Main thread. Takes or drops the send hold's wake lock and says so once per hold. */
    private fun setOutgoingHold(leftMs: Long) {
        val on = leftMs > 0
        try {
            if (on) outgoingHoldLock?.acquire(leftMs + 5_000L)
            else if (outgoingHoldActive) outgoingHoldLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "send hold: wake lock", e)
        }
        if (on != outgoingHoldActive) {
            outgoingHoldActive = on
            wakeLog(if (on) "send hold: an undelivered message keeps the accounts awake (${leftMs / 1000}s left)"
                    else "send hold: over")
        }
    }

    private val deactivateRunnable = Runnable {
        // Belt to scheduleBackgroundDeactivation's braces: guard the act itself, not only the
        // scheduling, so no caller can reach a teardown by posting this runnable directly.
        if (!BACKGROUND_DEACTIVATION_ENABLED) return@Runnable
        if (isAppVisible()) return@Runnable
        // Push no longer usable: restore accounts and fall back to always-connected behavior.
        if (!mPreferencesService.settings.enablePushNotifications || pushToken == null) {
            Log.d(TAG, "Push unavailable while backgrounded — restoring accounts")
            backgroundActiveSince.set(0L)
            mAccountService.restoreProxyAccountsAfterBackground()
            return@Runnable
        }
        val now = SystemClock.elapsedRealtime()
        val callGraceRemaining = lastCallPushTime.get() + CALL_PUSH_GRACE_MS - now
        val messageGraceRemaining = lastMessagePushTime.get() + PUSH_GRACE_MS - now
        val graceRemaining = maxOf(callGraceRemaining, messageGraceRemaining, lastPushTime.get() + PUSH_GRACE_MS - now)
        val automationHoldRemaining = automationHoldUntil.get() - now
        // SK-SENDHOLD: a message sent a moment ago that nobody has received yet. Before this the
        // accounts went to sleep five seconds after the app left the screen, with the message
        // still waiting for a device in doze to answer — it then left with the next wake, up to a
        // cooldown later. The bridge has had such a hold since its 13-minute delivery; a message
        // typed by hand had none.
        val outgoingHoldRemaining = mAccountService.undeliveredOutgoingHoldLeftMs(OUTGOING_HOLD_MS)
        setOutgoingHold(outgoingHoldRemaining)
        val episodeStart = backgroundActiveSince.get()
        val capReached = episodeStart != 0L && now - episodeStart >= MAX_BACKGROUND_ACTIVE_MS
        when {
            // Active/pending call or any running foreground service (file transfer, peer/hosted
            // tunnel, location sharing): keep accounts active and recheck until all sessions finish.
            mCallService.hasActiveCalls() || ActiveServiceMonitor.hasActiveServices() ->
                scheduleBackgroundDeactivation(CALL_ACTIVE_RECHECK_MS)
            // Call push still negotiating (not yet visible to hasActiveCalls): wait out its
            // grace window, also exempt from the cap.
            callGraceRemaining > 0 -> scheduleBackgroundDeactivation(callGraceRemaining)
            // An automation caller (the SMS bridge) holds the accounts awake: it sent, or is about
            // to, and delivery needs both ends up. Bounded by MAX_AUTOMATION_HOLD_MS per request.
            automationHoldRemaining > 0 -> scheduleBackgroundDeactivation(automationHoldRemaining)
            // The bridge's "keep awake" switch: a home phone on a charger whose whole job is to
            // relay must never sleep its accounts.
            cx.ring.automation.Bridge.keepAwake() -> scheduleBackgroundDeactivation(CALL_ACTIVE_RECHECK_MS)
            outgoingHoldRemaining > 0 ->
                scheduleBackgroundDeactivation(minOf(outgoingHoldRemaining, OUTGOING_HOLD_RECHECK_MS))
            messageGraceRemaining > 0 -> scheduleBackgroundDeactivation(messageGraceRemaining)
            // Recent push/token refresh: wait out the grace window unless the episode cap is reached.
            graceRemaining > 0 && !capReached -> scheduleBackgroundDeactivation(graceRemaining)
            // Never sleep into deafness: the watchdog knows when the push leg is not delivering
            // (dead endpoint, adaptive streaming-LISTEN mode, restricted network, a recovery still
            // settling). Deactivating there would leave nothing at all able to wake us, which is a
            // reliability failure, not a battery saving. Recheck instead of deactivating.
            !cx.ring.utils.ConnectionWatchdog.backgroundSleepSafe(this) -> {
                Log.d(TAG, "Background deactivation held — push leg not proven; rechecking")
                scheduleBackgroundDeactivation(SLEEP_UNSAFE_RECHECK_MS)
            }
            else -> {
                // Written out rather than `"literal" + if (…) … else ""`: that shape crashes lint's
                // Kotlin→UAST converter, and this file is in the built variant's lintVital scope.
                val capNote = if (capReached) " (background-active cap reached)" else ""
                Log.d(TAG, "App went to background with push enabled — deactivating accounts$capNote")
                // Open the non-call cooldown only when a real episode concludes; redundant
                // passes (no episode) must not slide it forward.
                if (episodeStart != 0L) lastBackgroundDeactivation.set(now)
                backgroundActiveSince.set(0L)
                wakeLog("deactivating accounts$capNote")
                mAccountService.deactivateProxyAccountsForBackground()
            }
        }
    }

    /** SK-WAKE diagnostic sink. Writes to the PERSISTENT recovery log rather than logcat, because
     *  EMUI drops this package's release Log.d/w — the reason the push→restore path has never been
     *  observable on-device. Timestamped here since appendRecoveryLog stores the line verbatim. */
    fun wakeLog(msg: String) {
        // Settings → Diagnostics → Push wake decisions (off by default).
        if (cx.ring.utils.DiagPrefs.isOn(cx.ring.utils.DiagPrefs.Group.WAKE)) diagLog("SK-WAKE $msg")
    }

    /** Ungated writer to the persistent recovery log, for diagnostics whose own switch was checked. */
    fun diagLog(line: String) = try {
        cx.ring.utils.UiPrefs.appendRecoveryLog(
            this,
            "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}  $line")
    } catch (e: Exception) {
        Log.w(TAG, "diagLog failed", e)
    }

    /** How many accounts the background optimization currently has asleep. */
    private fun asleepCount(): Int =
        try { mAccountService.backgroundDeactivatedIds().size } catch (e: Exception) { -1 }

    /**
     * Handles a push received while backgrounded: opens the grace window, restores accounts
     * (and reconnects for call/message pushes), then re-arms the deactivation check.
     */
    fun onBackgroundPushReceived(
        isCallPush: Boolean,
        isMessagePush: Boolean,
        isExpiration: Boolean = false,
        /** The expiry names a call/message type — see the EXPIRY WAKE block below. */
        isExpiredCallOrMessage: Boolean = false,
    ) {
        // SK-WAKE (2026-09-12, diagnostic): every decision on the push→restore path, to the
        // PERSISTENT recovery log — EMUI drops this package's release logcat, which is why this
        // path has never been observable on-device. Measured 2026-09-12: a backgrounded receiver
        // did not fetch a message at all; the push arrived and the accounts stayed asleep.
        wakeLog("push call=$isCallPush msg=$isMessagePush exp=$isExpiration asleep=${asleepCount()}")
        // Expired value: normally there is nothing to fetch or answer, so it is dropped.
        //
        // EXCEPT when we are asleep and the expiry names a call/message type (SK-WAKE fix,
        // 2026-09-12). Trial 6 measured the starvation this guards against: 62 pushes in ten
        // minutes, every one exp=true, ten of them carrying the real gitmessage type, 0 restores,
        // 0 wakes — the message never arrived. A sleeping client cannot fetch, so its key's values
        // age out, so the proxy has only expirations left to send it, so it stays asleep. Spending
        // ONE wake on that evidence breaks the loop; the rate limit keeps it from becoming the
        // restore/deactivate churn that NONCALL_RESTORE_COOLDOWN_MS exists to stop (a stream of 62
        // must still cost at most one restore).
        var expiryWake = false
        if (isExpiration) {
            val nowMs = SystemClock.elapsedRealtime()
            val last = lastExpiryWake.get()
            val due = last == 0L || nowMs - last >= EXPIRY_WAKE_MIN_INTERVAL_MS
            val asleep = asleepCount()
            if (isExpiredCallOrMessage && asleep > 0 && due && lastExpiryWake.compareAndSet(last, nowMs)) {
                expiryWake = true
                wakeLog("  → EXPIRY WAKE: asleep=$asleep and the expiry names a call/message — spending one restore")
            } else {
                wakeLog("  → DROPPED: expiration (named=$isExpiredCallOrMessage asleep=$asleep due=$due)")
                return
            }
        }
        // Background noise (neither call nor message): gated during the post-deactivation
        // cooldown to avoid re-feeding the reconnect churn. 0 means no deactivation yet.
        if (!isCallPush && !isMessagePush && !expiryWake) {
            val lastDeactivation = lastBackgroundDeactivation.get()
            if (lastDeactivation != 0L
                && SystemClock.elapsedRealtime() - lastDeactivation < NONCALL_RESTORE_COOLDOWN_MS
            ) {
                val left = NONCALL_RESTORE_COOLDOWN_MS - (SystemClock.elapsedRealtime() - lastDeactivation)
                // Only while the accounts sleep: awake, the request behind this push is being
                // answered right now, and a later wake for it would serve nothing (seen on the
                // first day, 2026-11-28: every wake drew such a push two seconds later).
                val armed = asleepCount() > 0 && armDeferredWake(left)
                wakeLog("  → DROPPED: noise inside cooldown (${left / 1000}s left, no restore${if (armed) "; one wake armed for the cooldown's end" else ""})")
                return
            }
        }
        // Whatever wakes the accounts now also serves a noise push that waited for the cooldown.
        deferredNoiseAt.set(0L)
        // Publish the grace window before cancelling: a deactivateRunnable already running
        // reads these atomics, and any deactivation it queues runs FIFO after the restore below.
        val now = SystemClock.elapsedRealtime()
        // Only a REAL delivery may hold the awake window open. Setting lastPushTime for noise too
        // was the whole reason deactivation looked worthless: speculative swarm dials push with an
        // empty `pt` (JamiAccount forces connType="" on the swarm path), they arrive ~35×/min, and
        // each one refreshed this clock — so once any noise push had woken us, graceRemaining never
        // lapsed and we stayed up until MAX_BACKGROUND_ACTIVE_MS. Measured duty cycle: 10 min awake
        // per 3 min asleep, i.e. 77% awake, at which point the optimization is break-even. The
        // restore cost is fixed per cycle while the awake cost is proportional to awake time, so
        // the objective is FEW, LONG sleeps — the opposite of what this produced.
        //
        // One exception (2026-11-26): the noise push that actually WAKES sleeping accounts — it
        // is past the cooldown, so at most one per NONCALL_RESTORE_COOLDOWN_MS — gets the ordinary
        // grace once. Without it the accounts were restored and deactivated again 5–7 s later
        // (six times on 2026-11-26): a full restore in which nothing could be fetched, and no
        // peer's request — a file pull, a sync — could be answered. Noise arriving while the
        // accounts are already awake still does not extend the window, so the trap above stays shut.
        val noiseWake = !isCallPush && !isMessagePush && !expiryWake && asleepCount() > 0
        if (noiseWake) wakeLog("  → noise past the cooldown wakes the accounts: one grace window")
        if (isCallPush || isMessagePush || expiryWake || noiseWake) lastPushTime.set(now)
        if (isCallPush) lastCallPushTime.set(now)
        // An expiry wake gets the ordinary message grace window: the fetch it exists to allow took
        // 3-54 s across the six trials, so a bare 5 s deactivation delay would re-sleep mid-fetch.
        if (isMessagePush || expiryWake) lastMessagePushTime.set(now)
        backgroundActiveSince.compareAndSet(0L, now)
        backgroundHandler.removeCallbacks(deactivateRunnable)
        backgroundHandler.post {
            // Call pushes always restore/reconnect; non-call pushes keep the push-availability
            // gate so a stale delivery after push was disabled cannot reactivate accounts.
            if (isCallPush || expiryWake
                || (mPreferencesService.settings.enablePushNotifications && pushToken != null)
            ) {
                val before = asleepCount()
                wakeLog("  → restore invoked (asleep=$before)")
                mAccountService.restoreProxyAccountsAfterBackground()
                // The restore runs on the account executor, so read the result a moment later
                // rather than inline — an unchanged count here is the interesting failure.
                backgroundHandler.postDelayed({
                    wakeLog("  → restore result: asleep $before → ${asleepCount()}")
                }, RESTORE_OBSERVE_MS)
                // No connectivityChanged() here. It was added in `+143` to rebuild sockets torn
                // down by background deactivation; with [BACKGROUND_DEACTIVATION_ENABLED] false
                // nothing tears them down, so there is nothing to rebuild — the premise expired.
                // What it still did was cost: connectivityChanged(true) fires a beacon with a 3 s
                // kill deadline on every peer socket of every account and re-maintains every
                // conversation's DRT buckets, ~17 times an hour, for sockets that were already up.
            } else {
                wakeLog("  → NO restore: enablePush=${mPreferencesService.settings.enablePushNotifications} token=${pushToken != null} (asleep=${asleepCount()})")
            }
            backgroundHandler.removeCallbacks(deactivateRunnable)
            if (BACKGROUND_DEACTIVATION_ENABLED)
                backgroundHandler.postDelayed(deactivateRunnable, BACKGROUND_DEACTIVATION_DELAY_MS)
        }
    }

    private fun deferredWakeIntent(): android.app.PendingIntent = android.app.PendingIntent.getBroadcast(
        this, 0, android.content.Intent(this, cx.ring.service.DeferredWakeReceiver::class.java),
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
    )

    /**
     * SK-DEFERWAKE (2026-11-28). A push without a type is "noise" and is dropped inside the
     * cooldown — but a peer on the full DHT cannot make its push carry a type: measured
     * 2026-11-28, the same connection request was stored on the public DHT both with and without
     * its `pt` field, and the proxy pushed the copy without it. Such a peer's request was then
     * answered only if it happened to be the first noise past a cooldown; one Slave's alive ping
     * failed 23 times out of 23 overnight. So the FIRST noise push dropped inside a cooldown is
     * remembered and buys exactly one wake at the cooldown's end — still at most one restore per
     * [NONCALL_RESTORE_COOLDOWN_MS], which is the bound the cooldown exists to keep. The request
     * is still on the DHT then (values live ten minutes) and is answered; the peer redials on the
     * late answer (SK-LATEANSWER). Returns whether this call armed the wake.
     */
    private fun armDeferredWake(cooldownLeftMs: Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!deferredNoiseAt.compareAndSet(0L, now)) return false
        return try {
            val am = getSystemService(ALARM_SERVICE) as android.app.AlarmManager
            val at = now + cooldownLeftMs.coerceAtLeast(0L) + DEFERRED_WAKE_MARGIN_MS
            val pi = deferredWakeIntent()
            val type = android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP
            try {
                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S || am.canScheduleExactAlarms())
                    am.setExactAndAllowWhileIdle(type, at, pi)
                else
                    am.setAndAllowWhileIdle(type, at, pi)
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(type, at, pi)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "deferred wake: arming failed", e)
            deferredNoiseAt.set(0L)
            false
        }
    }

    /** The cooldown in which a noise push was dropped is over ([cx.ring.service.DeferredWakeReceiver]). */
    fun onDeferredWake() {
        val since = deferredNoiseAt.getAndSet(0L)
        val asleep = asleepCount()
        if (since == 0L || asleep <= 0) {
            // Something else woke the accounts meanwhile, or the process is new: nothing is owed.
            wakeLog("deferred wake: nothing owed (pending=${since != 0L} asleep=$asleep)")
            return
        }
        // The alarm's own wake lock ends when its receiver returns; the restore and the answer to
        // the waiting request take longer than that.
        try {
            (getSystemService(POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "shiroikuma:deferred-wake")
                .acquire(DEFERRED_WAKE_AWAKE_MS)
        } catch (e: Exception) {
            Log.w(TAG, "deferred wake: wake lock", e)
        }
        wakeLog("deferred wake: the cooldown is over and a noise push waited ${(SystemClock.elapsedRealtime() - since) / 1000}s — waking once")
        onBackgroundPushReceived(isCallPush = false, isMessagePush = false)
    }

    /**
     * Schedules a delayed background deactivation, serialized through the main looper since
     * it is also called from the push service thread. The runnable re-schedules itself while
     * a call is active or a push grace window is open.
     */
    fun scheduleBackgroundDeactivation(delayMs: Long = BACKGROUND_DEACTIVATION_DELAY_MS) {
        // Off by measurement — see BACKGROUND_DEACTIVATION_ENABLED. Returning here (rather than
        // letting the runnable fire and decline) also keeps the main looper free of a wake-up per
        // push that could only ever decide to do nothing.
        if (!BACKGROUND_DEACTIVATION_ENABLED) return
        backgroundHandler.post {
            backgroundHandler.removeCallbacks(deactivateRunnable)
            backgroundHandler.postDelayed(deactivateRunnable, delayMs)
        }
    }

    /** A flavor just registered (or re-registered) its push token with the daemon: keep the
     *  accounts online long enough to re-announce it before the optimization shuts them down. */
    protected fun onPushTokenRegistered() {
        lastPushTime.set(SystemClock.elapsedRealtime())
        backgroundHandler.post {
            mAccountService.restoreProxyAccountsAfterBackground()
            if (!isAppVisible()) {
                hardwareService.connectivityChanged(true)
                scheduleBackgroundDeactivation(PUSH_GRACE_MS)
            }
        }
    }

    /** The flavor's push token became unusable: restore immediately (no-op if nothing was
     *  deactivated) so the accounts are never left asleep with no way to be woken. */
    protected fun onPushTokenLost() {
        mAccountService.restoreProxyAccountsAfterBackground()
    }

    // Guards against duplicate observer registration.
    private var lifecycleObserverRegistered = false
    private val processLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            isForeground = true
            backgroundHandler.removeCallbacks(deactivateRunnable)
            backgroundActiveSince.set(0L)
            // Unconditional restore: only touches the recorded set, a no-op otherwise.
            Log.d(TAG, "App came to foreground — reactivating accounts")
            mAccountService.restoreProxyAccountsAfterBackground()
            // Two-second connection polling is only worth paying for while something is on screen
            // (2026-07-30) — backgrounded, the only consumer is the dead-link alarm.
            mAccountService.setConnectionPollFast(true)
        }
        override fun onStop(owner: LifecycleOwner) {
            isForeground = false
            mAccountService.setConnectionPollFast(false)
            backgroundActiveSince.compareAndSet(0L, SystemClock.elapsedRealtime())
            scheduleBackgroundDeactivation()
        }
    }

    /** ProcessLifecycleOwner gives reliable app-wide foreground transitions across activity and
     *  configuration changes. Registered from [onCreate] so every flavor is covered. */
    private fun registerBackgroundOptimization() {
        if (lifecycleObserverRegistered) return
        lifecycleObserverRegistered = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(processLifecycleObserver)
    }

    protected open fun onRuntimeReady() {}

    /** Upstream 6ae921cb9 re-arms the Firebase flavor's background deactivation after a
     *  connectivity change; that policy lives in this base class in the fork, so the re-arm does too. */
    protected open fun onNetworkConnectivityChanged() {
        backgroundHandler.post { if (!isAppVisible()) scheduleBackgroundDeactivation() }
    }

    @Volatile
    private var runtimeInitialized = false
    private var runtimeRequested = false
    val isRuntimeReady: Boolean
        get() = runtimeInitialized && !JamiBackupAgent.isActive
    internal open val isDaemonRunning: Boolean
        get() = ::daemon.isInitialized && daemon.isStarted

    private val appInForeground = BehaviorSubject.createDefault(true)

    private var mBound = false
    private lateinit var networkMonitor: DaemonNetworkMonitor
    private val mConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, s: IBinder) {
            Log.d(TAG, "onServiceConnected: " + className.className)
            mBound = true
            // bootstrap Daemon
            //bootstrapDaemon();
        }

        override fun onServiceDisconnected(className: ComponentName) {
            Log.d(TAG, "onServiceDisconnected: " + className.className)
            mBound = false
        }
    }

    private fun ringerModeChanged(newMode: Int) {
        val mute = newMode == AudioManager.RINGER_MODE_VIBRATE || newMode == AudioManager.RINGER_MODE_SILENT
        mCallService.muteRingTone(mute)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AvatarFactory.clearCache()
        Glide.get(this).clearMemory()
        LinkPreview.clearCache()
    }

    fun bootstrapDaemon() {
        runtimeRequested = true
        val backupGeneration = JamiBackupAgent.generation
        if (!prepareRuntime()) return
        if (daemon.isStarted) {
            startNetworkMonitoring()
            return
        }
        Log.d(TAG, "bootstrapDaemon")
        mExecutor.execute {
            try {
                Log.d(TAG, "bootstrapDaemon: START")
                val started = synchronized(JamiBackupAgent.runtimeLock) {
                    if (!JamiBackupAgent.canStartRuntime(backupGeneration) || daemon.isStarted) {
                        false
                    } else {
                        daemon.startDaemon()
                        true
                    }
                }
                if (!started) return@execute

                // Check if the camera hardware feature is available.
                if (mDeviceRuntimeService.hasVideoPermission()) {
                    //initVideo is called here to give time to the application to initialize hardware cameras
                    Log.d(TAG, "bootstrapDaemon: At least one camera available. Initializing video...")
                    hardwareService.initVideo()
                            .onErrorComplete()
                            .subscribe()
                } else {
                    Log.d(TAG, "bootstrapDaemon: No camera available")
                }
                ringerModeChanged((getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode)
                registerReceiver(ringerModeListener, RINGER_FILTER)

                // load accounts from Daemon
                mAccountService.loadAccountsFromDaemon(mPreferencesService.hasNetworkConnected())
                // Sync embedded HTTP servers
                (mExposedServicesService as? AndroidExposedServicesService)?.syncAllAccounts()
                // Recover tunnels the daemon kept alive across a process restart
                peerServicesService.refreshActiveTunnels()
                if (mPreferencesService.settings.enablePushNotifications) {
                    pushToken.let { token -> if (token != null) mAccountService.setPushNotificationConfig(token.first, token.second, pushPlatform) }
                } else {
                    JamiService.setPushNotificationToken("")
                }
                sendBroadcast(Intent(DRING_CONNECTION_CHANGED).apply {
                    putExtra("connected", daemon.isStarted)
                })
                startNetworkMonitoring()
                scheduleRefreshJob()
                // A full-DHT phone stays present on the network: wake lock on power, timer on battery.
                cx.ring.utils.FullDhtKeepAlive.start(this, mAccountService)
            } catch (e: Exception) {
                Log.e(TAG, "DRingService start failed", e)
            }
        }
    }

    private fun scheduleRefreshJob() {
        Log.w(TAG, "JobScheduler: scheduling job")
        getSystemService(JobScheduler::class.java)
            .schedule(JobInfo.Builder(JamiJobService.JOB_ID, ComponentName(this, JamiJobService::class.java))
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(JamiJobService.JOB_INTERVAL, JamiJobService.JOB_FLEX)
                .build())
    }

    private fun startNetworkMonitoring() {
        // shiroikuma: connectivity monitoring stays in DRingService, where the fork's debounced
        // settle, path-change reconnect and watchdogs live. Running upstream's DaemonNetworkMonitor
        // (6ae921cb9) beside it would report every change to the daemon twice, and its immediate
        // onLost handling is exactly what the debounce replaced. DRingService calls
        // [notifyNetworkConnectivityChanged] instead, so upstream's re-arm hook still fires.
        if (FORK_MONITORS_NETWORK_IN_SERVICE) return
        Handler(mainLooper).post {
            if (!isRuntimeReady || !isDaemonRunning) return@post
            if (!::networkMonitor.isInitialized) {
                networkMonitor = DaemonNetworkMonitor(
                    this, { isRuntimeReady && isDaemonRunning },
                    mAccountService, mCallService, hardwareService, mPreferencesService,
                    ::onNetworkConnectivityChanged
                )
            }
            networkMonitor.start()
        }
    }

    /** Called by DRingService after it has pushed a connectivity state to the daemon. */
    fun notifyNetworkConnectivityChanged() = onNetworkConnectivityChanged()

    internal fun resumeAfterBackup() {
        if (runtimeRequested) bootstrapDaemon()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Settings → Diagnostics: load the switches and hand the daemon its mask BEFORE anything logs.
        cx.ring.utils.DiagPrefs.init(this)
        cx.ring.utils.MemDiag.init(this)
        // …and move every old diagnostic file into files/diag/ (off the main thread, idempotent).
        cx.ring.utils.DiagFiles.init(this)
        cx.ring.utils.ConnTrace.init(this)
        cx.ring.utils.PresenceLog.init(this)
        // SMS-over-Jami bridge: tap the daemon callbacks before any account loads (cx.ring.automation.Bridge).
        cx.ring.automation.Bridge.install(this)
        setupActivityListener()
        // shiroikuma: start the daemon with the process, as before upstream 31ab7c557 made it
        // wait for the first activity or push. The fork's watchdog alarms, automation receivers
        // and boot path all assume a process that is up has a daemon; upstream's backup gate
        // still holds, since bootstrapDaemon() declines while JamiBackupAgent is active.
        bootstrapDaemon()
    }

    fun prepareRuntime(): Boolean {
        if (JamiBackupAgent.isActive) return false
        if (Looper.myLooper() != mainLooper) {
            val preparation = FutureTask { prepareRuntime() }
            Handler(mainLooper).post(preparation)
            return preparation.get()
        }
        try {
            if (AccountDataBackup.hasPending(this)) {
                check(!isDaemonRunning) { "Account restore requires a stopped daemon" }
                AccountDataBackup.applyPending(this)
            }
            if (PortableSettingsBackup.applyPending(this)) {
                mPreferencesService.reloadSettings()
                mPreferencesService.loadDarkMode()
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Unable to complete device restore; runtime startup deferred", exception)
            return false
        }
        if (runtimeInitialized) return true
        LinkPreview.init(this)

        // Re-assert the user's chosen app language. Some ROMs (EMUI) don't keep the system
        // per-app locale across a sideload update, so we store the choice ourselves (UiPrefs) and
        // re-apply it here on every start — done in Application.onCreate so no activity flashes.
        cx.ring.utils.UiPrefs.getAppLanguage(this)?.let { tag ->
            val current = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().toLanguageTags()
            if (current != tag) androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
                if (tag.isEmpty()) androidx.core.os.LocaleListCompat.getEmptyLocaleList()
                else androidx.core.os.LocaleListCompat.forLanguageTags(tag))
        }
        // One-time: clear a stale connection-dot colour left over from when STATUS_ONLINE/OFFLINE
        // meant the account online/offline icon (green/grey) rather than the dot's connected/
        // disconnected states (yellow/red). After this the new defaults show; re-customising sticks.
        if (cx.ring.utils.UiPrefs.needsDotColorMigration(this)) {
            cx.ring.utils.ColorPrefs.reset(this, cx.ring.utils.ColorPrefs.STATUS_ONLINE)
            cx.ring.utils.ColorPrefs.reset(this, cx.ring.utils.ColorPrefs.STATUS_OFFLINE)
            cx.ring.utils.UiPrefs.setDotColorMigrated(this)
        }

        // Launch logging if previously set up by user (info is stored in shared preferences).
        // Subscribe on it (first element) to initialize pipe construction.
        if (hardwareService.mPreferenceService.isLogActive)
            hardwareService.startLogs().firstElement().subscribe()

        if (!BuildConfig.DEBUG) {
            // Set a default exception handler for RxJava.
            // Most of these errors bubble up here because the original Rx flow was normally disposed, and can be
            // safely ignored. In some cases this might hide real bugs so we only do that in production.
            RxJavaPlugins.setErrorHandler { e -> Log.e(TAG, "Unhandled RxJava error", e) }
        }

        // Initialize the Android Telecom API if available
        if (Build.VERSION.SDK_INT >= CONNECTION_SERVICE_TELECOM_API_SDK_COMPATIBILITY) {
            Schedulers.computation().scheduleDirect {
                getSystemService<TelecomManager>()?.let { telecomService ->
                    try {
                        val componentName = ComponentName(this, ConnectionService::class.java)
                        val handle = PhoneAccountHandle(componentName, ConnectionService.HANDLE_ID)
                        //telecomService.unregisterPhoneAccount(handle)
                        telecomService.registerPhoneAccount(
                            PhoneAccount.Builder(handle, getString(R.string.app_name))
                                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                                //.setCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING)
                                .setHighlightColor(getColor(R.color.color_primary_dark))
                                .addSupportedUriScheme("ring")
                                .addSupportedUriScheme("jami")
                                .addSupportedUriScheme("swarm")
                                .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
                                .build())
                        androidPhoneAccountHandle = handle
                        Log.d(TAG, "Registered Telecom API with handle $handle")
                    } catch (e: Exception) {
                        Log.e(TAG, "Can't register the Telecom API", e)
                    }
                }
            }
        }

        mPreferencesService.loadDarkMode()
        Completable.fromAction {
            val caRootFile = getString(R.string.ca_root_file)
            val dest = File(filesDir, caRootFile)
            AndroidFileUtils.copyAsset(assets, caRootFile, dest)
            Os.setenv("CA_ROOT_FILE", dest.absolutePath, true)

            val path = AndroidFileUtils.ringtonesPath(this)
            val defaultRingtone = File(path, getString(R.string.ringtone_default_name))
            val defaultLink = File(path, "default.opus")
            if (!defaultRingtone.exists()) {
                AndroidFileUtils.copyAssetFolder(assets, "ringtones", path)
            }
            if (!defaultLink.exists()) {
                AndroidFileUtils.linkOrCopy(defaultRingtone.absolutePath, defaultLink.absolutePath)
            }
        }
            .subscribeOn(Schedulers.io())
            .subscribe()
        runtimeInitialized = true
        setupBackgroundServiceListener()
        registerBackgroundOptimization()
        onRuntimeReady()
        return true
    }

    fun startDaemon(activityContext: Context) {
        if (!prepareRuntime()) return
        bootstrapDaemon()
        if (!DRingService.isRunning) {
            try {
                if (mPreferencesService.settings.enablePermanentService) {
                    startForegroundService(Intent(this, DRingService::class.java))
                } else {
                    startService(Intent(this, DRingService::class.java))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error starting daemon service")
            }
        }
        bindDaemon()
        activityInit(activityContext)
    }

    fun bindDaemon() {
        if (!prepareRuntime()) return
        if (!mBound) {
            try {
                bindService(Intent(this, DRingService::class.java), mConnection, BIND_AUTO_CREATE or BIND_IMPORTANT or BIND_ABOVE_CLIENT)
            } catch (e: Exception) {
                Log.w(TAG, "Error binding daemon service")
            }
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        instance = null
    }

    private fun setupActivityListener() {
        var startedActivityCount = 0

        cx.ring.sk.SkTheme.install(this)   // 白い熊: the black-yellow theme, before any screen is built
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, bundle: Bundle?) {
                bootstrapDaemon()
            }

            override fun onActivityCreated(activity: Activity, bundle: Bundle?) {
                bootstrapDaemon()
                if (!isRuntimeReady) return
                if (mPreferencesService.settings.isRecordingBlocked) {
                    activity.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            override fun onActivityStarted(activity: Activity) {
                startedActivityCount++
                if (startedActivityCount == 1) appInForeground.onNext(true)
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = maxOf(0, startedActivityCount - 1)
                if (startedActivityCount == 0) appInForeground.onNext(false)
            }

            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, bundle: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun setupBackgroundServiceListener() {
        Observable.combineLatest(
            appInForeground,
            peerServicesService.observeAnyActiveTunnel(),
            mExposedServicesService.observeHostingActive(),
        ) { inForeground, hasTunnels, hasHosting -> !inForeground && (hasTunnels || hasHosting) }
            .distinctUntilChanged()
            .switchMap { shouldRun ->
                if (shouldRun) Observable.just(true).delay(300, TimeUnit.MILLISECONDS)
                else Observable.just(false)
            }
            .subscribe { shouldRun ->
                if (shouldRun) {
                    try {
                        ContextCompat.startForegroundService(
                            this, Intent(this, PeerTunnelForegroundService::class.java)
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Cannot start tunnel foreground service: ${e.message}")
                    }
                } else {
                    stopService(Intent(this, PeerTunnelForegroundService::class.java))
                }
            }
    }
}