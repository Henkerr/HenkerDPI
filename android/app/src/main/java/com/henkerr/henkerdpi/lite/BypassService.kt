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
import java.util.concurrent.atomic.AtomicInteger

/** Owns the tunnel. "VPN" is only Android's name for it: traffic goes straight to its server. */
class BypassService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null
    private var engine: Engine? = null
    private var tuning: Thread? = null
    @Volatile private var technique = Desync.TECHNIQUES.first()
    @Volatile private var link: LinkProperties? = null
    @Volatile private var generation = 0
    @Volatile private var network: Network? = null
    private val dns = Dns({ link?.dnsServers ?: emptyList() }, { network?.openConnection(it) ?: it.openConnection() })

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
        if (intent?.action == ACTION_STOP) {
            shutDown()
            return START_NOT_STICKY
        }
        // Also reached with no intent (restarted by Android) and from "Always-on VPN".
        val notice = notification()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(1, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        else startForeground(1, notice)
        if (tunnel == null && !open()) {
            failed = true
            shutDown()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun open(): Boolean {
        if (prepare(this) != null) return false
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
                setBlocking(false)
                if (Build.VERSION.SDK_INT >= 29) setMetered(false)
                setConfigureIntent(openApp())
            }.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish", e)
            null
        } ?: return false
        tunnel = t
        bypassed.set(0)
        engine = Engine(t.fileDescriptor, dns, { technique }, { bypassed.incrementAndGet() }).also { it.start() }
        watchNetwork()
        startedAt = SystemClock.elapsedRealtime()
        failed = false
        running = true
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

    /** Use what this network is known to need, else measure it while traffic already flows. */
    private fun tune(n: Network, properties: LinkProperties) {
        val mine = ++generation
        val cache = getSharedPreferences("techniques", Context.MODE_PRIVATE)
        val id = signature(n, properties)
        cache.getString(id, null)?.takeIf { it in Desync.TECHNIQUES }?.let {
            technique = it
            Log.i(TAG, "technique $it (cached)")
            return
        }
        technique = Desync.TECHNIQUES.first()
        tuning = Thread({
            val (best, sure) = Tuner(dns) { mine != generation }.choose()
            if (mine != generation) return@Thread
            technique = best
            Log.i(TAG, "technique $best (measured, sure=$sure)")
            if (sure) cache.edit().putString(id, best).apply()
        }, "tuner").also { it.start() }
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
        running = false
        generation++
        if (engine != null) {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(watcher)
            engine?.stop()
            engine = null
        }
        tunnel?.close()
        tunnel = null
        network = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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

        @Volatile var running = false; private set
        @Volatile var failed = false
        @Volatile var startedAt = 0L; private set
        val bypassed = AtomicInteger()

        fun start(c: Context) {
            failed = false
            c.startForegroundService(Intent(c, BypassService::class.java))
        }

        fun stop(c: Context) {
            c.startService(Intent(c, BypassService::class.java).setAction(ACTION_STOP))
        }
    }
}
