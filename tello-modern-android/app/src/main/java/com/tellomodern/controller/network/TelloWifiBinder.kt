package com.tellomodern.controller.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.tellomodern.controller.logging.TelloLogManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramSocket
import java.net.Inet4Address

/**
 * Gerencia o vínculo explícito de rede Wi-Fi no Android 8–16.
 *
 * Em Android moderno (especialmente 12–16), redes Wi-Fi sem acesso à Internet (como o AP `TELLO-XXXXXX`)
 * fazem o sistema rotear tráfego padrão pelos dados móveis (4G/5G), quebrando a conexão UDP com `192.168.10.1`.
 * Esta classe registra um callback exclusivo para `TRANSPORT_WIFI` (sem exigir `NET_CAPABILITY_INTERNET`)
 * e chama `ConnectivityManager.bindProcessToNetwork(network)` + `network.bindSocket(socket)`.
 */
class TelloWifiBinder(
    private val context: Context,
    private val logManager: TelloLogManager
) {

    data class WifiBindState(
        val isWifiConnected: Boolean = false,
        val isProcessBound: Boolean = false,
        val ssid: String? = null,
        val localIp: String? = null,
        val statusText: String = "Wi-Fi não detectado"
    )

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Volatile
    private var activeWifiNetwork: Network? = null
    private var registered = false

    private val _state = MutableStateFlow(WifiBindState())
    val state: StateFlow<WifiBindState> = _state.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            activeWifiNetwork = network
            bindProcess(network)
            updateState(network, connectivityManager.getNetworkCapabilities(network))
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (activeWifiNetwork == null || activeWifiNetwork == network) {
                activeWifiNetwork = network
                bindProcess(network)
                updateState(network, networkCapabilities)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (activeWifiNetwork == network) {
                updateState(network, connectivityManager.getNetworkCapabilities(network), linkProperties)
            }
        }

        override fun onLost(network: Network) {
            if (activeWifiNetwork == network) {
                activeWifiNetwork = null
                try {
                    connectivityManager.bindProcessToNetwork(null)
                } catch (_: Exception) {
                }
                _state.value = WifiBindState(
                    isWifiConnected = false,
                    isProcessBound = false,
                    statusText = "Wi-Fi desconectado"
                )
                logManager.log(
                    TelloLogManager.Level.WARN,
                    TelloLogManager.Category.SYS,
                    "Wi-Fi perdido",
                    "Interface Wi-Fi desconectada; binding de processo limpo"
                )
            }
        }
    }

    fun start() {
        if (registered) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        try {
            connectivityManager.registerNetworkCallback(request, networkCallback)
            registered = true
            logManager.log(
                TelloLogManager.Level.INFO,
                TelloLogManager.Category.SYS,
                "Monitor Wi-Fi ativo",
                "NetworkCallback registrado (sem exigência de Internet)"
            )
            refreshNow()
        } catch (e: Exception) {
            logManager.log(
                TelloLogManager.Level.ERROR,
                TelloLogManager.Category.ERR,
                "Falha ao registrar monitor Wi-Fi",
                e.message ?: e.javaClass.simpleName
            )
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        try {
            connectivityManager.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
        activeWifiNetwork = null
    }

    fun refreshNow() {
        val current = activeWifiNetwork ?: findExistingWifiNetwork()
        if (current != null) {
            activeWifiNetwork = current
            bindProcess(current)
            updateState(current, connectivityManager.getNetworkCapabilities(current))
        }
    }

    fun bindSocket(socket: DatagramSocket) {
        val net = activeWifiNetwork ?: findExistingWifiNetwork() ?: return
        try {
            net.bindSocket(socket)
            logManager.log(
                TelloLogManager.Level.DEBUG,
                TelloLogManager.Category.SYS,
                "Socket vinculado ao Wi-Fi",
                "LocalPort=${socket.localPort} -> Network=$net"
            )
        } catch (e: Exception) {
            logManager.log(
                TelloLogManager.Level.WARN,
                TelloLogManager.Category.SYS,
                "bindSocket falhou (usando bindProcessToNetwork)",
                e.message ?: "erro"
            )
        }
    }

    private fun findExistingWifiNetwork(): Network? {
        @Suppress("DEPRECATION")
        for (net in connectivityManager.allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(net)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return net
            }
        }
        return null
    }

    private fun bindProcess(network: Network): Boolean {
        return try {
            val ok = connectivityManager.bindProcessToNetwork(network)
            logManager.log(
                if (ok) TelloLogManager.Level.INFO else TelloLogManager.Level.WARN,
                TelloLogManager.Category.SYS,
                "Binding Wi-Fi do processo",
                "bindProcessToNetwork($network) = $ok"
            )
            ok
        } catch (e: Exception) {
            logManager.log(
                TelloLogManager.Level.ERROR,
                TelloLogManager.Category.ERR,
                "Erro em bindProcessToNetwork",
                e.message ?: "erro"
            )
            false
        }
    }

    private fun updateState(
        network: Network,
        caps: NetworkCapabilities?,
        lp: LinkProperties? = connectivityManager.getLinkProperties(network)
    ) {
        val ip = lp?.linkAddresses
            ?.map { it.address }
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull()
            ?.hostAddress

        val ssid = extractSsid(caps)
        val bound = connectivityManager.boundNetworkForProcess == network
        val label = buildString {
            append(ssid ?: "Wi-Fi conectado")
            if (ip != null) append(" ($ip)")
            if (bound) append(" [Rota Wi-Fi ativa]")
        }
        _state.value = WifiBindState(
            isWifiConnected = true,
            isProcessBound = bound,
            ssid = ssid,
            localIp = ip,
            statusText = label
        )
    }

    private fun extractSsid(caps: NetworkCapabilities?): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && caps != null) {
            val info = caps.transportInfo
            if (info is WifiInfo) {
                val raw = info.ssid
                if (!raw.isNullOrBlank() && raw != WifiManager.UNKNOWN_SSID) {
                    return raw.removeSurrounding("\"")
                }
            }
        }
        val canReadLegacy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
        if (canReadLegacy) {
            @Suppress("DEPRECATION")
            val raw = wifiManager.connectionInfo?.ssid
            if (!raw.isNullOrBlank() && raw != WifiManager.UNKNOWN_SSID) {
                return raw.removeSurrounding("\"")
            }
        }
        return null
    }
}
