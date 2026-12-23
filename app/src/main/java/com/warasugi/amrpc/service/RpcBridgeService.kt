package com.warasugi.amrpc.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.warasugi.amrpc.App
import com.warasugi.amrpc.data.BridgeStatus
import com.warasugi.amrpc.data.ConnectionState
import com.warasugi.amrpc.data.PlaybackRepository
import com.warasugi.amrpc.data.PlaybackSnapshot
import com.warasugi.amrpc.data.Settings
import com.warasugi.amrpc.net.ArtworkResolver
import com.warasugi.amrpc.net.BridgeClient
import com.warasugi.amrpc.net.PresenceBuilder
import com.warasugi.amrpc.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.math.abs

/**
 * 常駐ブリッジ。再生がある間だけ起動し、WS で presence を送る。
 *
 * 設計上の肝(PROTOCOL / receiver / mapper の挙動に対応):
 *  - PC 側 TTL は既定 30s。曲が長くても無音だと失効するので keepaliveSeconds
 *    (既定 20s)ごとに「現在位置入りで」再送して TTL を更新する。
 *  - 再送ごとに position_ms を現在値にするため PC 側 start=now-position がずれない。
 *  - 曲変更/再生・一時停止/シーク時は即送信。位置だけの細かい更新は送らない。
 *  - セッションが消えたら約 3 秒後に clear を送り、grace 後に自分を止める。
 *  - 一時停止が 5 分続いたら clear を送り、再生再開か曲変更まで送信を止める。
 *  - 再接続直後(ready)は PC 側でソースが失効しているため現在状態を必ず再送
 *    (一時停止で消した後を除く)。
 *  - アートワークは最大 1.5 秒待って 1 通にまとめる。間に合わなければテキストだけ
 *    送り、URL が取れたら貼り直す。
 */
class RpcBridgeService : android.app.Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var settings: Settings
    private lateinit var client: BridgeClient
    private lateinit var artwork: ArtworkResolver
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    private val sendMutex = Mutex()
    @Volatile private var lastSent: PlaybackSnapshot? = null
    @Volatile private var seq = 0
    // 以下 4 つは sendMutex 内でのみ読み書きする。
    private var lastSentArt: String? = null
    private var pausedSnapshot: PlaybackSnapshot? = null
    private var pausedAtMs = 0L
    private var pauseCleared = false

    private val artworkLock = Any()
    private var artworkLookup: ArtworkLookup? = null // artworkLock で保護
    private var graceJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        settings = Settings(this)
        artwork = ArtworkResolver(country = settings.country, size = settings.artworkSize)
        startForegroundNotification("再生を待機中")

        client = BridgeClient(
            scope = scope,
            onReady = { resendCurrent() },
            onState = { state, detail -> onConnState(state, detail) },
        )

        if (settings.isConfigured) {
            client.start(settings.wsUrl, settings.token)
        } else {
            BridgeStatus.set { it.copy(connection = ConnectionState.ERROR, detail = "未設定: ホスト/トークンを入力してください") }
        }

        scope.launch { collectPlayback() }
        scope.launch { keepaliveLoop() }
        registerNetworkCallback()
    }

    /**
     * ネットワーク変化(Wi-Fi↔モバイル切替、WireGuard トンネル再確立)を検知したら
     * バックオフ待ちを打ち切って即再接続する。検知しないと OkHttp の ping 失敗
     * (最長20秒)+指数バックオフ(最長30秒)まで復帰が遅れる。
     */
    private fun registerNetworkCallback() {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            private var lastNetwork: android.net.Network? = null
            private var seenFirst = false
            override fun onAvailable(network: android.net.Network) {
                val isFirst = !seenFirst
                seenFirst = true
                val same = lastNetwork == network
                lastNetwork = network
                // 登録直後の初回通知では張り直さない。経路が変わった/復帰した時のみ。
                if (!isFirst && !same && settings.isConfigured) client.reconnectNow()
            }
            override fun onLost(network: android.net.Network) {
                if (lastNetwork == network) lastNetwork = null
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: RuntimeException) {
            // コールバック上限などで登録できなくても致命的ではない(従来のバックオフで復帰する)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) reload()
        return START_STICKY
    }

    /** UI から設定変更後に呼ばれる。新しいホスト/トークン/解像度で接続し直す。 */
    private fun reload() {
        settings = Settings(this)
        synchronized(artworkLock) {
            artwork = ArtworkResolver(country = settings.country, size = settings.artworkSize)
            artworkLookup = null
        }
        client.stop()
        if (settings.isConfigured) {
            client.start(settings.wsUrl, settings.token)
        } else {
            BridgeStatus.set {
                it.copy(connection = ConnectionState.ERROR, detail = "未設定: ホスト/トークンを入力してください")
            }
        }
    }

    override fun onDestroy() {
        networkCallback?.let {
            getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(it)
        }
        networkCallback = null
        scope.cancel()
        client.send(PresenceBuilder.clear(settings.sourceId)) // close より先に送り切られる
        client.stop()
        BridgeStatus.reset()
        isRunning = false
        super.onDestroy()
    }

    // ---- 再生状態の収集 ----------------------------------------------------

    private suspend fun collectPlayback() {
        PlaybackRepository.snapshot.collect { snap ->
            if (snap == null) {
                scheduleStop()
            } else {
                cancelStop()
                handleSnapshot(snap)
            }
        }
    }

    private fun handleSnapshot(snap: PlaybackSnapshot) {
        ensureArtwork(snap, retryFailed = true)
        scope.launch { pushPresence(force = false) }
    }

    private fun shouldSend(snap: PlaybackSnapshot, art: String?): Boolean {
        val last = lastSent ?: return true
        if (!snap.isSameTrack(last)) return true
        if (snap.isPlaying != last.isPlaying) return true
        if (art != null && art != lastSentArt) return true // 文字だけ送った後に解決できた
        // シーク検知: 直前送信を現在まで外挿した位置と実位置の差。
        val drift = abs(snap.livePositionMs() - last.livePositionMs())
        return drift > 3_000
    }

    private fun resendCurrent() {
        val cur = PlaybackRepository.snapshot.value ?: return
        ensureArtwork(cur, retryFailed = true)
        scope.launch { pushPresence(force = true) }
    }

    // ---- 送信 --------------------------------------------------------------

    /**
     * 「送信時点の」再生状態を送る。アートワーク解決中なら少し待って 1 通にまとめる。
     * 待っている間に曲が変わったら、新しい曲のアートワークを待ち直す。
     */
    private suspend fun pushPresence(force: Boolean) {
        while (true) {
            val snap = PlaybackRepository.snapshot.value
            val lookup = snap?.let { ensureArtwork(it, retryFailed = false) }
            lookup?.await()
            val settled = sendMutex.withLock {
                val cur = PlaybackRepository.snapshot.value
                if (cur != null && (snap == null || trackKey(cur) != trackKey(snap))) {
                    false
                } else {
                    sendLocked(cur, lookup?.url, force)
                    true
                }
            }
            if (settled) return
        }
    }

    /** sendMutex を保持して呼ぶこと。 */
    private fun sendLocked(snap: PlaybackSnapshot?, art: String?, force: Boolean) {
        if (snap == null) {
            lastSent = null // TTL 更新を飛ばしたので、再生が戻ったら必ず送り直す
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (snap.isPlaying) {
            pausedSnapshot = null
            pauseCleared = false
        } else if (!snap.isSameTrack(pausedSnapshot)) {
            pausedSnapshot = snap
            pausedAtMs = now
            pauseCleared = false
        } else if (!pauseCleared && now - pausedAtMs >= PAUSE_CLEAR_MS) {
            sendClearLocked()
            pauseCleared = true
        }
        if (pauseCleared) return // 再生再開か曲変更まで送らない(ready 時の再送も含む)
        if (!force && !shouldSend(snap, art)) return

        val json = PresenceBuilder.presence(
            snapshot = snap,
            sourceId = settings.sourceId,
            sourceName = settings.sourceName,
            seq = ++seq,
            artworkUrl = art,
        )
        if (client.send(json)) {
            lastSent = snap
            lastSentArt = art
        }
        val np = "${snap.artist} - ${snap.title}".trim(' ', '-')
        // 接続の失敗理由(detail)は BridgeClient が出すので、ここでは触らない。
        BridgeStatus.set { it.copy(lastNowPlaying = np, lastArtworkResolved = art != null) }
        updateNotification(if (snap.isPlaying) "♪ $np" else "⏸ $np")
    }

    /** sendMutex を保持して呼ぶこと。 */
    private fun sendClearLocked() {
        client.send(PresenceBuilder.clear(settings.sourceId))
        lastSent = null
        BridgeStatus.set { it.copy(lastNowPlaying = null, lastArtworkResolved = false) }
        updateNotification("再生を待機中")
    }

    /**
     * この曲のアートワーク検索を返す(無ければ開始する)。通信に失敗した検索は、
     * retryFailed かつ一定時間が経っている場合だけやり直す(キープアライブでは再検索しない)。
     */
    private fun ensureArtwork(snap: PlaybackSnapshot, retryFailed: Boolean): ArtworkLookup? =
        synchronized(artworkLock) {
            if (!settings.artworkEnabled) {
                artworkLookup = null
                return@synchronized null
            }
            val key = trackKey(snap)
            val current = artworkLookup
            if (current != null && current.key == key) {
                val failedAt = current.failedAtMs
                val retry = retryFailed && failedAt != null &&
                    SystemClock.elapsedRealtime() - failedAt >= ARTWORK_RETRY_MS
                if (!retry) return@synchronized current
            }
            val lookup = ArtworkLookup(key)
            artworkLookup = lookup
            val resolver = artwork
            scope.launch {
                try {
                    lookup.url = resolver.resolve(snap.title, snap.artist)
                } catch (_: IOException) {
                    lookup.failedAtMs = SystemClock.elapsedRealtime()
                } finally {
                    lookup.done.complete()
                }
                if (lookup.url != null) pushPresence(force = false)
            }
            lookup
        }

    /** 1 曲分のアートワーク検索。 */
    private class ArtworkLookup(val key: String) {
        private val startedAtMs = SystemClock.elapsedRealtime()
        val done = Job()
        @Volatile var url: String? = null
        @Volatile var failedAtMs: Long? = null

        /** 検索開始から ARTWORK_WAIT_MS が過ぎるまで、完了を待つ。 */
        suspend fun await() {
            val remaining = startedAtMs + ARTWORK_WAIT_MS - SystemClock.elapsedRealtime()
            withTimeoutOrNull(remaining) { done.join() }
        }
    }

    private fun trackKey(s: PlaybackSnapshot): String =
        "${s.artist}|${s.album ?: ""}|${s.title}".lowercase()

    // ---- 停止判断 ----------------------------------------------------------

    private fun scheduleStop() {
        if (graceJob?.isActive == true) return
        graceJob = scope.launch {
            // 曲間の一瞬の消失では消さない。PC 側 TTL(30s)より先に clear する。
            delay(CLEAR_DELAY_MS)
            sendMutex.withLock {
                if (PlaybackRepository.snapshot.value == null) sendClearLocked()
            }
            delay(settings.graceSeconds * 1000L - CLEAR_DELAY_MS)
            if (PlaybackRepository.snapshot.value == null) stopSelf()
        }
    }

    private fun cancelStop() {
        graceJob?.cancel()
        graceJob = null
    }

    // ---- keepalive ---------------------------------------------------------

    private suspend fun keepaliveLoop() {
        while (scope.isActive) {
            delay(settings.keepaliveSeconds * 1000L)
            pushPresence(force = true) // TTL 更新(一時停止中は PAUSE_CLEAR_MS まで維持)
        }
    }

    // ---- UI 状態・通知 -----------------------------------------------------

    private fun onConnState(state: ConnectionState, detail: String) {
        BridgeStatus.set { it.copy(connection = state, detail = detail) }
        val short = when (state) {
            ConnectionState.READY -> "接続済み"
            ConnectionState.CONNECTING -> "接続中…"
            ConnectionState.ERROR -> "未接続"
            ConnectionState.IDLE -> "停止中"
        }
        updateNotification(short)
    }

    private fun startForegroundNotification(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(android.app.NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setContentTitle("Apple Music → Discord")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        const val ACTION_RELOAD = "com.warasugi.amrpc.action.RELOAD"

        /** 二重起動を避けるためのプロセス内フラグ。NLS から参照する。 */
        @Volatile var isRunning = false
            private set
        private const val NOTIF_ID = 1001

        /** セッション消失から clear を送るまでの猶予。 */
        private const val CLEAR_DELAY_MS = 3_000L
        /** 一時停止がこれだけ続いたら表示を消す。 */
        private const val PAUSE_CLEAR_MS = 5 * 60_000L
        /** 曲変更時にアートワーク解決を待つ上限。 */
        private const val ARTWORK_WAIT_MS = 1_500L
        /** 通信に失敗したアートワーク検索をやり直すまでの最短間隔。 */
        private const val ARTWORK_RETRY_MS = 60_000L
    }
}
