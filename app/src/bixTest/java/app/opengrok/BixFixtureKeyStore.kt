package app.opengrok

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.util.Date
import javax.crypto.spec.SecretKeySpec

/** Only in Robolectric tests; keeps the application's real AES/GCM and persistence code exercised. */
class BixFixtureKeyStore : KeyStoreSpi() {
    companion object {
        private val key = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES")
        private const val ALIAS = "og_api_key"
    }
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = key.takeIf { alias == ALIAS }
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = error("test key is read only")
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = error("test key is read only")
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = error("test key is read only")
    override fun engineDeleteEntry(alias: String?) = error("test key is read only")
    override fun engineAliases(): java.util.Enumeration<String> = java.util.Collections.enumeration(listOf(ALIAS))
    override fun engineContainsAlias(alias: String?) = alias == ALIAS
    override fun engineSize() = 1
    override fun engineIsKeyEntry(alias: String?) = alias == ALIAS
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?) = null
}

internal fun <T> withBixFixtureKeyStore(block: () -> T): T {
    val provider = object : Provider("AndroidKeyStore", 1.0, "Robolectric fixture, no user keys") {
        init { put("KeyStore.AndroidKeyStore", BixFixtureKeyStore::class.java.name) }
    }
    check(Security.addProvider(provider) > 0) { "Expected no Android Keystore in this test JVM" }
    try { return block() } finally { Security.removeProvider(provider.name) }
}
