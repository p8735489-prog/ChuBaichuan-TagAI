package Shirakawa.LocalCueWord.lan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import Shirakawa.LocalCueWord.R
import Shirakawa.LocalCueWord.ml.TaggerEngine

/**
 * 本地 HTTP 接口的前台服务：让 5488 端口的服务在 app 切到后台、锁屏后依然可用，
 * 其他 app 可随时通过 HTTP 调用反推打标能力。
 *
 * 服务自带一个 TaggerEngine，不依赖界面是否打开；引擎闲置一段时间后会自动释放内存，
 * 下一次请求时再重新加载模型。
 */
class LanApiService : Service(), LanTagProvider {

    private var server: LanApiServer? = null
    private var engine: TaggerEngine? = null
    private var loadedModelId: String? = null
    private var lastUsedAt = 0L
    private val engineLock = Any()
    private val handler = Handler(Looper.getMainLooper())

    /** 闲置释放：放到子线程里做，避免主线程等推理锁造成卡顿。 */
    private val idleRelease = Runnable {
        Thread({
            synchronized(engineLock) {
                val idle = SystemClock.elapsedRealtime() - lastUsedAt
                if (loadedModelId != null && idle >= IDLE_RELEASE_MS) {
                    runCatching { engine?.close() }
                    loadedModelId = null
                    Log.i(TAG, "engine released after idle")
                }
            }
        }, "lan-api-idle").start()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> applyAndStart()
            ACTION_STOP -> stopAndExit()
            null -> {
                // 系统因内存等原因重启服务时没有 action：按用户设置决定是否继续运行。
                if (LanApiPrefs.isEnabled(this)) applyAndStart() else stopAndExit()
            }
        }
        return START_STICKY
    }

    /**
     * Android 15（targetSdk 35）起，dataSync 前台服务每 24 小时最多运行 6 小时，
     * 到点必须在几秒内 stopSelf()，否则系统会抛 RemoteServiceException 导致整个 app 崩溃。
     * 这里主动停止并把开关置为关闭，让界面状态与实际一致，用户重新打开即可。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timeout (type=$fgsType), stopping")
        stopAndExit()
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleRelease)
        server?.stop()
        server = null
        synchronized(engineLock) {
            runCatching { engine?.close() }
            engine = null
            loadedModelId = null
        }
        super.onDestroy()
    }

    /** 读取当前设置，（重新）启动 HTTP 服务；配置没变且正在运行时不重启，避免打断进行中的请求。 */
    private fun applyAndStart() {
        val allowLan = LanApiPrefs.allowLan(this)
        val token = LanApiPrefs.token(this)

        // startForegroundService 之后必须尽快 startForeground，即使不重启服务也要调用。
        // 后台被系统拉起时可能被拒绝（ForegroundServiceStartNotAllowedException），此时直接退出。
        try {
            startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.lan_api_notify_starting)))
        } catch (e: Exception) {
            Log.e(TAG, "startForeground not allowed", e)
            stopSelf()
            return
        }

        val current = server
        if (current != null && current.isRunning && current.allowLan == allowLan && current.token == token) {
            updateNotification(buildNotification(runningText(allowLan)))
            return
        }

        current?.stop()
        server = null
        try {
            val s = LanApiServer(LanApiPrefs.PORT, allowLan, token, this)
            s.start()
            server = s
            updateNotification(buildNotification(runningText(allowLan)))
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            updateNotification(buildNotification(getString(R.string.lan_api_notify_failed, LanApiPrefs.PORT)))
        }
    }

    private fun stopAndExit() {
        // 通知栏"停止服务"、超时、设置页关闭开关最终都走这里：同步把开关置为关闭，
        // 否则界面仍显示"已启用"，下次打开 app 还会自动重新拉起。
        LanApiPrefs.prefs(this).edit().putBoolean(LanApiPrefs.KEY_ENABLED, false).apply()
        server?.stop()
        server = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun runningText(allowLan: Boolean): String {
        return if (allowLan) {
            val ip = LanApiPrefs.localIpv4Addresses().firstOrNull() ?: "127.0.0.1"
            getString(R.string.lan_api_notify_running_lan, "http://$ip:${LanApiPrefs.PORT}")
        } else {
            getString(R.string.lan_api_notify_running_local, LanApiPrefs.PORT)
        }
    }

    // ---------- LanTagProvider ----------

    override fun models(): List<TaggerEngine.ModelConfig> = TaggerEngine.scanModelConfigs(applicationContext)

    override fun tag(bitmap: Bitmap, modelId: String?, threshold: Float): TagResult {
        return synchronized(engineLock) {
            try {
                val configs = TaggerEngine.scanModelConfigs(applicationContext)
                val wanted = modelId ?: prefsSelectedModelId()
                val config = configs.firstOrNull { it.id == wanted }
                    ?: throw IllegalArgumentException("model not found: $wanted")

                val eng = engine ?: TaggerEngine(applicationContext).also { engine = it }
                // 每次都同步一次性能模式，用户在设置里改了之后无需重启服务
                eng.highPerformanceMode = LanApiPrefs.prefs(this).getString(
                    KEY_PERF_MODE, DEFAULT_PERF_MODE
                ) ?: DEFAULT_PERF_MODE
                if (loadedModelId != config.id) {
                    val err = eng.load(config)
                    if (err != null) throw IllegalStateException(err)
                    loadedModelId = config.id
                }
                TagResult(config.id, eng.tag(bitmap, threshold))
            } finally {
                lastUsedAt = SystemClock.elapsedRealtime()
                handler.removeCallbacks(idleRelease)
                handler.postDelayed(idleRelease, IDLE_RELEASE_MS)
            }
        }
    }

    private fun prefsSelectedModelId(): String =
        LanApiPrefs.prefs(this).getString(KEY_SELECTED_MODEL, TaggerEngine.DEFAULT_MODEL_ID)
            ?: TaggerEngine.DEFAULT_MODEL_ID

    // ---------- 通知 ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.lan_api_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, LanApiService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.lan_api_notify_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.lan_api_notify_stop),
                stopIntent
            )
            .build()
    }

    private fun updateNotification(notification: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val TAG = "LanApiService"
        const val ACTION_START = "Shirakawa.LocalCueWord.lan.START"
        const val ACTION_STOP = "Shirakawa.LocalCueWord.lan.STOP"
        private const val CHANNEL_ID = "lan_api_service"
        private const val NOTIFICATION_ID = 5488
        private const val IDLE_RELEASE_MS = 5 * 60 * 1000L

        private const val KEY_PERF_MODE = "inference_performance_mode"
        private const val DEFAULT_PERF_MODE = "performance"
        private const val KEY_SELECTED_MODEL = "selected_ai_model_id"

        /** 按当前设置启动（或重启）服务。 */
        fun apply(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LanApiService::class.java).setAction(ACTION_START)
            )
        }

        /** 停止服务。 */
        fun stop(context: Context) {
            context.startService(
                Intent(context, LanApiService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
