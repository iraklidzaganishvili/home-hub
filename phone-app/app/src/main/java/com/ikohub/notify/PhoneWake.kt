package com.ikohub.notify

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.agenda.Agenda
import com.ikohub.attempt
import com.ikohub.hubConfigs
import com.ikohub.machines.UpdateAlerts
import com.ikohub.mail.MailAlerts
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Alerts pushed over Tailscale, with no push provider in between. Holding a request open in a loop would mean one every
 * ~15 s, so the cell radio never goes idle. Instead, Live alerts listen on the phone's own tailnet address and register it
 * with the server, which POSTs `/hub/wake` when there is something new. The wake carries only the reason, no content; the
 * phone then reads what changed itself. The 15-minute worker stays the safety net and re-registers.
 */
internal object PhoneWake {
    /** Listener port on the phone's tailnet address (hub-api 8790, pc-agent 8791). */
    const val PORT = 8795
    private const val MAX_HEAD = 8 * 1024
    private const val MAX_BODY = 4 * 1024
    private const val READ_TIMEOUT_MS = 5_000
    /** The whole request must arrive in this time, however it is split into packets. */
    private const val READ_DEADLINE_MS = 10_000L
    /** hub-api waits 30 s for the answer; the reads behind a wake must finish before that. */
    const val HANDLE_TIMEOUT_MS = 25_000L
    /** Android stops a background run after 10 min: the reads after the wait must fit in too. */
    const val NETWORK_WAIT_MS = 90_000L

    /** 100.64.0.0/10 or fd7a:115c:a1e0::/48. */
    fun isTailnet(address: InetAddress): Boolean {
        val b = address.address
        return when (address) {
            is Inet4Address -> (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
            is Inet6Address -> b.size == 16 && (b[0].toInt() and 0xff) == 0xfd && (b[1].toInt() and 0xff) == 0x7a &&
                (b[2].toInt() and 0xff) == 0x11 && (b[3].toInt() and 0xff) == 0x5c &&
                (b[4].toInt() and 0xff) == 0xa1 && (b[5].toInt() and 0xff) == 0xe0
            else -> false
        }
    }

    /**
     * The phone's own tailnet address, IPv4 first; null while Tailscale is off. Taken from the VPN network's addresses
     * (a carrier can hand the cell interface a 100.64/10 CGNAT address too), else from a `tun` interface.
     */
    @Suppress("DEPRECATION")
    fun tailnetAddress(context: Context): InetAddress? = attempt {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val vpn = connectivity.allNetworks.filter {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }.flatMap { connectivity.getLinkProperties(it)?.linkAddresses.orEmpty().map { link -> link.address } }
        val candidates = vpn.ifEmpty {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && it.name.startsWith("tun") }
                .flatMap { it.inetAddresses.toList() }
        }
        candidates.filter(::isTailnet).sortedBy { if (it is Inet4Address) 0 else 1 }.firstOrNull()
    }.getOrNull()

    /**
     * Waits until Android lets this app use the network, at most [NETWORK_WAIT_MS]. WorkManager repeats a failed run inside
     * the app, where Android may have cut the app off: every read then fails, and the next try comes only minutes later.
     * WorkManager's own job, due at the same time, opens the network again, and the waiting run goes on at once.
     * Not `activeNetwork`: with a VPN (Tailscale) up it names a network also while the app is cut off.
     */
    suspend fun awaitNetwork(context: Context) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val open = CompletableDeferred<Unit>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            // For this app alone: told right after registering if there is a network, and on every change.
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) { if (!blocked) open.complete(Unit) }
        }
        attempt { connectivity.registerDefaultNetworkCallback(callback) }.onFailure { return }
        try {
            withTimeoutOrNull(NETWORK_WAIT_MS) { open.await() }
        } finally {
            attempt { connectivity.unregisterNetworkCallback(callback) }
        }
    }

    /** One parsed request: a wake to act on, or the status to refuse it with. */
    sealed interface Request {
        data class Wake(val mail: Boolean = false, val agenda: Boolean = false) : Request
        data class Refuse(val status: Int) : Request
    }

    /** Checks the request line, the Bearer token (constant time) and reads the reasons; any odd body = do everything. */
    fun parse(head: String, body: String, token: String): Request {
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return Request.Refuse(400)
        if (parts[1] != "/hub/wake") return Request.Refuse(404)
        if (parts[0] != "POST") return Request.Refuse(405)
        val auth = lines.drop(1).firstNotNullOfOrNull { line ->
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("authorization", ignoreCase = true))
                line.substring(colon + 1).trim() else null
        }
        val expected = "Bearer ${token.trim()}"
        if (token.isBlank() || auth == null ||
            !MessageDigest.isEqual(auth.toByteArray(), expected.toByteArray())) return Request.Refuse(401)
        val reasons = attempt {
            val array = JSONObject(body).getJSONArray("reasons")
            (0 until array.length()).map { array.getString(it) }.toSet()
        }.getOrNull()
        if (reasons == null) return Request.Wake(mail = true, agenda = true)
        return Request.Wake(mail = "mail" in reasons, agenda = "agenda" in reasons)
    }

    /** Reads a request head (to the blank line) and its Content-Length body; null if it is too big or cut short. */
    fun read(input: InputStream): Pair<String, String>? {
        val head = StringBuilder()
        var last4 = 0
        while (true) {
            val c = input.read()
            if (c < 0 || head.length >= MAX_HEAD) return null
            head.append(c.toChar())
            last4 = (last4 shl 8) or c
            if (last4 == 0x0d0a0d0a) break
        }
        val text = head.removeSuffix("\r\n\r\n").toString()
        val length = text.split("\r\n").firstNotNullOfOrNull { line ->
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("content-length", ignoreCase = true))
                line.substring(colon + 1).trim().toIntOrNull() ?: -1 else null
        } ?: 0
        if (length !in 0..MAX_BODY) return null
        val body = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = input.read(body, got, length - got)
            if (n < 0) return null
            got += n
        }
        return text to String(body, Charsets.UTF_8)
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
        405 -> "Method Not Allowed"; else -> "Service Unavailable"
    }

    private fun answer(socket: Socket, status: Int) = attempt {
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status ${reason(status)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            flush()
        }
    }

    /**
     * Serves one connection: only from a tailnet peer ([fromTailnet] decides), only a POST /hub/wake with the token.
     * [handle] runs before the answer, so 200 means the phone has read what was new; 503 makes hub-api retry.
     */
    suspend fun serve(socket: Socket, token: String, fromTailnet: (InetAddress) -> Boolean = ::isTailnet,
        handle: suspend (Request.Wake) -> Boolean) {
        socket.use {
            if (!fromTailnet(socket.inetAddress)) return
            val request = coroutineScope {
                val deadline = launch { delay(READ_DEADLINE_MS); attempt { socket.close() } }
                withContext(Dispatchers.IO) {
                    socket.soTimeout = READ_TIMEOUT_MS
                    attempt { read(socket.getInputStream()) }.getOrNull()
                }.also { deadline.cancel() }
            }?.let { (head, body) -> parse(head, body, token) } ?: Request.Refuse(400)
            if (socket.isClosed) return
            val status = when (request) {
                is Request.Refuse -> request.status
                is Request.Wake -> if (withTimeoutOrNull(HANDLE_TIMEOUT_MS) { handle(request) } == true) 200 else 503
            }
            withContext(Dispatchers.IO) { answer(socket, status) }
        }
    }

    enum class Registered { Yes, Unsupported, Failed }

    suspend fun register(config: HubConfig): Registered = attempt {
        when (val code = HubApi(config).registerPhone(PORT)) {
            in 200..299 -> Registered.Yes
            404, 405 -> Registered.Unsupported
            else -> throw IOException("HTTP $code")
        }
    }.getOrElse { Registered.Failed }

    /** Live alerts turned off: tell hub-api to stop waking this phone (best effort; it forgets after 24 h anyway). */
    fun unregisterLater(context: Context) {
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            attempt { withTimeoutOrNull(10_000) { HubApi(app.hubConfigs().first()).registerPhone(null) } }
        }
    }

    /** What a wake does: read the newest important mail, or the agenda. Success = every read it asked for worked. */
    suspend fun wake(context: Context, config: HubConfig, wake: Request.Wake): Boolean {
        val mail = !wake.mail || attempt { MailAlerts.poll(context, config) }.isSuccess
        // On its own: a closed laptop takes seconds to be sure of, and the wake has to be answered.
        if (wake.mail) UpdateAlerts.pollSoon(context, config)
        val agenda = !wake.agenda || attempt { Agenda.sync(context, config) }.isSuccess
        return mail && agenda
    }
}

/**
 * The listener inside [LiveAlertsService]: binds [PhoneWake.PORT] on the phone's tailnet address only, registers it,
 * serves wakes one at a time, and rebinds + re-registers when the address changes (Tailscale restarted). Waits without
 * any network traffic while Tailscale is off. Returns [Outcome.Unsupported] when hub-api has no `/api/phone` (an old
 * server: the service then polls as before) and [Outcome.Stopped] when alerts are no longer allowed.
 */
internal class PushListener(private val context: Context, private val config: HubConfig) {
    enum class Outcome { Unsupported, Stopped }

    private val changes = Channel<Unit>(Channel.CONFLATED)

    suspend fun run(): Outcome {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { changes.trySend(Unit) }
            override fun onLost(network: Network) { changes.trySend(Unit) }
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) { changes.trySend(Unit) }
        }
        // Every network including the VPN (Tailscale), whose link change means a new tailnet address.
        val request = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        attempt { connectivity.registerNetworkCallback(request, callback) }
        try {
            while (true) {
                if (!allowed()) return Outcome.Stopped
                val address = PhoneWake.tailnetAddress(context)
                if (address == null) {
                    awaitChange(60_000)
                    continue
                }
                val server = attempt {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(address, PhoneWake.PORT), 8)
                    }
                }.getOrNull()
                if (server == null) {
                    awaitChange(10_000)
                    continue
                }
                val outcome = try {
                    serveOn(server, address)
                } finally {
                    attempt { server.close() }
                }
                if (outcome != null) return outcome
            }
        } finally {
            attempt { connectivity.unregisterNetworkCallback(callback) }
        }
    }

    private fun allowed() = HubAlerts.allowed(context) && HubAlerts.networkAllowed(context) &&
        config.token.isNotBlank()

    private suspend fun awaitChange(ms: Long) {
        withTimeoutOrNull(ms) { changes.receive() }
    }

    /** Serves on [server] until the address changes (null: rebind) or registration says the server is old. */
    private suspend fun serveOn(server: ServerSocket, address: InetAddress): Outcome? = coroutineScope {
        var outcome: Outcome? = null
        // A blocked accept() ignores cancellation: closing the socket is what ends it (children are cancelled at once).
        // UNDISPATCHED: the try is entered before this returns, so a cancel that comes before accept() still closes it.
        launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { attempt { server.close() } }
        }
        launch {
            var retry = 5_000L
            while (isActive) {
                when (PhoneWake.register(config)) {
                    PhoneWake.Registered.Yes -> {
                        // Catch up on anything that arrived before the listener was registered (no wake covers it).
                        attempt { Agenda.sync(context, config) }
                        attempt { MailAlerts.poll(context, config) }
                        UpdateAlerts.pollSoon(context, config)
                        break
                    }
                    PhoneWake.Registered.Unsupported -> {
                        outcome = Outcome.Unsupported
                        attempt { server.close() }
                        break
                    }
                    PhoneWake.Registered.Failed -> {
                        delay(retry)
                        retry = (retry * 2).coerceAtMost(15 * 60_000L)
                    }
                }
            }
        }
        launch {
            while (isActive) {
                awaitChange(5 * 60_000L)
                if (PhoneWake.tailnetAddress(context) != address || !allowed()) {
                    attempt { server.close() }
                    break
                }
            }
        }
        val power = context.getSystemService(PowerManager::class.java)
        while (isActive) {
            val socket = try {
                runInterruptible(Dispatchers.IO) { server.accept() }
            } catch (closed: SocketException) {
                break
            } catch (error: IOException) {
                break
            }
            PhoneWake.serve(socket, config.token) { wake ->
                val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ikohub:hub-wake")
                lock.acquire(PhoneWake.HANDLE_TIMEOUT_MS + 10_000)
                try {
                    allowed() && PhoneWake.wake(context, config, wake)
                } finally {
                    if (lock.isHeld) lock.release()
                }
            }
        }
        coroutineContext.cancelChildren()
        outcome ?: if (!allowed()) Outcome.Stopped else null
    }
}
