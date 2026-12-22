package com.sajjad.jarvis

import android.content.Context
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Wake-on-LAN PC Control Helper (v5.2.0).
 *
 * Zero-dependency UDP Magic Packet builder & sender (6x 0xFF + 16x MAC = 102 bytes).
 * Supports strict MAC validation, configurable broadcast IP/port (default 9),
 * EN/FA voice triggers, and local PC profile persistence.
 */
object WakeOnLanHelper {

    private const val PREFS_NAME = "jarvis_wol_v52"
    private const val KEY_MAC = "pc_mac"
    private const val KEY_BROADCAST = "pc_broadcast"
    private const val KEY_PORT = "pc_port"
    const val MAGIC_PACKET_SIZE = 102
    const val DEFAULT_BROADCAST_IP = "255.255.255.255"
    const val DEFAULT_PORT = 9

    private val MAC_RE = Regex("""^([0-9A-Fa-f]{2}([:-])){5}[0-9A-Fa-f]{2}$""")
    private val WAKE_PC_RE = Regex(
        """(?i)\b(?:wake(?:\s+up)?\s+(?:my\s+)?pc|turn\s+on\s+(?:my\s+)?(?:pc|computer)|wake\s+computer)\b|(?:کامپیوتر\s*رو\s*روشن\s*کن|پی\s*سی\s*رو\s*روشن\s*کن|روشن\s*کردن\s*کامپیوتر)"""
    )

    data class PcProfile(
        val macAddress: String,
        val broadcastIp: String = DEFAULT_BROADCAST_IP,
        val port: Int = DEFAULT_PORT
    )

    fun isWakePcCommand(raw: String): Boolean =
        WAKE_PC_RE.containsMatchIn(
            raw.replace('\u200c', ' ').replace('\u064a', '\u06cc').replace('\u0643', '\u06a9').trim()
        )

    fun isValidMac(mac: String): Boolean = MAC_RE.matches(mac.trim())

    /**
     * Pure-JVM builder returning the exact 102-byte Wake-on-LAN magic packet.
     * Throws IllegalArgumentException for invalid MAC formats.
     */
    fun buildMagicPacket(mac: String): ByteArray {
        val clean = mac.trim()
        require(isValidMac(clean)) { "Invalid MAC address: $mac" }
        val hexParts = clean.split(':', '-')
        val macBytes = ByteArray(6) { i -> hexParts[i].toInt(16).toByte() }
        val packet = ByteArray(MAGIC_PACKET_SIZE)
        for (i in 0 until 6) {
            packet[i] = 0xFF.toByte()
        }
        for (rep in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + rep * 6, 6)
        }
        return packet
    }

    fun saveProfile(context: Context, profile: PcProfile) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MAC, profile.macAddress.trim())
            .putString(KEY_BROADCAST, profile.broadcastIp.trim().ifBlank { DEFAULT_BROADCAST_IP })
            .putInt(KEY_PORT, profile.port.coerceIn(1, 65535))
            .apply()
    }

    fun loadProfile(context: Context): PcProfile? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mac = prefs.getString(KEY_MAC, null)?.trim().orEmpty()
        if (!isValidMac(mac)) return null
        val broadcast = prefs.getString(KEY_BROADCAST, DEFAULT_BROADCAST_IP) ?: DEFAULT_BROADCAST_IP
        val port = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1, 65535)
        return PcProfile(mac, broadcast, port)
    }

    fun sendMagicPacket(profile: PcProfile): Boolean {
        return try {
            val bytes = buildMagicPacket(profile.macAddress)
            val address = InetAddress.getByName(profile.broadcastIp)
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val datagram = DatagramPacket(bytes, bytes.size, address, profile.port.coerceIn(1, 65535))
                socket.send(datagram)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
