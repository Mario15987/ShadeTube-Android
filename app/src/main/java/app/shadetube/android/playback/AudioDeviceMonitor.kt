package app.shadetube.android.playback

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class OutputDeviceType {
    SPEAKER,
    WIRED_HEADSET,
    USB_DAC,
    BLUETOOTH,
    HDMI_CAST,
    OTHER,
}

data class AudioOutputDevice(
    val id: String,
    val name: String,
    val type: OutputDeviceType,
    val isActive: Boolean = false,
    val isHiResCapable: Boolean = false,
    val detail: String = "",
    val routeId: String? = null,
)

/**
 * Monitors active audio output hardware (Built-in Speaker, Wired Headset, USB-C DAC, Bluetooth A2DP / LE Audio)
 * and MediaRouter routes. Drives:
 * 1. Per-device AutoEq profile auto-switching when output hardware changes.
 * 2. Auto-pause on external output disconnect & auto-resume if reconnected within 30 minutes.
 * 3. MediaRouter route selection & Android 15 One UI Media Output switcher.
 */
class AudioDeviceMonitor(private val context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaRouter: MediaRouter? = null

    private val _activeDevice = MutableStateFlow(
        AudioOutputDevice(
            id = BUILTIN_SPEAKER_ID,
            name = "Phone Speaker",
            type = OutputDeviceType.SPEAKER,
            isActive = true,
            detail = "48 kHz",
        ),
    )
    val activeDevice: StateFlow<AudioOutputDevice> = _activeDevice.asStateFlow()

    private val _availableDevices = MutableStateFlow<List<AudioOutputDevice>>(emptyList())
    val availableDevices: StateFlow<List<AudioOutputDevice>> = _availableDevices.asStateFlow()

    @Volatile
    private var pausedForLostDeviceId: String? = null
    @Volatile
    private var pausedForLostAtMs: Long = 0L

    var onExternalDeviceDisconnected: ((lostDeviceId: String) -> Boolean)? = null
    var onExternalDeviceReconnected: ((returnedDeviceId: String) -> Unit)? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            val prevLostId = pausedForLostDeviceId
            refreshDevices()
            if (prevLostId != null) {
                val now = System.currentTimeMillis()
                if (now - pausedForLostAtMs <= RECONNECT_WINDOW_MS) {
                    val returned = addedDevices.any { stableDeviceId(it) == prevLostId }
                    if (returned) {
                        pausedForLostDeviceId = null
                        onExternalDeviceReconnected?.invoke(prevLostId)
                    }
                } else {
                    pausedForLostDeviceId = null
                }
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val previousActive = _activeDevice.value
            val lostExternal = removedDevices.firstOrNull { info ->
                val t = classifyType(info)
                t == OutputDeviceType.BLUETOOTH || t == OutputDeviceType.USB_DAC || t == OutputDeviceType.WIRED_HEADSET
            }
            refreshDevices()
            if (lostExternal != null) {
                val lostId = stableDeviceId(lostExternal)
                if (previousActive.id == lostId || previousActive.type != OutputDeviceType.SPEAKER) {
                    val didPause = onExternalDeviceDisconnected?.invoke(lostId) == true
                    if (didPause) {
                        pausedForLostDeviceId = lostId
                        pausedForLostAtMs = System.currentTimeMillis()
                    }
                }
            }
        }
    }

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
            refreshDevices()
        }

        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshDevices()
        }

        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshDevices()
        }

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshDevices()
        }
    }

    init {
        mainHandler.post {
            runCatching {
                audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
            }
            runCatching {
                val router = MediaRouter.getInstance(context)
                mediaRouter = router
                val selector = MediaRouteSelector.Builder()
                    .addControlCategory(MediaControlIntent.CATEGORY_LIVE_AUDIO)
                    .addControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK)
                    .build()
                router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
            }
            refreshDevices()
        }
    }

    fun refreshDevices() {
        val outputs = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        }.getOrDefault(emptyArray())

        val seenIds = LinkedHashSet<String>()
        val list = mutableListOf<AudioOutputDevice>()

        for (info in outputs) {
            val type = classifyType(info) ?: continue
            val id = stableDeviceId(info)
            if (!seenIds.add(id)) continue
            list.add(
                AudioOutputDevice(
                    id = id,
                    name = readableName(info, type),
                    type = type,
                    isHiResCapable = isHiRes(info),
                    detail = buildHardwareDetail(info, type),
                ),
            )
        }

        // Also include MediaRouter live/remote routes not represented as hardware AudioDeviceInfo
        val router = mediaRouter
        if (router != null) {
            for (route in router.routes) {
                if (route.isDefault || route.isSystemRoute) continue
                val rid = "route:${route.id}"
                if (seenIds.add(rid)) {
                    list.add(
                        AudioOutputDevice(
                            id = rid,
                            name = route.name.ifBlank { "Cast / Network Audio" },
                            type = OutputDeviceType.HDMI_CAST,
                            isActive = route.isSelected,
                            detail = route.description.orEmpty().ifBlank { "MediaRouter" },
                            routeId = route.id,
                        ),
                    )
                }
            }
        }

        if (list.isEmpty()) {
            list.add(
                AudioOutputDevice(
                    id = BUILTIN_SPEAKER_ID,
                    name = "Phone Speaker",
                    type = OutputDeviceType.SPEAKER,
                    isActive = true,
                    detail = "48 kHz",
                ),
            )
        }

        // Determine currently routed output: prioritize active external MediaRoute, then USB DAC, Wired, BT, Speaker
        val selectedRoute = router?.selectedRoute?.takeIf { !it.isDefault && !it.isSystemRoute }
        val activeIdx = when {
            selectedRoute != null -> list.indexOfFirst { it.routeId == selectedRoute.id }
            else -> {
                list.indexOfFirst { it.type == OutputDeviceType.USB_DAC }.takeIf { it >= 0 }
                    ?: list.indexOfFirst { it.type == OutputDeviceType.WIRED_HEADSET }.takeIf { it >= 0 }
                    ?: list.indexOfFirst { it.type == OutputDeviceType.BLUETOOTH }.takeIf { it >= 0 }
                    ?: list.indexOfFirst { it.type == OutputDeviceType.HDMI_CAST }.takeIf { it >= 0 }
                    ?: list.indexOfFirst { it.type == OutputDeviceType.SPEAKER }.takeIf { it >= 0 }
                    ?: 0
            }
        }.coerceIn(0, list.lastIndex)

        val marked = list.mapIndexed { idx, dev -> dev.copy(isActive = idx == activeIdx) }
        _availableDevices.value = marked
        _activeDevice.value = marked[activeIdx]
    }

    fun selectDevice(device: AudioOutputDevice): Boolean {
        val router = mediaRouter ?: return false
        if (device.routeId != null) {
            val route = router.routes.firstOrNull { it.id == device.routeId } ?: return false
            router.selectRoute(route)
            refreshDevices()
            return true
        }
        if (device.type == OutputDeviceType.SPEAKER) {
            router.selectRoute(router.defaultRoute)
            refreshDevices()
            return true
        }
        return false
    }

    fun openSystemOutputSwitcher(hostContext: Context) {
        val intents = listOf(
            // Samsung One UI / Android 14-15 Media Output Panel
            Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").apply {
                putExtra("package_name", hostContext.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Settings.ACTION_SOUND_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        for (intent in intents) {
            val ok = runCatching {
                hostContext.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) return
        }
    }

    fun clearPendingReconnect() {
        pausedForLostDeviceId = null
    }

    private fun classifyType(info: AudioDeviceInfo): OutputDeviceType? = when (info.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputDeviceType.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_AUX_LINE,
        -> OutputDeviceType.WIRED_HEADSET
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        -> OutputDeviceType.USB_DAC
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_HEARING_AID,
        -> OutputDeviceType.BLUETOOTH
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        -> OutputDeviceType.HDMI_CAST
        else -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (info.type == AudioDeviceInfo.TYPE_BLE_HEADSET || info.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            ) {
                OutputDeviceType.BLUETOOTH
            } else {
                null
            }
        }
    }

    private fun stableDeviceId(info: AudioDeviceInfo): String {
        val type = classifyType(info) ?: OutputDeviceType.OTHER
        if (type == OutputDeviceType.SPEAKER) return BUILTIN_SPEAKER_ID
        val addr = info.address.orEmpty().trim()
        val prod = info.productName?.toString().orEmpty().trim()
        val key = when {
            addr.isNotEmpty() && addr != "0" -> addr
            prod.isNotEmpty() -> prod.lowercase(Locale.ROOT)
            else -> "type_${info.type}"
        }
        return "${type.name.lowercase(Locale.ROOT)}:$key"
    }

    private fun readableName(info: AudioDeviceInfo, type: OutputDeviceType): String {
        val prod = info.productName?.toString().orEmpty().trim()
        return when (type) {
            OutputDeviceType.SPEAKER -> "Phone Speaker"
            OutputDeviceType.WIRED_HEADSET -> prod.ifEmpty { "Wired Headphones" }
            OutputDeviceType.USB_DAC -> prod.ifEmpty { "USB-C Audio DAC" }
            OutputDeviceType.BLUETOOTH -> prod.ifEmpty { "Bluetooth Audio" }
            OutputDeviceType.HDMI_CAST -> prod.ifEmpty { "Digital / HDMI Output" }
            OutputDeviceType.OTHER -> prod.ifEmpty { "Audio Output" }
        }
    }

    private fun isHiRes(info: AudioDeviceInfo): Boolean {
        val maxRate = info.sampleRates.maxOrNull() ?: 48_000
        val hasHighBit = info.encodings.any {
            it == AudioFormat.ENCODING_PCM_FLOAT ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (it == AudioFormat.ENCODING_PCM_24BIT_PACKED || it == AudioFormat.ENCODING_PCM_32BIT))
        }
        return maxRate >= 96_000 || hasHighBit
    }

    private fun buildHardwareDetail(info: AudioDeviceInfo, type: OutputDeviceType): String {
        val maxRate = info.sampleRates.maxOrNull()
        val rateStr = when {
            maxRate == null || maxRate <= 0 -> "48 kHz"
            maxRate % 1000 == 0 -> "${maxRate / 1000} kHz"
            else -> "%.1f kHz".format(Locale.US, maxRate / 1000.0)
        }
        val tag = when (type) {
            OutputDeviceType.USB_DAC -> if (isHiRes(info)) "USB-C Hi-Res DAC" else "USB-C Audio"
            OutputDeviceType.BLUETOOTH -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    "LE Audio"
                } else {
                    "Bluetooth A2DP"
                }
            }
            OutputDeviceType.WIRED_HEADSET -> "Wired"
            OutputDeviceType.SPEAKER -> "Internal"
            OutputDeviceType.HDMI_CAST -> "Digital"
            OutputDeviceType.OTHER -> "Audio"
        }
        return "$tag • $rateStr"
    }

    companion object {
        const val BUILTIN_SPEAKER_ID = "speaker:builtin"
        private const val RECONNECT_WINDOW_MS = 30L * 60L * 1000L
    }
}
