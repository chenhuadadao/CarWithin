package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    val fps: Int = 20,
    val model: InstrumentModel = InstrumentModel.NINEBOT_FIVE,
    val logs: List<String> = emptyList(),
    val p2pInterface: String = "",
    val p2pLocalIp: String = "",
    val p2pRemoteIp: String = "",
    val p2pNetworkBound: Boolean = false,
    val nwgP2pPrefix: String = DeviceCatalog.DEFAULT_NWG150_PREFIX,
    val nwgWifiSsid: String = ProjectionService.DEFAULT_NWG_WIFI_SSID,
    val nwgWifiPassword: String = "",
    val nwgWifiHidden: Boolean = true,
    val nwgTargetIp: String = "",
    val nwgPreset: PxcTestPatternSession.Preset = PxcTestPatternSession.Preset.WUYANG_NWG150,
    val nwgPackageName: String = PxcTestPatternSession.Preset.WUYANG_NWG150.defaultPackageName(),
    val nwgRunning: Boolean = false,
    val nwgStatus: String = "待机 · 开启仪表后点击启动，将自动 P2P 直连 NWG150 并推测试图",
    val nwgNegotiatedSize: String = "",
    val nwgPullCount: Long = 0L,
    val nwgFramesSent: Int = 0,
    val nwgLogs: List<String> = emptyList(),
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val pxcExecutor = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    internal lateinit var vehicleBle: NinebotVehicleBle
        private set
    private var route: P2pController.Route? = null
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var pxcSession: PxcTestPatternSession? = null
    private var nwgAwaitingP2p = false
    private var lastNwgStartAttemptMs = 0L
    private var nwgP2pScanTimeout: Runnable? = null
    private var nwgP2pRetry1: Runnable? = null
    private var nwgP2pRetry2: Runnable? = null
    private var foreground = false
    private var autoOutput = false
    private var needsVehicleNavigation = false
    private var vehicleNavigationReady = false
    private var canReconnectVehicleWifi = false
    private var pendingVehicleTarget: Target? = null
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        CrashStore.install(this)

        val savedModel = InstrumentModel.entries.find { it.name == settings.getString("model", null) }
        val savedPreset = PxcTestPatternSession.Preset.entries.find { it.name == settings.getString("nwg_preset", null) }
            ?: PxcTestPatternSession.Preset.WUYANG_NWG150
        val savedNwgP2pPrefix = settings.getString("nwg_p2p_prefix", DeviceCatalog.DEFAULT_NWG150_PREFIX)
            ?: DeviceCatalog.DEFAULT_NWG150_PREFIX
        val savedNwgSsid = settings.getString("nwg_wifi_ssid", DEFAULT_NWG_WIFI_SSID) ?: ""
        val savedNwgPassword = settings.getString("nwg_wifi_password", "") ?: ""
        val savedNwgHidden = settings.getBoolean("nwg_wifi_hidden", true)
        val savedNwgIp = settings.getString("nwg_target_ip", "") ?: ""
        val savedNwgPkg = settings.getString("nwg_package_name", null) ?: savedPreset.defaultPackageName()
        val lastCrashLines = CrashStore.toDisplayLines(CrashStore.peekLastCrash(this))
        mutableState.update {
            it.copy(
                fps = settings.getInt("fps", 20).takeIf { fps -> fps in listOf(20, 25, 30) } ?: 20,
                model = savedModel ?: it.model,
                nwgP2pPrefix = savedNwgP2pPrefix,
                nwgWifiSsid = savedNwgSsid,
                nwgWifiPassword = savedNwgPassword,
                nwgWifiHidden = savedNwgHidden,
                nwgTargetIp = savedNwgIp,
                nwgPreset = savedPreset,
                nwgPackageName = savedNwgPkg,
                nwgLogs = if (lastCrashLines.isNotEmpty()) lastCrashLines + it.nwgLogs else it.nwgLogs,
                logs = if (lastCrashLines.isNotEmpty()) {
                    listOf("检测到上次未捕获崩溃记录，已置顶显示在 NWG150 诊断日志中") + it.logs
                } else it.logs,
            )
        }
        vehicleBle = NinebotVehicleBle(this, ::record, ::vehicleNavigationChanged)
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) {
                record(message)
                if (state.value.model == InstrumentModel.NWG150_PXC) {
                    recordNwg("[P2P] $message")
                    if (nwgAwaitingP2p && route == null && !state.value.connecting &&
                        (message.contains("权限缺失") || message.contains("不可用"))
                    ) {
                        cancelNwgP2pWait()
                        mutableState.update { it.copy(nwgRunning = false, nwgStatus = "P2P 无法启动：$message") }
                        releaseForegroundIfIdle()
                    }
                }
            }

            override fun peers(peers: List<WifiP2pDevice>) {
                mutableState.update { it.copy(peers = peers) }
                if (state.value.model == InstrumentModel.NWG150_PXC
                    && nwgAwaitingP2p
                    && route == null
                    && !state.value.connecting
                    && pxcSession == null
                ) {
                    pickMatchingNwgPeer(peers, state.value.nwgP2pPrefix)?.let { peer ->
                        connectNwgP2pPeer(peer)
                    }
                }
            }

            override fun route(next: P2pController.Route?) {
                try {
                    val changed = next != route
                    if (changed) {
                        stopOutput()
                        if (pxcSession != null) {
                            val active = pxcSession
                            pxcSession = null
                            active?.stop()
                            recordNwg("P2P 链路已断开或切换，已停止 PXC 测试图推流")
                            mutableState.update {
                                it.copy(
                                    nwgRunning = false,
                                    nwgStatus = if (next == null) "P2P 链路已断开，PXC 推流已停止" else "P2P 链路已切换",
                                )
                            }
                            releaseForegroundIfIdle()
                        }
                    }
                    route = next
                    mutableState.update {
                        it.copy(
                            connected = next != null,
                            connecting = false,
                            connection = next?.let { r -> "已连接 " + r.target().name() } ?: it.connection,
                            p2pInterface = next?.iface().orEmpty(),
                            p2pLocalIp = next?.local()?.hostAddress.orEmpty(),
                            p2pRemoteIp = next?.remote()?.hostAddress.orEmpty(),
                            p2pNetworkBound = next?.network() != null,
                            output = if (next == null && autoOutput) "等待连接仪表" else it.output,
                        )
                    }
                    if (next != null) {
                        val key = state.value.model.name
                        settings.edit().putString("target_name_" + key, next.target().name())
                            .putString("target_mac_" + key, next.target().mac()).apply()
                        if (needsVehicleNavigation && vehicleNavigationReady && pendingVehicleTarget == next.target()) {
                            bindVehicleTarget(next.target())
                        }
                        pendingVehicleTarget = null
                        if (autoOutput) startOutput(false)
                        if (state.value.model == InstrumentModel.NWG150_PXC) {
                            recordNwg(
                                "★★★ P2P 通道已就绪：${next.target().name()} (${next.target().mac()}) | " +
                                    "${next.iface()} ${next.local()?.hostAddress ?: "-"} → ${next.remote()?.hostAddress ?: "-"} | " +
                                    (if (next.network() != null) "P2P Network" else "本地 IP 直绑") + " ★★★",
                            )
                            if (nwgAwaitingP2p) {
                                cancelNwgP2pWait()
                                launchNwgPxcOnRoute(next)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    val summary = formatThrowableSummary("处理 P2P 路由回调异常", t)
                    android.util.Log.e("CarWithinNwg", summary, t)
                    record(summary)
                    if (state.value.model == InstrumentModel.NWG150_PXC) {
                        cancelNwgP2pWait()
                        recordNwg("✗ $summary")
                        mutableState.update { it.copy(nwgRunning = false, nwgStatus = summary) }
                        releaseForegroundIfIdle()
                    }
                }
            }

            override fun connectionStatus(message: String, connecting: Boolean) {
                val wasConnecting = state.value.connecting
                mutableState.update { it.copy(connection = message, connecting = connecting) }
                if (state.value.model == InstrumentModel.NWG150_PXC && nwgAwaitingP2p) {
                    val isTerminalFailure = !connecting && route == null && (
                        wasConnecting
                            || message.contains("失败")
                            || message.contains("超时")
                            || message.contains("未找到")
                            || message.contains("不符")
                            || message.contains("已断开")
                            || message.contains("请开启 Wi-Fi")
                            || message.contains("已有其他")
                            || message.contains("不可用")
                            || message.contains("已关闭")
                            || message.contains("异常")
                        )
                    if (isTerminalFailure) {
                        cancelNwgP2pWait()
                        recordNwg("✗ P2P 直连中止：$message")
                        mutableState.update { it.copy(nwgRunning = false, nwgStatus = "P2P 连接未完成：$message") }
                        releaseForegroundIfIdle()
                    } else if (connecting || !message.contains("请选择")) {
                        mutableState.update { it.copy(nwgStatus = message) }
                    }
                }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopNwgTestPattern()
            stopOutput()
            stopCarLife()
        }
        return START_NOT_STICKY
    }

    internal fun scan() {
        p2p.scan()
    }

    internal fun selectModel(model: InstrumentModel) {
        if (state.value.connecting || route != null || needsVehicleNavigation || pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(model = model) }
        settings.edit().putString("model", model.name).apply()
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName, state.value.nwgP2pPrefix)) return
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess {
                if (needsVehicleNavigation && vehicleNavigationReady) pendingVehicleTarget = it
                p2p.connect(it, false)
            }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun disconnect() {
        val hadNwg = nwgAwaitingP2p || pxcSession != null
        cancelNwgP2pWait()
        val session = pxcSession
        pxcSession = null
        session?.stop()
        if (hadNwg) {
            recordNwg("已手动断开 P2P 并停止测试图推流")
            mutableState.update { it.copy(nwgRunning = false, nwgStatus = "已断开 P2P") }
            releaseForegroundIfIdle()
        }
        p2p.disconnect()
    }

    private fun vehicleTargetKey(): String? = vehicleBle.state.value.saved?.let {
        "vehicle_route_${it.address}_${state.value.model.name}"
    }

    private fun pairedVehicleTarget(): Target? {
        val key = vehicleTargetKey() ?: return null
        val name = settings.getString(key + "_name", null) ?: return null
        val mac = settings.getString(key + "_mac", null) ?: return null
        return runCatching { Target(name, mac) }.getOrNull()
    }

    internal fun bindConnectedVehicleTarget() {
        val active = route?.target() ?: return
        if (!state.value.model.supportsVehicleBle || source != null) return
        bindVehicleTarget(active)
        record("已为当前车辆保存仪表 ${active.name()}")
    }

    private fun bindVehicleTarget(target: Target) {
        val key = vehicleTargetKey() ?: return
        settings.edit().putString(key + "_name", target.name()).putString(key + "_mac", target.mac()).apply()
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in listOf(20, 25, 30)) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    internal fun displayArea(model: InstrumentModel) =
        OutputDisplayArea.decode(settings.getString("output_area_${model.name}", null))
            .bounded(model.profile.width(), model.profile.height())

    internal fun saveDisplayArea(model: InstrumentModel, area: OutputDisplayArea) {
        if (output != null || state.value.model != model) return
        val bounded = area.bounded(model.profile.width(), model.profile.height())
        settings.edit().putString("output_area_${model.name}", bounded.encode()).apply()
    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false) {
        if (source != null) return
        if (state.value.testPattern) stopOutput()
        keepRunning()
        val session = CarLifeSession(state.value.fps)
        source = session
        autoOutput = withInstrument
        needsVehicleNavigation = withInstrument && state.value.model.supportsVehicleBle && vehicleBle.state.value.saved != null
        vehicleNavigationReady = false
        canReconnectVehicleWifi = canReconnect
        pendingVehicleTarget = null
        session.attach(previewSurface)
        mutableState.update { it.copy(carLifeRunning = true, source = "等待 Car+ 的本机 CarLife 连接") }
        receiver.execute { session.link.connect(45_000) }
        if (needsVehicleNavigation) {
            if (vehicleBle.startNavigation()) mutableState.update { it.copy(output = "正在通过蓝牙唤醒九号仪表…") }
            else mutableState.update { it.copy(output = vehicleBle.state.value.status) }
        } else if (autoOutput) prepareInstrument(canReconnect)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, 50_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                finishSource(session, "等待 CarLife 首帧超时，请检查 Car+ 版本和车联界面")
            }
        }, 75_000)
    }

    private fun vehicleNavigationChanged(ready: Boolean, message: String) {
        if (!needsVehicleNavigation || !autoOutput || source == null) return
        vehicleNavigationReady = ready
        if (ready) {
            prepareInstrument(canReconnectVehicleWifi)
        } else {
            stopOutput(message)
            mutableState.update { it.copy(output = message) }
        }
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        if (state.value.model.usesWifiLanPxc) return
        val vehicleTarget = if (needsVehicleNavigation) pairedVehicleTarget() else null
        if (route != null && (!needsVehicleNavigation || route?.target() == vehicleTarget)) {
            startOutput(false)
            return
        }
        val model = state.value.model
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (needsVehicleNavigation) vehicleTarget
        else if (name != null && mac != null && model.matches(name)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            needsVehicleNavigation && route != null -> "当前 Wi-Fi 仪表未与此车辆关联，请断开后重新选择仪表"
            state.value.connecting -> "等待连接仪表"
            target == null && needsVehicleNavigation -> "导航已开启，请扫描并选择这辆车的 Wi-Fi 仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (route == null && target != null && canReconnect && !state.value.connecting) p2p.connect(target, true)
    }

    internal fun stopCarLife() {
        source?.let { finishSource(it, "CarLife 已停止") }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        autoOutput = false
        endVehicleNavigation()
        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        mutableState.update { it.copy(carLifeRunning = false, source = message) }
        record(message)
        releaseForegroundIfIdle()
    }

    internal fun startOutput(testPattern: Boolean) {
        if (state.value.model.usesWifiLanPxc) return
        val target = route ?: return
        if (needsVehicleNavigation && (!vehicleNavigationReady || target.target() != pairedVehicleTarget())) return
        if ((!testPattern && source == null) || output != null) return
        keepRunning()
        lateinit var session: InstrumentOutput
        val settings = state.value
        val model = settings.model
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(model.profile.width(), model.profile.height(), settings.fps,
                model.profile.bitrate(), 0, StreamProfile.Scale.FIT)
        } else model.profile
        var failed: String? = null
        session = InstrumentOutput(
            this, target, profile, if (testPattern) null else preview, displayArea(model),
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = { reason ->
                main.post {
                    if (output === session) {
                        stopOutput(reason ?: failed ?: "仪表投屏会话已结束")
                        if (needsVehicleNavigation) {
                            autoOutput = false
                            endVehicleNavigation()
                        }
                    }
                }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = when {
                model == InstrumentModel.NINEBOT_JPEG -> "等待九号 4.3 寸仪表回应…"
                testPattern -> "正在发送动态测试图"
                else -> "等待 CarLife 画面"
            },
        ) }
        sender.execute { session.run() }
    }

    internal fun pauseOutput() {
        autoOutput = false
        endVehicleNavigation()
        stopOutput()
    }

    private fun endVehicleNavigation() {
        if (needsVehicleNavigation) vehicleBle.stopNavigation()
        needsVehicleNavigation = false
        vehicleNavigationReady = false
        pendingVehicleTarget = null
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        output = null
        session.stop()
        source?.enableInstrument(false)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    internal fun updateNwgP2pPrefix(prefix: String) {
        if (state.value.connected || state.value.connecting || pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(nwgP2pPrefix = prefix) }
        settings.edit().putString("nwg_p2p_prefix", prefix).apply()
    }

    internal fun updateNwgWifiSsid(ssid: String) {
        if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(nwgWifiSsid = ssid) }
        settings.edit().putString("nwg_wifi_ssid", ssid).apply()
    }

    internal fun updateNwgWifiPassword(password: String) {
        if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(nwgWifiPassword = password) }
        settings.edit().putString("nwg_wifi_password", password).apply()
    }

    internal fun updateNwgWifiHidden(hidden: Boolean) {
        if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(nwgWifiHidden = hidden) }
        settings.edit().putBoolean("nwg_wifi_hidden", hidden).apply()
    }

    internal fun updateNwgTargetIp(ip: String) {
        if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(nwgTargetIp = ip) }
        settings.edit().putString("nwg_target_ip", ip).apply()
    }

    internal fun selectNwgPreset(preset: PxcTestPatternSession.Preset) {
        if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        val defaultPkg = preset.defaultPackageName()
        mutableState.update { it.copy(nwgPreset = preset, nwgPackageName = defaultPkg) }
        settings.edit()
            .putString("nwg_preset", preset.name)
            .putString("nwg_package_name", defaultPkg)
            .apply()
    }

    internal fun updateNwgPackageName(packageName: String) {
        if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning) return
        mutableState.update { it.copy(nwgPackageName = packageName) }
        settings.edit().putString("nwg_package_name", packageName).apply()
    }

    internal fun clearNwgLogs() {
        CrashStore.clearLastCrash(this)
        mutableState.update { it.copy(nwgLogs = emptyList()) }
    }

    internal fun startNwgTestPattern() {
        try {
            if (pxcSession != null || nwgAwaitingP2p || state.value.nwgRunning || !state.value.model.usesWifiLanPxc) return
            val now = SystemClock.elapsedRealtime()
            if (shouldDebounce(lastNwgStartAttemptMs, now)) return
            lastNwgStartAttemptMs = now
            keepRunning(hasMediaProjectionToken = false)
            val snapshot = state.value
            val activeRoute = route
            if (activeRoute != null) {
                launchNwgPxcOnRoute(activeRoute)
                return
            }

            val prefix = snapshot.nwgP2pPrefix.trim().ifEmpty { DeviceCatalog.DEFAULT_NWG150_PREFIX }
            nwgAwaitingP2p = true
            mutableState.update {
                it.copy(
                    nwgRunning = true,
                    nwgStatus = if (snapshot.connecting) snapshot.connection else "正在扫描 P2P 仪表（$prefix）…",
                    nwgNegotiatedSize = "",
                    nwgPullCount = 0L,
                    nwgFramesSent = 0,
                )
            }
            recordNwg(
                "===== 启动 NWG150 P2P 联调（${snapshot.nwgPreset.title()} | 目标前缀=$prefix | package=${snapshot.nwgPackageName}）=====",
            )
            if (snapshot.connecting) {
                recordNwg("检测到 P2P 正在连接中，等待通道就绪后自动启动 PXC 推流…")
                return
            }

            val existingPeer = pickMatchingNwgPeer(snapshot.peers, prefix)
            if (existingPeer != null) {
                connectNwgP2pPeer(existingPeer)
                return
            }

            scheduleNwgP2pDiscovery(prefix)
            p2p.scan()
        } catch (t: Throwable) {
            cancelNwgP2pWait()
            val summary = formatThrowableSummary("启动 NWG150 测试图推流异常", t)
            android.util.Log.e("CarWithinNwg", summary, t)
            recordNwg("✗ $summary")
            mutableState.update { it.copy(nwgRunning = false, nwgStatus = summary) }
            releaseForegroundIfIdle()
        }
    }

    private fun pickMatchingNwgPeer(peers: List<WifiP2pDevice>, prefix: String): WifiP2pDevice? {
        val trimmed = prefix.trim()
        val candidates = peers.filter {
            !it.deviceAddress.isNullOrBlank() && DeviceCatalog.nwg150Candidate(it.deviceName, prefix)
        }
        if (candidates.isEmpty()) return null
        if (trimmed.isNotEmpty()) {
            candidates.firstOrNull { it.deviceName.orEmpty().trim().equals(trimmed, ignoreCase = true) }?.let { return it }
        }
        return candidates.minByOrNull { it.deviceName.orEmpty() }
    }

    private fun connectNwgP2pPeer(peer: WifiP2pDevice) {
        cancelNwgP2pScanTimers()
        val name = peer.deviceName.orEmpty()
        val mac = peer.deviceAddress.orEmpty()
        runCatching { Target(name, mac) }
            .onSuccess { target ->
                recordNwg("发现匹配仪表：${target.name()} (${target.mac()})，正在以 P2P Client (WPS PBC / goIntent=0) 直连…")
                mutableState.update { it.copy(nwgStatus = "正在 P2P 连接 ${target.name()}，请留意系统提示…") }
                p2p.connect(target, false)
            }
            .onFailure {
                cancelNwgP2pWait()
                recordNwg("✗ 发现的 P2P 设备缺少完整名称或 MAC 地址：$name / $mac")
                mutableState.update { it.copy(nwgRunning = false, nwgStatus = "P2P 设备信息不完整，请重试") }
                releaseForegroundIfIdle()
            }
    }

    private fun scheduleNwgP2pDiscovery(prefix: String) {
        cancelNwgP2pScanTimers()
        val retry1 = Runnable {
            if (nwgAwaitingP2p && route == null && !state.value.connecting) {
                recordNwg("P2P 二次扫描中（目标 $prefix）…")
                p2p.scan()
            }
        }
        val retry2 = Runnable {
            if (nwgAwaitingP2p && route == null && !state.value.connecting) {
                recordNwg("P2P 三次扫描中（目标 $prefix）…")
                p2p.scan()
            }
        }
        val timeout = Runnable {
            if (nwgAwaitingP2p && route == null && !state.value.connecting) {
                cancelNwgP2pWait()
                val msg = "未发现匹配「$prefix」的 P2P 仪表（15s 超时），请确认仪表已开机并进入投屏/互联界面"
                recordNwg("✗ $msg")
                mutableState.update { it.copy(nwgRunning = false, nwgStatus = msg) }
                releaseForegroundIfIdle()
            }
        }
        nwgP2pRetry1 = retry1
        nwgP2pRetry2 = retry2
        nwgP2pScanTimeout = timeout
        main.postDelayed(retry1, 4_000L)
        main.postDelayed(retry2, 9_000L)
        main.postDelayed(timeout, NWG_P2P_DISCOVERY_TIMEOUT_MS)
    }

    private fun cancelNwgP2pScanTimers() {
        nwgP2pRetry1?.let(main::removeCallbacks)
        nwgP2pRetry2?.let(main::removeCallbacks)
        nwgP2pScanTimeout?.let(main::removeCallbacks)
        nwgP2pRetry1 = null
        nwgP2pRetry2 = null
        nwgP2pScanTimeout = null
    }

    private fun cancelNwgP2pWait() {
        nwgAwaitingP2p = false
        cancelNwgP2pScanTimers()
    }

    private fun launchNwgPxcOnRoute(activeRoute: P2pController.Route) {
        if (pxcSession != null) return
        try {
            val snapshot = state.value
            mutableState.update {
                it.copy(
                    nwgRunning = true,
                    nwgStatus = "P2P 已连接 ${activeRoute.target().name()}，正在启动 PXC 握手…",
                    nwgNegotiatedSize = "",
                    nwgPullCount = 0L,
                    nwgFramesSent = 0,
                )
            }
            recordNwg(
                "===== 启动 NWG150 PXC 推流（${snapshot.nwgPreset.title()} | P2P=${activeRoute.target().name()} | " +
                    "${activeRoute.iface()} ${activeRoute.local()?.hostAddress ?: "等待DHCP"} → ${activeRoute.remote()?.hostAddress ?: "-"}）=====",
            )
            lateinit var session: PxcTestPatternSession
            session = PxcTestPatternSession(
                this,
                activeRoute,
                snapshot.nwgPreset,
                snapshot.nwgPackageName,
                object : PxcTestPatternSession.Listener {
                    override fun onLog(message: String) {
                        main.post { recordNwg(message) }
                    }

                    override fun onStatus(status: String) {
                        main.post {
                            if (pxcSession === session) {
                                mutableState.update { it.copy(nwgStatus = status) }
                            }
                        }
                    }

                    override fun onNegotiated(mediaSize: PxcProtocol.MediaSize) {
                        main.post {
                            if (pxcSession === session) {
                                mutableState.update {
                                    it.copy(nwgNegotiatedSize = "${mediaSize.width()}×${mediaSize.height()} @ ${mediaSize.fps()} FPS")
                                }
                            }
                        }
                    }

                    override fun onMetrics(pullCount: Long, framesSent: Int, summary: String) {
                        main.post {
                            if (pxcSession === session) {
                                mutableState.update {
                                    it.copy(nwgPullCount = pullCount, nwgFramesSent = framesSent, nwgStatus = summary)
                                }
                            }
                        }
                    }

                    override fun onFinished(reason: String) {
                        main.post {
                            if (pxcSession === session) {
                                pxcSession = null
                                mutableState.update { it.copy(nwgRunning = false, nwgStatus = reason) }
                                recordNwg("会话结束：$reason")
                                releaseForegroundIfIdle()
                            }
                        }
                    }
                },
            )
            pxcSession = session
            pxcExecutor.execute {
                try {
                    session.run()
                } catch (t: Throwable) {
                    val summary = formatThrowableSummary("PXC 后台推流线程异常", t)
                    android.util.Log.e("CarWithinNwg", summary, t)
                    main.post {
                        recordNwg("✗ $summary")
                        if (pxcSession === session) {
                            pxcSession = null
                            mutableState.update { it.copy(nwgRunning = false, nwgStatus = summary) }
                            releaseForegroundIfIdle()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            pxcSession = null
            val summary = formatThrowableSummary("初始化 NWG150 PXC 会话异常", t)
            android.util.Log.e("CarWithinNwg", summary, t)
            recordNwg("✗ $summary")
            mutableState.update { it.copy(nwgRunning = false, nwgStatus = summary) }
            releaseForegroundIfIdle()
        }
    }

    internal fun stopNwgTestPattern() {
        val wasAwaiting = nwgAwaitingP2p
        val session = pxcSession
        if (!wasAwaiting && session == null && !state.value.nwgRunning) return
        cancelNwgP2pWait()
        pxcSession = null
        session?.stop()
        if (wasAwaiting && state.value.connecting) {
            p2p.disconnect()
        }
        recordNwg(
            if (session != null) "已停止测试图推流，正在释放三端口监听与编码器"
            else "已取消 NWG150 P2P 自动连接",
        )
        mutableState.update { it.copy(nwgRunning = false, nwgStatus = "测试图推流已停止") }
        releaseForegroundIfIdle()
    }

    private fun recordNwg(message: String) {
        if (message.isBlank()) return
        val line = "${LocalTime.now().format(NWG_TIME_FORMAT)}  $message"
        android.util.Log.i("CarWithinNwg", line)
        mutableState.update { current ->
            val updated = current.nwgLogs + line
            current.copy(nwgLogs = if (updated.size > 250) updated.takeLast(250) else updated)
        }
    }

    internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        mutableState.update { it.copy(logs = (listOf(message) + it.logs).take(30)) }
    }

    internal fun recordP2pPermissionDenied(missingPermissions: List<String>) {
        val detail = if (missingPermissions.isEmpty()) {
            "附近 Wi-Fi 设备与精确位置权限"
        } else {
            missingPermissions.joinToString("、")
        }
        val message = "未授予 $detail，无法发起 P2P 扫描，请在应用权限中允许后重试"
        record(message)
        if (state.value.model == InstrumentModel.NWG150_PXC) {
            recordNwg("[P2P] ✗ $message")
            mutableState.update { it.copy(connection = "缺少 P2P 所需权限", nwgStatus = message) }
        }
    }

    private fun keepRunning(hasMediaProjectionToken: Boolean = false) {
        if (foreground) return
        try {
            startService(Intent(this, ProjectionService::class.java))
        } catch (t: Throwable) {
            val summary = formatThrowableSummary("启动前台服务 startService 异常", t)
            android.util.Log.e("CarWithin", summary, t)
            record(summary)
            if (state.value.model == InstrumentModel.NWG150_PXC) recordNwg("✗ $summary")
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText("车联会话运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgType = resolveForegroundServiceType(Build.VERSION.SDK_INT, hasMediaProjectionToken)
                startForeground(1, notification, fgType)
            } else {
                startForeground(1, notification)
            }
            foreground = true
        } catch (t: Throwable) {
            val primaryErr = formatThrowableSummary("startForeground(CONNECTED_DEVICE) 异常", t)
            android.util.Log.e("CarWithin", primaryErr, t)
            record(primaryErr)
            if (state.value.model == InstrumentModel.NWG150_PXC) recordNwg("✗ $primaryErr")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasMediaProjectionToken) {
                try {
                    startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    foreground = true
                    if (state.value.model == InstrumentModel.NWG150_PXC) {
                        recordNwg("已降级为 FOREGROUND_SERVICE_TYPE_SPECIAL_USE 前台保活")
                    }
                } catch (fallbackErr: Throwable) {
                    val fbSummary = formatThrowableSummary("startForeground(SPECIAL_USE) 回退仍异常，继续运行", fallbackErr)
                    android.util.Log.e("CarWithin", fbSummary, fallbackErr)
                    record(fbSummary)
                    if (state.value.model == InstrumentModel.NWG150_PXC) recordNwg("✗ $fbSummary")
                }
            }
        }
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null && pxcSession == null && !nwgAwaitingP2p && foreground) {
            foreground = false
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (ignored: Throwable) {
            }
            try {
                stopSelf()
            } catch (ignored: Throwable) {
            }
        }
    }

    override fun onDestroy() {
        cancelNwgP2pWait()
        pxcSession?.stop()
        pxcSession = null
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        vehicleBle.close()
        p2p.close()
        receiver.shutdownNow()
        sender.shutdown()
        pxcExecutor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private inner class CarLifeSession(fps: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val link = CarLifeLink(this, InstrumentOutput.WIDTH, InstrumentOutput.HEIGHT, fps)
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = InstrumentOutput.WIDTH
        private var height = InstrumentOutput.HEIGHT
        private var lastPts = 0L
        private var lastReport = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            dispatch { mutableState.update { it.copy(width = width, height = height) } }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                }
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        override fun onClosed(reason: String) = dispatch { finishSource(this, reason) }
        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            instrumentDecoder?.release()
            instrumentDecoder = if (enabled) H264Decoder(this) else null
            instrumentWaitingForKey = enabled
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            preview.clear()
        }
    }

    companion object {
        internal const val DEFAULT_NWG_WIFI_SSID = "NWG150-174FB3"
        internal const val NWG_START_DEBOUNCE_MS = 600L
        private const val NWG_P2P_DISCOVERY_TIMEOUT_MS = 15_000L
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
        private val NWG_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

        internal fun resolveForegroundServiceType(sdkInt: Int, hasMediaProjectionToken: Boolean): Int {
            if (sdkInt < Build.VERSION_CODES.Q) return 0
            return if (hasMediaProjectionToken) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
        }

        internal fun shouldDebounce(lastClickMs: Long, nowMs: Long, windowMs: Long = NWG_START_DEBOUNCE_MS): Boolean =
            lastClickMs > 0L && nowMs >= lastClickMs && (nowMs - lastClickMs) < windowMs

        internal fun formatThrowableSummary(prefix: String, t: Throwable): String {
            val msg = t.message?.trim().orEmpty()
            val cause = t.cause?.let { c ->
                val cm = c.message?.trim().orEmpty()
                " (cause: ${c.javaClass.simpleName}${if (cm.isEmpty()) "" else ": $cm"})"
            }.orEmpty()
            return "$prefix：${t.javaClass.simpleName}${if (msg.isEmpty()) "" else ": $msg"}$cause"
        }
    }
}
