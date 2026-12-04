package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.SslStoreBundle
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.TimeUnit

/**
 * O Itaú de mentira (WireMock) para os testes de contrato do adaptador `ITAU` (E09 do M7): HTTPS só, exigindo o
 * certificado de cliente (mTLS), com o token OAuth2 em [TOKEN_PATH] e a API Pix em [API_PATH]. Os certificados do
 * servidor e do cliente são gerados uma vez por JVM pelo `keytool` do próprio JDK, numa pasta temporária: nenhum
 * certificado nem chave fica no repositório. Um servidor por JVM, zerado por teste com `server.resetAll()`.
 */
object ItauTestServer {
    const val TOKEN_PATH = "/api/oauth/token"
    const val API_PATH = "/pix_recebimentos/v2"
    const val CLIENT_ID = "itau-client-Marcador-5521"
    const val CLIENT_SECRET = "itau-secret-Marcador-8873"
    private const val PASSWORD = "test-only"
    private const val KEYTOOL_TIMEOUT_S = 60L

    private val dir: Path = Files.createTempDirectory("itau-mtls").also { it.toFile().deleteOnExit() }

    private val serverStore = keyPair("server", "CN=localhost", "SAN=dns:localhost,ip:127.0.0.1")
    private val clientStore = keyPair("client", "CN=zeny-test-client", null)
    private val serverTrust = trusting("client", clientStore, "server-trust.p12")
    private val clientTrust = trusting("server", serverStore, "client-trust.p12")

    val server: WireMockServer =
        WireMockServer(
            options()
                .httpDisabled(true)
                .dynamicHttpsPort()
                .keystorePath(serverStore.toString())
                .keystorePassword(PASSWORD)
                .keyManagerPassword(PASSWORD)
                .keystoreType("PKCS12")
                .needClientAuth(true)
                .trustStorePath(serverTrust.toString())
                .trustStorePassword(PASSWORD)
                .trustStoreType("PKCS12"),
        ).also { it.start() }

    val baseUrl: String get() = "https://localhost:${server.httpsPort()}$API_PATH"

    val tokenUrl: String get() = "https://localhost:${server.httpsPort()}$TOKEN_PATH"

    /** O bundle do cliente: o certificado e a chave que o servidor confia, e a confiança no certificado dele. */
    val clientBundle: SslBundle = SslBundle.of(SslStoreBundle.of(load(clientStore), PASSWORD, load(clientTrust)))

    /** Um bundle que confia no servidor mas não apresenta certificado de cliente. */
    val bundleWithoutClientCertificate: SslBundle = SslBundle.of(SslStoreBundle.of(null, null, load(clientTrust)))

    private fun keyPair(
        alias: String,
        dname: String,
        extension: String?,
    ): Path {
        val store = dir.resolve("$alias.p12")
        keytool(
            listOf(
                "-genkeypair",
                "-alias",
                alias,
                "-keyalg",
                "EC",
                "-groupname",
                "secp256r1",
                "-dname",
                dname,
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                PASSWORD,
                "-keypass",
                PASSWORD,
            ) + extension?.let { listOf("-ext", it) }.orEmpty(),
        )
        return store
    }

    private fun trusting(
        alias: String,
        source: Path,
        name: String,
    ): Path {
        val certificate = dir.resolve("$alias.cer")
        if (!Files.exists(certificate)) {
            keytool(
                listOf(
                    "-exportcert",
                    "-alias",
                    alias,
                    "-keystore",
                    source.toString(),
                    "-storepass",
                    PASSWORD,
                    "-file",
                    certificate.toString(),
                ),
            )
        }
        val store = dir.resolve(name)
        keytool(
            listOf(
                "-importcert",
                "-noprompt",
                "-alias",
                alias,
                "-file",
                certificate.toString(),
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                PASSWORD,
            ),
        )
        return store
    }

    private fun keytool(arguments: List<String>) {
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val process =
            ProcessBuilder(listOf(keytool) + arguments)
                .redirectErrorStream(true)
                .redirectOutput(dir.resolve("keytool.log").toFile())
                .start()
        check(process.waitFor(KEYTOOL_TIMEOUT_S, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "keytool falhou: ${arguments.first()}"
        }
    }

    private fun load(path: Path): KeyStore =
        KeyStore.getInstance("PKCS12").apply { Files.newInputStream(path).use { load(it, PASSWORD.toCharArray()) } }
}
