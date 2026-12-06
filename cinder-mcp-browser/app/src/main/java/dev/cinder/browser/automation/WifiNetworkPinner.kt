package dev.cinder.browser.automation

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Optionally pins Cinder's process network to Wi-Fi (including offline LAN
 * Wi-Fi networks that lack internet validation) for split-network operation:
 * Cinder reaches LAN hosts like `192.168.23.1` over Wi-Fi while the companion
 * app reaches cloud LLMs over cellular. Loopback `127.0.0.1:8788` continues to
 * route over `lo` (Linux table `local`, priority 0).
 */
class WifiNetworkPinner(context: Context) {

  private val cm: ConnectivityManager? =
    context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
  private val lock = Any()
  private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

  private var pinRequested = false
  private var activeCallback: ConnectivityManager.NetworkCallback? = null
  private var boundNetwork: Network? = null

  @Volatile
  private var statusText: String = STATUS_DEFAULT

  fun currentStatus(): String = statusText

  fun isPinned(): Boolean = synchronized(lock) { pinRequested && boundNetwork != null }

  fun isRequested(): Boolean = synchronized(lock) { pinRequested }

  fun addStatusListener(listener: (String) -> Unit) {
    listeners.add(listener)
  }

  fun removeStatusListener(listener: (String) -> Unit) {
    listeners.remove(listener)
  }

  fun setPinned(enabled: Boolean) {
    if (!enabled) {
      unpin()
      return
    }
    pin()
  }

  private fun pin() {
    val updated: String
    synchronized(lock) {
      if (pinRequested && activeCallback != null) return
      val manager = cm
      if (manager == null) {
        statusText = STATUS_UNAVAILABLE
        updated = statusText
      } else {
        pinRequested = true
        statusText = STATUS_WAITING
        val callback = object : ConnectivityManager.NetworkCallback() {
          override fun onAvailable(network: Network) {
            val next = synchronized(lock) {
              if (!pinRequested || activeCallback !== this) return
              val bound = try {
                manager.bindProcessToNetwork(network)
              } catch (_: Exception) {
                false
              }
              if (bound) {
                boundNetwork = network
                val validated = try {
                  manager.getNetworkCapabilities(network)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                } catch (_: Exception) {
                  false
                }
                statusText = if (validated) STATUS_PINNED_WIFI else STATUS_PINNED_LAN
              } else {
                statusText = STATUS_BIND_FAILED
              }
              statusText
            }
            notifyListeners(next)
          }

          override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
          ) {
            val next = synchronized(lock) {
              if (!pinRequested || activeCallback !== this || boundNetwork != network) return
              val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
              val candidate = if (validated) STATUS_PINNED_WIFI else STATUS_PINNED_LAN
              if (candidate == statusText) return
              statusText = candidate
              candidate
            }
            notifyListeners(next)
          }

          override fun onLost(network: Network) {
            val next = synchronized(lock) {
              if (!pinRequested || activeCallback !== this) return
              if (boundNetwork != network) return
              boundNetwork = null
              try {
                manager.bindProcessToNetwork(null)
              } catch (_: Exception) {
              }
              statusText = STATUS_WAITING
              statusText
            }
            notifyListeners(next)
          }

          override fun onUnavailable() {
            val next = synchronized(lock) {
              if (!pinRequested || activeCallback !== this) return
              statusText = STATUS_WAITING
              statusText
            }
            notifyListeners(next)
          }
        }

        activeCallback = callback
        val lanRequest = NetworkRequest.Builder()
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          .build()
        try {
          manager.requestNetwork(lanRequest, callback)
        } catch (_: Exception) {
          val fallbackRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
          try {
            manager.requestNetwork(fallbackRequest, callback)
          } catch (e: Exception) {
            activeCallback = null
            pinRequested = false
            statusText = "Wi-Fi pin error: ${e.message ?: e.javaClass.simpleName}"
          }
        }
        updated = statusText
      }
    }
    notifyListeners(updated)
  }

  private fun unpin() {
    val cb: ConnectivityManager.NetworkCallback?
    val updated: String
    synchronized(lock) {
      pinRequested = false
      cb = activeCallback
      activeCallback = null
      boundNetwork = null
      statusText = STATUS_DEFAULT
      updated = statusText
    }
    val manager = cm
    if (manager != null) {
      if (cb != null) {
        try {
          manager.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
      }
      try {
        manager.bindProcessToNetwork(null)
      } catch (_: Exception) {
      }
    }
    notifyListeners(updated)
  }

  private fun notifyListeners(status: String) {
    for (listener in listeners) {
      try {
        listener(status)
      } catch (_: Exception) {
      }
    }
  }

  companion object {
    const val STATUS_DEFAULT = "Off (system default)"
    const val STATUS_WAITING = "Waiting for Wi-Fi..."
    const val STATUS_PINNED_LAN = "Pinned to Wi-Fi LAN (offline)"
    const val STATUS_PINNED_WIFI = "Pinned to Wi-Fi"
    const val STATUS_BIND_FAILED = "Wi-Fi bind failed"
    const val STATUS_UNAVAILABLE = "ConnectivityManager unavailable"
  }
}
