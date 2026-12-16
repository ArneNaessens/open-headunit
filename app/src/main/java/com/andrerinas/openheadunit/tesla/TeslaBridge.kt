package com.andrerinas.openheadunit.tesla

import android.content.Context
import android.os.SystemClock
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.protocol.messages.TouchEvent
import com.andrerinas.openheadunit.aap.protocol.proto.Input
import com.andrerinas.openheadunit.secondscreen.H264Units
import com.andrerinas.openheadunit.secondscreen.StreamBacklog
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.HeadUnitScreenConfig
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Shows the Android Auto picture in the Tesla browser.
 *
 * The phone runs Open Headunit in Self-Mode, so Android Auto projects to this app on the same
 * phone. Every H.264 access unit of the main picture is teed to [onAccessUnit] and forwarded to
 * the browsers connected to [TeslaWebServer]; their touches come back through [handleText].
 */
object TeslaBridge {

    /** This fork always runs the bridge. */
    const val ENABLED = true
    const val PORT = 8080

    /** Throttle for keyframe asks, so a flapping browser cannot flood the phone with focus events. */
    private const val KEYFRAME_ASK_MIN_INTERVAL_MS = 1500L

    @Volatile private var server: TeslaWebServer? = null
    @Volatile private var appContext: Context? = null

    /** Set by the transport: asks Android Auto for a fresh keyframe. */
    @Volatile var keyframeRequester: (() -> Unit)? = null

    @Volatile private var parameterSets: ByteArray? = null
    @Volatile private var lastConfigJson: String? = null
    @Volatile private var lastKeyframeAskMs = 0L

    val hasClients: Boolean get() = (server?.clientCount ?: 0) > 0

    @Synchronized
    fun start(context: Context) {
        if (!ENABLED || server != null) return
        val ctx = context.applicationContext
        appContext = ctx
        val s = TeslaWebServer(
            port = PORT,
            assets = { name ->
                try { ctx.assets.open("tesla/$name").use { it.readBytes() } } catch (_: Exception) { null }
            },
            onClientJoined = { client -> onClientJoined(client) },
            onText = ::handleText,
        )
        try {
            s.start()
            server = s
            AppLog.i("TeslaBridge: open ${urls().joinToString()} in the Tesla browser")
        } catch (e: Exception) {
            AppLog.e("TeslaBridge: could not start on port $PORT: ${e.message}")
        }
    }

    /** The addresses the car can use, e.g. http://192.168.43.1:8080 on the phone's hotspot. */
    fun urls(): List<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { "http://${it.hostAddress}:$PORT" }
    } catch (_: Exception) { emptyList() }

    /** Every IPv4 address of the phone with its interface, so the hotspot one can be told apart. */
    fun addressReport(): String = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { nif.name to it.hostAddress } }
            .joinToString("\n") { (name, ip) -> "$name  http://$ip:$PORT" } +
            "\n\nTesla VPN: " + (if (TeslaVpnService.running) "on -> open http://${TeslaVpnService.ADDRESS}:$PORT in the Tesla" else "off")
    } catch (e: Exception) { "error: ${e.message}" }

    private fun onClientJoined(client: TeslaWebServer.Client) {
        currentConfigJson()?.let { client.sendText(it) }
        parameterSets?.let { client.offerVideo(StreamBacklog.Chunk(it, keyframe = false, config = true)) }
        requestKeyframe("a browser connected")
    }

    /** Called on the video thread for each access unit of the main picture. Must stay cheap. */
    fun onAccessUnit(buf: ByteArray, offset: Int, length: Int) {
        val s = server ?: return
        if (length <= 0) return
        val config = H264Units.parameterSets(buf, offset, length)
        if (config != null) {
            parameterSets = config
            // A new stream may come with a new size; tell the browsers before its first frame.
            currentConfigJson()?.let { json ->
                if (json != lastConfigJson) {
                    lastConfigJson = json
                    s.broadcastText(json)
                }
            }
        }
        if (s.clientCount == 0) return
        val chunk = StreamBacklog.Chunk(
            buf.copyOfRange(offset, offset + length),
            H264Units.isKeyframe(buf, offset, length),
            config != null,
        )
        if (s.broadcastVideo(chunk)) requestKeyframe("a browser fell behind")
    }

    fun requestKeyframe(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeAskMs < KEYFRAME_ASK_MIN_INTERVAL_MS) return
        lastKeyframeAskMs = now
        val requester = keyframeRequester ?: return
        AppLog.i("TeslaBridge: asking for a keyframe ($reason)")
        try { requester() } catch (e: Exception) { AppLog.w("TeslaBridge: keyframe ask failed: ${e.message}") }
    }

    private fun currentConfigJson(): String? {
        val w = HeadUnitScreenConfig.getNegotiatedWidth()
        val h = HeadUnitScreenConfig.getNegotiatedHeight()
        if (w <= 0 || h <= 0) return null
        val mw = HeadUnitScreenConfig.getWidthMargin()
        val mh = HeadUnitScreenConfig.getHeightMargin()
        return """{"type":"cfg","w":$w,"h":$h,"mw":$mw,"mh":$mh}"""
    }

    /**
     * Browser input, one line per event: "k" asks for a keyframe; "d|m|u,id,nx,ny" is a touch,
     * with nx and ny from 0 to 1 across the visible Android Auto area.
     */
    private fun handleText(msg: String) {
        if (msg == "k") { requestKeyframe("the browser asked"); return }
        val parts = msg.split(',')
        if (parts.size < 4) return
        val action = when (parts[0]) {
            "d" -> Input.TouchEvent.PointerAction.TOUCH_ACTION_DOWN
            "m" -> Input.TouchEvent.PointerAction.TOUCH_ACTION_MOVE
            "u" -> Input.TouchEvent.PointerAction.TOUCH_ACTION_UP
            else -> return
        }
        val w = HeadUnitScreenConfig.getNegotiatedWidth()
        val h = HeadUnitScreenConfig.getNegotiatedHeight()
        if (w <= 0 || h <= 0) return
        // Android Auto draws its UI at the top-left of the buffer; the margins sit right and bottom.
        val uiW = w - HeadUnitScreenConfig.getWidthMargin()
        val uiH = h - HeadUnitScreenConfig.getHeightMargin()
        val nx = parts[2].toFloat().coerceIn(0f, 1f)
        val ny = parts[3].toFloat().coerceIn(0f, 1f)
        val x = (nx * uiW).toInt().coerceIn(0, w)
        val y = (ny * uiH).toInt().coerceIn(0, h)
        val ctx = appContext ?: return
        App.provide(ctx).commManager.send(TouchEvent(SystemClock.elapsedRealtime(), action, x, y))
    }
}
