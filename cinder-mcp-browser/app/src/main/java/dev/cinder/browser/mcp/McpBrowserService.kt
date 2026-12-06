package dev.cinder.browser.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import dev.cinder.browser.MainActivity
import dev.cinder.browser.R
import dev.cinder.browser.automation.HeadlessServiceTabHost
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Foreground service hosting Cinder's built-in MCP HTTP/SSE server and the
 * headless [HeadlessServiceTabHost] so external AI agents can drive the
 * browser even when [MainActivity] is backgrounded or closed.
 */
class McpBrowserService : Service() {

  private val headlessHostLock = Any()
  @Volatile private var headlessHost: HeadlessServiceTabHost? = null
  private var wakeLock: PowerManager.WakeLock? = null
  @Volatile private var currentActionLabel: String? = null

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    McpHost.ensureInitialized(applicationContext)
    McpHost.attachService(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      McpHost.settings.enabled = false
      McpHost.mcpServer.stop()
      releaseWakeLock()
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
      return START_NOT_STICKY
    }

    currentActionLabel = intent?.getStringExtra(EXTRA_ACTION_LABEL)
    val notification = buildNotification(currentActionLabel)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }

    McpHost.mcpServer.start()
    McpHost.wifiPinner.setPinned(McpHost.settings.pinWifiEnabled)
    acquireWakeLock()
    updateNotification(currentActionLabel)
    return START_STICKY
  }

  fun peekHeadlessHost(): HeadlessServiceTabHost? = headlessHost

  fun getOrCreateHeadlessHost(): HeadlessServiceTabHost {
    headlessHost?.let { return it }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return synchronized(headlessHostLock) {
        headlessHost ?: HeadlessServiceTabHost(this).also { headlessHost = it }
      }
    }
    val latch = CountDownLatch(1)
    var created: HeadlessServiceTabHost? = null
    var error: Throwable? = null
    Handler(Looper.getMainLooper()).post {
      try {
        created = synchronized(headlessHostLock) {
          headlessHost ?: HeadlessServiceTabHost(this).also { headlessHost = it }
        }
      } catch (t: Throwable) {
        error = t
      } finally {
        latch.countDown()
      }
    }
    latch.await(10, TimeUnit.SECONDS)
    error?.let { throw it }
    return created ?: throw IllegalStateException("Failed to initialize HeadlessServiceTabHost")
  }

  fun updateNotification(actionLabel: String?) {
    currentActionLabel = actionLabel
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
    nm.notify(NOTIFICATION_ID, buildNotification(actionLabel))
  }

  override fun onDestroy() {
    releaseWakeLock()
    McpHost.wifiPinner.setPinned(false)
    val hostToDestroy = synchronized(headlessHostLock) {
      val current = headlessHost
      headlessHost = null
      current
    }
    if (hostToDestroy != null) {
      if (Looper.myLooper() == Looper.getMainLooper()) {
        hostToDestroy.closeAllAutomationTabs()
      } else {
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
          try {
            hostToDestroy.closeAllAutomationTabs()
          } finally {
            latch.countDown()
          }
        }
        latch.await(3, TimeUnit.SECONDS)
      }
    }
    McpHost.detachService(this)
    McpHost.mcpServer.stop()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun acquireWakeLock() {
    if (wakeLock == null) {
      val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
      wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cinder:mcp")
    }
    if (wakeLock?.isHeld == false) {
      wakeLock?.acquire(WAKE_LOCK_MS)
    }
  }

  private fun releaseWakeLock() {
    try {
      if (wakeLock?.isHeld == true) wakeLock?.release()
    } catch (_: Exception) {
    }
    wakeLock = null
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      val ch = NotificationChannel(
        CHANNEL_ID,
        "Cinder MCP Server",
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = "Shows when Cinder's built-in MCP server is listening for external AI agents."
      }
      nm.createNotificationChannel(ch)
    }
  }

  private fun buildNotification(actionLabel: String?): Notification {
    val openIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
    }
    val openPi = PendingIntent.getActivity(
      this,
      1,
      openIntent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val stopIntent = Intent(this, McpBrowserService::class.java).apply {
      action = ACTION_STOP
    }
    val stopPi = PendingIntent.getService(
      this,
      2,
      stopIntent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    val bindDesc = "${McpHost.settings.bindAddress}:${McpHost.settings.port}/mcp"
    val modeTag = McpHost.settings.hostMode.wireValue
    val text = actionLabel ?: "Listening on http://$bindDesc ($modeTag)"

    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }

    return builder
      .setSmallIcon(R.drawable.ic_globe)
      .setContentTitle("Cinder MCP Server")
      .setContentText(text)
      .setContentIntent(openPi)
      .setOngoing(true)
      .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
      .build()
  }

  companion object {
    const val CHANNEL_ID = "cinder_mcp_server"
    const val NOTIFICATION_ID = 8789
    const val ACTION_STOP = "dev.cinder.browser.mcp.STOP"
    const val EXTRA_ACTION_LABEL = "action_label"
    private const val WAKE_LOCK_MS = 60L * 60L * 1000L

    fun start(context: Context, actionLabel: String? = null) {
      val intent = Intent(context, McpBrowserService::class.java).apply {
        if (actionLabel != null) putExtra(EXTRA_ACTION_LABEL, actionLabel)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, McpBrowserService::class.java))
    }
  }
}
