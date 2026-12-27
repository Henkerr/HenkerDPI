package com.henkerr.henkerdpi.lite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** Owns the tunnel. "VPN" is only Android's name for it: traffic goes straight to its server. */
class BypassService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null
    private var engine: Engine? = null
    private var tuning: Thread? = null
    private var lastStart = 0
    @Volatile private var options = Options()
    @Volatile private var link: LinkProperties? = null
    @Volatile private var generation = 0
    @Volatile private var network: Network? = null
    private val dns = Dns({ link?.dnsServers ?: emptyList() }, { network?.openConnection(it) ?: it.openConnection() },
        { network?.socketFactory?.createSocket() ?: Socket() })

    private val watcher = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(n: Network, properties: LinkProperties) {
            link = properties
            if (n == network) return
            val moved = network != null
            network = n
            dns.forget()
            if (moved) engine?.networkChanged()
            tune(n, properties)
        }

        override fun onLost(n: Network) {
            if (n == network) link = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == ACTION_STOP) {
            shutDown()
            return START_NOT_STICKY
        }
        // Only while on: neither of these may turn protection on.
        if (intent?.action == ACTION_APPLY || intent?.action == ACTION_MEASURE) {
            if (tunnel == null) stopSelf(startId)
            else if (intent.action == ACTION_APPLY) applyOptions()
            else {
                getSharedPreferences("techniques", Context.MODE_PRIVATE).edit().clear().apply()
                retune()
            }
            return START_STICKY
        }
        // Also reached with no intent (restarted by Android) and from "Always-on VPN".
        val notice = notification()
        try {
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(1, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            else startForeground(1, notice)
        } catch (e: RuntimeException) {
            // Restarted by Android after the VPN permission was taken away.
            Log.e(TAG, "startForeground", e)
            failed = true
            shutDown()
            return START_NOT_STICKY
        }
        if (tunnel == null && !open()) {
            failed = true
            shutDown()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun open(): Boolean {
        if (prepare(this) != null) return false
        options = Options.load(this)
        dns.prefer(options.resolver)
        options.technique?.let { technique = it }
        Journal.clear()
        if (!connect()) return false
        bypassed.set(0)
        watchNetwork()
        startedAt = SystemClock.elapsedRealtime()
        failed = false
        running = true
        return true
    }

    /** Settings changed while on: they count from the next connection. */
    private fun applyOptions() {
        val old = options
        options = Options.load(this)
        dns.prefer(options.resolver)
        if (options.technique != old.technique) retune()
        // Which apps stay outside is fixed when the tunnel is made, so make a new one.
        if (options.excluded != old.excluded && !connect()) {
            failed = true
            shutDown()
        }
    }

    private fun retune() {
        val n = network ?: return
        tune(n, link ?: return)
    }

    /** Opens the tunnel, in place of the one before if there is one. */
    private fun connect(): Boolean {
        engine?.stop()
        engine = null
        val old = tunnel
        val t = try {
            Builder().apply {
                setSession(getString(R.string.app_name))
                setMtu(Engine.MTU)
                addAddress("198.18.0.2", 30)
                addDnsServer("198.18.0.1")
                Routes.complement(Routes.LOCAL).forEach {
                    addRoute(java.net.InetAddress.getByAddress(Packets.ipBytes(it.ip)), it.bits)
                }
                // Our own sockets must leave the phone, not come back into the tunnel.
                addDisallowedApplication(packageName)
                for (app in options.excluded) try {
                    addDisallowedApplication(app)
                } catch (_: PackageManager.NameNotFoundException) {
                    // removed since it was chosen
                }
                setBlocking(false)
                if (Build.VERSION.SDK_INT >= 29) setMetered(false)
                setConfigureIntent(openApp())
            }.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish", e)
            null
        } ?: return false
        tunnel = t
        old?.close()
        engine = Engine(t.fileDescriptor, dns, { technique }, { options.sites }, { bypassed.incrementAndGet() }).also { it.start() }
        return true
    }

    /**
     * Follow the network under the tunnel. Since Android 9 the "default" network of a
     * VPN app is its own tunnel, so ask for the best one that is not a VPN.
     */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val main = Handler(Looper.getMainLooper())
        when {
            Build.VERSION.SDK_INT >= 31 -> cm.registerBestMatchingNetworkCallback(request, watcher, main)
            Build.VERSION.SDK_INT >= 28 -> cm.requestNetwork(request, watcher, main)
            else -> cm.registerDefaultNetworkCallback(watcher, main)
        }
    }

    /**
     * Use what was chosen or what this network is known to need, else measure it while
     * traffic already flows.
     */
    private fun tune(n: Network, properties: LinkProperties) {
        val mine = ++generation
        measuring = false
        options.technique?.let { use(it); return }
        val cache = getSharedPreferences("techniques", Context.MODE_PRIVATE)
        val id = signature(n, properties)
        cache.getString(id, null)?.takeIf { it in Desync.TECHNIQUES }?.let {
            use(it)
            Log.i(TAG, "technique $it (cached)")
            return
        }
        technique = Desync.TECHNIQUES.first()
        measuring = true
        tuning = Thread({
            val (best, sure) = Tuner(dns) { mine != generation }.choose()
            if (mine != generation) return@Thread
            use(best)
            measuring = false
            Log.i(TAG, "technique $best (measured, sure=$sure)")
            if (sure) cache.edit().putString(id, best).apply()
        }, "tuner").also { it.start() }
    }

    private fun use(t: String) {
        technique = t
        Journal.add(t, Journal.METHOD)
    }

    private fun signature(n: Network, p: LinkProperties): String {
        val caps = getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(n)
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
            return "cell|" + getSystemService(TelephonyManager::class.java)?.networkOperator
        // Reading the Wi-Fi name needs the location permission; this comes close without it.
        // IPv4 only: IPv6 addresses arrive later and would make one network look like two.
        val gateway = p.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway
        return "lan|" + gateway?.hostAddress + "|" + p.domains + "|" +
            p.dnsServers.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.sorted()
    }

    override fun onRevoke() = shutDown()

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    private fun shutDown() {
        if (running) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(watcher)
        running = false
        generation++
        measuring = false
        engine?.stop()
        engine = null
        tunnel?.close()
        tunnel = null
        network = null
        Journal.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStart)                            // never a start that is still on its way
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BypassService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle(getString(R.string.on))
            .setContentIntent(openApp())
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_status), getString(R.string.stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "HenkerDPI"
        private const val CHANNEL = "status"
        private const val ACTION_STOP = "stop"
        private const val ACTION_APPLY = "apply"
        private const val ACTION_MEASURE = "measure"

        @Volatile var running = false; private set
        @Volatile var failed = false
        @Volatile var startedAt = 0L; private set
        @Volatile var technique = Desync.TECHNIQUES.first(); private set
        @Volatile var measuring = false; private set
        val bypassed = AtomicInteger()

        fun start(c: Context) {
            failed = false
            c.startForegroundService(Intent(c, BypassService::class.java))
        }

        fun stop(c: Context) = tell(c, ACTION_STOP)

        /** Settings changed. While off there is nobody to tell: the next start reads them. */
        fun apply(c: Context) { if (running) tell(c, ACTION_APPLY) }

        /** Forget what was measured, on every network, and measure this one again. */
        fun measure(c: Context) {
            if (!running) return
            measuring = true
            tell(c, ACTION_MEASURE)
        }

        private fun tell(c: Context, action: String) {
            c.startService(Intent(c, BypassService::class.java).setAction(action))
        }
    }
}
