package com.dbvcam.dualcamera

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {

    /**
     * 取当前局域网 IPv4 地址。优先 wlan 接口，避免拿到 4G/VPN 的地址。
     */
    fun localIpAddress(): String {
        val candidates = ArrayList<Pair<String, String>>()   // (ifName, ip)
        try {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("169.254.")) continue   // 链路本地地址
                        candidates.add(nif.name to ip)
                    }
                }
            }
        } catch (e: Exception) {
            Logs.e("读取网卡失败: ${e.message}")
        }

        candidates.firstOrNull { it.first.startsWith("wlan") }?.let { return it.second }
        candidates.firstOrNull { it.first.startsWith("eth") }?.let { return it.second }
        return candidates.firstOrNull()?.second ?: "0.0.0.0"
    }
}
