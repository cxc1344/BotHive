package app.opengrok

import android.net.ConnectivityManager
import android.net.LinkProperties
import java.net.InetAddress
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 30])
class CliDnsTest {
    @Test fun refreshAfterNetworkChangeAndKeepLastUsableResolver() {
        val ctx = RuntimeEnvironment.getApplication()
        val cm = requireNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val network = requireNotNull(cm.activeNetwork)
        val root = Files.createTempDirectory("guest").toFile().canonicalFile
        try {
            val target = root.resolve("etc/resolv.conf")
            target.parentFile!!.mkdirs()
            val outside = root.resolve("keep").apply { writeText("preserve") }
            Files.createSymbolicLink(target.toPath(), outside.toPath())
            fun refresh(address: String) {
                val lp = LinkProperties().apply { setDnsServers(listOf(InetAddress.getByName(address))) }
                shadowOf(cm).setLinkProperties(network, lp)
                LinuxRuntime.refreshCliDns(ctx, root)
            }
            refresh("192.0.2.1")
            assertEquals("preserve", outside.readText())
            assertEquals("nameserver 192.0.2.1", target.readLines().first())
            refresh("192.0.2.2")
            refresh("127.0.0.1")
            assertEquals("nameserver 192.0.2.2", target.readLines().first())
            assertEquals(listOf("siwc", "pi", "device", "browser"), BixAuth.methods("codex").map { it.first })
        } finally {
            root.deleteRecursively()
        }
    }
}
