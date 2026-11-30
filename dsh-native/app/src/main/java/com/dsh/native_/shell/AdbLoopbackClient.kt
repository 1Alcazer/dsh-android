package com.dsh.native_.shell

import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.TimeUnit

/**
 * Pure-Kotlin native ADB TCP loopback client (`127.0.0.1:5555`).
 *
 * Implements the official ADB wire protocol (`CNXN`, `AUTH` PKCS#1 RSA-2048 signature,
 * `OPEN`, `WRTE`, `OKAY`, `CLSE`) with zero external binaries or libraries.
 *
 * When ADB TCP (`5555`) is active (e.g., enabled once via PC or automatically bootstrapped
 * via Shizuku/Stellar), DSH Native maintains an independent `uid=2000(shell)` execution
 * channel directly to local `adbd`.
 */
class AdbLoopbackClient(private val keyDir: File) {

    companion object {
        private const val A_SYNC = 0x434e5953
        private const val A_CNXN = 0x4e584e43
        private const val A_OPEN = 0x4e45504f
        private const val A_OKAY = 0x59414b4f
        private const val A_CLSE = 0x45534c43
        private const val A_WRTE = 0x45545257
        private const val A_AUTH = 0x48545541

        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3

        private const val ADB_VERSION = 0x01000001
        private const val MAX_PAYLOAD = 256 * 1024

        private val SHA1_DIGEST_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
    }

    private data class AdbPacket(val cmd: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    @Volatile var lastError: String = ""
        private set

    fun isLoopbackReachable(host: String = "127.0.0.1", port: Int = 5555, timeoutMs: Int = 350): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun execute(command: String, host: String = "127.0.0.1", port: Int = 5555, timeoutMs: Long = 30_000L): ShellResult {
        val startNs = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 1500)
                socket.soTimeout = timeoutMs.coerceIn(1000L, 120_000L).toInt()
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                val (privKey, pubKeyStr) = loadOrCreateKeyPair()
                writePacket(output, A_CNXN, ADB_VERSION, MAX_PAYLOAD, "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8))

                var pkt = readPacket(input)
                var sentPub = false
                while (pkt.cmd == A_AUTH) {
                    if (pkt.arg0 != AUTH_TOKEN) break
                    if (!sentPub) {
                        val sig = signAdbToken(privKey, pkt.payload)
                        writePacket(output, A_AUTH, AUTH_SIGNATURE, 0, sig)
                        sentPub = true
                    } else {
                        writePacket(output, A_AUTH, AUTH_RSAPUBLICKEY, 0, ("$pubKeyStr dsh@android\u0000").toByteArray(Charsets.UTF_8))
                    }
                    pkt = readPacket(input)
                }

                if (pkt.cmd != A_CNXN) {
                    lastError = "ADB handshake rejected (cmd=0x${Integer.toHexString(pkt.cmd)})"
                    return ShellResult(-1, "", lastError, elapsedMs(startNs), false, command)
                }

                val localId = 1
                val service = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
                writePacket(output, A_OPEN, localId, 0, service)

                var remoteId = 0
                val outBuf = StringBuilder()
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val p = readPacket(input)
                    when (p.cmd) {
                        A_OKAY -> {
                            if (remoteId == 0) remoteId = p.arg0
                        }
                        A_WRTE -> {
                            if (remoteId == 0) remoteId = p.arg0
                            if (p.payload.isNotEmpty()) {
                                outBuf.append(String(p.payload, Charsets.UTF_8))
                            }
                            writePacket(output, A_OKAY, localId, remoteId, ByteArray(0))
                        }
                        A_CLSE -> {
                            writePacket(output, A_CLSE, localId, p.arg0, ByteArray(0))
                            break
                        }
                    }
                }
                lastError = ""
                val elapsedUs = TimeUnit.NANOSECONDS.toMicros(maxOf(0L, System.nanoTime() - startNs))
                ShellResult(0, outBuf.toString(), "", elapsedUs / 1000L, false, command, elapsedUs)
            }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            ShellResult(-1, "", "ADB loopback error: $lastError", elapsedMs(startNs), false, command)
        }
    }

    private fun writePacket(out: DataOutputStream, cmd: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        var crc = 0
        for (b in payload) crc += (b.toInt() and 0xFF)
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(cmd)
        header.putInt(arg0)
        header.putInt(arg1)
        header.putInt(payload.size)
        header.putInt(crc)
        header.putInt(cmd xor -1)
        out.write(header.array())
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readPacket(inp: DataInputStream): AdbPacket {
        val hdrBytes = ByteArray(24)
        inp.readFully(hdrBytes)
        val bb = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.getInt()
        val arg0 = bb.getInt()
        val arg1 = bb.getInt()
        val len = bb.getInt().coerceIn(0, 1024 * 1024)
        bb.getInt() // crc
        bb.getInt() // magic
        val payload = ByteArray(len)
        if (len > 0) inp.readFully(payload)
        return AdbPacket(cmd, arg0, arg1, payload)
    }

    private fun signAdbToken(privKey: PrivateKey, token: ByteArray): ByteArray {
        val padded = ByteArray(SHA1_DIGEST_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_PREFIX, 0, padded, 0, SHA1_DIGEST_PREFIX.size)
        System.arraycopy(token, 0, padded, SHA1_DIGEST_PREFIX.size, token.size)
        val sig = Signature.getInstance("NONEwithRSA")
        sig.initSign(privKey)
        sig.update(padded)
        return sig.sign()
    }

    private fun loadOrCreateKeyPair(): Pair<PrivateKey, String> {
        if (!keyDir.exists()) keyDir.mkdirs()
        val privFile = File(keyDir, "adbkey.pk8")
        val pubFile = File(keyDir, "adbkey.adbpub")
        if (privFile.isFile && pubFile.isFile) {
            val kf = KeyFactory.getInstance("RSA")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
            return priv to pubFile.readText(Charsets.UTF_8).trim()
        }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val adbPub = encodeAdbPublicKey(kp.public as RSAPublicKey)
        privFile.writeBytes(kp.private.encoded)
        pubFile.writeText(adbPub, Charsets.UTF_8)
        return kp.private to adbPub
    }

    /**
     * Encodes an RSA-2048 public key into Android `adb_keys` binary struct (524 bytes, base64).
     */
    private fun encodeAdbPublicKey(pub: RSAPublicKey): String {
        val numWords = 64 // 2048 / 32
        val r32 = BigInteger.ONE.shiftLeft(32)
        val mod = pub.modulus
        val n0inv = r32.subtract(mod.modInverse(r32)).longValueExact()
        val rr = BigInteger.ONE.shiftLeft(4096).mod(mod)

        val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(numWords)
        buf.putInt(n0inv.toInt())

        val modWords = toLittleEndianWords(mod, numWords)
        val rrWords = toLittleEndianWords(rr, numWords)
        for (w in modWords) buf.putInt(w)
        for (w in rrWords) buf.putInt(w)
        buf.putInt(pub.publicExponent.toInt())

        return Base64.encodeToString(buf.array(), Base64.NO_WRAP)
    }

    private fun toLittleEndianWords(v: BigInteger, numWords: Int): IntArray {
        var cur = v
        val mask = BigInteger.valueOf(0xFFFFFFFFL)
        val out = IntArray(numWords)
        for (i in 0 until numWords) {
            out[i] = cur.and(mask).toInt()
            cur = cur.shiftRight(32)
        }
        return out
    }

    private fun elapsedMs(startNs: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(maxOf(0L, System.nanoTime() - startNs))
}
