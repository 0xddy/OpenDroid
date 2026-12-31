package io.opendroid.app.wireless

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit
import javax.security.auth.x500.X500Principal

internal fun String.toLocalAdbPortOrNull(): Int? =
    takeIf { it.length in 4..5 && it.all { c -> c in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in 1024..65535 }

// One local identity. Android Settings controls revocation. The private key
// stays in AndroidKeyStore and is never shared with the guest or a backup.
internal class LoopbackAdb : AbsAdbConnectionManager() {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "opendroid.wireless.local"

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(8, TimeUnit.SECONDS)
        setThrowOnUnauthorised(true)
        if (!store.containsAlias(alias)) {
            val generator = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore")
            generator.initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    .setCertificateSubject(X500Principal("CN=OpenDroid"))
                    // Conscrypt prepares the TLS 1.3 RSA-PSS signature block
                    // before handing it to the non-exportable signing key.
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PSS, KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .build(),
            )
            generator.generateKeyPair()
        }
    }

    override fun getDeviceName() = "OpenDroid"
    override fun getPrivateKey(): PrivateKey = store.getKey(alias, null) as PrivateKey
    override fun getCertificate(): Certificate = store.getCertificate(alias)

    fun pairLocal(port: Int, code: String) {
        require(port in 1024..65535 && code.matches(Regex("[0-9]{6}")))
        check(pair("127.0.0.1", port, code))
    }

    // Opening the preparation page does not authorize a settings change.
    fun verifyLocal(port: Int, files: HostSetup) = connected(port) {
        if (Build.VERSION.SDK_INT >= 31 && files.canRestore) files.effectiveLimit(::execute)
        "本机连接验证成功。"
    }

    fun prepareLocal(port: Int, files: HostSetup, kernel: Boolean, limit: Boolean) = connected(port) {
        files.prepareLaunch(kernel, limit, run = ::execute)
        "本机准备完成，正在启动…"
    }

    fun applyLocal(port: Int, action: SetupAction, files: HostSetup) = connected(port) {
        when (action) {
            SetupAction.IMPORT -> {
                files.importKernel(::execute)
                "已导入并校验本机内核信息，下次启动实例时生效。"
            }
            SetupAction.RAISE -> files.changeLimit(false, ::execute)
            SetupAction.DISABLE, SetupAction.RESTORE ->
                files.changeMonitor(action == SetupAction.RESTORE, ::execute)
        }
    }

    private fun connected(port: Int, task: () -> String): String {
        require(port in 1024..65535)
        try {
            if (!connect("127.0.0.1", port)) throw IOException()
            return task()
        } finally {
            disconnect()
        }
    }

    // Raw exec avoids PTY newline translation in config.gz. A truncated
    // stream or a failing command must not be accepted as a valid snapshot.
    private fun execute(command: HostCommand): ByteArray {
        val marker = "OD_COMMAND_OK".encodeToByteArray()
        val stream = openStream("exec:${command.command} && printf OD_COMMAND_OK")
        // libadb can signal EOF with either -1 or an IOException. Stop
        // at the success trailer instead of depending on peer close timing.
        val bytes = ByteArray(command.maxBytes + marker.size)
        var count = 0
        stream.use {
            while (count < bytes.size) {
                val n = try {
                    it.read(bytes, count, bytes.size - count)
                } catch (e: IOException) {
                    if (it.isClosed) break else throw e
                }
                if (n <= 0) break
                count += n
                if (count >= marker.size && bytes.copyOfRange(count - marker.size, count).contentEquals(marker)) {
                    return bytes.copyOf(count - marker.size)
                }
            }
        }
        throw SetupFailure("系统拒绝操作或返回的数据不完整。请检查无线调试授权和厂商限制。")
    }
}
