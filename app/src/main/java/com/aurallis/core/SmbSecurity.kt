package com.aurallis.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class DiscoveredSmbHost(
    val name: String,
    val host: String,
    val port: Int = 445
)

/**
 * Host normalization, LAN discovery helper, and AndroidKeyStore AES-GCM credential encryption for SMB.
 * Accepts any reachable IPv4/IPv6 address or hostname (LAN, VPN, WireGuard/Tailscale, or remote host).
 */
object SmbSecurity {
    private const val TAG = "AurallisSmbSec"
    private const val KEYSTORE_ALIAS = "aurallis_smb_aes_v1"
    private const val ENC_PREFIX = "enc1:"

    /**
     * Normalizes user-entered host string (strips smb://, leading slashes, trailing path).
     */
    fun normalizeHost(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("smb://", ignoreCase = true)) s = s.substring(6)
        s = s.trimStart('\\', '/')
        val slash = s.indexOfAny(charArrayOf('/', '\\'))
        if (slash >= 0) s = s.substring(0, slash)
        val colon = s.lastIndexOf(':')
        // Strip :port for IPv4 / hostname (not bare IPv6)
        if (colon > 0 && s.indexOf(':') == colon && !s.startsWith("[")) {
            val maybePort = s.substring(colon + 1)
            if (maybePort.all { it.isDigit() }) {
                s = s.substring(0, colon)
            }
        }
        return s.trim('[', ']', ' ')
    }

    /**
     * Resolves host to an IP address (preferring IPv4 when dual-stack).
     * Accepts any IP address range or resolvable hostname without IP-range restrictions.
     */
    fun resolveAndValidateLanHost(rawHost: String): InetAddress {
        val clean = normalizeHost(rawHost)
        if (clean.isBlank()) {
            throw IllegalArgumentException("ホスト名または IP アドレスを入力してください")
        }
        val addrs = try {
            InetAddress.getAllByName(clean)
        } catch (e: Throwable) {
            throw IllegalArgumentException("ホスト「$clean」の名前解決に失敗しました")
        }
        if (addrs.isEmpty()) {
            throw IllegalArgumentException("ホスト「$clean」が見つかりません")
        }
        // Prefer IPv4 when dual-stack for predictable SMB TCP:445 connectivity
        return addrs.firstOrNull { it is Inet4Address } ?: addrs.first()
    }

    fun isPrivateLanAddress(addr: InetAddress): Boolean {
        if (addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isLoopbackAddress) {
            return true
        }
        val b = addr.address
        if (addr is Inet4Address && b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            // 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 100.64.0.0/10 (RFC 6598 / CGNAT LAN), 169.254.0.0/16, 127.0.0.0/8
            return b0 == 10 ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 100 && b1 in 64..127) ||
                (b0 == 169 && b1 == 254) ||
                b0 == 127
        }
        if (addr is Inet6Address && b.size == 16) {
            val first = b[0].toInt() and 0xFF
            // Unique Local Address fc00::/7 or Link-Local fe80::/10
            if ((first and 0xFE) == 0xFC) return true
            if (first == 0xFE && ((b[1].toInt() and 0xC0) == 0x80)) return true
        }
        return false
    }

    // ---- AndroidKeyStore AES-GCM Credential Protection ----

    private fun getOrCreateKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(spec)
            kg.generateKey()
        } catch (t: Throwable) {
            Log.w(TAG, "KeyStore unavailable: ${t.message}")
            null
        }
    }

    fun encryptSecret(plain: String): String {
        if (plain.isEmpty()) return ""
        val key = getOrCreateKey() ?: return Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(1 + iv.size + enc.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(enc, 0, combined, 1 + iv.size, enc.size)
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (t: Throwable) {
            Log.w(TAG, "Encrypt fallback: ${t.message}")
            Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun decryptSecret(stored: String): String {
        if (stored.isEmpty()) return ""
        if (stored.startsWith(ENC_PREFIX)) {
            val key = getOrCreateKey() ?: return ""
            return try {
                val raw = Base64.decode(stored.substring(ENC_PREFIX.length), Base64.NO_WRAP)
                if (raw.size < 14) return ""
                val ivLen = raw[0].toInt() and 0xFF
                if (1 + ivLen >= raw.size) return ""
                val iv = raw.copyOfRange(1, 1 + ivLen)
                val enc = raw.copyOfRange(1 + ivLen, raw.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                String(cipher.doFinal(enc), Charsets.UTF_8)
            } catch (t: Throwable) {
                Log.w(TAG, "Decrypt failed: ${t.message}")
                ""
            }
        }
        return try {
            String(Base64.decode(stored, Base64.NO_WRAP), Charsets.UTF_8)
        } catch (_: Throwable) {
            stored
        }
    }
}

/**
 * Discovers SMB servers on the local LAN using both mDNS (_smb._tcp.) and fast /24 TCP:445 probing.
 */
object SmbLanDiscovery {
    private const val TAG = "AurallisSmbDisc"

    fun discoverLanServers(
        context: Context,
        onPartialResult: (List<DiscoveredSmbHost>) -> Unit = {}
    ): List<DiscoveredSmbHost> {
        val found = ConcurrentHashMap<String, DiscoveredSmbHost>()

        fun emit() {
            val list = found.values.sortedWith(
                compareBy<DiscoveredSmbHost> { it.name.lowercase() }.thenBy { it.host }
            )
            onPartialResult(list)
        }

        // 1. mDNS / Bonjour discovery (_smb._tcp.) for Synology, QNAP, TrueNAS, Samba/Avahi, macOS
        val nsdManager = try {
            context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        } catch (_: Throwable) {
            null
        }
        var nsdListener: NsdManager.DiscoveryListener? = null
        if (nsdManager != null) {
            try {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        try {
                            @Suppress("DEPRECATION")
                            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                                override fun onServiceResolved(resolved: NsdServiceInfo) {
                                    @Suppress("DEPRECATION")
                                    val hostAddr = resolved.host ?: return
                                    if (!SmbSecurity.isPrivateLanAddress(hostAddr)) return
                                    val ip = hostAddr.hostAddress ?: return
                                    val port = if (resolved.port > 0) resolved.port else 445
                                    val cleanName = resolved.serviceName?.trim().orEmpty().ifBlank { ip }
                                    found[ip] = DiscoveredSmbHost(name = cleanName, host = ip, port = port)
                                    emit()
                                }
                            })
                        } catch (_: Throwable) {}
                    }
                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                        try { nsdManager.stopServiceDiscovery(this) } catch (_: Throwable) {}
                    }
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                        try { nsdManager.stopServiceDiscovery(this) } catch (_: Throwable) {}
                    }
                }
                nsdListener = listener
                nsdManager.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (t: Throwable) {
                Log.w(TAG, "mDNS discovery unavailable: ${t.message}")
            }
        }

        // 2. Fast parallel TCP:445 probe on the active private LAN /24 subnet (catches Windows PCs & older NAS)
        val localIp = findLocalLanIpv4(context)
        if (localIp != null) {
            val parts = localIp.split('.')
            if (parts.size == 4) {
                val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
                val myOctet = parts[3].toIntOrNull() ?: -1
                val pool = Executors.newFixedThreadPool(32)
                val latch = CountDownLatch(254)
                for (octet in 1..254) {
                    val ip = "$prefix$octet"
                    if (octet == myOctet) {
                        latch.countDown()
                        continue
                    }
                    pool.execute {
                        try {
                            Socket().use { sock ->
                                sock.connect(InetSocketAddress(ip, 445), 220)
                            }
                            if (!found.containsKey(ip)) {
                                val resolvedName = try {
                                    val hostName = InetAddress.getByName(ip).hostName
                                    if (!hostName.isNullOrBlank() && hostName != ip) hostName.removeSuffix(".local") else ip
                                } catch (_: Throwable) {
                                    ip
                                }
                                found.putIfAbsent(ip, DiscoveredSmbHost(name = resolvedName, host = ip, port = 445))
                                emit()
                            }
                        } catch (_: Throwable) {
                            // Not an SMB host or unreachable
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                try {
                    latch.await(2600, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {}
                pool.shutdownNow()
            }
        } else {
            // Give mDNS a short window if no IPv4 subnet was determined
            try { Thread.sleep(1800) } catch (_: InterruptedException) {}
        }

        // Stop mDNS discovery cleanly
        if (nsdManager != null && nsdListener != null) {
            try { nsdManager.stopServiceDiscovery(nsdListener) } catch (_: Throwable) {}
        }

        return found.values.sortedWith(
            compareBy<DiscoveredSmbHost> { it.name.lowercase() }.thenBy { it.host }
        )
    }

    private fun findLocalLanIpv4(context: Context): String? {
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val active = cm?.activeNetwork
            val props: LinkProperties? = if (active != null) cm.getLinkProperties(active) else null
            props?.linkAddresses?.forEach { la ->
                val addr = la.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && SmbSecurity.isPrivateLanAddress(addr)) {
                    return addr.hostAddress
                }
            }
        } catch (_: Throwable) {}

        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && SmbSecurity.isPrivateLanAddress(addr)) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }
}
