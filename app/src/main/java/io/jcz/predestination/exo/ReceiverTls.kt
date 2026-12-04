package io.jcz.predestination.exo

import android.os.ParcelFileDescriptor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal

internal object ReceiverTls {
    private const val alias = "receiver-https-ec"
    val context by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }.time
            val spec = KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=Predestination TV Exo"))
                .setCertificateNotAfter(end).build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(spec)
                generateKeyPair()
            }
        }
        val entry = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
        val manager = object : X509ExtendedKeyManager() {
            override fun chooseServerAlias(type: String, issuers: Array<Principal>?, socket: Socket?) =
                alias.takeIf { type == "EC" }
            override fun chooseEngineServerAlias(type: String, issuers: Array<Principal>?, engine: SSLEngine?) =
                chooseServerAlias(type, issuers, null)
            override fun getServerAliases(type: String, issuers: Array<Principal>?) =
                if (type == "EC") arrayOf(alias) else null
            override fun getCertificateChain(name: String?) =
                entry.certificateChain.map { it as X509Certificate }.toTypedArray().takeIf { name == alias }
            override fun getPrivateKey(name: String?): PrivateKey? = entry.privateKey.takeIf { name == alias }
            override fun getClientAliases(type: String?, issuers: Array<Principal>?): Array<String>? = null
            override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?): String? = null
        }
        SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, null) }
    }

    fun negotiate(client: Socket): Socket {
        val first = ByteArray(1)
        ParcelFileDescriptor.fromSocket(client).use { fd ->
            // Peek so Conscrypt receives the entire ClientHello, including the record type.
            val count = Os.recvfrom(fd.fileDescriptor, first, 0, 1, OsConstants.MSG_PEEK, null)
            if (count != 1 || first[0].toInt() != 0x16) return client
        }
        val tls = context.socketFactory.createSocket(client, client.inetAddress.hostAddress, client.port, true) as SSLSocket
        try {
            tls.useClientMode = false
            tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            tls.startHandshake()
            return tls
        } catch (e: Exception) {
            tls.close()
            throw e
        }
    }
}
