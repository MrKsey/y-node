package com.yggnode.app.vpn

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yggnode.app.R
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import yggnode.Node
import yggnode.Yggnode

/**
 * The Yggdrasil tunnel.
 *
 * The service owns the TUN descriptor, the Yggdrasil node, the data path and the
 * peer supervisor. The Flutter UI never talks to it directly: it writes settings
 * and the peer list into [Prefs], asks the service to connect, and follows
 * [VpnState] for everything else. That keeps the tunnel alive when the activity
 * is gone.
 */
class YggVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.yggnode.app.action.CONNECT"
        const val ACTION_DISCONNECT = "com.yggnode.app.action.DISCONNECT"
        const val ACTION_WAKEUP = "com.yggnode.app.action.WAKEUP"

        /** Starts the service without a tunnel: the app comes back in the
         *  notification panel after a boot and waits for the user. */
        const val ACTION_IDLE = "com.yggnode.app.action.IDLE"

        /** Marks a connect that came from the panel instead of the UI. A
         *  failure then has to stay visible: the activity is not on screen to
         *  show the error. */
        const val EXTRA_FROM_PANEL = "com.yggnode.app.extra.FROM_PANEL"

        private const val CHANNEL_ID = "y_node_tunnel"
        private const val ALERTS_CHANNEL_ID = "y_node_alerts"
        private const val NOTIFICATION_ID = 1001
        private const val FAILURE_NOTIFICATION_ID = 1002
        private const val WAKEUP_REQUEST = 42

        /** How many times the tun is requested before the connect is given up.
         *  Right after a reboot the system can refuse the interface for a
         *  moment, and the panel action used to fail on the first try. */
        private const val ESTABLISH_ATTEMPTS = 3
        private const val ESTABLISH_RETRY_MS = 1_500L

        /** While the screen is off the CPU is allowed to suspend, and the Go
         *  timers of the node — the peer supervisor and the exit health loop —
         *  then run only when something else wakes the device. The alarm buys
         *  them a short slot every five minutes; traffic wakes the CPU by
         *  itself, so this is a keep-alive for the idle case, not part of the
         *  data path. A dead peer is allowed to sit for a while at night: the
         *  data path only needs one live link, and the supervisor swaps the
         *  rest on the next slot. */
        private const val SCREEN_OFF_WAKEUP_INTERVAL_MS = 300_000L

        /** With "Save battery" the timers are allowed to lag much more: the
         *  tunnel itself does not depend on them, only their freshness does. */
        private const val SCREEN_OFF_WAKEUP_INTERVAL_SAVING_MS = 900_000L

        /** How long the screen may stay off before the peer links are recreated
         *  on wake. Shorter sleeps are handled by the wake alarm; a longer one
         *  can leave a TCP link in a state the core never notices. */
        private const val SLEEP_RESTART_MS = 120_000L

        /** How often a sleeping service re-reads the real screen state. Some
         *  vendor builds drop ACTION_SCREEN_ON after a deep sleep, and the
         *  cached "off" value then keeps the UI timers parked and the peers of
         *  the "exit node only" mode dropped until the window is opened. The
         *  poll is a flag read on the main thread; it does not keep the CPU up. */
        private const val SCREEN_POLL_MS = 15_000L

        /** Consecutive exit health polls that may find the node unreachable
         *  before its link is recreated. One failed poll can be a hiccup. */
        private const val EXIT_UNREACHABLE_BEFORE_RESTART = 2

        /** Gap between two health polls while the active exit is silent and the
         *  screen is off. The five-minute alarm slot made the ladder wait two
         *  slots before it recreated the link, so every app sat on the direct
         *  connection for minutes after a single dead path. */
        private const val EXIT_SILENT_RECHECK_MS = 15_000L

        /** How long the exit health loop waits while there is no network at all.
         *  Nothing can leave the phone, so a probe would only burn its budget;
         *  the network callback asks for a check as soon as the uplink is back. */
        private const val EXIT_OFFLINE_PAUSE_MS = 60_000L

        /** How many silent polls in a row keep the short gap. An exit that is
         *  really down must not cost more battery than the slow slot did: the
         *  ladder runs a full cycle in about four polls, and two cycles are
         *  plenty to tell a dead path from a dead exit. */
        private const val EXIT_SILENT_POLL_LIMIT = 8

        /** Gap before the repeated greeting of a cold probe. The first greeting
         *  of an alarm races the modem, and a second look a few seconds later
         *  costs one datagram instead of the whole five-minute slot. */
        private const val EXIT_COLD_RECHECK_MS = 3_000L

        /** Budget of one status request in the health loop. The Go bridge caps
         *  a single profile at the same value, so a silent exit cannot hold the
         *  loop for the sum of every profile. */
        private const val EXIT_CHECK_MS = 8_000L

        /** Budget of the fast first stage of the exit check: one SOCKS greeting
         *  over the same path the traffic uses. A lost route fails it quickly,
         *  while the status request waits its whole budget. It stays above two
         *  seconds: the first dial after a Doze wake crosses five hops while the
         *  radio is still waking, and a budget that short turned a slow wake
         *  into an outage and restarted the link the apps were using. */
        private const val EXIT_SOCKS_PROBE_MS = 4_000L

        /** Budget of the datagram that keeps the UDP relay of the exit open.
         *  It only runs while an association is already open, so it measures a
         *  warm relay: a few hundred milliseconds on a live path. */
        private const val EXIT_UDP_KEEPALIVE_MS = 4_000L

        /** The first wait after an exit link was recreated, and the cap it
         *  doubles up to while the exit stays unreachable. A node that is
         *  really offline must not be redialled every minute. */
        private const val EXIT_LINK_RESTART_MS = 60_000L
        private const val EXIT_LINK_RESTART_MAX_MS = 300_000L

        /** How close together the drop contexts of one burst may be. A
         *  screen-off drop closes every public link at once. */
        private const val DROP_DETAILS_GAP_MS = 1_000L

        /** How long a tunnel must be up before a lost exit path is treated as
         *  an outage. The first moments after a connect are a warm-up. */
        private const val EXIT_PATH_SETTLE_MS = 30_000L

        /** How long the path table after a route reset says nothing about the
         *  exit. A reset leaves the table empty by construction: the first
         *  request rebuilds the route, and the wake probe itself is that
         *  request. The log of a wake shows the exit answering 27 s after the
         *  reset, while an empty table at 21 s was read as a lost path and
         *  cost the exit session. */
        private const val ROUTES_SETTLE_MS = 45_000L

        /** The shortest gap between two route table drops caused by a failed
         *  DNS check. A resolver that is really down would otherwise drop the
         *  table on every check of the settings screen. */
        private const val DNS_RESET_GAP_MS = 60_000L

        /** How long without app traffic still counts as "nothing needs the
         *  exit". With the screen off the radio parks between slots, and a
         *  greeting that times out while no packet is waiting says nothing
         *  about the exit. */
        private const val EXIT_IDLE_QUIET_MS = 60_000L

        /** How soon the health is confirmed after the exit link was recreated
         *  because the core had no path to the exit. The link handshake takes
         *  about a second and the path follows it, so the ten-second stage
         *  pause would only keep the card on "Degraded" for nothing. */
        private const val EXIT_PATH_RECHECK_MS = 5_000L

        /** A failed exit poll that ran while its link was younger than this
         *  proves nothing: the status request raced the handshake of a fresh
         *  redial. The verdict is dropped and the poll is repeated instead.
         *  The window covers a rebuild that is still settling: the overlay
         *  aborted the first handshake 13.6 s after the node had started. */
        private const val EXIT_LINK_FRESH_MS = 20_000L

        /** How soon that repeated poll runs. The link is up by then, and the
         *  next regular slot may be five minutes away with the screen off. */
        private const val EXIT_FRESH_RECHECK_MS = 15_000L

        /** Wait between the steps of the exit recovery ladder. Each step is
         *  followed by one fresh health poll: a link that was just dialled has
         *  to be given a moment to handshake before the next step is blamed. */
        private const val EXIT_HEAL_STAGE_MS = 10_000L

        /** How long a rebuild waits before the node is started again. One
         *  second lets the old sockets close and the radio settle. */
        private const val REBUILD_DELAY_MS = 1_000L

        /** How long one overlay check may take. The check is a single request
         *  that has to leave the phone and come back through Yggdrasil, so a
         *  dead overlay costs this much and no more. The status API gets the
         *  same eight-second budget as the health poll; 2.5 seconds used to
         *  call a slow but live path dead. */
        private const val OVERLAY_PROBE_MS = 5_000L

        /** How long a freshly dialled link needs before the overlay check means
         *  anything: the handshake is a few round trips on a radio that may
         *  itself be waking up. */
        private const val OVERLAY_PROBE_SETTLE_MS = 1_500L

        /** The first overlay check of a wake. The user is looking at the screen
         *  at that moment, and a route that is really live answers in a couple
         *  of seconds; a miss only decides that the links are recreated, so it
         *  must not cost the full budget. */
        private const val OVERLAY_PROBE_WAKE_MS = 2_000L

        /** The budget of one resolver of the post-wake warm-up. The check is
         *  the same request the DNS tab makes; the app queries that follow
         *  then find a path that is already built. */
        private const val WARM_DNS_MS = 5_000L

        /** How long one wait of the post-restart exit probe lasts. The radio of
         *  a sleeping phone comes up after the CPU, so the fresh link may need
         *  several seconds before the exit answers; a probe that gives up after
         *  three seconds rebuilds the tunnel over a healthy exit. */
        private const val EXIT_LINK_PROBE_STEP_MS = 1_000L

        /** How many waits the post-restart exit probe gets: five seconds in
         *  total. The log shows the exit answering five seconds after the
         *  restart, when the old three-second budget had already failed. */
        private const val EXIT_LINK_PROBE_TRIES = 5

        /** Seconds between keepalive frames on an idle peer link. The setting
         *  no longer controls them: the links that carry no traffic still need
         *  their NAT mapping refreshed, and the value meant for the exit
         *  greeting must not leave every idle link to be dropped. */
        private const val PEER_KEEPALIVE_SEC = 25L

        /** Minimum gap between two rebuilds that were caused by a silent core.
         *  A stalled core is rare, but a rebuild loop would hide a real network
         *  problem and drain the battery. */
        private const val CORE_REBUILD_MIN_MS = 30_000L

        /** Long enough for one round of Go timers to run and for the exit
         *  health poll, whose budget is eight seconds, to answer. A lock of
         *  four seconds parked the CPU while the reply was still on its way,
         *  so the peer timeout of the server stayed armed until the next slot.
         *  The slot runs every five to nine minutes, and the extra eight
         *  seconds of CPU cost nothing noticeable. */
        private const val SCREEN_OFF_WAKE_LOCK_MS = 12_000L
        private const val DATA_ACTIVITY_REFRESH_MS = 1_000L

        /** How long the CPU is kept up after a burst of traffic with the screen
         *  off. The lock is renewed by every further burst, so a download keeps
         *  the CPU up for as long as it runs and the speed is never limited;
         *  the value only decides how long the tail after the last packet is
         *  covered, and a long tail is pure battery. */
        private const val DATA_ACTIVITY_WAKE_LOCK_MS = 3_000L
        private const val DATA_ACTIVITY_MIN_BYTES = 16 * 1024

        /** How long the CPU is kept up after a link died with the screen off.
         *  The core redials the link itself, but a parked radio times every
         *  attempt out and the tunnel waits for the next alarm slot. */
        private const val REDIAL_WAKE_LOCK_MS = 10_000L

        /** Minimum gap between two such wake locks. Every link of a sleeping
         *  radio dies at once, and the first drop already wakes the CPU for
         *  the whole burst. */
        private const val REDIAL_WAKE_GAP_MS = 30_000L

        /** How often the figures in the panel are refreshed while the window is
         *  hidden. The screen is on, so the notification is visible, and a
         *  download that ran for minutes used to show the same number for half
         *  a minute, which read as a frozen counter. Five seconds is what the
         *  panel of a download manager shows; a post still happens only when the
         *  text changed, so an idle tunnel costs nothing. */
        private const val HIDDEN_STATS_INTERVAL_MS = 5_000L

        /** How often the peer links are read while the window is hidden but the
         *  screen is on. The data path never waits for the supervisor: it only
         *  swaps a peer that died, and a minute of delay costs nothing while
         *  nobody watches the list. */
        private const val HIDDEN_PEER_INTERVAL_MS = 60_000L

        /** A background pool refill is a probe run: five candidates per round,
         *  eight seconds each, and at most a minute of it in total. */
        private const val POOL_PROBE_BATCH = 5
        private const val POOL_PROBE_TIMEOUT_MS = 8_000L
        private const val POOL_PROBE_BUDGET_MS = 60_000L

        /** How often the spanning tree is read for the transit counter. The
         *  number only moves when a peer changes its parent, so a few seconds
         *  of lag cost nothing. */
        private const val TRANSIT_INTERVAL_MS = 10_000L

        private const val MAX_REVOKE_ATTEMPTS = 5
        private const val REVOKE_SETTLE_MS = 2_000L
        private const val NETWORK_CHANGE_DEBOUNCE_MS = 1_500L
        private const val NETWORK_SETTLE_MS = 10_000L

        /** The address the apps of the allow list see as their own. It only
         *  exists inside the tunnel; tun2socks forwards the traffic behind it. */
        private const val FORWARD_ADDRESS = "10.111.222.1"

        /** The resolver the tunnel answers itself while an exit node is on. */
        private const val EXIT_DNS_ADDRESS = "10.111.222.2"

        @Volatile
        var isActive: Boolean = false
            private set

        @Volatile
        private var instance: YggVpnService? = null

        /** Pushes a peer list edited in the UI into the running supervisor. */
        fun applyPeers(peers: List<PeerEntry>, pool: List<PeerEntry>) {
            val service = instance ?: return
            service.supervisor?.applyUserPeers(peers)
            service.supervisor?.applyPool(pool)
        }

        /**
         * Re-applies the exit path keepalive after the settings changed. The
         * loop reads the interval from the prefs on every wait, so the new
         * value applies at once; a zero interval or "Save battery" stops the
         * loop and drops the CPU lock it held.
         */
        fun setPathKeepAlive() {
            instance?.applyPathKeepAlive()
        }

        /** Re-reads the live peer state right away, for the Refresh button. */
        fun refreshPeers() {
            instance?.supervisor?.requestCheck()
        }

        /** Re-reads the peer state and waits for the supervisor to finish the
         *  tick, so the UI can show the fresh list instead of a toast that
         *  arrives before anything was read. The overlay is checked first: a
         *  list of links that only look alive is exactly the state the button
         *  is meant to fix. */
        fun refreshPeersBlocking(timeoutMs: Int): Boolean {
            val service = instance ?: return false
            return service.refreshPeersOnDemand(timeoutMs.toLong())
        }

        /**
         * The window came back on screen. The service does not keep a reference
         * to the activity: this one call is enough to give the first frame real
         * figures instead of the ones from the moment it went away.
         */
        fun onUiShown() {
            instance?.applyUiShown()
        }

        /** The window is gone again: the timers may fall back to the slow pace. */
        fun onUiHidden() {
            instance?.applyUiHidden()
        }

        /**
         * Leaves the notification panel when the service only waits there: the
         * app was started at boot and the user turned that option off. A running
         * tunnel is never touched by this.
         */
        fun stopIdle() {
            val service = instance ?: return
            if (!service.idle) return
            service.idle = false
            service.stopForeground(STOP_FOREGROUND_REMOVE)
            service.stopSelf()
        }

        /** Checks the DNS servers through the running node. */
        fun checkDns(serversJson: String, timeoutMs: Int): String {
            val service = instance ?: return "[]"
            return try {
                val first = service.node.checkDNS(serversJson, timeoutMs.toLong())
                service.retryDeadResolvers(first, timeoutMs)
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "DNS check failed: ${t.message}")
                "[]"
            }
        }

        /** Reads an Yggdrasil page through the running node. */
        fun fetchUrl(url: String, timeoutMs: Int): String {
            val service = instance ?: return """{"error":"the tunnel is not running"}"""
            return try {
                service.node.fetchURL(url, timeoutMs.toLong())
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "page fetch failed: ${t.message}")
                """{"error":"${t.message}"}"""
            }
        }

        /** The exit state and profile health, as reported by the Go bridge. */
        fun exitStatus(): String {
            val service = instance ?: return ""
            return try {
                service.node.exitStatusJSON
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "exit status failed: ${t.message}")
                ""
            }
        }

        /**
         * Rebuilds the forwarding stack with the exit configuration in the
         * shared store. The Yggdrasil node and the TUN stay up; only forwarded
         * connections are reset.
         */
        fun applyExitConfig(): Boolean {
            val service = instance ?: return false
            return try {
                val current = service.prefs.settings()
                service.node.setExitConfig(
                    current.exitConfigJson(service.systemDnsServers()),
                )
                service.settings = current
                // Restart the health loop so a newly enabled exit is checked
                // right away and a disabled one stops being polled.
                service.startExitWatch()
                service.startPathKeepAlive()
                // The heading names the selected node: repaint it at once
                // instead of waiting for the next stats tick.
                service.updateNotification()
                ConnectionLog.append("SERVICE", "exit configuration applied")
                true
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "exit configuration failed: ${t.message}")
                false
            }
        }

        /** Asks one exit profile's status API whether this node is allowed.
         *  An empty id selects the active profile. A profile that does not
         *  answer gets the same link heal a wake does, in the background: the
         *  button returns the answer of this moment instead of waiting for a
         *  handshake it did not ask for. The automatic check that runs when the
         *  tunnel comes up passes heal = false: it only picks up the resolver
         *  the exit publishes, and a fresh tunnel is still handshaking its exit
         *  session, so a timeout there says nothing about the links. */
        fun checkExitProfiles(profileId: String, timeoutMs: Int, heal: Boolean = true): String {
            val service = instance
                ?: return """{"error":"the tunnel is not running"}"""
            return try {
                val raw = service.node.checkExitProfile(profileId, timeoutMs.toLong())
                if (heal) service.healExitOnDemand(raw, profileId)
                raw
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "exit check failed: ${t.message}")
                """{"error":"${t.message}"}"""
            }
        }

        /**
         * Checks the UDP relay of the active exit: a DNS query through the exit
         * and a QUIC handshake to the resolved address.
         */
        fun testExitUdp(timeoutMs: Int): String {
            val service = instance
                ?: return """{"ok":false,"state":"off","error":"the tunnel is not running"}"""
            return try {
                service.node.testExitUDP(timeoutMs.toLong())
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "UDP check failed: ${t.message}")
                """{"ok":false,"state":"error","error":"${t.message}"}"""
            }
        }

        /**
         * Checks IPv6 through the active exit: an HTTPS request to a literal
         * IPv6 address and an AAAA query over the UDP relay.
         */
        fun testExitIPv6(timeoutMs: Int): String {
            val service = instance
                ?: return """{"ok":false,"state":"off","error":"the tunnel is not running"}"""
            return try {
                service.node.testExitIPv6(timeoutMs.toLong())
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "IPv6 check failed: ${t.message}")
                """{"ok":false,"state":"error","error":"${t.message}"}"""
            }
        }

        /**
         * Reports the address a remote service sees for this device. "exit"
         * goes through the running exit node, so the answer is what websites
         * see while their traffic is carried by it.
         */
        fun publicIp(via: String, timeoutMs: Int): String {
            val service = instance
                ?: return """{"ok":false,"via":"$via","error":"tunnel_off"}"""
            return try {
                service.node.publicIP(via, timeoutMs.toLong())
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "public IP check failed: ${t.message}")
                """{"ok":false,"via":"$via","error":"native_error"}"""
            }
        }

        /** Redeems an invite token on one exit profile through the tunnel. */
        fun registerExit(profileId: String, invite: String, label: String = ""): String {
            val service = instance
                ?: return """{"ok":false,"error":"vpn_not_running"}"""
            val version = try {
                service.appVersion()
            } catch (_: Throwable) {
                "?"
            }
            val device = deviceName()
            val effectiveLabel = label.trim().ifEmpty { device }.take(32)
            return try {
                val raw = service.node.registerExit(
                    profileId,
                    invite,
                    device,
                    version,
                    effectiveLabel,
                )
                if (JSONObject(raw).optBoolean("ok", false)) {
                    // The exit answered, so the route is built: warm the UDP
                    // relay now instead of racing the first lookup.
                    service.exitRegistered = true
                    service.node.warmExit()
                }
                raw
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "exit registration failed: ${t.message}")
                """{"ok":false,"error":"native_error"}"""
            }
        }

        private fun deviceName(): String = try {
            Build.MODEL ?: "Android"
        } catch (_: Throwable) {
            "Android"
        }

        fun connect(context: Context) {
            val intent = Intent(context, YggVpnService::class.java).setAction(ACTION_CONNECT)
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Starts the service from a system event. With [connect] false it only
         * waits in the notification panel: that is what "start with the system"
         * means on Android, where the app has no tray.
         */
        fun start(context: Context, connect: Boolean) {
            val action = if (connect) ACTION_CONNECT else ACTION_IDLE
            val intent = Intent(context, YggVpnService::class.java).setAction(action)
            ContextCompat.startForegroundService(context, intent)
        }

        fun disconnect(context: Context) {
            val intent = Intent(context, YggVpnService::class.java).setAction(ACTION_DISCONNECT)
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    private lateinit var prefs: Prefs
    private var settings: Settings = Settings()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Everything that touches the Go node runs here. Starting the node,
     * building the TUN interface and stopping them all block for a while; doing
     * that on the main thread froze the UI and the platform channels with it.
     */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ygg-service").apply { isDaemon = true }
    }

    /** A background probe can run for a minute. It must never queue behind, or
     *  in front of, a connect or a teardown on [worker]: a disconnect has to
     *  happen at once even while the pool is being refilled. */
    private val poolWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ygg-pool").apply { isDaemon = true }
    }

    /** Link healing runs here. A probe and a redial can take half a minute, and
     *  neither the UI nor the connect path may wait for them. One thread keeps
     *  the heals ordered instead of closing the same link twice. */
    private val healWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ygg-heal").apply { isDaemon = true }
    }

    /** True while a link heal is running. The health ladder and the buttons
     *  must not redial the same links twice. */
    @Volatile
    private var healInFlight = false

    /** Snapshots for the drop line run here. The Go logger calls back on a
     *  goroutine of the core, and the peer table is an actor call that must not
     *  block it: a busy core would then stall the link it is reporting. */
    private val snapshotWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ygg-snapshot").apply { isDaemon = true }
    }

    /** Set as soon as a disconnect is requested, so a queued connect stops. */
    @Volatile
    private var stopRequested = false

    /** True once the system has destroyed the service; nothing may start then. */
    @Volatile
    private var destroyed = false

    private val node: Node by lazy {
        Yggnode.newNode().also { it.setLogger(goLogger) }
    }

    private val goLogger = object : yggnode.Logger {
        override fun log(level: String, message: String) {
            ConnectionLog.append("YGG/${level.uppercase(Locale.US)}", message)
            // A link that dies is the one moment worth a context line: the
            // error alone cannot tell a sleeping radio from a peer that closed
            // the socket. Only the core's own report is used, so a link that
            // reports both its disconnect and its error does not log twice.
            if (message.startsWith("Disconnected outbound")) {
                // A screen-off drop closes every public link at once: one line
                // of context is enough for the whole burst.
                val now = SystemClock.elapsedRealtime()
                if (now - lastDropDetailsAt > DROP_DETAILS_GAP_MS) {
                    lastDropDetailsAt = now
                    // The snapshot reads the peer table of the core. This
                    // callback runs on a goroutine of that same core, so the
                    // read happens off it: a stuck actor must not hold up the
                    // link that is being reported.
                    snapshotWorker.execute {
                        ConnectionLog.append("INFO", "link drop: ${linkDropDetails()}")
                    }
                }
                // The redial that follows a drop has to run while the radio is
                // awake. With the screen off the core's dials otherwise time
                // out until the next alarm slot, and a socket that was reset a
                // second ago keeps the tunnel down for minutes.
                mainHandler.post { keepCpuForRedial() }
            }
            // A redialled link has a fresh path, and the UDP association of the
            // exit may have died with the old one. Warming it here keeps the
            // first DNS query after a reconnect inside its budget. Before the
            // exit has registered the path is still being built by the first
            // request: the dial then loses the race and logs a false "exit is
            // not reachable", so the greeting is the signal to start.
            if (exitRegistered && message.startsWith("Connected outbound")) {
                worker.execute { node.warmExit() }
            }
        }
    }

    /**
     * Binds an upstream socket of the forwarding stack to the real network. The
     * stack dials on behalf of the apps in the allow list, so without this the
     * socket would be routed into the tunnel and back into the stack.
     */
    private val socketProtector = object : yggnode.Protector {
        override fun protect(fd: Long): Boolean {
            return try {
                protect(fd.toInt())
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "tun2socks socket not protected: ${t.message}")
                false
            }
        }
    }

    private var descriptor: ParcelFileDescriptor? = null
    private var bridge: TunBridge? = null
    private var supervisor: PeerSupervisor? = null
    private var networkMonitor: NetworkMonitor? = null
    private var screenMonitor: ScreenStateMonitor? = null
    private var statsThread: Thread? = null
    private var exitWatchThread: Thread? = null
    private var pathKeepAliveThread: Thread? = null

    /** Guards the sleep of the stats loop so a visible window can cut it short. */
    private val statsSleeper = Object()

    /** Guards the sleep of the exit health loop so a wake can cut it short. */
    private val exitSleeper = Object()

    @Volatile
    private var exitCheckRequested = false

    @Volatile
    private var screenInteractive = true

    @Volatile
    private var stopping = false

    /** True while the service waits in the notification panel without a
     *  tunnel, which is how the app runs after a boot with the switch on. */
    @Volatile
    private var idle = false

    /** True when the tunnel was closed because the screen went off and the
     *  user asked for that. The service stays in the panel: its screen
     *  receiver is the only way to hear that the screen is back, because
     *  ACTION_SCREEN_ON cannot be declared in the manifest. */
    @Volatile
    private var screenPaused = false

    /** When the screen went off, in elapsed-realtime millis. A long sleep can
     *  leave the peer links in a half-dead TCP state: the core has no keep-alive
     *  and no read deadline, so the links are recreated when the screen is back
     *  after [SLEEP_RESTART_MS]. Zero means the screen is on or the service was
     *  started with the screen already off. */
    private var screenOffAt = 0L

    /** True while the screen-off poll of [screenPollRunnable] is scheduled. */
    private var screenPollScheduled = false

    /** Consecutive exit health polls that found the active profile unreachable. */
    private var exitUnreachableCount = 0

    /** Silent polls in a row, including the ones the ladder already acted on.
     *  It decides how long the short retry gap stays on: reset by any poll that
     *  gets an answer, grows while the exit stays silent. */
    @Volatile
    private var exitSilentPolls = 0

    /** True when the last exit poll was aborted while the connection to the
     *  exit was being opened. The overlay stack reports "operation aborted"
     *  when the handshake is torn down locally, which is not a silent exit:
     *  one such poll is repeated, a second one is counted as a failure. */
    private var exitAbortedOnce = false

    /** True when the last poll found the greeting timed out while the core
     *  still had the exit path. That is the radio waking up, not a dead exit,
     *  and the poll is repeated once; a second miss in a row is a verdict. */
    private var exitColdOnce = false

    /** Earliest time the exit link may be recreated again, elapsed-realtime
     *  millis. A node that is really offline must not be redialled every poll. */
    private var nextExitLinkRestartAt = 0L

    /** The wait after an exit link restart, doubled while the exit stays down. */
    private var exitLinkRestartBackoffMs = EXIT_LINK_RESTART_MS

    /** How far the exit recovery ladder has gone: 0 nothing tried yet, 1 the
     *  pinned link was recreated, 2 every active link was recreated. The next
     *  silent poll rebuilds the whole tunnel and resets the ladder. */
    private var exitHealStage = 0

    /** True once the exit link was recreated after the core reported no path
     *  to the exit. A fresh poll that still finds no path rebuilds the whole
     *  tunnel: the route did not come back with a new link. */
    private var exitPathLinkTried = false

    /** True once the core state was logged for the current exit session, so
     *  the outage report has a baseline to compare its counters against. */
    private var exitBaselineLogged = false

    /** When the tunnel was last rebuilt because the core stopped answering,
     *  elapsed-realtime millis. A rebuild is heavy: a core that keeps stalling
     *  must not turn into a rebuild loop. */
    private var lastCoreRebuildAt = 0L

    /** How many nodes route their traffic through this one. Read from the
     *  spanning tree on the stats tick and shown in Diagnostics. */
    private var transitPeers = 0
    private var lastTransitAt = 0L

    /** True once the Go node of this service instance was started. The node
     *  has to be stopped on every teardown: a connect that failed after it was
     *  started used to leave it running, and the next attempt then started a
     *  second node with the same identity. */
    @Volatile
    private var nodeStarted = false

    /** True once the active exit confirmed a registration. Before that the
     *  route to the exit is still being built by the first request, so a UDP
     *  relay dial only spends its budget on the lookup. */
    @Volatile
    private var exitRegistered = false

    /** True when the running connect was requested from the panel. */
    @Volatile
    private var panelConnect = false

    @Volatile
    private var lastEstablishedAt = 0L

    /** When the route table of the core was last dropped, elapsed-realtime
     *  millis. The table is empty for the next seconds by construction, and a
     *  path query in that window says nothing about the exit. */
    @Volatile
    private var routesResetAt = 0L

    /** When the keepalive greeting last came back, elapsed-realtime millis.
     *  A screen-on probe that races the radio is not allowed to restart the
     *  links while the greeting proved the route a moment ago. */
    @Volatile
    private var lastKeepAliveOkAt = 0L

    /** When a failed DNS check last dropped the route table, elapsed-realtime
     *  millis. A resolver that is really down must not pay that price on every
     *  check of the settings screen. */
    @Volatile
    private var lastDnsResetAt = 0L

    /** True once the sleeping radio was reported for the current screen-off
     *  stretch, so one line per stretch is written instead of one per slot. */
    private var screenOffProbeQuiet = false

    /** The last peer snapshot the supervisor published. A link that dies is
     *  described from it: the core removes the dead link before anyone can ask
     *  again, so the uptime and the counters of a moment ago are the only
     *  evidence of whether it ever carried anything. */
    @Volatile
    private var lastPeersJson = ""

    /** When the drop context was last written, elapsed-realtime millis. */
    @Volatile
    private var lastDropDetailsAt = 0L

    /** When the CPU was last kept up for a redial after a link died. */
    private var lastRedialWakeAt = 0L

    /** True while a background pool refill is running on the worker. */
    @Volatile
    private var poolRefillRunning = false

    private var revokeAttempts = 0
    private var networkChangeScheduled = false
    private var lastNetworkChangeAt = 0L

    /**
     * The status and text of the notification that is already posted. The stats
     * thread wakes once a second, but the notification shows the same few words
     * and formatted byte counts, so posting it again when nothing visible has
     * changed is pure work on the main thread.
     */
    private var lastNotificationKey: String? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeAlarm: AlarmManager? = null
    private var wakePending: PendingIntent? = null
    private val releaseWakeLockRunnable = Runnable { releaseWakeLockIfIdle() }
    private var lastActivityAt = 0L
    private var bytesSinceRenew = 0

    /** When the last stats snapshot was built, in elapsed-realtime millis. */
    private var lastStatsPushAt = 0L

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        settings = prefs.settings()
        ConnectionLog.init(this, appVersion())
        ConnectionLog.enabled = settings.logging
        ConnectionLog.append("SERVICE", "service created")

        createChannel()

        networkMonitor = NetworkMonitor(this) { reason -> onUnderlyingNetworkChanged(reason) }
        networkMonitor?.start()

        screenMonitor = ScreenStateMonitor(this) { interactive -> onScreenStateChanged(interactive) }
        screenMonitor?.start()
        screenInteractive = screenMonitor?.isInteractive ?: true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means Android restarted the sticky service. A tunnel the
        // user left on comes back; an app started at boot keeps waiting in the
        // panel instead of connecting behind the user's back.
        val action = intent?.action ?: stickyAction()
        ConnectionLog.append("SERVICE", "start command: $action")

        return when (action) {
            ACTION_CONNECT -> {
                // The five second foreground deadline is unforgiving: show the
                // notification before doing anything slow.
                idle = false
                // An explicit connect overrides a pause for the screen.
                screenPaused = false
                panelConnect = intent?.getBooleanExtra(EXTRA_FROM_PANEL, false) == true
                goForeground(VpnState.STATUS_CONNECTING, "")
                stopRequested = false
                worker.execute { runConnect() }
                START_STICKY
            }

            ACTION_IDLE -> {
                idle = true
                panelConnect = false
                // A restart that skipped the connect only because the screen
                // was off is still a pause: the screen coming back has to
                // rebuild the tunnel. At boot nothing was wanted, so the flag
                // stays off and the panel just waits.
                screenPaused = prefs.getString(Prefs.KEY_WANTED) == "1" &&
                    prefs.settings().screenOffDisconnect &&
                    !screenInteractive
                goForeground(
                    VpnState.STATUS_DISCONNECTED,
                    if (screenPaused) {
                        "Paused while the screen is off"
                    } else {
                        "Waiting in the background"
                    },
                )
                START_STICKY
            }

            ACTION_WAKEUP -> {
                handleWakeup()
                START_STICKY
            }

            else -> {
                // A connect may still be queued: make it stop before it builds
                // anything, then tear down what is already up.
                idle = false
                panelConnect = false
                stopRequested = true
                worker.execute { handleDisconnect(userInitiated = true) }
                START_NOT_STICKY
            }
        }
    }

    /** Runs one connect on the worker. A crash here used to kill the thread
     *  and leave the panel on "Connecting…" for good. */
    private fun runConnect() {
        try {
            handleConnect()
        } catch (t: Throwable) {
            ConnectionLog.append("ERROR", "connect crashed: ${t.message}")
            fail("connect_failed", t.message ?: "Could not start the tunnel")
        }
    }

    /** What a restart without an intent means for this install. */
    private fun stickyAction(): String {
        if (prefs.getString(Prefs.KEY_WANTED) == "1") {
            // A restart with the screen off must not rebuild a tunnel the user
            // asked to keep closed until the screen is back. It stays in the
            // panel and waits for the window instead.
            if (prefs.settings().screenOffDisconnect && !screenInteractive) return ACTION_IDLE
            return ACTION_CONNECT
        }
        return if (prefs.settings().startOnBoot) ACTION_IDLE else ACTION_DISCONNECT
    }

    override fun onRevoke() {
        ConnectionLog.append("SERVICE", "VPN slot revoked by another app")
        if (stopping) {
            super.onRevoke()
            return
        }
        VpnState.setStatus(VpnState.STATUS_RECONNECTING, "Another VPN took over")
        worker.execute {
            teardown(keepState = true)
            scheduleRevokeRecovery()
        }
    }

    override fun onDestroy() {
        ConnectionLog.append("SERVICE", "service destroyed")
        destroyed = true
        stopping = true
        stopStats()
        cancelWakeAlarm()
        releaseWakeLock()
        networkMonitor?.stop()
        networkMonitor = null
        screenMonitor?.stop()
        screenMonitor = null
        isActive = false
        if (VpnState.current.status != VpnState.STATUS_DISCONNECTED) {
            VpnState.setStatus(VpnState.STATUS_DISCONNECTED)
        }
        if (instance === this) instance = null
        // The node and the descriptor are released off the main thread; the
        // executor still runs the queued task after shutdown().
        worker.execute {
            supervisor?.stop()
            supervisor = null
            bridge?.stop()
            bridge = null
            closeDescriptor()
            // A node started by an attempt that never reached the data path has
            // no bridge to stop it: leaving it up in a live process started a
            // second node with the same identity on the next connect.
            if (nodeStarted) {
                nodeStarted = false
                try {
                    node.stop()
                } catch (t: Throwable) {
                    ConnectionLog.append("WARN", "node stop failed: ${t.message}")
                }
            }
        }
        worker.shutdown()
        poolWorker.shutdownNow()
        healWorker.shutdownNow()
        snapshotWorker.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Connect / disconnect
    // ------------------------------------------------------------------

    private fun handleConnect() {
        if (destroyed || stopRequested) {
            ConnectionLog.append("SERVICE", "connect cancelled before it started")
            return
        }
        idle = false
        if (nodeStarted || node.isRunning) {
            // A connect while a node is still up means either the settings
            // changed (the split-tunnel list is read only on start) or a
            // previous attempt died after starting the node: tear it down and
            // build the link again from the stored settings and peers. Leaving
            // it running started a second node with the same identity, and the
            // exit node then saw two clients for one address, which is why the
            // exit link only came back after a force-stop.
            ConnectionLog.append("SERVICE", "connect with a running node, restarting")
            teardown(keepState = true)
        }
        stopping = false
        revokeAttempts = 0
        settings = prefs.settings()
        ConnectionLog.enabled = settings.logging

        val identity = prefs.identity()
        if (identity == null) {
            fail("identity_missing", "The node identity is missing, open the app to create one")
            return
        }

        val peers = prefs.peers()
        if (peers.isEmpty()) {
            fail("no_peers", "No peers configured")
            return
        }

        VpnState.setStatus(VpnState.STATUS_CONNECTING)
        VpnState.setStage("starting")
        ConnectionLog.startSession(
            buildString {
                append("Node: ").append(identity.address).append("\n")
                append("Peers: ").append(peers.size).append("\n")
                peers.take(6).forEach { append("  - ").append(it.uri).append("\n") }
                append("DNS: ").append(settings.dnsMode)
                    .append(' ').append(settings.effectiveDns().joinToString(", ")).append("\n")
                append("MTU: ").append(settings.mtu).append("\n")
                append("Split tunnel: ").append(settings.splitEnabled)
                    .append(" (").append(settings.splitApps.size).append(" app(s))\n")
                append("Exit node: ")
                    .append(
                        if (settings.exitActive()) {
                            settings.exitActiveId.ifBlank {
                                settings.exitProfiles.firstOrNull()?.name ?: ""
                            }
                        } else {
                            "off"
                        },
                    )
                    .append('\n')
            },
        )

        val started = startNode(identity, peers)
        if (!started) return
        if (stopRequested) {
            ConnectionLog.append("SERVICE", "connect cancelled after the node start")
            teardown(keepState = false)
            return
        }

        VpnState.setStage("tunnel")
        if (!buildTunnel(identity)) {
            teardown(keepState = false)
            fail("vpn_permission", "Android did not grant the VPN interface")
            return
        }
        if (stopRequested) {
            ConnectionLog.append("SERVICE", "connect cancelled after the tunnel")
            teardown(keepState = false)
            return
        }

        startDataPath()
        // The tunnel carries IPv4 for the ordinary internet, so the forwarding
        // stack has to be up before the first app packet arrives.
        bridge?.startForwarding(
            socketProtector,
            FORWARD_ADDRESS,
            settings.exitConfigJson(systemDnsServers()),
        )
        VpnState.setStage("network")
        startSupervisor(peers)
        VpnState.setStage("peers")

        isActive = true
        lastEstablishedAt = SystemClock.elapsedRealtime()
        prefs.putString(Prefs.KEY_WANTED, "1")
        VpnState.update {
            it.copy(
                status = VpnState.STATUS_CONNECTED,
                stage = "",
                error = null,
                nodeAddress = identity.address,
                subnet = identity.subnet,
                publicKey = identity.publicKey,
                connectedAt = System.currentTimeMillis(),
                dns = if (settings.exitActive()) {
                    EXIT_DNS_ADDRESS
                } else {
                    settings.effectiveDns().joinToString(", ")
                },
                mtu = settings.mtu,
                peersTotal = peers.size,
            )
        }
        startStats()
        // A new node has new links: the exit recovery ladder of the previous
        // tunnel says nothing about this one. The wait before the next step is
        // kept on purpose: a rebuild that did not help must not be followed by
        // another one a minute later.
        exitUnreachableCount = 0
        exitHealStage = 0
        exitAbortedOnce = false
        exitPathLinkTried = false
        exitBaselineLogged = false
        startExitWatch()
        startPathKeepAlive()
        goForeground(VpnState.STATUS_CONNECTED, "")
        if (!screenInteractive) {
            updateWakeAlarm()
            scheduleScreenPoll()
            // The screen may have gone off while the tunnel was still coming
            // up: the screen receiver fired before the supervisor existed, so
            // the two Power switches are applied here as well.
            if (settings.screenOffDisconnect) {
                pauseForScreenOff()
                return
            }
            if (settings.exitActive() && settings.screenOffExitOnly) {
                supervisor?.setExitOnly(true)
            }
        }
        ConnectionLog.append("SERVICE", "tunnel established")
    }

    /**
     * Re-applies the exit path keepalive after the settings changed.
     *
     * The loop re-reads the interval from the prefs on every wait, so a new
     * value applies to the next greeting; a zero interval, "Save battery" or a
     * switched-off exit node stop it here. The CPU lock the greeting held goes
     * with the loop: keeping it would make the battery saver hold the device
     * awake for a thread that no longer runs.
     */
    private fun applyPathKeepAlive() {
        startPathKeepAlive()
        if (screenInteractive) return
        releaseWakeLockIfIdle()
        if (isActive) updateWakeAlarm()
    }

    private fun startNode(identity: Identity, peers: List<PeerEntry>): Boolean {
        return try {
            val cfg = buildString {
                append('{')
                append("\"privateKey\":\"").append(identity.privateKey).append("\",")
                append("\"mtu\":").append(settings.mtu).append(',')
                append("\"keepAlive\":").append(PEER_KEEPALIVE_SEC).append(',')
                // The handshake clock keeps its last value here, so a clock
                // that moves backwards cannot make the node invisible to its
                // peers after the process is restarted.
                append("\"dataDir\":\"")
                    .append(filesDir.absolutePath.replace("\\", "\\\\").replace("\"", "\\\""))
                    .append("\",")
                append("\"peers\":[")
                peers.forEachIndexed { index, peer ->
                    if (index > 0) append(',')
                    append('"').append(peer.uri.replace("\\", "\\\\").replace("\"", "\\\""))
                        .append('"')
                }
                append("]}")
            }
            // A node from a previous attempt must never stay up: two nodes with
            // one key look like two clients to the exit node.
            if (node.isRunning) {
                ConnectionLog.append("WARN", "the node was still running, stopping it first")
                node.stop()
                nodeStarted = false
            }
            node.start(cfg)
            nodeStarted = true
            ConnectionLog.append(
                "SERVICE",
                "node started: ${node.address} mtu=${node.mtu}",
            )
            true
        } catch (t: Throwable) {
            ConnectionLog.append("ERROR", "node start failed: ${t.message}")
            fail("node_start", t.message ?: "Could not start the Yggdrasil node")
            false
        }
    }

    private fun buildTunnel(identity: Identity): Boolean {
        val builder = Builder()
        builder.setSession("Y-Node")
        builder.setMtu(settings.mtu)
        builder.addAddress(identity.address, 128)
        // The whole Yggdrasil address space.
        builder.addRoute("200::", 7)
        // Android only tells apps that IPv6 is usable when the VPN network has a
        // global IPv6 route. Without it Chrome and Samsung Internet ask for A
        // records only, and a `.ygg` name has nothing but AAAA, so the browser
        // reports "host not found" even though the tunnel is fine. The route is
        // deliberately 2000::/3 (global unicast): link-local and multicast stay
        // untouched, [TunBridge] sends 200::/7 to the node, and the forwarding
        // stack carries the rest through the exit node when one is enabled.
        builder.addRoute("2000::", 3)
        // Android 12 binds every app in the VPN to the VPN network and never
        // falls back to the real network for an address family the VPN does not
        // route. Without IPv4 the apps simply lose the ordinary internet, so the
        // tunnel carries it too and tun2socks forwards it out.
        builder.addAddress(FORWARD_ADDRESS, 32)
        builder.addRoute("0.0.0.0", 0)
        builder.setBlocking(true)

        for (server in if (settings.exitActive()) {
            listOf(EXIT_DNS_ADDRESS)
        } else {
            settings.effectiveDns()
        }) {
            // The system resolver takes a bare address. A resolver on a
            // non-default port is stored as "[address]:port" and is only
            // reachable through the bridge's DNS router, which understands
            // that form.
            if (server.startsWith("[")) continue
            try {
                builder.addDnsServer(server)
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "DNS $server rejected: ${t.message}")
            }
        }

        if (settings.splitEnabled) {
            for (pkg in settings.splitApps) {
                // The app itself must never be inside its own tunnel: the node
                // dials peers and the exit API on the real network.
                if (pkg == packageName) continue
                try {
                    builder.addAllowedApplication(pkg)
                } catch (_: Exception) {
                    ConnectionLog.append("WARN", "split tunnel: $pkg is not installed")
                }
            }
            // With an allow list everything else — this app included — already
            // stays outside the tunnel, so no explicit exclusion is allowed here.
            ConnectionLog.append(
                "INFO",
                "split tunnel on, ${settings.splitApps.size} app(s) routed into Yggdrasil",
            )
        } else {
            // The app must never send its own traffic into the tunnel: the node's
            // dials to public peers, the peer test and the DNS lookups all have to
            // use the real network, and a tunnel that depends on itself would
            // never come up.
            try {
                builder.addDisallowedApplication(packageName)
            } catch (t: Throwable) {
                ConnectionLog.append(
                    "WARN",
                    "could not exclude the app from the VPN: ${t.message}",
                )
            }
        }

        descriptor = establishWithRetry(builder)
        return descriptor != null
    }

    /**
     * Requests the tun interface, retrying a few times. Right after a reboot the
     * system can refuse the interface for a moment: the panel action then failed
     * with `vpn_permission` on its first attempt and the user had to open the
     * app and press Connect again.
     */
    private fun establishWithRetry(builder: Builder): ParcelFileDescriptor? {
        for (attempt in 1..ESTABLISH_ATTEMPTS) {
            try {
                val fd = builder.establish()
                if (fd != null) return fd
                ConnectionLog.append("WARN", "establish returned null (attempt $attempt)")
            } catch (t: Throwable) {
                ConnectionLog.append(
                    "WARN",
                    "establish failed (attempt $attempt): ${t.message}",
                )
            }
            if (attempt < ESTABLISH_ATTEMPTS) {
                try {
                    Thread.sleep(ESTABLISH_RETRY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        return null
    }

    private fun startDataPath() {
        val fd = descriptor ?: return
        val mtu = settings.mtu
        // A drop in the first moments of a new tunnel must not describe the
        // links of the session that just ended.
        lastPeersJson = ""
        bridge = TunBridge(
            node = node,
            input = FileInputStream(fd.fileDescriptor),
            output = FileOutputStream(fd.fileDescriptor),
            mtu = mtu,
            onLog = { tag, message -> ConnectionLog.append(tag, message) },
            onError = { t ->
                ConnectionLog.append("ERROR", "data path: ${t.message}")
                if (!stopping) {
                    worker.execute { onDataPathFailure(t) }
                }
            },
            onActivity = { bytes -> noteDataActivity(bytes) },
        ).also { it.start() }
        ConnectionLog.append("SERVICE", "data path started (mtu=$mtu)")
    }

    private fun startSupervisor(peers: List<PeerEntry>) {
        supervisor?.stop()
        supervisor = PeerSupervisor(
            prefs = prefs,
            node = node,
            settingsProvider = { prefs.settings() },
            onLog = { tag, message -> ConnectionLog.append(tag, message) },
            onActiveChanged = { updated ->
                VpnState.update { it.copy(peersTotal = updated.size) }
            },
            onStats = { up, total, latency, peersJson ->
                lastPeersJson = peersJson
                VpnState.update {
                    it.copy(
                        peersUp = up,
                        peersTotal = total,
                        latencyMs = latency,
                        peersJson = peersJson,
                    )
                }
                // The panel is the only consumer while the window is hidden, and
                // a fresh tick is exactly when its "0/0 peers" line becomes a
                // lie. The key check inside makes a repeat a no-op.
                updateNotification()
            },
            onPoolEmpty = {
                poolWorker.execute { refillPoolFromCache() }
            },
            onBeforePeerDrop = {
                logLinkDrop()
                // The core drops every cached route when the last link of a
                // peer is removed, so the table is empty until the next
                // greeting rebuilds the exit path over the direct link. The
                // health loop must not read that window as a lost exit and
                // restart the link the sleep is meant to keep.
                markRoutesReset()
            },
            networkAvailable = { hasUnderlyingNetwork() },
        ).also {
            it.start(peers, prefs.pool())
            // A connect started from the panel can run with the screen already
            // off: the supervisor has to begin at the background pace.
            supervisor = it
            updateSupervisorPace()
        }
    }

    /**
     * Refills an empty replacement pool from the catalogue the UI stored last
     * time it was open. Called by the supervisor when every active peer is
     * down and there is nothing left to swap in: without it a tunnel that lost
     * all its peers overnight stayed dead until the user opened the app.
     *
     * The probe is the same one the Peers screen runs, in rounds of five, and
     * the whole run is capped at a minute. It is skipped while the window is
     * visible: the user may be running a probe of their own there.
     */
    private fun refillPoolFromCache() {
        if (poolRefillRunning) return
        poolRefillRunning = true
        try {
            if (!isActive || stopping || VpnState.uiVisible) return
            val settings = prefs.settings()
            if (!settings.autoReplace) return
            val supervisor = supervisor ?: return
            val cached = readCachedPeers()
            if (cached.isEmpty()) {
                ConnectionLog.append("WARN", "the peer pool is empty and there is no cached catalogue")
                return
            }
            val activeUris = supervisor.currentPeers().map { it.uri }.toSet()
            val usedHosts = activeUris.map { hostOf(it) }.toSet()
            val queue = cached.filter {
                it.uri !in activeUris && hostOf(it.uri) !in usedHosts
            }
            if (queue.isEmpty()) {
                ConnectionLog.append("WARN", "the cached catalogue has no unused peer")
                return
            }
            val target = settings.peerCount.coerceAtLeast(2)
            val alive = LinkedHashMap<String, PeerEntry>()
            val deadline = SystemClock.elapsedRealtime() + POOL_PROBE_BUDGET_MS
            var index = 0
            while (index < queue.size && alive.size < target &&
                isActive && !stopping && !VpnState.uiVisible &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                val end = minOf(index + POOL_PROBE_BATCH, queue.size)
                val slice = queue.subList(index, end)
                index = end
                val json = try {
                    Yggnode.probePeers(
                        JSONArray(slice.map { it.uri }).toString(),
                        POOL_PROBE_TIMEOUT_MS,
                        goLogger,
                    )
                } catch (t: Throwable) {
                    ConnectionLog.append("WARN", "pool probe failed: ${t.message}")
                    "[]"
                }
                val results = try {
                    JSONArray(json)
                } catch (_: Exception) {
                    JSONArray()
                }
                for (i in 0 until results.length()) {
                    val o = results.optJSONObject(i) ?: continue
                    if (!o.optBoolean("up", false)) continue
                    val latency = o.optDouble("latencyMs", 0.0)
                    if (latency <= 0.0) continue
                    val uri = o.optString("uri")
                    val peer = slice.firstOrNull { it.uri == uri } ?: continue
                    alive.putIfAbsent(
                        uri,
                        PeerEntry(
                            uri = uri,
                            country = peer.country,
                            city = peer.city,
                            latencyMs = latency,
                        ),
                    )
                }
            }
            if (alive.isEmpty()) {
                ConnectionLog.append("WARN", "the pool refill found no live peer")
                return
            }
            supervisor.applyPool(alive.values.toList())
            supervisor.requestCheck()
            ConnectionLog.append(
                "INFO",
                "pool refilled with ${alive.size} live peer(s) from the cache",
            )
        } finally {
            poolRefillRunning = false
        }
    }

    private data class CachedPeer(
        val uri: String,
        val country: String,
        val city: String,
    )

    /** The catalogue the UI stored on its last run, or an empty list. */
    private fun readCachedPeers(): List<CachedPeer> {
        val raw = prefs.getString(Prefs.KEY_PEER_CACHE) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val uri = o.optString("uri")
                    if (uri.isBlank()) continue
                    add(
                        CachedPeer(
                            uri = uri,
                            country = o.optString("country"),
                            city = o.optString("city"),
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun hostOf(uri: String): String = try {
        java.net.URI(uri).host?.lowercase() ?: uri
    } catch (_: Exception) {
        uri
    }

    private fun handleDisconnect(userInitiated: Boolean) {
        if (userInitiated) {
            ConnectionLog.append("SERVICE", "disconnect requested by the user")
            prefs.putString(Prefs.KEY_WANTED, "0")
        }
        // A pause for the screen is over as soon as the tunnel is closed for
        // any other reason: the screen coming back must not rebuild a tunnel
        // the user has just switched off.
        screenPaused = false
        stopping = true
        VpnState.setStatus(VpnState.STATUS_DISCONNECTING)
        try {
            teardown(keepState = false)
        } finally {
            // The UI has to leave the "Disconnecting…" state even when one of
            // the pieces below throws while it is being released.
            VpnState.setStatus(VpnState.STATUS_DISCONNECTED)
            isActive = false
            idle = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Releases everything the tunnel owns. Safe to call more than once. */
    private fun teardown(keepState: Boolean) {
        stopStats()
        stopExitWatch()
        stopPathKeepAlive()
        cancelWakeAlarm()
        cancelScreenPoll()
        releaseWakeLock()
        supervisor?.stop()
        supervisor = null
        bridge?.stop()
        bridge = null
        closeDescriptor()
        // The bridge stops the node on its way out, but a connect that failed
        // before the data path existed left the node running: the next attempt
        // then started a second node with the same key, and the exit node saw
        // two clients for one address.
        if (nodeStarted) {
            nodeStarted = false
            try {
                node.stop()
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "node stop failed: ${t.message}")
            }
        }
        isActive = false
        exitRegistered = false
        if (!keepState) {
            VpnState.reset()
        }
    }

    private fun closeDescriptor() {
        try {
            descriptor?.close()
        } catch (_: Throwable) {
        }
        descriptor = null
    }

    private fun fail(code: String, message: String) {
        ConnectionLog.append("ERROR", "$code: $message")
        teardown(keepState = false)
        isActive = false
        idle = false
        VpnState.update {
            it.copy(
                status = VpnState.STATUS_DISCONNECTED,
                error = code,
            )
        }
        // A connect started from the panel used to make the notification vanish
        // without a word: the activity was not on screen to show the error, so
        // the user saw the tunnel disappear and had to guess why. Keep a short
        // note that opens the app instead.
        if (panelConnect) {
            panelConnect = false
            notifyFailure(code, message)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** A plain, dismissible notification that explains a failed connect. */
    private fun notifyFailure(code: String, message: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val open = PendingIntent.getActivity(
            this,
            3,
            Intent(this, Class.forName("com.yggnode.app.MainActivity"))
                .setFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = if (code == "vpn_permission") {
            "$message. Open Y-Node and allow the VPN connection."
        } else {
            message
        }
        val notification = NotificationCompat.Builder(this, ALERTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Could not connect")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(open)
            .build()
        try {
            manager.notify(FAILURE_NOTIFICATION_ID, notification)
        } catch (t: Throwable) {
            ConnectionLog.append("WARN", "failure notification failed: ${t.message}")
        }
    }

    private fun onDataPathFailure(t: Throwable) {
        if (stopping) return
        // The two bridge threads carry every packet in both directions. Once
        // one of them is gone the tunnel is dead even though the node and its
        // links still look healthy: nothing reads the node any more, so even
        // the exit health poll starves and the app reports the exit as
        // unreachable. A fresh node, descriptor and stack is the only way back.
        ConnectionLog.append("WARN", "data path stopped (${t.message}), rebuilding")
        rebuildTunnel("the data path stopped")
    }

    /**
     * Tears the tunnel down and builds it again from the stored settings, the
     * way the user does it by hand. Used when the data path died or when the
     * exit stayed silent after every link was redialled: both leave the node
     * and its links looking healthy while nothing gets through.
     */
    private fun rebuildTunnel(reason: String) {
        if (!isActive || stopping) return
        ConnectionLog.append("SERVICE", "rebuilding the tunnel: $reason")
        VpnState.setStatus(VpnState.STATUS_RECONNECTING, reason)
        teardown(keepState = true)
        mainHandler.postDelayed({
            if (!stopping) worker.execute { handleConnect() }
        }, REBUILD_DELAY_MS)
    }

    // ------------------------------------------------------------------
    // Slot recovery and network changes
    // ------------------------------------------------------------------

    private fun scheduleRevokeRecovery() {
        if (revokeAttempts >= MAX_REVOKE_ATTEMPTS) {
            ConnectionLog.append("WARN", "giving up on the VPN slot after $revokeAttempts tries")
            VpnState.update {
                it.copy(
                    status = VpnState.STATUS_DISCONNECTED,
                    error = "vpn_taken_over",
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        revokeAttempts++
        goForeground(VpnState.STATUS_RECONNECTING, "Another VPN took over")
        // Let the competing VPN finish its own startup before taking the slot
        // back, otherwise the two fight and neither settles.
        mainHandler.postDelayed({
            if (stopping) return@postDelayed
            if (VpnService.prepare(this) != null) {
                ConnectionLog.append("WARN", "VPN permission must be granted again")
                VpnState.update {
                    it.copy(status = VpnState.STATUS_DISCONNECTED, error = "vpn_permission")
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@postDelayed
            }
            ConnectionLog.append("INFO", "reclaiming the VPN slot (attempt $revokeAttempts)")
            worker.execute { handleConnect() }
        }, REVOKE_SETTLE_MS)
    }

    private fun onUnderlyingNetworkChanged(reason: String) {
        if (!isActive) return
        val now = SystemClock.elapsedRealtime()
        // The TUN setup itself reshapes the network list; ignore the noise right
        // after a successful connect.
        if (now - lastEstablishedAt < NETWORK_SETTLE_MS) return
        if (networkChangeScheduled) return
        networkChangeScheduled = true
        mainHandler.postDelayed({
            networkChangeScheduled = false
            worker.execute networkWork@{
                if (!isActive || stopping) return@networkWork
                if (SystemClock.elapsedRealtime() - lastNetworkChangeAt < NETWORK_CHANGE_DEBOUNCE_MS) {
                    return@networkWork
                }
                lastNetworkChangeAt = SystemClock.elapsedRealtime()
                ConnectionLog.append("SERVICE", "underlying network changed: $reason")
                if (!hasUnderlyingNetwork()) {
                    // Nothing is dialled without a network. Every retry would
                    // only burn the radio and fill the log with timeouts that
                    // say nothing about the peers, and the health ladder would
                    // end up rebuilding a tunnel that is fine. The peer list
                    // stays configured: the "network is back" branch below
                    // restores exactly the links that were up before.
                    ConnectionLog.append("INFO", "no network, pausing the tunnel work")
                    VpnState.setStatus(VpnState.STATUS_RECONNECTING, "Waiting for the network")
                    // The keepalive holds the CPU for a greeting that cannot
                    // leave the phone: drop the lock and let the device sleep
                    // until the network is back.
                    releaseWakeLock()
                    cancelWakeAlarm()
                    return@networkWork
                }
                VpnState.setStatus(VpnState.STATUS_RECONNECTING, "Network changed")
                // The network is back: the alarm and the keepalive have to run
                // again, and the exit health is worth one look right away.
                scheduleWakeAlarm()
                if (!screenInteractive && keepAliveActive()) acquireWakeLock()
                requestExitCheck()
                try {
                    node.retryPeersNow()
                } catch (t: Throwable) {
                    ConnectionLog.append("WARN", "retry after network change failed: ${t.message}")
                }
                // Give the node a moment to redial on the new network; if it still
                // has nothing, rebuild the whole tunnel.
                mainHandler.postDelayed({
                    worker.execute recoverWork@{
                        if (!isActive || stopping) return@recoverWork
                        val up = countUpPeers()
                        if (up == 0) {
                            ConnectionLog.append("WARN", "no peer came back after the network change")
                            teardown(keepState = true)
                            handleConnect()
                        } else {
                            VpnState.setStatus(VpnState.STATUS_CONNECTED)
                            // A network can stay up while its uplink dies. The
                            // links then keep their sockets and report "up"
                            // while nothing gets through, so one request decides
                            // whether the overlay really works. This runs on a
                            // network change only, never on a timer.
                            if (!probeOverlay()) {
                                ConnectionLog.append(
                                    "WARN",
                                    "the overlay does not answer after the network change, " +
                                        "recreating every link",
                                )
                                supervisor?.let { sup ->
                                    sup.restartLinks(
                                        sup.currentPeers(),
                                        "the network change broke the overlay",
                                    )
                                }
                            }
                        }
                    }
                }, 20_000L)
            }
        }, NETWORK_CHANGE_DEBOUNCE_MS)
    }

    private fun countUpPeers(): Int {
        return try {
            val raw = node.peersJSON
            if (raw.isBlank()) return 0
            val arr = org.json.JSONArray(raw)
            var up = 0
            for (i in 0 until arr.length()) {
                if (arr.optJSONObject(i)?.optBoolean("up", false) == true) up++
            }
            up
        } catch (_: Exception) {
            0
        }
    }

    /**
     * True while at least one underlying network carries internet.
     *
     * Without a network every dial waits for its timeout and fails, so a retry
     * costs the radio and the log and changes nothing. All the background work
     * of the tunnel is gated on this answer: nothing is probed, registered or
     * recreated until the network is back. A monitor that is not running yet
     * answers "yes": refusing to work on a guess would be worse than a failed
     * dial.
     */
    /**
     * Rebuilds the paths to the resolvers right after a wake.
     *
     * A phone that slept keeps the routes built before the sleep: ironwood
     * never invalidates them when the tree moves, and the timers that would
     * drop them do not run while the CPU is parked. The first query of an app
     * then goes into a path that carries nothing and waits for its whole
     * timeout, which is the half-minute of silence after the screen comes on.
     * One check per resolver either proves its route or makes
     * [retryDeadResolvers] drop the stale table and ask again on a fresh one,
     * so the app finds a working path instead of paying that timeout itself.
     */
    private fun warmResolvers() {
        if (!isActive || stopping) return
        val servers = prefs.settings().dnsServers
        if (servers.isEmpty()) return
        try {
            val raw = node.checkDNS(JSONArray(servers).toString(), WARM_DNS_MS)
            retryDeadResolvers(raw, WARM_DNS_MS.toInt())
        } catch (t: Throwable) {
            ConnectionLog.append("DEBUG", "resolver warm-up failed: ${t.message}")
        }
    }

    private fun hasUnderlyingNetwork(): Boolean = networkMonitor?.hasInternet() ?: true

    /**
     * The resolvers of the real network, used for local names while an exit is
     * on. They are read from the active link instead of the VPN: the tunnel is
     * configured with the split-DNS address and would hide the real servers.
     */
    private fun systemDnsServers(): List<String> {
        return try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return emptyList()
            val network = manager.activeNetwork ?: return emptyList()
            manager.getLinkProperties(network)?.dnsServers
                ?.mapNotNull { it.hostAddress }
                ?.filter { it.isNotBlank() }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // ------------------------------------------------------------------
    // Screen state, wake lock and stats
    // ------------------------------------------------------------------

    private fun onScreenStateChanged(interactive: Boolean) {
        screenInteractive = interactive
        ConnectionLog.append(
            "SERVICE",
            if (interactive) "screen on, resuming UI updates" else "screen off, suspending UI updates",
        )
        val current = prefs.settings()
        if (!interactive) {
            screenOffAt = SystemClock.elapsedRealtime()
            scheduleScreenPoll()
            // The two Power switches own the screen-off state of the tunnel
            // itself; the code below only slows the loops down. Closing the
            // tunnel wins over keeping the exit link: there is nothing to
            // keep a link to once the tunnel is gone.
            if (isActive && !stopping) {
                if (current.screenOffDisconnect) {
                    pauseForScreenOff()
                    return
                }
                if (current.exitActive() && current.screenOffExitOnly) {
                    // The peer calls go into the Go node, so they belong on the
                    // worker like every other peer edit. The executor keeps
                    // the order of a quick screen off/on pair.
                    //
                    // The keepalive used to win over this switch: the route to
                    // the exit ran through the public peers, and dropping them
                    // left the greeting without a path. That is no longer true.
                    // ironwood drops the whole route table when the last link
                    // of a peer is removed, so the first greeting after the
                    // drop builds a new route, and the exit is a pinned peer of
                    // this node: the new route is the direct link, one hop
                    // instead of five. The greeting then holds that direct path
                    // for the whole sleep, which is exactly what the two
                    // switches promise together.
                    supervisor?.let { sup -> worker.execute { sup.setExitOnly(true) } }
                }
            }
        } else {
            cancelScreenPoll()
            val offAt = screenOffAt
            screenOffAt = 0L
            // The first requests after a wake race the radio. Their failures
            // are not an outage, and the log should not say they are.
            node.notePathWarmup()
            if (screenPaused) {
                resumeFromScreenOff()
                return
            }
            // Restoring the peers is cheap and idempotent: the supervisor
            // keeps the list that was dropped while the screen was off.
            supervisor?.let { sup -> worker.execute { sup.setExitOnly(false) } }
            // The links of a tunnel that just woke come up one by one, and the
            // panel has to follow them instead of waiting out the hidden pace.
            // The window is longer than a connect's warm-up: after a night of
            // sleep the radio itself may take a while to come back.
            supervisor?.restartWakeWarmUp()
            restartLinksAfterSleep(offAt)
            // The alarm slot may be hours away in Doze, and the probe above
            // only proves that one request came back. A fresh health poll now
            // makes a lost exit path visible on this wake: with the screen off
            // the loop would otherwise wait for its next slot.
            if (prefs.settings().exitActive()) requestExitCheck()
        }
        if (interactive) {
            cancelWakeAlarm()
            mainHandler.removeCallbacks(releaseWakeLockRunnable)
            releaseWakeLock()
        } else if (isActive) {
            // No alarm at all without a tunnel: the idle app must not wake the
            // phone for work it does not do. An exit profile keeps the slot
            // alive even with "auto replace" off: its health is what the alarm
            // is for as well.
            updateWakeAlarm()
            if (keepAliveActive()) {
                // A parked CPU freezes the greeting thread, the route expires
                // after a minute without traffic, and the wake then pays a link
                // restart. Holding the CPU while the screen is off is exactly
                // the battery cost the keepalive switch buys: the exit stays
                // reachable the whole night, and the screen coming on finds the
                // same link instead of rebuilding it.
                acquireWakeLock()
            } else {
                releaseWakeLock()
            }
        }
        // The supervisor checks much less often while the screen is off, and
        // less often again while the window is hidden: a peer that dies is
        // replaced on the next slot, which is plenty when nobody watches the
        // list. Returning to the foreground restores the normal pace.
        updateSupervisorPace()
        // Push the current figures right away so the UI is fresh on wake, but
        // only when there is a UI to refresh: with the screen off the window is
        // hidden and the next visible frame asks for its own round.
        if (interactive && VpnState.uiVisible) {
            applyUiShown()
        } else if (interactive) {
            // The window is not on screen, but the panel is: give the stats
            // loop a tick so the notification shows the numbers from this
            // moment instead of the ones from before the sleep. The peer
            // counts come from the supervisor, and its loop may still be
            // parked after the wake, so they are read from the node here.
            wakeStats()
            worker.execute { supervisor?.publishNow() }
        }
    }

    /**
     * A long screen-off period can leave the peer links half-dead: Android may
     * freeze the network while the device sleeps, and the Yggdrasil core has no
     * keep-alive or read deadline on a TCP link, so it keeps writing into a
     * socket that carries nothing. Recreating the links is the only way back
     * without tearing the whole tunnel down.
     *
     * A link that still reports a measured latency is recreated too. That figure
     * is the round trip of the last router exchange, and ironwood refreshes it
     * once per four minutes and never clears it: after a sleep it says nothing
     * about the socket. One handshake per wake is cheaper than a few minutes of
     * an overlay that is up on paper and dead in practice.
     */
    private fun restartLinksAfterSleep(offAt: Long) {
        if (offAt <= 0L || !isActive || stopping) return
        // A wake without a network cannot redial: the new sockets would only
        // wait for their timeout. The links are recreated by the network
        // callback once the uplink is back.
        if (!hasUnderlyingNetwork()) return
        val slept = SystemClock.elapsedRealtime() - offAt
        if (slept < SLEEP_RESTART_MS) return
        // The keepalive held the CPU and the route for the whole stretch: a
        // probe that times out right after the wake is the radio, not the
        // exit. Restarting the links here would drop the exit session the
        // greeting just kept alive, which is exactly the break the switch
        // promises not to happen.
        val sleptSettings = prefs.settings()
        if (keepAliveActive(sleptSettings)) {
            val sinceOk = SystemClock.elapsedRealtime() - lastKeepAliveOkAt
            if (lastKeepAliveOkAt > 0L &&
                sinceOk < sleptSettings.keepAliveSec * 3_000L
            ) {
                ConnectionLog.append(
                    "INFO",
                    "the exit path was kept alive until the wake, keeping the peer links",
                )
                // The routes are deliberately kept: the greeting just proved
                // that the path the traffic uses still answers. Dropping the
                // table here used to leave the core with no path at all for the
                // next minute, because a fresh lookup has to cross a tree whose
                // bloom filters went stale during the sleep. The wake then
                // looked healthy while every resolver timed out until something
                // recreated the links.
                node.warmExit()
                // The exit path answered, but the resolvers of the tunnel are
                // other nodes with routes of their own, and those were not
                // touched while the phone slept.
                warmResolvers()
                supervisor?.let { sup -> worker.execute { sup.setExitOnly(false) } }
                return
            }
        }
        val reason = "screen was off for ${slept / 1000}s"
        // The elapsed value next to the wall clock in the log separates a
        // suspended timer from a clock that moved.
        ConnectionLog.append(
            "SERVICE",
            "wake after $reason, elapsed ${SystemClock.elapsedRealtime() / 1000}s",
        )
        worker.execute {
            val sup = supervisor
            if (sup != null) {
                val current = prefs.settings()
                if (current.exitActive()) {
                    // The SOCKS greeting of the exit is the fastest honest check
                    // of the path the traffic uses. The route table is left
                    // alone for it: the exit path runs over the pinned link
                    // that stayed up during the sleep, so the first probe after
                    // the wake must use it instead of paying for a new lookup
                    // through bloom filters that went stale while the radio was
                    // off. A path that really died is caught below, and only
                    // then is the table dropped together with the link.
                    var probeError = probeExitPath()
                    if (probeError.isNotEmpty() && isProbeTimeout(probeError) &&
                        !exitPathGone(current)
                    ) {
                        for (attempt in 0 until 2) {
                            sleepQuietly(OVERLAY_PROBE_SETTLE_MS)
                            probeError = probeExitPath()
                            if (probeError.isEmpty()) break
                        }
                    }
                    if (probeError.isEmpty()) {
                        // The exit answered on its own path, so the routes are
                        // live: a cached path that still carries a request is
                        // not stale, and dropping the table here only made the
                        // next lookup cross a tree whose bloom filters went
                        // stale during the sleep. Warming the association keeps
                        // the first DNS query after the wake inside its budget.
                        node.warmExit()
                        // The exit path is live; the resolvers are separate
                        // destinations whose routes went stale in the sleep.
                        warmResolvers()
                        ConnectionLog.append(
                            "INFO",
                            "the exit answers after $reason, keeping the peer links",
                        )
                        sup.setExitOnly(false)
                        return@execute
                    }
                    // The greeting has nothing to prove yet: the route table was
                    // dropped a moment ago and the first request is rebuilding
                    // the route while the radio is still waking. The health loop
                    // reads the fresh table and recreates the link only if the
                    // exit stays silent after that.
                    if (isProbeTimeout(probeError) && !exitPathGone(current)) {
                        ConnectionLog.append(
                            "DEBUG",
                            "the exit probe timed out after the wake while its path is settling, keeping the link",
                        )
                        sup.setExitOnly(false)
                        return@execute
                    }
                    // The peers dropped by the "exit node only" mode are
                    // restored first: a restore dials them afresh, and
                    // restarting a fresh link would only cancel it again.
                    sup.setExitOnly(false)
                    val peers = sup.currentPeers()
                    val pinned = peers.filter { it.pinned }
                    // The exit path stayed silent even though its link was up,
                    // so the socket is gone for real. The table is dropped here
                    // and not earlier: the probe above had to try the old path
                    // first, and the routes are rebuilt only once the link that
                    // carried them is replaced.
                    node.resetPaths()
                    markRoutesReset()
                    ConnectionLog.append(
                        "WARN",
                        "the exit does not answer after $reason, recreating its link",
                    )
                    if (pinned.isEmpty()) {
                        sup.restartLinks(peers, "the exit does not answer")
                    } else {
                        // The link of the exit is recreated first: it is the one
                        // the traffic needs, and the other links may take
                        // another second to come back.
                        sup.restartLinks(pinned, "the exit does not answer")
                        sup.restartLinks(peers.filter { !it.pinned }, reason)
                    }
                    // A fresh link needs a moment to handshake: one probe that
                    // races it would blame the exit for the wake and rebuild the
                    // tunnel.
                    var alive = false
                    for (attempt in 0 until EXIT_LINK_PROBE_TRIES) {
                        sleepQuietly(EXIT_LINK_PROBE_STEP_MS)
                        if (probeExitPath().isEmpty()) {
                            alive = true
                            break
                        }
                    }
                    if (alive) {
                        ConnectionLog.append("INFO", "the exit answers again after the link restart")
                        return@execute
                    }
                    ConnectionLog.append(
                        "WARN",
                        "the exit is still silent after the link restart, rebuilding the tunnel",
                    )
                    rebuildTunnel("the exit does not answer after $reason")
                    return@execute
                }
                // A link that carries a request is alive, whatever the sleep
                // did to the socket. Recreating it then costs the exit session
                // and a handshake for nothing, and the exit reports the drop as
                // a fresh uptime. Only a link that stays silent is redialled.
                // The budget is short: a wake is the moment the user is looking
                // at the screen, and a route that is really live answers in a
                // couple of seconds. A miss is followed by the link restart
                // below instead of another full-budget probe.
                if (probeOverlay(OVERLAY_PROBE_WAKE_MS)) {
                    ConnectionLog.append(
                        "INFO",
                        "the overlay answers after $reason, keeping the peer links",
                    )
                    // The answer came over a cached route, so the routes are
                    // live. Dropping the table here used to cost the next
                    // minute: a fresh lookup has to cross a tree whose bloom
                    // filters went stale during the sleep, and every resolver
                    // timed out until the links were recreated by hand.
                    sup.setExitOnly(false)
                    warmResolvers()
                    return@execute
                }
                // The peers dropped by the "exit node only" mode are restored
                // first: a restore dials them afresh, and restarting a fresh
                // link would only cancel it again. The links are recreated once,
                // not twice: the probe after the restart decides whether the
                // overlay is back, and a second restart of the same fresh links
                // only doubled the wait the user saw after the screen came on.
                val kept = sup.currentPeers()
                sup.setExitOnly(false)
                sup.restartLinks(kept, reason)
                sleepQuietly(OVERLAY_PROBE_SETTLE_MS)
                if (probeOverlay()) {
                    ConnectionLog.append("INFO", "the overlay answers again after the link restart")
                    warmResolvers()
                    return@execute
                }
                ConnectionLog.append(
                    "WARN",
                    "the overlay is still down after the link restart, rebuilding the tunnel",
                )
                rebuildTunnel("the overlay does not answer after $reason")
                return@execute
            }
        }
    }

    /**
     * Checks that the overlay really carries a request and recreates the links
     * when it does not.
     *
     * Nothing inside the core notices a dead link on its own: ironwood measures
     * a peer once per four minutes and keeps the old figure, so a socket that
     * died in the sleep looks healthy. A request that has to reach another node
     * is the only honest signal, and it costs one packet burst per wake.
     */
    private fun healOverlay(reason: String): Boolean {
        if (!isActive || stopping) return false
        val sup = supervisor ?: return false
        // A link that was just dialled needs a moment to finish the handshake.
        sleepQuietly(OVERLAY_PROBE_SETTLE_MS)
        if (probeOverlay()) {
            ConnectionLog.append("INFO", "the overlay answers after $reason")
            return true
        }
        ConnectionLog.append("WARN", "the overlay does not answer after $reason, recreating every link")
        ConnectionLog.append("WARN", peerSummary())
        ConnectionLog.append("WARN", coreStats(""))
        sup.restartLinks(sup.currentPeers(), "the overlay check failed")
        sleepQuietly(OVERLAY_PROBE_SETTLE_MS)
        if (probeOverlay()) {
            ConnectionLog.append("INFO", "the overlay answers again after the link restart")
            return true
        }
        ConnectionLog.append(
            "WARN",
            "the overlay is still down after the link restart, rebuilding the tunnel",
        )
        rebuildTunnel("the overlay does not answer after $reason")
        return false
    }

    /**
     * One request that has to leave the phone and come back through Yggdrasil.
     *
     * With an exit configured its status API is used: it is the same request the
     * health loop already makes, and an answer proves the whole path. Without
     * one, a resolver on a Yggdrasil address is the same proof. The check runs
     * only on a wake or on a button press, never on a timer.
     */
    private fun probeOverlay(timeoutMs: Long = OVERLAY_PROBE_MS): Boolean {
        if (!isActive || stopping) return false
        val current = prefs.settings()
        if (current.exitActive()) {
            val profile = current.exitProfiles.firstOrNull { it.id == current.exitActiveId }
                ?: current.exitProfiles.firstOrNull()
            val raw = try {
                node.checkExitProfile(profile?.id ?: "", timeoutMs)
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "overlay check failed: ${t.message}")
                return false
            }
            return exitAnswered(raw, profile?.id ?: "")
        }
        // The configured resolvers are used when they point into the overlay.
        // A check of the network itself must not depend on the DNS mode the
        // user picked, so the built-in pair is the fallback. Every server is
        // asked, not just the first one: the list is a fallback, and a single
        // silent resolver says nothing about the overlay. Judging the whole
        // tunnel by one dead entry used to recreate every peer link while the
        // other resolver was answering in a fifth of a second.
        val servers = current.dnsServers
            .map { it.trim() }
            .filter { it.isNotEmpty() && isYggAddress(it) }
            .ifEmpty { Settings.DEFAULT_DNS }
        val raw = try {
            node.checkDNSFirst(JSONArray(servers).toString(), timeoutMs)
        } catch (t: Throwable) {
            ConnectionLog.append("WARN", "overlay check failed: ${t.message}")
            return false
        }
        return dnsAnswered(raw)
    }

    /** True when the selected exit profile answered. A refusal still counts: it
     *  proves the request reached the exit through the overlay. An empty id
     *  keeps the old "any profile" behaviour for callers without a selection. */
    private fun exitAnswered(raw: String, profileId: String = ""): Boolean {
        if (raw.isBlank()) return false
        return try {
            val profiles = JSONObject(raw).optJSONArray("profiles") ?: return false
            for (index in 0 until profiles.length()) {
                val item = profiles.optJSONObject(index) ?: continue
                if (profileId.isNotEmpty() && item.optString("id") != profileId) continue
                val state = item.optString("state")
                if (state == "online" || state == "denied") return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /** True when the address belongs to the Yggdrasil range (200::/7). */
    private fun isYggAddress(value: String): Boolean {
        val address = try {
            java.net.InetAddress.getByName(value)
        } catch (_: Exception) {
            return false
        }
        val bytes = address.address
        return bytes.size == 16 && (bytes[0] == 0x02.toByte() || bytes[0] == 0x03.toByte())
    }

    /** True when at least one resolver returned an address. */
    private fun dnsAnswered(raw: String): Boolean {        if (raw.isBlank()) return false
        return try {
            val results = JSONArray(raw)
            for (index in 0 until results.length()) {
                if (results.optJSONObject(index)?.optBoolean("ok", false) == true) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Sleeps on the worker without swallowing the interrupt that a stop sets. */
    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Runs one link heal at a time. The probe and the redial are slow and the
     * user must not wait for them: the caller gets its answer first, and the
     * heal continues on its own thread.
     */
    private fun startHeal(block: () -> Unit) {
        if (healInFlight) return
        healInFlight = true
        healWorker.execute {
            try {
                block()
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "link heal failed: ${t.message}")
            } finally {
                healInFlight = false
            }
        }
    }

    /** The exit profile the tunnel is carrying traffic through, if any. */
    private fun activeExitProfile(): ExitProfile? {
        val current = prefs.settings()
        if (!current.exitActive()) return null
        return current.exitProfiles.firstOrNull { it.id == current.exitActiveId }
            ?: current.exitProfiles.firstOrNull()
    }

    /**
     * One SOCKS greeting to the active exit, the fast first stage of a check.
     *
     * The greeting goes over the same overlay path the public traffic uses, so
     * a lost route fails it in about two seconds. An empty string means the
     * port answered; otherwise the text names the failure. A bridge that cannot
     * answer yet is not a verdict about the exit.
     */
    private fun probeExitPath(): String {
        return try {
            node.probeExitSocks(EXIT_SOCKS_PROBE_MS).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * True when the core itself reports no route to the exit.
     *
     * The probe is the fast signal, but its failure is not proof: an alarm or a
     * screen wake brings the CPU up before the modem, and the first greeting
     * through four hops outlives the two-second budget while the exit is fine.
     * The core keeps the path table, so only a missing exit path there turns a
     * missed greeting into an outage.
     */
    private fun exitPathGone(current: Settings): Boolean {
        // A table that was just dropped is empty by construction: the first
        // request rebuilds the route, and a probe that fails before it says
        // nothing about the exit.
        if (routesSettling()) return false
        val profile = current.exitProfiles.firstOrNull { it.id == current.exitActiveId }
            ?: current.exitProfiles.firstOrNull() ?: return false
        val line = try {
            node.coreStats(profile.address).orEmpty()
        } catch (_: Throwable) {
            return false
        }
        return line.contains("paths 0") || line.contains("no exit path")
    }

    /** Remembers that the route table of the core was dropped: the empty table
     *  that follows is not a lost path, it is the state before the first
     *  request rebuilds the route. */
    private fun markRoutesReset() {
        routesResetAt = SystemClock.elapsedRealtime()
    }

    /**
     * Repeats the resolvers of a check that did not answer, on a fresh route
     * table.
     *
     * ironwood never invalidates a cached path when a remote node moves in the
     * tree: the path keeps pointing at a branch this node no longer belongs to,
     * and every query on it is lost without an error until the timer expires.
     * The exit path survives that because the keepalive touches it every
     * round; a resolver of the "in use" list is asked rarely enough to sit on a
     * dead path for its whole timeout, which is what kept the list red long
     * after the overlay healed. One lookup on a fresh table answers at once, so
     * the check retries the failed servers instead of reporting them dead.
     *
     * The table is dropped only when another server of the same check answered:
     * a check that is entirely red says nothing about one route, and dropping
     * the table then would only cost the exit path. The drop is announced with
     * [markRoutesReset], otherwise the empty table reads to the health loop as a
     * lost exit path and restarts the links.
     */
    private fun retryDeadResolvers(raw: String, timeoutMs: Int): String {
        val results = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return raw
        }
        val failed = mutableListOf<String>()
        var answered = false
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            if (item.optBoolean("ok", false)) {
                answered = true
                continue
            }
            val server = item.optString("server")
            if (server.isNotEmpty()) failed.add(server)
        }
        if (!answered || failed.isEmpty()) return raw
        val now = SystemClock.elapsedRealtime()
        if (lastDnsResetAt > 0L && now - lastDnsResetAt < DNS_RESET_GAP_MS) return raw
        lastDnsResetAt = now
        node.resetPaths()
        markRoutesReset()
        worker.execute { node.warmExit() }
        ConnectionLog.append(
            "DEBUG",
            "dns: ${failed.size} resolver(s) did not answer, retrying on a fresh route table",
        )
        val retried = try {
            JSONArray(node.checkDNS(JSONArray(failed).toString(), timeoutMs.toLong()))
        } catch (t: Throwable) {
            ConnectionLog.append("WARN", "DNS retry failed: ${t.message}")
            return raw
        }
        val byServer = HashMap<String, JSONObject>()
        var revived = 0
        for (index in 0 until retried.length()) {
            val item = retried.optJSONObject(index) ?: continue
            if (item.optBoolean("ok", false)) revived++
            byServer[item.optString("server")] = item
        }
        if (byServer.isEmpty()) return raw
        ConnectionLog.append(
            "DEBUG",
            "dns: $revived of ${failed.size} resolver(s) answered on a fresh route table",
        )
        val merged = JSONArray()
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            merged.put(byServer[item.optString("server")] ?: item)
        }
        return merged.toString()
    }

    /** True while the route table after a reset still says nothing about the
     *  exit. A zero stamp means no reset happened in this session. */    private fun routesSettling(now: Long = SystemClock.elapsedRealtime()): Boolean =
        routesResetAt > 0L && now - routesResetAt < ROUTES_SETTLE_MS

    /** How much of the settle window is left, zero when it is over. */
    private fun routesSettleLeft(now: Long = SystemClock.elapsedRealtime()): Long {
        if (routesResetAt <= 0L) return 0L
        return (ROUTES_SETTLE_MS - (now - routesResetAt)).coerceAtLeast(0L)
    }

    /** A greeting that ran out of its own budget says nothing about the exit. */
    private fun isProbeTimeout(error: String): Boolean {
        return error.contains("timeout") || error.contains("deadline exceeded")
    }

    /**
     * A status answer for the active exit when the fast SOCKS probe failed for
     * a reason that is not a cold radio.
     *
     * The status request would only spend its whole budget on the same dead
     * path, so the verdict of the probe is reported as the poll result. The
     * recovery ladder then sees an unreachable exit and recreates its link.
     */
    private fun exitProbeFailureStatus(current: Settings, reason: String): String {
        val profile = current.exitProfiles.firstOrNull { it.id == current.exitActiveId }
            ?: current.exitProfiles.firstOrNull() ?: return ""
        return JSONObject().apply {
            put("activeId", profile.id)
            put("profiles", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", profile.id)
                    put("address", profile.address)
                    put("state", "unreachable")
                    put("error", reason)
                })
            })
        }.toString()
    }

    /**
     * Clears the last verdict of the active exit. The card then shows
     * "Connecting" while a fresh poll is on its way, instead of a stale
     * "Unreachable" or "Degraded" from before the wake. Only the bridge knows
     * which profile is active, so the id comes from the settings and the
     * bridge resolves it.
     */
    private fun resetExitVerdict() {
        if (!isActive || stopping) return
        val id = activeExitProfile()?.id ?: return
        try {
            node.resetExitHealth(id)
        } catch (_: Throwable) {
        }
    }

    /**
     * The "Re-check now" path: the fresh peer list for the panel, then one
     * overlay check and a link heal in the background. The button reports what
     * the supervisor read, not the result of a handshake that may take half a
     * minute; the heal still runs, so a tunnel that was really dead recovers.
     */
    private fun refreshPeersOnDemand(timeoutMs: Long): Boolean {
        val sup = supervisor ?: return false
        if (!isActive || stopping) return false
        val waitMs = timeoutMs.coerceIn(1_000L, 6_000L)
        if (!sup.requestCheckAndWait(waitMs)) {
            // The tick is still running: the panel will read its result on the
            // next frame, and the user must not see "the node did not answer"
            // for a tunnel that is up. The heal below still runs.
            ConnectionLog.append(
                "DEBUG",
                "the supervisor tick did not finish within ${waitMs}ms, refreshing in the background",
            )
        }
        startHeal {
            if (!probeOverlay()) {
                ConnectionLog.append(
                    "WARN",
                    "the overlay does not answer on demand, recreating every link",
                )
                ConnectionLog.append("WARN", coreStats(""))
                sup.restartLinks(sup.currentPeers(), "the overlay check failed on demand")
                sleepQuietly(OVERLAY_PROBE_SETTLE_MS)
                probeOverlay()
            }
        }
        return true
    }

    /**
     * The exit card's "Check now": a profile that did not answer gets the same
     * link heal a wake does, in the background. The answer is returned as it
     * came, so the panel shows the state of this moment; the caller re-reads it
     * after the heal.
     */
    private fun healExitOnDemand(raw: String, profileId: String) {
        if (exitAnswered(raw, profileId)) return
        if (!isActive || stopping) return
        val profile = activeExitProfile() ?: return
        // A link that was just dialled is still handshaking: the failed check
        // proves nothing, and closing it now only restarts the same race.
        val linkAge = supervisor?.pinnedLinkAgeMs() ?: -1L
        if (linkAge in 0L until EXIT_LINK_FRESH_MS) {
            ConnectionLog.append(
                "DEBUG",
                "the exit link is ${linkAge}ms old, not healing on demand",
            )
            return
        }
        startHeal {
            ConnectionLog.append(
                "WARN",
                "the exit does not answer on demand, recreating every link",
            )
            ConnectionLog.append("WARN", peerSummary())
            ConnectionLog.append("WARN", coreStats(profile.address))
            val sup = supervisor ?: return@startHeal
            sup.restartLinks(sup.currentPeers(), "the exit check failed on demand")
            sleepQuietly(OVERLAY_PROBE_SETTLE_MS)
        }
    }

    /**
     * Closes the tunnel for as long as the screen is off. The service itself
     * stays in the notification panel: Android does not deliver
     * ACTION_SCREEN_ON to a manifest receiver, so the running service is the
     * only place that can hear the screen come back.
     */
    private fun pauseForScreenOff() {
        ConnectionLog.append("SERVICE", "screen off, closing the tunnel until the screen is back")
        prefs.noteScreenOffPause()
        screenPaused = true
        scheduleScreenPoll()
        // The teardown joins the node and the data path, so it runs on the
        // worker like every other connect and disconnect. A resume that comes
        // in meanwhile is queued behind it on the same thread.
        worker.execute {
            teardown(keepState = false)
            idle = true
            mainHandler.post {
                // The screen may be back already: the resume has posted its
                // own notification by now, and this one must not overwrite it.
                if (screenPaused) {
                    goForeground(VpnState.STATUS_DISCONNECTED, "Paused while the screen is off")
                }
            }
        }
    }

    /** Rebuilds the tunnel that [pauseForScreenOff] closed. */
    private fun resumeFromScreenOff() {
        if (!screenPaused || stopping || destroyed) return
        screenPaused = false
        idle = false
        panelConnect = false
        stopRequested = false
        ConnectionLog.append("SERVICE", "screen on, rebuilding the tunnel")
        // The status is set here rather than in `handleConnect`, which runs a
        // moment later on the worker: the window is already drawing, and it has
        // to show "Connecting…" instead of the state from before the pause.
        VpnState.setStatus(VpnState.STATUS_CONNECTING)
        goForeground(VpnState.STATUS_CONNECTING, "")
        worker.execute { runConnect() }
    }

    /** One fresh round for a window that just came back on screen. */
    private fun applyUiShown() {
        // The state may have changed while the window was hidden and nobody was
        // listening: a tunnel closed for the screen, peers dropped by the
        // "exit node only" mode. `update` skips the listeners in that case, so
        // the first visible frame is given the current snapshot explicitly.
        // Without this the screen came back showing the tunnel and its peers
        // exactly as they were before the pause.
        VpnState.notifyCurrent()
        // Some vendor builds miss ACTION_SCREEN_ON after a deep sleep, and the
        // cached value then keeps the tunnel at the background pace with the
        // public peers of the "exit node only" mode still dropped. A window
        // that comes back is proof the screen is on: the callback runs the
        // whole wake path, this call included, from a correct state.
        if (!screenInteractive) screenMonitor?.refresh()
        if (!isActive) return
        // Some vendor builds miss ACTION_SCREEN_ON after a deep sleep: the
        // window coming back is the second chance to replace dead links.
        val offAt = screenOffAt
        screenOffAt = 0L
        restartLinksAfterSleep(offAt)
        // The stats loop may be parked in a long screen-off sleep; a visible
        // window needs its first frame at once, not in a minute.
        updateSupervisorPace()
        wakeStats()
        pushStats()
        supervisor?.restartWarmUp()
        // The stats tick above only carries the traffic counters: the peer
        // figures belong to the supervisor, and its next tick may be a minute
        // away. A window that comes back reads the node right away.
        worker.execute { supervisor?.publishNow() }
        // A wake is the moment the previous verdict stops being trustworthy:
        // the radio and the path start over. Without this the card keeps
        // "Degraded" from before the sleep until the fresh poll answers.
        resetExitVerdict()
        requestExitCheck()
    }

    /** The window went away: the supervisor drops to the hidden pace at once. */
    private fun applyUiHidden() {
        updateSupervisorPace()
        wakeStats()
    }

    /** The interval the supervisor has to use for the current visibility. */
    private fun updateSupervisorPace() {
        val supervisor = supervisor ?: return
        val autoReplace = prefs.settings().autoReplace
        supervisor.setUiVisible(VpnState.uiVisible)
        // The "exit node only" mode parks the loop on its own, from the moment
        // the peers are dropped: the pace below is what it returns to once the
        // screen is back.
        supervisor.setPace(
            when {
                // Screen off with auto replace on: one look per wake-up slot,
                // the same one the alarm gives the Go timers.
                !screenInteractive && autoReplace -> wakeupIntervalMs()
                // Screen off and nothing to replace: park the loop completely.
                // Only a real request (the alarm, a new window, a manual
                // refresh) wakes it, so an idle tunnel costs no timer at all.
                !screenInteractive -> -1L
                VpnState.uiVisible -> 0L
                // Hidden window with the screen on: still watched, but once a
                // minute is enough for a list nobody is looking at.
                else -> HIDDEN_PEER_INTERVAL_MS
            },
        )
    }

    private fun noteDataActivity(bytes: Int) {
        val now = SystemClock.elapsedRealtime()
        bytesSinceRenew += bytes
        if (now - lastActivityAt < DATA_ACTIVITY_REFRESH_MS) return
        if (bytesSinceRenew < DATA_ACTIVITY_MIN_BYTES) return
        bytesSinceRenew = 0
        // The moment of the last real traffic is read by the exit checks as
        // "something needs the exit". A screen that is on does not change that,
        // and the health loop used to see a phone in active use as idle because
        // the value only moved while the screen was off.
        lastActivityAt = now
        // Only the sleeping radio needs the CPU kept up: with the screen on the
        // wake lock would be pure battery.
        if (screenInteractive) return
        acquireWakeLock()
        mainHandler.removeCallbacks(releaseWakeLockRunnable)
        mainHandler.postDelayed(releaseWakeLockRunnable, DATA_ACTIVITY_WAKE_LOCK_MS)
    }

    /**
     * Keeps the CPU up for a moment after a link died with the screen off.
     *
     * The core redials a persistent link on its own, but in Doze the radio is
     * parked: every attempt times out and the link only comes back on the next
     * alarm slot. The drop itself is reason enough to wake the CPU, and one
     * lock covers the whole burst, because every link of a sleeping radio dies
     * at once. No traffic is added: the redial is the core's own, this only
     * lets it run.
     */
    private fun keepCpuForRedial() {
        if (screenInteractive || !isActive || stopping) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRedialWakeAt < REDIAL_WAKE_GAP_MS) return
        lastRedialWakeAt = now
        acquireWakeLock()
        mainHandler.removeCallbacks(releaseWakeLockRunnable)
        mainHandler.postDelayed(releaseWakeLockRunnable, REDIAL_WAKE_LOCK_MS)
    }

    /** The state of the active exit profile in a status JSON, or an empty string. */
    private fun activeExitState(raw: String): String {
        if (raw.isBlank()) return ""
        return try {
            val status = JSONObject(raw)
            val profiles = status.optJSONArray("profiles") ?: return ""
            val activeId = status.optString("activeId")
            var active: JSONObject? = null
            for (i in 0 until profiles.length()) {
                val item = profiles.optJSONObject(i) ?: continue
                if (active == null) active = item
                if (activeId.isNotEmpty() && item.optString("id") == activeId) {
                    active = item
                    break
                }
            }
            active?.optString("state").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: run {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Y-Node::tunnel")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
        }
        try {
            if (!lock.isHeld) lock.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) lock.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun releaseWakeLockIfIdle() {
        // The keepalive owns the CPU while the screen is off: releasing the
        // lock here would park it and the greeting would stop until the next
        // alarm slot, which is the outage this lock exists to prevent.
        if (!screenInteractive && !keepAliveActive()) releaseWakeLock()
    }

    /**
     * Decides whether the screen-off slot is needed at all.
     *
     * The slot exists to give the peer supervisor and the exit poll one look
     * while the CPU is parked. With the keepalive running the CPU is held by
     * the wake lock and the exit is greeted every interval, so the slot adds
     * nothing: it only writes one `WAKEUP` line per wake-up and brings the
     * radio up for a check the greeting already did. The slot comes back the
     * moment the keepalive is turned off.
     */
    private fun updateWakeAlarm() {
        val current = prefs.settings()
        if (!screenInteractive && keepAliveActive(current)) {
            cancelWakeAlarm()
            return
        }
        scheduleWakeAlarm()
    }

    private fun scheduleWakeAlarm() {
        // The alarm exists for one job only: let the peer supervisor notice a
        // peer that died silently and swap it while the phone sleeps. The data
        // path never waits for it — a packet wakes the CPU by itself — and the
        // UI is refreshed from `onUiShown` the moment the window comes back.
        // Without a tunnel there is nothing to do in the background. With an
        // exit profile the alarm also covers its health: the fallback to the
        // direct connection must not stay unnoticed for hours just because
        // "auto replace" is off.
        if (!isActive || (!prefs.settings().autoReplace && !prefs.settings().exitActive())) {
            cancelWakeAlarm()
            return
        }
        val manager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        wakeAlarm = manager
        val intent = Intent(this, YggVpnService::class.java).setAction(ACTION_WAKEUP)
        val pending = PendingIntent.getService(
            this,
            WAKEUP_REQUEST,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        wakePending = pending
        try {
            manager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + wakeupIntervalMs(),
                pending,
            )
        } catch (_: Exception) {
        }
    }

    /** A minute of keep-alive normally, five with "Save battery" on. The value
     *  is read from the prefs every time so a toggle applies to the next slot
     *  without waiting for a reconnect. */
    private fun wakeupIntervalMs(): Long =
        if (prefs.settings().energySaving) {
            SCREEN_OFF_WAKEUP_INTERVAL_SAVING_MS
        } else {
            SCREEN_OFF_WAKEUP_INTERVAL_MS
        }

    private fun cancelWakeAlarm() {
        val pending = wakePending ?: return
        try {
            (wakeAlarm ?: getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(pending)
        } catch (_: Exception) {
        }
        wakePending = null
    }

    /**
     * Re-reads the real screen state while the screen is supposed to be off.
     *
     * ACTION_SCREEN_ON cannot be declared in the manifest, and some vendor
     * builds drop it after a deep sleep. The cached "off" value then keeps the
     * stats loop parked and the public peers of the "exit node only" mode
     * dropped, so the panel shows the figures from before the sleep until the
     * window is opened. The poll runs on the main thread and only reads a flag;
     * in Doze the handler simply fires when the device is up again.
     */
    private val screenPollRunnable = object : Runnable {
        override fun run() {
            screenPollScheduled = false
            if (screenInteractive || stopping) return
            // A paused tunnel needs the signal as much as a running one: the
            // service stays in the panel and only this poll can rebuild it.
            if (!isActive && !screenPaused) return
            screenMonitor?.refresh()
            if (!screenInteractive && (isActive || screenPaused)) scheduleScreenPoll()
        }
    }

    private fun scheduleScreenPoll() {
        if (screenPollScheduled) return
        screenPollScheduled = true
        mainHandler.postDelayed(screenPollRunnable, SCREEN_POLL_MS)
    }

    private fun cancelScreenPoll() {
        screenPollScheduled = false
        mainHandler.removeCallbacks(screenPollRunnable)
    }

    private fun handleWakeup() {
        // The alarm is the only wake-up this app gets in Doze, and the cached
        // screen state may be stale when ACTION_SCREEN_ON was lost: re-read the
        // real state before deciding what this slot is for. A screen that is
        // already back runs the whole wake path, this call included.
        screenMonitor?.refresh()
        // A slot without a network has nothing to look at: the peers cannot be
        // dialled and the exit cannot be greeted. The slot is dropped instead of
        // waking the CPU for a check that is known to fail; the network callback
        // brings the alarm back the moment the uplink returns.
        if (!hasUnderlyingNetwork()) {
            cancelWakeAlarm()
            return
        }
        if (!screenInteractive && isActive &&
            (prefs.settings().autoReplace || prefs.settings().exitActive())
        ) {
            prefs.noteWakeUp()
            acquireWakeLock()
            mainHandler.removeCallbacks(releaseWakeLockRunnable)
            mainHandler.postDelayed(releaseWakeLockRunnable, SCREEN_OFF_WAKE_LOCK_MS)
            // The wake lock only keeps the CPU up; the Go loops sleep on their
            // own monitors and would otherwise wait out the rest of their
            // five-minute interval. The slot exists to give them one look at
            // the live links, so they are asked to do it now.
            supervisor?.requestCheck()
            requestExitCheck()
            scheduleWakeAlarm()
        } else {
            cancelWakeAlarm()
        }
    }

    private fun startStats() {
        stopStats()
        statsThread = Thread({
            while (isActive && !stopping) {
                // A throw here used to end the thread for good: the panel kept
                // the figures from that moment until the tunnel was rebuilt.
                try {
                    pushStats()
                } catch (t: Throwable) {
                    ConnectionLog.append("WARN", "stats push failed: ${t.message}")
                }
                // One second only for a visible window without "Save battery":
                // that is the only case where a human watches the counters.
                // With the window hidden the notification is the only consumer,
                // and with the screen off nothing is drawn at all: the loop then
                // waits for `wakeStats` instead of polling, so the CPU is not
                // woken for a snapshot that `pushStats` would throw away.
                val visible = screenInteractive && VpnState.uiVisible
                val sleep = when {
                    // Nothing draws the numbers while the screen is off, so the
                    // loop parks until `wakeStats` and costs no wake-up at all.
                    !screenInteractive -> 0L
                    visible && !settings.energySaving -> 1_000L
                    // Hidden window: the panel is the only consumer and it is
                    // redrawn at `HIDDEN_STATS_INTERVAL_MS` anyway. The tick has
                    // to be no slower than that, otherwise the counters in the
                    // panel freeze between two posts.
                    else -> HIDDEN_STATS_INTERVAL_MS
                }
                synchronized(statsSleeper) {
                    if (!isActive || stopping) return@Thread
                    try {
                        // A zero timeout means "until notified": the screen is
                        // off and there is nothing to report.
                        if (sleep <= 0L) {
                            statsSleeper.wait()
                        } else {
                            statsSleeper.wait(sleep)
                        }
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }, "ygg-stats").apply {
            isDaemon = true
            start()
        }
    }

    /** Cuts the sleep of the stats loop short, for a window that just appeared. */
    private fun wakeStats() {
        synchronized(statsSleeper) { statsSleeper.notifyAll() }
    }

    private fun stopStats() {
        statsThread?.interrupt()
        statsThread = null
    }

    /** A status poll of every configured profile. The health loop refreshes the
     *  whole list so the profile page shows the state of each node; the checks
     *  run in parallel with one budget each, so a silent node cannot delay the
     *  answer of the active one. */
    private fun pollExitProfiles(): String = try {
        node.checkExitProfiles(EXIT_CHECK_MS)
    } catch (t: Throwable) {
        ConnectionLog.append("WARN", "exit health check failed: ${t.message}")
        ""
    }

    /**
     * Keeps the exit profile health fresh. The bridge only knows a profile is
     * reachable after a connection went through it or after its status API was
     * polled, so without this loop a reconnected tunnel would show "Connecting"
     * until the first public request.
     */
    private fun startExitWatch() {
        stopExitWatch()
        if (!settings.exitActive()) return
        var self: Thread? = null
        self = Thread({
            var first = true
            var registered = false
            while (isActive && !stopping && exitWatchThread === self) {
                val current = prefs.settings()
                if (!current.exitActive()) break
                if (first) {
                    // Give the overlay a moment to finish the peer handshakes.
                    try {
                        Thread.sleep(1200L)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    first = false
                    if (!isActive || stopping) break
                }
                // Without a network the probe and the status request can only
                // spend their budgets: nothing leaves the phone, and the failed
                // verdict would start the recovery ladder over an exit that is
                // fine. The loop waits out the slot in silence; the network
                // callback asks for a check the moment the uplink is back.
                if (!hasUnderlyingNetwork()) {
                    exitCheckRequested = false
                    synchronized(exitSleeper) {
                        if (isActive && !stopping && exitWatchThread === self) {
                            try {
                                exitSleeper.wait(maxOf(EXIT_OFFLINE_PAUSE_MS, wakeupIntervalMs()))
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                        }
                    }
                    continue
                }
                // A route table that was just dropped says nothing about the
                // exit: the first request after the reset is still rebuilding
                // the route while the radio wakes, and every probe in that
                // window measures the modem. The check waits the window out
                // instead of feeding the recovery ladder a verdict it cannot
                // trust.
                val settleLeft = routesSettleLeft()
                if (settleLeft > 0L) {
                    synchronized(exitSleeper) {
                        if (isActive && !stopping && exitWatchThread === self) {
                            try {
                                exitSleeper.wait(settleLeft)
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                        }
                    }
                    exitCheckRequested = false
                    continue
                }
                // The fast first stage: one SOCKS greeting to the active exit
                // over the same path the traffic uses. A lost route fails it in
                // about two seconds, so the status request is skipped while the
                // path table says the route is gone: it would only spend its
                // whole budget on the same dead path.
                val probeError = if (current.exitActive()) probeExitPath() else ""
                // The first tick can run before the exit peer finished its
                // handshake. Keep trying on the health ticks until the exit
                // confirms the registration, otherwise the Clients page of
                // X-Node keeps the version from the day the invite was redeemed.
                // A greeting that already failed means the path is dead: the
                // registration would spend its twenty-second budget on the same
                // dead path and only add a "refused" line per tick. The probe
                // decides, and the registration follows a live path.
                if (!registered && probeError.isEmpty()) {
                    registered = refreshRegistration(current)
                }
                // A timeout while the core still has the exit path is a radio
                // that is still waking, not a dead exit: every alarm and every
                // screen wake brings the CPU up before the modem. One such miss
                // is repeated after a short pause; the next miss is answered by
                // the status poll, which has a wider budget and goes through the
                // exit session the apps already use. Without the repeat every
                // alarm dismissed the miss as a cold radio and the exit stayed
                // dead for the whole screen-off stretch.
                val probeTimeout = probeError.isNotEmpty() && isProbeTimeout(probeError)
                // With the screen off the radio parks between slots. A greeting
                // that times out while the core still holds the exit path and no
                // packet is waiting for it is the sleeping modem, not a dead
                // exit: the status request would only spend its budget on the
                // same silent radio, and the link restart it triggers costs the
                // exit session the next slot needs. Nothing is checked until an
                // app sends something again.
                val idle = SystemClock.elapsedRealtime() - lastActivityAt > EXIT_IDLE_QUIET_MS
                // The keepalive holds the CPU while the screen is off, so a
                // timed-out probe is a dead route, not a parked radio: the
                // recovery ladder has to see it instead of clearing the
                // counters and waiting for the next alarm slot.
                val sleepingRadio = probeTimeout && !screenInteractive && idle &&
                    !exitPathGone(current) && !keepAliveActive(current)
                if (probeError.isEmpty()) screenOffProbeQuiet = false
                val probeCold = probeTimeout && !sleepingRadio && !exitPathGone(current) &&
                    !exitColdOnce
                if (probeCold) {
                    exitColdOnce = true
                    ConnectionLog.append(
                        "DEBUG",
                        "the exit probe timed out while its path is present, rechecking",
                    )
                    requestExitCheckLater(EXIT_COLD_RECHECK_MS)
                } else if (probeTimeout || probeError.isEmpty()) {
                    exitColdOnce = false
                }
                val probeFailed = probeError.isNotEmpty() && !probeCold && !sleepingRadio
                val status = when {
                    sleepingRadio -> ""
                    probeFailed && exitPathGone(current) -> {
                        // The core itself has no route to the exit: the probe
                        // and the path table agree, and the link has to be
                        // recreated now.
                        exitProbeFailureStatus(current, probeError)
                    }
                    probeFailed -> {
                        // The probe opens a new connection, and a fresh dial
                        // after a wake can outlive its two-second budget while
                        // the exit session that carries the traffic is still
                        // alive. The status poll is the authoritative answer: it
                        // has a wider budget and fails only when the exit really
                        // does not answer. Without this, a slow wake restarted
                        // the exit link and dropped every stream of the apps.
                        pollExitProfiles()
                    }
                    probeCold -> ""
                    else -> pollExitProfiles()
                }
                if (sleepingRadio) {
                    // The verdict of this slot is the sleeping radio. The
                    // counters are cleared so the next slot starts clean and no
                    // short retry keeps the CPU up for the same silence.
                    exitColdOnce = false
                    exitUnreachableCount = 0
                    exitHealStage = 0
                    exitSilentPolls = 0
                    if (!screenOffProbeQuiet) {
                        screenOffProbeQuiet = true
                        ConnectionLog.append(
                            "DEBUG",
                            "the exit probe timed out with the screen off and its path present, keeping the link",
                        )
                    }
                } else {
                    noteExitHealth(status, probeFailed)
                }
                pushStats()
                // A silent exit is retried on a short gap while the ladder is
                // still working: it needs two failed polls before the link is
                // recreated, and the five-minute slot kept every app on the
                // direct connection for minutes. The counter stops the short
                // gap after a couple of minutes, so an exit that is really down
                // costs no more battery than before.
                val silent = !sleepingRadio &&
                    (probeFailed || activeExitState(status) == "unreachable")
                if (!silent) exitSilentPolls = 0
                val shortRetry = silent && !screenInteractive &&
                    exitSilentPolls <= EXIT_SILENT_POLL_LIMIT
                if (shortRetry) {
                    // The wait below is a Java timer: it does not fire while the
                    // CPU is parked, so the slot is held open for the retry.
                    acquireWakeLock()
                    mainHandler.removeCallbacks(releaseWakeLockRunnable)
                    mainHandler.postDelayed(
                        releaseWakeLockRunnable,
                        EXIT_SILENT_RECHECK_MS + EXIT_CHECK_MS + 2_000L,
                    )
                }
                // The health check is an HTTP round trip through the tunnel.
                // With the window hidden it is only kept warm: the data path
                // never waits for it, so one check a minute is plenty. With the
                // screen off even that is more than the tunnel needs — the exit
                // keeps forwarding without the poll — so it runs on the same
                // five-minute slot as the supervisor.
                val base = current.healthCheckSec.coerceIn(5, 120) * 1000L
                val sleep = when {
                    // The repeated look of a cold probe is already posted with
                    // its own wake lock: this thread only has to meet it there.
                    probeCold -> EXIT_COLD_RECHECK_MS
                    shortRetry -> EXIT_SILENT_RECHECK_MS
                    // The same slot as the supervisor: the exit keeps forwarding
                    // without the poll, so this only refreshes its health.
                    !screenInteractive -> maxOf(base, wakeupIntervalMs())
                    VpnState.uiVisible -> base
                    else -> maxOf(base, 60_000L)
                }
                synchronized(exitSleeper) {
                    if (isActive && !stopping && exitWatchThread === self &&
                        !exitCheckRequested
                    ) {
                        try {
                            exitSleeper.wait(sleep)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                    }
                }
                exitCheckRequested = false
            }
        }, "ygg-exit")
        exitWatchThread = self
        self.isDaemon = true
        self.start()
    }

    private fun stopExitWatch() {
        exitWatchThread?.interrupt()
        exitWatchThread = null
    }

    /**
     * True when the user asked the route to the exit to be kept alive.
     *
     * The switch is the promise of a permanent exit connection with the screen
     * off, so everything that would break it steps aside while it is on: the
     * "exit node only" peer drop, the idle wake-lock release and the sleep
     * restart of the links.
     */
    private fun keepAliveActive(current: Settings = prefs.settings()): Boolean =
        current.keepAliveSec > 0 && !current.energySaving && current.exitActive()

    /**
     * Keeps the route to the exit alive with one SOCKS greeting every
     * `keepAliveSec` seconds.
     *
     * ironwood drops a path after a minute without traffic, and a request for
     * a route sends nothing: only traffic rebuilds the path. An idle phone
     * therefore wakes with an empty path table and pays a link restart for a
     * healthy exit. The greeting is the cheapest traffic that crosses the same
     * path as the public one. While the screen is off the service holds a
     * partial wake lock, so the loop really runs on its interval instead of
     * sleeping with the CPU.
     *
     * A greeting that fails twice in a row is a dead path, not a parked radio:
     * the health loop is asked for a check at once and runs its recovery ladder
     * with a growing pause. This loop never redials by itself: two mechanisms
     * dialling the same node kept the exit server busy through an outage.
     * Without a network the loop stays silent: nothing can leave the phone, so
     * a greeting would only spend its timeout. Zero turns the loop off, and
     * "Save battery" does the same.
     */
    private fun startPathKeepAlive() {
        stopPathKeepAlive()
        if (!isActive || stopping) return
        if (!keepAliveActive()) return
        // A tunnel started with the screen already off gets no screen event:
        // the lock is taken here so the first greeting does not wait for the
        // next alarm slot.
        if (!screenInteractive) acquireWakeLock()
        var self: Thread? = null
        self = Thread({
            var failing = false
            var silent = 0
            while (isActive && !stopping && pathKeepAliveThread === self) {
                val now = prefs.settings()
                if (!keepAliveActive(now)) break
                try {
                    Thread.sleep(now.keepAliveSec * 1000L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!isActive || stopping) break
                // No network, no greeting: the dial would only wait for its
                // timeout and prove nothing about the exit. The loop keeps its
                // pace and stays silent, so a night without an uplink costs no
                // retries at all.
                if (!hasUnderlyingNetwork()) {
                    failing = false
                    silent = 0
                    continue
                }
                val error = probeExitPath()
                if (error.isEmpty()) {
                    silent = 0
                    lastKeepAliveOkAt = SystemClock.elapsedRealtime()
                    // The greeting proves the exit port, not the datagram relay
                    // the apps use: that association is closed by the exit after
                    // two silent minutes, and every app burst then pays for a
                    // fresh control connection and a new associate over the
                    // overlay. One query through the relay that is already open
                    // keeps it alive, so the log stops showing a reconnect per
                    // minute and the first DNS query after the wake finds a
                    // relay that is ready.
                    node.touchExitUDP(EXIT_UDP_KEEPALIVE_MS)
                    if (failing) {
                        failing = false
                        ConnectionLog.append(
                            "DEBUG",
                            "the exit path keepalive works again",
                        )
                    }
                    continue
                }
                // One timeout with the screen off can be the radio between
                // slots. The second one in a row is a path that died while the
                // CPU was held: the greeting was really sent, so the exit link
                // is recreated now.
                if (!screenInteractive && isProbeTimeout(error) && !exitPathGone(now)) {
                    silent++
                    if (silent < 2) continue
                } else {
                    silent = 0
                }
                silent = 0
                if (!failing) {
                    failing = true
                    ConnectionLog.append(
                        "DEBUG",
                        "the exit path keepalive failed: $error",
                    )
                }
                // The greeting found the path dead. Recreating the link is the
                // job of the health ladder: it backs off from a minute up to
                // five, while this loop would redial on every interval. Two
                // mechanisms dialling the same node is what kept the exit
                // server busy through a whole outage and hid the real pace of
                // the recovery. The ladder is asked for one fresh look and
                // decides on its own.
                requestExitCheck()
            }
        }, "ygg-path")
        pathKeepAliveThread = self
        self.isDaemon = true
        self.start()
    }

    private fun stopPathKeepAlive() {
        pathKeepAliveThread?.interrupt()
        pathKeepAliveThread = null
    }

    /**
     * Sends the device name and the app version to the active exit once per
     * connection. An empty invite is accepted for an address that is already
     * allowlisted, so the exit shows the current version after an app update
     * instead of the one from the day the invite was redeemed. An older exit
     * answers "invite_invalid"; that is harmless and only logged.
     *
     * Returns true when the exit accepted the refresh. A false result makes the
     * health loop retry on its next tick, which covers a peer that was still
     * connecting when the tunnel came up.
     */
    private fun refreshRegistration(current: Settings): Boolean {
        val profile = current.exitProfiles.firstOrNull {
            it.id == current.exitActiveId
        } ?: current.exitProfiles.firstOrNull() ?: return false
        // A profile without a token has not redeemed its invite yet. An empty
        // invite is only accepted for an address that is already allowlisted,
        // so asking here would just fill the exit log with "invite_invalid";
        // the app redeems the stored invite as soon as the tunnel is up.
        if (profile.token.isBlank()) return true
        val device = try {
            Build.MODEL ?: "Android"
        } catch (_: Throwable) {
            "Android"
        }
        return try {
            val raw = node.registerExit(
                profile.id,
                "",
                device,
                appVersion(),
                current.exitLabel(device),
            )
            val ok = JSONObject(raw).optBoolean("ok", false)
            if (!ok) {
                ConnectionLog.append("DEBUG", "registration refresh was refused")
            } else {
                // The registration went through the exit, so the route is
                // there: the relay dial now spends its budget on the
                // association instead of the lookup.
                exitRegistered = true
                node.warmExit()
            }
            ok
        } catch (t: Throwable) {
            ConnectionLog.append("WARN", "registration refresh failed: ${t.message}")
            false
        }
    }

    /**
     * Watches the health answer for the active exit and recreates its link when
     * the node stops answering.
     *
     * The Yggdrasil core has no keep-alive and no read deadline on a TCP link,
     * so a link whose path died — the radio slept, the carrier rebound the NAT
     * mapping, the Wi-Fi handover lost the flow — keeps reporting `up` and the
     * node keeps writing into a socket that carries nothing. Nothing in the
     * core ever notices, and the only way back is a fresh dial. The status API
     * poll is the one request that goes through Yggdrasil to the exit, so a
     * poll that cannot reach it is the signal: the pinned link is dropped and
     * dialled again.
     *
     * A node that is really offline is not redialled on every poll: the wait
     * doubles from a minute up to five and resets with the first healthy answer.
     *
     * [probeFailed] means the fast SOCKS probe already found the path dead. That
     * verdict is fresh and does not need a second poll: the ladder starts at
     * once, so the exit link is recreated the moment the screen comes back.
     */
    private fun noteExitHealth(raw: String, probeFailed: Boolean = false) {
        if (raw.isBlank() || !isActive || stopping) return
        var state = ""
        var reason = ""
        var exitAddress = ""
        try {
            val status = JSONObject(raw)
            val profiles = status.optJSONArray("profiles") ?: return
            val activeId = status.optString("activeId")
            var active: JSONObject? = null
            for (i in 0 until profiles.length()) {
                val item = profiles.optJSONObject(i) ?: continue
                if (active == null) active = item
                if (activeId.isNotEmpty() && item.optString("id") == activeId) {
                    active = item
                    break
                }
            }
            state = active?.optString("state").orEmpty()
            // The bridge names the failing step (dial, greeting, status API).
            // Without it every outage reads as "stopped answering", which is
            // the symptom, not the cause.
            reason = active?.optString("error").orEmpty()
            exitAddress = active?.optString("address").orEmpty()
        } catch (_: Exception) {
            return
        }
        when (state) {
            "online" -> {
                if (exitUnreachableCount > 0 || exitHealStage > 0 || exitPathLinkTried) {
                    ConnectionLog.append("INFO", "the exit node answers again")
                    ConnectionLog.append("INFO", coreStats(exitAddress))
                } else if (!exitBaselineLogged) {
                    // The counters before anything goes wrong: the outage
                    // report is only readable next to them.
                    exitBaselineLogged = true
                    ConnectionLog.append("INFO", coreStats(exitAddress))
                }
                exitUnreachableCount = 0
                exitHealStage = 0
                exitAbortedOnce = false
                exitPathLinkTried = false
                exitLinkRestartBackoffMs = EXIT_LINK_RESTART_MS
            }
            // "denied" means the exit answered and refused this client: its
            // link is fine, so recreating it would only cost a handshake.
            "unreachable" -> {
                // "operation aborted" is the overlay stack's own verdict on a
                // handshake that was torn down locally, not a timeout of a
                // silent exit. One such poll is repeated instead of counting a
                // failure; a second one in a row is a real problem.
                if (reason.contains("operation aborted") && !exitAbortedOnce) {
                    exitAbortedOnce = true
                    // The verdict of this poll is not the state of the exit:
                    // the card must not keep "Unreachable" for the pause.
                    resetExitVerdict()
                    ConnectionLog.append(
                        "DEBUG",
                        "the exit poll was aborted while dialling, rechecking instead of counting a failure",
                    )
                    mainHandler.postDelayed(
                        { if (isActive && !stopping) requestExitCheck() },
                        EXIT_FRESH_RECHECK_MS,
                    )
                    return
                }
                exitAbortedOnce = false
                // A route table that was just dropped is empty by construction:
                // the first request after a reset rebuilds the route, and a
                // poll that ran before it proves nothing about the exit. The
                // wake handler owns the verdict then, and its probe is exactly
                // that first request.
                val now = SystemClock.elapsedRealtime()
                val settleLeft = routesSettleLeft(now)
                if (settleLeft > 0L) {
                    resetExitVerdict()
                    ConnectionLog.append(
                        "DEBUG",
                        "the exit poll ran while the routes were settling, rechecking",
                    )
                    requestExitCheckLater(settleLeft + 1_000L)
                    return
                }
                // A poll that ran while the exit link was still handshaking
                // proves nothing: the status request needs that link, and the
                // link came up a moment ago. The verdict is dropped and the
                // poll repeated after the handshake instead of starting the
                // recovery ladder over a node that is already back.
                val linkAge = supervisor?.pinnedLinkAgeMs() ?: -1L
                if (linkAge in 0L until EXIT_LINK_FRESH_MS) {
                    // A link that just came up is handshaking: the failed poll
                    // proves nothing, and the card must not read "Degraded"
                    // while the fresh link is still settling.
                    resetExitVerdict()
                    ConnectionLog.append(
                        "DEBUG",
                        "the exit link is ${linkAge}ms old, rechecking the health instead of counting a failure",
                    )
                    mainHandler.postDelayed(
                        { if (isActive && !stopping) requestExitCheck() },
                        EXIT_FRESH_RECHECK_MS,
                    )
                    return
                }
                // The core's own view: a link that stopped receiving, a
                // session that stopped receiving, or a core that stopped
                // answering at all are three different failures. The state
                // query is local and needs no network.
                val core = coreStats(exitAddress)
                // The core drops a path after a minute without traffic, so a
                // phone that slept longer wakes with an empty path table. A
                // path request alone sends nothing and finds nothing: only
                // traffic rebuilds the route, and an idle client makes none.
                // An empty table is therefore a lost route only when something
                // actually waits for it; otherwise the next real request
                // rebuilds the route over the link that is still up, and the
                // link restart below would only cost a handshake.
                val idle = SystemClock.elapsedRealtime() - lastActivityAt > EXIT_IDLE_QUIET_MS
                val noRoute = core.contains("paths 0") || core.contains("no exit path")
                val pathLost = now - lastEstablishedAt > EXIT_PATH_SETTLE_MS &&
                    noRoute && !idle
                if (exitUnreachableCount == 0) {
                    // One line per outage with every link and its overlay
                    // state: the next report then shows whether the exit link
                    // itself went silent or the route through another peer did.
                    val detail = if (reason.isBlank()) "" else " ($reason)"
                    ConnectionLog.append(
                        "WARN",
                        "the exit node stopped answering$detail, links: ${peerSummary()}",
                    )
                    // The counters of the node's own stack tell whether the
                    // answer never arrived or never left the phone.
                    ConnectionLog.append("WARN", internalStackStats())
                    ConnectionLog.append("WARN", core)
                    // A state query that times out means the actors of the core
                    // itself stopped answering. Redialling links cannot help
                    // then, and every second of the ladder is a second of the
                    // apps falling back to the direct connection: rebuild the
                    // node right away.
                    if (core.contains("does not answer")) {
                        if (now - lastCoreRebuildAt < CORE_REBUILD_MIN_MS) {
                            ConnectionLog.append(
                                "WARN",
                                "the core of the node stopped answering again, keeping the tunnel",
                            )
                        } else {
                            lastCoreRebuildAt = now
                            ConnectionLog.append(
                                "WARN",
                                "the core of the node stopped answering, rebuilding the tunnel",
                            )
                            exitUnreachableCount = 0
                            exitHealStage = 0
                            worker.execute { rebuildTunnel("the core stopped answering") }
                            return
                        }
                    }
                }
                // A lost path is not a hiccup: the core says there is no route
                // to the exit at all. A fresh link handshake can rebuild that
                // route, so the exit link is recreated first and the tunnel is
                // rebuilt only if a fresh poll still finds no path. The rebuild
                // costs the exit session and every TCP stream of the apps,
                // while the link restart costs one handshake. An idle client
                // with no sessions but a live path is not an outage: only the
                // path is checked.
                if (pathLost) {
                    exitUnreachableCount = 0
                    exitHealStage = 0
                    exitAbortedOnce = false
                    nextExitLinkRestartAt = now + exitLinkRestartBackoffMs
                    exitLinkRestartBackoffMs =
                        minOf(exitLinkRestartBackoffMs * 2, EXIT_LINK_RESTART_MAX_MS)
                    if (!exitPathLinkTried) {
                        exitPathLinkTried = true
                        ConnectionLog.append(
                            "WARN",
                            "the exit path is gone, recreating its link",
                        )
                        worker.execute {
                            val sup = supervisor ?: return@execute
                            val pinned = sup.currentPeers().filter { it.pinned }
                            if (pinned.isEmpty()) return@execute
                            sup.restartLinks(pinned, "the exit path is gone")
                        }
                        // The fresh link is the route: the verdict of the next
                        // poll is read as soon as the handshake settles instead
                        // of after the pause of the ladder.
                        requestExitCheckLater(EXIT_PATH_RECHECK_MS)
                        return
                    }
                    exitPathLinkTried = false
                    ConnectionLog.append(
                        "WARN",
                        "the exit path is still gone, rebuilding the tunnel",
                    )
                    worker.execute { rebuildTunnel("the exit path is gone") }
                    return
                }
                exitPathLinkTried = false
                exitUnreachableCount++
                exitSilentPolls++
                // The first step waits for a second failed poll, because one can
                // be a hiccup. After a step has run, a single silent poll is
                // enough: that poll was already given the stage pause. A failed
                // SOCKS probe is a fresh verdict of the data path itself and
                // starts the ladder at once.
                if (exitHealStage == 0 && !probeFailed &&
                    exitUnreachableCount < EXIT_UNREACHABLE_BEFORE_RESTART
                ) {
                    return
                }
                if (now < nextExitLinkRestartAt) return
                exitUnreachableCount = 0
                when (exitHealStage) {
                    0 -> {
                        exitHealStage = 1
                        nextExitLinkRestartAt = now + EXIT_HEAL_STAGE_MS
                        ConnectionLog.append(
                            "WARN",
                            "the exit node did not answer, recreating its link",
                        )
                        worker.execute {
                            val sup = supervisor ?: return@execute
                            val pinned = sup.currentPeers().filter { it.pinned }
                            if (pinned.isEmpty()) return@execute
                            sup.restartLinks(pinned, "the exit node stopped answering")
                        }
                        requestExitCheckLater()
                    }
                    1 -> {
                        exitHealStage = 2
                        nextExitLinkRestartAt = now + EXIT_HEAL_STAGE_MS
                        ConnectionLog.append(
                            "WARN",
                            "the exit node is still silent, recreating every peer link",
                        )
                        // The route to the exit is not necessarily carried by
                        // the pinned link: the core picks a parent from the whole
                        // peer set, and a dead socket of any of them blackholes
                        // the exit while still reporting "up". Recreating all of
                        // them is the only way to be sure the path is fresh.
                        worker.execute {
                            val sup = supervisor ?: return@execute
                            sup.restartLinks(sup.currentPeers(), "the exit node is still silent")
                        }
                        requestExitCheckLater()
                    }
                    else -> {
                        exitHealStage = 0
                        nextExitLinkRestartAt = now + exitLinkRestartBackoffMs
                        exitLinkRestartBackoffMs =
                            minOf(exitLinkRestartBackoffMs * 2, EXIT_LINK_RESTART_MAX_MS)
                        ConnectionLog.append(
                            "WARN",
                            "the exit node is still silent after the link restart, rebuilding the tunnel",
                        )
                        // A fresh node, descriptor and forwarding stack is what
                        // the user did by hand: stop and start the tunnel. The
                        // links were already redialled, so the stuck piece is
                        // below them.
                        worker.execute { rebuildTunnel("the exit node is unreachable") }
                    }
                }
            }
        }
    }

    /** Asks for one health poll after the stage pause of the recovery ladder. */
    private fun requestExitCheckLater(delayMs: Long = EXIT_HEAL_STAGE_MS + 3_000L) {
        // The pause plus the budget of the poll that follows it: without the
        // lock the CPU parks after the last write, and the verdict of the fresh
        // link waits for the next five-minute slot, which is exactly the delay
        // the ladder exists to remove.
        if (!screenInteractive) {
            acquireWakeLock()
            mainHandler.removeCallbacks(releaseWakeLockRunnable)
            mainHandler.postDelayed(
                releaseWakeLockRunnable,
                delayMs + EXIT_CHECK_MS + 2_000L,
            )
        }
        mainHandler.postDelayed(
            { if (isActive && !stopping) requestExitCheck() },
            delayMs,
        )
    }

    /** Asks the exit health loop to poll right away instead of waiting a tick. */
    private fun requestExitCheck() {
        exitCheckRequested = true
        synchronized(exitSleeper) { exitSleeper.notifyAll() }
    }

    private fun pushStats() {
        val b = bridge ?: return
        // Nobody can see the figures with the screen off: the counters live in
        // the bridge and the first visible frame reads them later. Skipping the
        // snapshot keeps the event channel and the main thread quiet during the
        // sleep instead of waking them every few seconds for nothing.
        if (!screenInteractive) return
        val now = SystemClock.elapsedRealtime()
        // The window is hidden but the screen is on: the notification is the
        // only consumer, and a byte counter in the panel does not need a fresh
        // number every second. A visible window keeps the full rate.
        val visible = VpnState.uiVisible
        if (!visible && now - lastStatsPushAt < HIDDEN_STATS_INTERVAL_MS) return
        lastStatsPushAt = now
        val rx = b.rxBytes()
        val tx = b.txBytes()
        val exit = try {
            node.exitStatusJSON
        } catch (_: Throwable) {
            ""
        }
        // How many nodes route through this one. The tree only moves when a
        // peer changes its parent, so reading it once per ten seconds is
        // enough and keeps the stats tick cheap.
        if (visible && now - lastTransitAt >= TRANSIT_INTERVAL_MS) {
            lastTransitAt = now
            transitPeers = try {
                // gomobile exposes the Go int as a long.
                node.transitCount.toInt()
            } catch (_: Throwable) {
                0
            }
        }
        VpnState.update {
            it.copy(
                rxBytes = rx,
                txBytes = tx,
                exitStatus = exit,
                transitPeers = transitPeers,
            )
        }
        if (screenInteractive || !settings.energySaving) {
            updateNotification()
        }
    }

    // ------------------------------------------------------------------
    // Notification
    // ------------------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(ALERTS_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    ALERTS_CHANNEL_ID,
                    "Connection problems",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "A connect started from the notification failed"
                    setShowBadge(true)
                },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.tile_label),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Yggdrasil tunnel status"
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** The second line of the notification: the live figures or the reason. */
    private fun notificationBody(status: String, detail: String): String {
        val snapshot = VpnState.current
        return if (detail.isNotEmpty()) {
            detail
        } else if (status == VpnState.STATUS_CONNECTED) {
            // A quota refusal or an operator suspension is the reason a site
            // stops opening while the tunnel itself stays up, so the panel says
            // it in one short line instead of showing only peer counts.
            if (clientSuspended()) {
                "Suspended by the operator"
            } else if (quotaExhausted()) {
                "Traffic quota exhausted"
            } else {
                val speed = if (snapshot.status == VpnState.STATUS_CONNECTED) {
                    String.format(
                        Locale.US,
                        "↓ %s  ↑ %s",
                        formatBytes(snapshot.rxBytes),
                        formatBytes(snapshot.txBytes),
                    )
                } else {
                    ""
                }
                "${snapshot.peersUp}/${snapshot.peersTotal} peers · $speed"
            }
        } else {
            snapshot.nodeAddress
        }
    }

    /**
     * Reads the quota of the active exit profile from the last status poll. The
     * bridge publishes the whole exit status as JSON in [VpnState], so the
     * service needs no extra call to the exit.
     */
    private fun quotaExhausted(): Boolean {
        val raw = VpnState.current.exitStatus
        if (raw.isEmpty()) return false
        return try {
            val status = JSONObject(raw)
            val profiles = status.optJSONArray("profiles") ?: return false
            val activeId = status.optString("activeId")
            for (index in 0 until profiles.length()) {
                val profile = profiles.optJSONObject(index) ?: continue
                // An unset active id means the bridge uses the first profile.
                if (activeId.isNotEmpty() && profile.optString("id") != activeId) continue
                val quota = profile.optJSONObject("quota") ?: return false
                return quota.optBoolean("exhausted")
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** Every link with its overlay state, short enough for one log line. */
    private fun peerSummary(): String {
        return try {
            val arr = org.json.JSONArray(node.peersJSON)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val uri = o.optString("uri")
                    val parsed = try {
                        java.net.URI(uri)
                    } catch (_: Exception) {
                        null
                    }
                    val host = parsed?.host ?: uri
                    val port = parsed?.port ?: -1
                    val state = if (o.optBoolean("up", false)) "up" else "down"
                    val latency = o.optDouble("latencyMs", 0.0).toInt()
                    add("${if (port > 0) "$host:$port" else host} $state ${latency}ms")
                }
            }.joinToString("; ")
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Counters of the node's own userspace stack. The stack carries the exit
     * health poll and the DNS check, so its figures separate a lost answer from
     * a phone that never sent the request.
     */
    private fun internalStackStats(): String {
        return try {
            node.internalStats().orEmpty()
        } catch (t: Throwable) {
            "stack: unavailable (${t.message})"
        }
    }

    /**
     * What the phone was doing when a link died, in one line.
     *
     * The error alone cannot tell a sleeping radio from a peer that closed the
     * socket. A drop with the screen off, a validated network and no Doze points
     * at the peer or the server; the same drop with Doze on points at the system
     * freezing the process. The uptime and the counters come from the last
     * snapshot: a link that died three seconds after it was dialled never
     * carried anything, while one that moved megabytes died under traffic.
     */
    private fun linkDropDetails(): String {
        val power = getSystemService(PowerManager::class.java)
        val screen = if (screenInteractive) {
            "screen on"
        } else {
            val offAt = screenOffAt
            if (offAt > 0L) {
                "screen off for ${(SystemClock.elapsedRealtime() - offAt) / 1000}s"
            } else {
                "screen off"
            }
        }
        val doze = if (power?.isDeviceIdleMode == true) "doze" else "no doze"
        val save = if (power?.isPowerSaveMode == true) "power save on" else "power save off"
        val network = networkMonitor?.describeActive() ?: "network unknown"
        val session = if (lastEstablishedAt > 0L) {
            "session ${(SystemClock.elapsedRealtime() - lastEstablishedAt) / 1000}s"
        } else {
            "session down"
        }
        return "$screen, $network, $doze, $save, $session; links: ${linkList()}"
    }

    /**
     * Writes the drop line while the links are still in the core's table.
     *
     * The "exit node only" mode removes the public peers from the core, and the
     * disconnect report arrives after that: a snapshot taken there finds no
     * links at all and loses the uptime and counters of the ones that just went.
     * This call runs on the supervisor's own thread, so the read may block it
     * without holding up the core.
     */
    private fun logLinkDrop() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDropDetailsAt <= DROP_DETAILS_GAP_MS) return
        lastDropDetailsAt = now
        ConnectionLog.append("INFO", "link drop: ${linkDropDetails()}")
    }

    /** Every configured link with its uptime and counters, for a drop line. */
    private fun linkList(): String {
        // The figures are read from the core right now. The published snapshot
        // only moves on a supervisor tick, and in the "exit node only" mode the
        // supervisor parks for the whole screen-off period: the old figures
        // then describe a link that has been up for hours, not the one that
        // just died.
        val raw = try {
            node.peersJSON
        } catch (_: Throwable) {
            ""
        }.ifBlank { lastPeersJson }
        if (raw.isBlank()) return "none"
        // A link that was just dropped is recreated with zero counters, and
        // the line would then say it never carried anything. The counters of
        // the previous snapshot keep the description honest: they are labelled
        // as the last ones seen, not as the ones of this socket.
        val previous = previousLinkCounters()
        return try {
            val arr = JSONArray(raw)
            val parts = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val peer = arr.optJSONObject(i) ?: continue
                val uri = peer.optString("uri")
                if (uri.isBlank()) continue
                val up = peer.optBoolean("up")
                val state = if (up) "up" else "down"
                val uptime = peer.optDouble("uptimeSeconds", 0.0).toLong()
                val rxBytes = peer.optLong("rxBytes")
                val txBytes = peer.optLong("txBytes")
                val last = if (!up && rxBytes == 0L && txBytes == 0L) {
                    previous[uri]?.let { " (last $it)" }.orEmpty()
                } else {
                    ""
                }
                parts.add(
                    "$uri $state ${uptime}s rx ${formatBytes(rxBytes)} " +
                        "tx ${formatBytes(txBytes)}$last",
                )
            }
            if (parts.isEmpty()) "none" else parts.joinToString(", ")
        } catch (_: Exception) {
            "unreadable"
        }
    }

    /** The byte counters of the previous peer snapshot, by URI. */
    private fun previousLinkCounters(): Map<String, String> {
        val raw = lastPeersJson
        if (raw.isBlank()) return emptyMap()
        return try {
            val arr = JSONArray(raw)
            val out = HashMap<String, String>(arr.length())
            for (i in 0 until arr.length()) {
                val peer = arr.optJSONObject(i) ?: continue
                val uri = peer.optString("uri")
                if (uri.isBlank()) continue
                val rx = peer.optLong("rxBytes")
                val tx = peer.optLong("txBytes")
                if (rx == 0L && tx == 0L) continue
                out[uri] = "rx ${formatBytes(rx)} tx ${formatBytes(tx)}"
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * The core's view of the overlay for one exit address: links with their
     * byte counters, the session and the path to that exit. A log line from
     * the Go side, bounded there by a timeout, so a core whose actors stopped
     * answering reports itself instead of blocking this thread.
     */
    private fun coreStats(exitAddress: String): String {
        val line = try {
            node.coreStats(exitAddress).orEmpty()
        } catch (t: Throwable) {
            "core: unavailable (${t.message})"
        }
        // A timed-out query means some actor of the core stopped answering:
        // the stacks of the overlay goroutines then name the call it is stuck
        // in, which is the only way to find the deadlock from a phone log.
        if (line.contains("does not answer")) {
            try {
                ConnectionLog.append("WARN", node.goroutineDump().orEmpty())
            } catch (t: Throwable) {
                ConnectionLog.append("WARN", "dump: unavailable (${t.message})")
            }
        }
        return line
    }

    /**
     * Reads the operator block of the active exit profile from the last status
     * poll. A suspended client keeps its tunnel up: only the exit refuses new
     * connections, so the notification must explain the state.
     */
    private fun clientSuspended(): Boolean {
        val raw = VpnState.current.exitStatus
        if (raw.isEmpty()) return false
        return try {
            val status = JSONObject(raw)
            val profiles = status.optJSONArray("profiles") ?: return false
            val activeId = status.optString("activeId")
            for (index in 0 until profiles.length()) {
                val profile = profiles.optJSONObject(index) ?: continue
                if (activeId.isNotEmpty() && profile.optString("id") != activeId) continue
                return profile.optBoolean("suspended")
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * The heading of the notification. A tunnel that sends public traffic
     * through an exit node names it, so the panel shows where the traffic
     * leaves the mesh; without an exit the heading stays short.
     */
    private fun notificationTitle(status: String): String {
        val base = when (status) {
            VpnState.STATUS_CONNECTED -> "Connected"
            VpnState.STATUS_CONNECTING -> "Connecting…"
            VpnState.STATUS_RECONNECTING -> "Reconnecting…"
            VpnState.STATUS_DISCONNECTING -> "Disconnecting…"
            else -> "Disconnected"
        }
        if (status != VpnState.STATUS_CONNECTED) return base
        val current = prefs.settings()
        if (!current.exitActive()) return base
        // An unset active id means the bridge uses the first profile.
        val profile = current.exitProfiles.firstOrNull {
            it.id == current.exitActiveId
        } ?: current.exitProfiles.firstOrNull()
        val name = profile?.name?.trim().orEmpty()
        return if (name.isEmpty()) base else "$base - $name"
    }

    private fun buildNotification(status: String, detail: String): Notification {
        val openIntent = Intent(this, Class.forName("com.yggnode.app.MainActivity"))
            .setFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        val open = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, YggVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Without the VPN consent nothing can be established from the panel:
        // Android only shows the consent dialog over an activity, so the action
        // opens the app instead of failing a second later.
        val needsConsent = idle && try {
            VpnService.prepare(this) != null
        } catch (_: Throwable) {
            false
        }
        val start = if (needsConsent) {
            PendingIntent.getActivity(
                this,
                2,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else {
            PendingIntent.getService(
                this,
                2,
                Intent(this, YggVpnService::class.java)
                    .setAction(ACTION_CONNECT)
                    .putExtra(EXTRA_FROM_PANEL, true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val title = if (idle) "Y-Node" else notificationTitle(status)
        val body = notificationBody(status, detail)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(body)
            // An idle service is the app itself after a boot: its notification
            // must stay in the panel like the tray icon of the desktop build.
            .setOngoing(idle || status != VpnState.STATUS_DISCONNECTED)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .apply {
                if (status == VpnState.STATUS_CONNECTED || status == VpnState.STATUS_CONNECTING) {
                    addAction(0, "Disconnect", stop)
                } else if (idle) {
                    addAction(0, "Connect", start)
                }
            }
            .build()
    }

    /**
     * The text the notification carries. The heading is part of the key: a
     * switch of the exit node changes it while the counters stay the same, and
     * without it the panel would keep the name of the previous node.
     */
    private fun notificationKey(status: String, detail: String): String =
        "$idle|$status|${if (idle) "Y-Node" else notificationTitle(status)}|" +
            notificationBody(status, detail)

    private fun goForeground(status: String, detail: String) {
        val notification = buildNotification(status, detail)
        // The posted notification now carries this text; the stats thread must
        // not post the same thing again a moment later.
        lastNotificationKey = notificationKey(status, detail)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } catch (t: Throwable) {
                    // A missing manifest declaration or a vendor restriction:
                    // fall back to the untyped call so the tunnel still gets its
                    // foreground slot instead of being killed at once.
                    ConnectionLog.append("WARN", "typed startForeground failed: ${t.message}")
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            ConnectionLog.append("ERROR", "startForeground failed: ${t.message}")
        }
    }

    private fun updateNotification() {
        if (!isActive) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val status = VpnState.current.status
        val key = notificationKey(status, "")
        if (key == lastNotificationKey) return
        lastNotificationKey = key
        try {
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(status, ""),
            )
        } catch (_: Exception) {
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble() / 1024.0
        var index = 0
        while (value >= 1024.0 && index < units.size - 1) {
            value /= 1024.0
            index++
        }
        return String.format(Locale.US, "%.1f %s", value, units[index])
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }
}
