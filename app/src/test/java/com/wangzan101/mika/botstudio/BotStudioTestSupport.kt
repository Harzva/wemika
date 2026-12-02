package com.wangzan101.mika.botstudio

import com.wangzan101.mika.settings.AesGcmKeyCipher
import com.wangzan101.mika.settings.KeyCipher
import okhttp3.mockwebserver.MockWebServer
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

internal object BotStudioTestSupport {
    data class TlsFixture(
        val sslContext: SSLContext,
        val cert: X509Certificate,
        val spkiPin: String,
    )

    data class KeyMaterial(
        val privateKey: PrivateKey,
        val cert: X509Certificate,
        val spkiPin: String,
    )

    data class ChainFixture(
        val sslContext: SSLContext,
        val leaf: KeyMaterial,
        val ca: KeyMaterial,
    )

    fun memoryAesCipher(): KeyCipher {
        val gen = KeyGenerator.getInstance("AES").apply { init(256) }
        val key: SecretKey = gen.generateKey()
        return AesGcmKeyCipher { key }
    }

    fun generateSelfSignedTls(tempDir: File, name: String = "server.p12"): TlsFixture {
        tempDir.mkdirs()
        val ksFile = File(tempDir, name)
        if (ksFile.exists()) ksFile.delete()
        val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val proc = ProcessBuilder(
            keytool,
            "-genkeypair",
            "-alias", "server",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "365",
            "-keystore", ksFile.absolutePath,
            "-storetype", "PKCS12",
            "-storepass", "changeit",
            "-dname", "CN=OpenBot Personal Device CA",
            "-ext", "SAN=IP:127.0.0.1,DNS:localhost",
        ).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        check(exit == 0) { "keytool failed ($exit): $output" }

        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, "changeit".toCharArray())
        }
        val ctx = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
        val cert = ks.getCertificate("server") as X509Certificate
        return TlsFixture(
            sslContext = ctx,
            cert = cert,
            spkiPin = PinnedTlsSupport.computeSpkiPin(cert),
        )
    }

    fun startTlsMockServer(tempDir: File, name: String = "server.p12"): Pair<MockWebServer, TlsFixture> {
        val fixture = generateSelfSignedTls(tempDir, name)
        val server = MockWebServer()
        server.useHttps(fixture.sslContext.socketFactory, false)
        server.start()
        return server to fixture
    }

    private fun runKeytool(vararg args: String) {
        val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val proc = ProcessBuilder(listOf(keytool) + args)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        check(exit == 0) { "keytool failed ($exit): $output" }
    }

    fun generateKeyMaterial(
        tempDir: File,
        name: String,
        dname: String,
        sanExt: String? = "SAN=IP:127.0.0.1,DNS:localhost",
        isCa: Boolean = false,
    ): KeyMaterial {
        tempDir.mkdirs()
        val ksFile = File(tempDir, "$name.p12")
        if (ksFile.exists()) ksFile.delete()
        val args = mutableListOf(
            "-genkeypair",
            "-alias", "entry",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "365",
            "-keystore", ksFile.absolutePath,
            "-storetype", "PKCS12",
            "-storepass", "changeit",
            "-dname", dname,
        )
        if (isCa) {
            args += listOf("-ext", "bc=ca:true,pathlen:0", "-ext", "ku=keyCertSign,cRLSign")
        } else {
            args += listOf("-ext", "bc=ca:false", "-ext", "ku=digitalSignature,keyEncipherment", "-ext", "eku=serverAuth")
        }
        if (sanExt != null) {
            args += listOf("-ext", sanExt)
        }
        runKeytool(*args.toTypedArray())

        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
        val priv = ks.getKey("entry", "changeit".toCharArray()) as PrivateKey
        val cert = ks.getCertificate("entry") as X509Certificate
        return KeyMaterial(
            privateKey = priv,
            cert = cert,
            spkiPin = PinnedTlsSupport.computeSpkiPin(cert),
        )
    }

    fun generateCaSignedChain(tempDir: File): ChainFixture {
        tempDir.mkdirs()
        val caKs = File(tempDir, "ca.p12")
        val leafKs = File(tempDir, "leaf.p12")
        val csrFile = File(tempDir, "leaf.csr")
        val leafCer = File(tempDir, "leaf.cer")
        listOf(caKs, leafKs, csrFile, leafCer).forEach { if (it.exists()) it.delete() }

        runKeytool(
            "-genkeypair", "-alias", "ca", "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
            "-keystore", caKs.absolutePath, "-storetype", "PKCS12", "-storepass", "changeit",
            "-dname", "CN=OpenBot Personal Device CA",
            "-ext", "bc=ca:true,pathlen:0", "-ext", "ku=keyCertSign,cRLSign",
        )
        runKeytool(
            "-genkeypair", "-alias", "leaf", "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
            "-keystore", leafKs.absolutePath, "-storetype", "PKCS12", "-storepass", "changeit",
            "-dname", "CN=OpenBot Local Connection",
        )
        runKeytool(
            "-certreq", "-alias", "leaf",
            "-keystore", leafKs.absolutePath, "-storepass", "changeit",
            "-file", csrFile.absolutePath,
        )
        runKeytool(
            "-gencert", "-alias", "ca",
            "-keystore", caKs.absolutePath, "-storepass", "changeit",
            "-infile", csrFile.absolutePath, "-outfile", leafCer.absolutePath, "-rfc", "-validity", "365",
            "-ext", "bc=ca:false", "-ext", "ku=digitalSignature,keyEncipherment",
            "-ext", "eku=serverAuth", "-ext", "SAN=IP:127.0.0.1,DNS:localhost",
        )

        val caStore = KeyStore.getInstance("PKCS12").apply {
            caKs.inputStream().use { load(it, "changeit".toCharArray()) }
        }
        val caKey = caStore.getKey("ca", "changeit".toCharArray()) as PrivateKey
        val caCert = caStore.getCertificate("ca") as X509Certificate

        val leafStore = KeyStore.getInstance("PKCS12").apply {
            leafKs.inputStream().use { load(it, "changeit".toCharArray()) }
        }
        val leafKey = leafStore.getKey("leaf", "changeit".toCharArray()) as PrivateKey
        val cf = CertificateFactory.getInstance("X.509")
        val signedLeafCert = leafCer.inputStream().use { cf.generateCertificate(it) as X509Certificate }

        val sslCtx = buildSslContextFromChain(leafKey, arrayOf(signedLeafCert, caCert))
        return ChainFixture(
            sslContext = sslCtx,
            leaf = KeyMaterial(leafKey, signedLeafCert, PinnedTlsSupport.computeSpkiPin(signedLeafCert)),
            ca = KeyMaterial(caKey, caCert, PinnedTlsSupport.computeSpkiPin(caCert)),
        )
    }

    fun buildSslContextFromChain(privateKey: PrivateKey, chain: Array<X509Certificate>): SSLContext {
        val km = object : javax.net.ssl.X509ExtendedKeyManager() {
            override fun getClientAliases(
                keyType: String?,
                issuers: Array<out java.security.Principal>?,
            ): Array<String>? = null

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out java.security.Principal>?,
                socket: java.net.Socket?,
            ): String? = null

            override fun getServerAliases(
                keyType: String?,
                issuers: Array<out java.security.Principal>?,
            ): Array<String> = arrayOf("server")

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out java.security.Principal>?,
                socket: java.net.Socket?,
            ): String = "server"

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out java.security.Principal>?,
                engine: javax.net.ssl.SSLEngine?,
            ): String = "server"

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == "server") chain else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == "server") privateKey else null
        }
        return SSLContext.getInstance("TLS").apply {
            init(arrayOf(km), null, SecureRandom())
        }
    }
}
