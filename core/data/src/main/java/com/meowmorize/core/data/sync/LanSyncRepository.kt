package com.meowmorize.core.data.sync

import android.os.Build
import com.meowmorize.core.domain.repository.SyncDefaults
import com.meowmorize.core.domain.repository.SyncPeer
import com.meowmorize.core.domain.repository.SyncProgress
import com.meowmorize.core.domain.repository.SyncRepository
import com.meowmorize.core.domain.repository.SyncSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * 局域网同步：UDP 广播发现 + TCP 传输 + PIN 派生密钥加密。
 *
 * 为什么不是真正的 P2P（WebRTC）：NAT 穿透需要信令服务器，而本项目的出发点正是
 * **没有服务器**。同一 Wi-Fi 下直连既不需要任何第三方，速度也远好于中转；
 * 代价是跨网络（一台在 4G、一台在家）用不了——那种情况仍走 `.mmr` 文件。
 *
 * 协议（v1，全部长度前缀帧）：
 * ```
 * 客户端 → 主机   {t:hello, proto, device, pinHash}        明文
 * 主机 → 客户端   {t:ok, proto, device} | {t:err, reason}  明文
 * 主机 → 客户端   加密(快照 JSON)                            AES-GCM
 * 客户端 → 主机   加密(已合并快照 JSON)                       AES-GCM
 * ```
 * 最后一帧是必需的：客户端先应用主机快照、再回发合并结果，主机才能拿到
 * 只在客户端存在的数据。两端各自应用一次，最终收敛到并集。
 *
 * 加密：密钥 = SHA-256(固定盐 || PIN)。PIN 只有 6 位数字（约 20 bit 熵），
 * 它的定位是「防止同网段的人误连/手滑连上」，而不是对抗有备而来的离线爆破。
 */
@Singleton
class LanSyncRepository @Inject constructor(
    private val applier: SyncSnapshotApplier,
) : SyncRepository {

    override suspend fun discover(timeoutMillis: Long): List<SyncPeer> = withContext(Dispatchers.IO) {
        val socket = DatagramSocket()
        socket.broadcast = true
        socket.soTimeout = RECEIVE_POLL_MS
        coroutineContext[Job]?.invokeOnCompletion { runCatching { socket.close() } }

        val peers = LinkedHashMap<String, SyncPeer>()
        try {
            val probe = PROBE.toByteArray(Charsets.UTF_8)
            broadcastAddresses().forEach { address ->
                runCatching {
                    socket.send(DatagramPacket(probe, probe.size, address, UDP_PORT))
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMillis
            val buffer = ByteArray(2048)
            while (System.currentTimeMillis() < deadline && coroutineContext.isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                if (runCatching { socket.receive(packet) }.isFailure) continue
                val length = packet.length
                val json = runCatching { JSONObject(String(packet.data, 0, length)) }.getOrNull() ?: continue
                if (json.optInt("proto", 0) != PROTO) continue
                val host = packet.address?.hostAddress ?: continue
                peers[host] = SyncPeer(
                    name = json.optString("device").ifBlank { "未命名设备" },
                    host = host,
                    port = json.optInt("tcpPort", TCP_PORT),
                )
            }
        } finally {
            runCatching { socket.close() }
        }
        peers.values.toList()
    }

    override suspend fun localAddressHint(): String? = withContext(Dispatchers.IO) {
        siteLocalAddress()?.hostAddress
    }

    override suspend fun host(pin: String, onProgress: (SyncProgress) -> Unit): SyncSummary =
        withContext(Dispatchers.IO) {
            val deviceName = localDeviceName()
            val key = keyFor(pin)
            val expectedPinHash = pinHash(pin)

            val server = ServerSocket()
            server.reuseAddress = true
            try {
                server.bind(InetSocketAddress(TCP_PORT))
            } catch (error: IOException) {
                throw IOException("端口 $TCP_PORT 被占用，请关掉其它正在同步的应用后重试", error)
            }
            coroutineContext[Job]?.invokeOnCompletion { runCatching { server.close() } }

            coroutineScope {
                // 发现响应器失败不影响主机继续等待（对方仍可手动输入 IP 连进来）
                val responder = launch { runCatching { respondToDiscovery(deviceName) } }
                try {
                    serveOneClient(server, key, expectedPinHash, deviceName, onProgress)
                } finally {
                    responder.cancel()
                    runCatching { server.close() }
                }
            }
        }

    override suspend fun join(
        peer: SyncPeer,
        pin: String,
        onProgress: (SyncProgress) -> Unit,
    ): SyncSummary = withContext(Dispatchers.IO) {
        val deviceName = localDeviceName()
        val key = keyFor(pin)
        val socket = Socket()
        coroutineContext[Job]?.invokeOnCompletion { runCatching { socket.close() } }

        socket.use { s ->
            try {
                s.connect(InetSocketAddress(peer.host, peer.port), CONNECT_TIMEOUT_MS)
            } catch (error: IOException) {
                throw IOException("连不上 ${peer.host}：请确认两台设备在同一 Wi-Fi，且对方仍在等待", error)
            }
            s.tcpNoDelay = true
            s.soTimeout = IO_TIMEOUT_MS

            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

            writeHandshake(
                output,
                JSONObject().apply {
                    put("t", "hello")
                    put("proto", PROTO)
                    put("device", deviceName)
                    put("pinHash", pinHash(pin))
                },
            )

            val reply = readHandshake(input)
            if (reply.optString("t") == "err") {
                throw IOException(reply.optString("reason").ifBlank { "对方拒绝连接" })
            }
            val proto = reply.optInt("proto", 0)
            if (proto != PROTO) {
                throw IOException("两端协议不一致（对方 v$proto），请升级到同一版本")
            }
            onProgress(SyncProgress.Connected(reply.optString("device").ifBlank { peer.name }))

            // 1) 收主机快照并应用
            val theirs = receivePayload(input, key, 0f, 0.45f, onProgress)
            onProgress(SyncProgress.Applying)
            val summary = applier.apply(SyncSnapshotCodec.decode(theirs))

            // 2) 回发合并后的快照，主机据此补齐只在它那边缺失的数据
            val merged = applier.snapshotJson(deviceName)
            sendPayload(output, key, merged, 0.45f, 0.95f, onProgress)
            summary
        }
    }

    // ---------- 主机侧 ----------

    private suspend fun serveOneClient(
        server: ServerSocket,
        key: SecretKey,
        expectedPinHash: String,
        deviceName: String,
        onProgress: (SyncProgress) -> Unit,
    ): SyncSummary {
        onProgress(SyncProgress.WaitingForPeer)
        server.soTimeout = WAIT_FOR_PEER_MS

        val socket = try {
            server.accept()
        } catch (_: SocketTimeoutException) {
            throw IOException("等待超时：两分钟内没有设备连入")
        }
        return socket.use { s ->
            s.tcpNoDelay = true
            s.soTimeout = IO_TIMEOUT_MS

            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

            val hello = readHandshake(input)
            val proto = hello.optInt("proto", 0)
            if (proto != PROTO) {
                runCatching {
                    writeHandshake(
                        output,
                        JSONObject().apply {
                            put("t", "err")
                            put("reason", "两端协议不一致（我方 v$PROTO），请升级到同一版本")
                        },
                    )
                }
                throw IOException("两端协议不一致（对方 v$proto），请升级到同一版本")
            }
            // 定长比较，避免用 == 提前返回泄露信息
            val pinMatches = MessageDigest.isEqual(
                hello.optString("pinHash").toByteArray(Charsets.UTF_8),
                expectedPinHash.toByteArray(Charsets.UTF_8),
            )
            if (!pinMatches) {
                runCatching {
                    writeHandshake(
                        output,
                        JSONObject().apply {
                            put("t", "err")
                            put("reason", "PIN 不正确，请对照主机屏幕上的 6 位数字")
                        },
                    )
                }
                throw IOException("PIN 不正确，请对照主机屏幕上的 6 位数字")
            }
            writeHandshake(
                output,
                JSONObject().apply {
                    put("t", "ok")
                    put("proto", PROTO)
                    put("device", deviceName)
                },
            )
            onProgress(SyncProgress.Connected(hello.optString("device").ifBlank { "对方设备" }))

            // 1) 发本方快照
            val mine = applier.snapshotJson(deviceName)
            sendPayload(output, key, mine, 0f, 0.45f, onProgress)

            // 2) 收对方合并后的快照并应用（此时对方已含本方数据，应用是幂等的）
            val theirs = receivePayload(input, key, 0.45f, 0.9f, onProgress)
            onProgress(SyncProgress.Applying)
            applier.apply(SyncSnapshotCodec.decode(theirs))
        }
    }

    // ---------- 发现 ----------

    private suspend fun respondToDiscovery(deviceName: String) {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(UDP_PORT))
        socket.broadcast = true
        socket.soTimeout = RECEIVE_POLL_MS
        coroutineContext[Job]?.invokeOnCompletion { runCatching { socket.close() } }

        try {
            val buffer = ByteArray(256)
            while (coroutineContext.isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                if (runCatching { socket.receive(packet) }.isFailure) continue
                if (String(packet.data, 0, packet.length, Charsets.UTF_8) != PROBE) continue
                val reply = JSONObject().apply {
                    put("device", deviceName)
                    put("tcpPort", TCP_PORT)
                    put("proto", PROTO)
                }.toString().toByteArray(Charsets.UTF_8)
                runCatching {
                    socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                }
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    // ---------- 帧与加解密 ----------

    private fun sendPayload(
        output: DataOutputStream,
        key: SecretKey,
        json: String,
        from: Float,
        to: Float,
        onProgress: (SyncProgress) -> Unit,
    ) {
        val payload = encrypt(key, json.toByteArray(Charsets.UTF_8))
        output.writeInt(payload.size)
        var sent = 0
        var lastStep = -1
        while (sent < payload.size) {
            val chunk = minOf(CHUNK_BYTES, payload.size - sent)
            output.write(payload, sent, chunk)
            sent += chunk
            lastStep = reportProgress(sent.toFloat() / payload.size, from, to, lastStep, onProgress)
        }
        output.flush()
    }

    private fun receivePayload(
        input: DataInputStream,
        key: SecretKey,
        from: Float,
        to: Float,
        onProgress: (SyncProgress) -> Unit,
    ): String {
        val size = input.readInt()
        if (size <= 0 || size > MAX_FRAME_BYTES) {
            throw IOException("数据包大小异常（$size 字节），同步已中止")
        }
        val payload = ByteArray(size)
        var read = 0
        var lastStep = -1
        while (read < size) {
            val n = input.read(payload, read, size - read)
            if (n < 0) throw IOException("连接中断，同步未完成")
            read += n
            lastStep = reportProgress(read.toFloat() / size, from, to, lastStep, onProgress)
        }
        val plain = try {
            decrypt(key, payload)
        } catch (_: Exception) {
            throw IOException("数据解密失败：PIN 可能不一致，或数据在传输中损坏")
        }
        return String(plain, Charsets.UTF_8)
    }

    private fun reportProgress(
        fraction: Float,
        from: Float,
        to: Float,
        lastStep: Int,
        onProgress: (SyncProgress) -> Unit,
    ): Int {
        val mapped = from + (to - from) * fraction.coerceIn(0f, 1f)
        val step = (mapped * 100).toInt()
        if (step != lastStep) {
            onProgress(SyncProgress.Transferring(mapped.coerceIn(0f, 1f)))
        }
        return step
    }

    private fun writeHandshake(output: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    private fun readHandshake(input: DataInputStream): JSONObject {
        val size = input.readInt()
        if (size <= 0 || size > MAX_HANDSHAKE_BYTES) {
            throw IOException("握手数据异常，请确认对方是 Meowmorize")
        }
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }
            .getOrElse { throw IOException("握手数据无法解析，请确认对方是 Meowmorize") }
    }

    private fun keyFor(pin: String): SecretKey {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(KEY_SALT)
        digest.update(pin.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest.digest(), "AES")
    }

    private fun pinHash(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(PIN_SALT)
        digest.update(pin.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun encrypt(key: SecretKey, plain: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return iv + cipher.doFinal(plain)
    }

    private fun decrypt(key: SecretKey, payload: ByteArray): ByteArray {
        if (payload.size <= IV_BYTES) throw IOException("数据包过短")
        val iv = payload.copyOfRange(0, IV_BYTES)
        val body = payload.copyOfRange(IV_BYTES, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    // ---------- 网络环境 ----------

    private fun localDeviceName(): String {
        val model = runCatching { Build.MODEL }.getOrNull().orEmpty().trim()
        return model.ifBlank { "Meowmorize" }.take(24)
    }

    private fun siteLocalAddress(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()

    private fun broadcastAddresses(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        runCatching { targets += InetAddress.getByName("255.255.255.255") }
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().forEach { nif ->
                if (!nif.isUp || nif.isLoopback) return@forEach
                nif.interfaceAddresses.orEmpty().forEach { address ->
                    address.broadcast?.let { targets += it }
                }
            }
        }
        return targets.toList()
    }

    private companion object {
        const val PROTO = 1
        const val TCP_PORT = SyncDefaults.TCP_PORT
        const val UDP_PORT = 47825
        const val PROBE = "MEOWMORIZE_SYNC_V1"

        const val WAIT_FOR_PEER_MS = 120_000
        const val CONNECT_TIMEOUT_MS = 8_000
        const val IO_TIMEOUT_MS = 120_000
        const val RECEIVE_POLL_MS = 400

        const val CHUNK_BYTES = 32 * 1024
        const val MAX_FRAME_BYTES = 64 * 1024 * 1024
        const val MAX_HANDSHAKE_BYTES = 8 * 1024

        const val IV_BYTES = 12
        const val TAG_BITS = 128

        val KEY_SALT = "meowmorize-lan-sync-key-v1".toByteArray(Charsets.UTF_8)
        val PIN_SALT = "meowmorize-lan-sync-pin-v1".toByteArray(Charsets.UTF_8)
    }
}
