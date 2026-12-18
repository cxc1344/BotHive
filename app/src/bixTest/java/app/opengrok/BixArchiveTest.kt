package app.opengrok

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipFile

class BixArchiveTest {
    private val assets = File("build/generated/bixRuntime/assets/bix-runtime")

    @Test fun architectureMatchesTheDeviceAndNeverFakes32BitSupport() {
        assertEquals("arm64", BixRuntime.arch(listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("amd64", BixRuntime.arch(listOf("x86_64", "x86")))
        assertNull(BixRuntime.arch(listOf("armeabi-v7a")))
        assertNull(BixRuntime.arch(listOf("x86")))
    }

    @Test fun neverTrustsTruncatedImagesOrFollowsOldGuestDirectoriesToTheHost() {
        val dir = Files.createTempDirectory("bix-archive").toFile()
        try {
            val installer = BixRuntime("arm64", dir) {
                if (it == "runtime.json") File(assets, it).inputStream() else ByteArrayInputStream(byteArrayOf(1, 2))
            }
            val guest = File(dir, "root").apply { mkdirs() }
            assertThrows(IOException::class.java) { installer.extractUbuntu(guest) }
            assertTrue(guest.listFiles()!!.isEmpty())
            val outer = File(dir, "outside").apply { mkdirs() }
            Files.createSymbolicLink(File(guest, "opt").toPath(), outer.toPath())
            assertThrows(IOException::class.java) { installer.installTools(guest, false) }
            assertTrue(outer.listFiles()!!.isEmpty())
            assertTrue(dir.listFiles()!!.none { it.name.endsWith(".stage") })
        } finally { TarExtract.deleteTree(dir) }
    }

    @Test fun oldNodeAndCertificatesAreNotReplacedByOfflineUpgrade() {
        val dir = Files.createTempDirectory("bix-upgrade").toFile()
        try {
            val guest = File(dir, "old").apply { mkdirs() }
            val originals = listOf("opt/node/bin/node", "etc/profile.d/bothive-node.sh",
                "etc/ssl/certs/ca-certificates.crt", "root/.config/settings.json",
                "root/.bothive-cli/sessions/original").map { path ->
                File(guest, path).apply { parentFile!!.mkdirs(); writeText("user file") }
            }
            val installer = BixRuntime("arm64", dir) { File(assets, it).inputStream() }
            assertEquals("/opt/bothive-node/bin/node", installer.installTools(guest, fresh = false))
            originals.forEach { assertEquals("user file", it.readText()) }
        } finally { TarExtract.deleteTree(dir) }
    }

    /**
     * Uses exactly the production unarchiver. When run after assemble with BIX_TEST_APK, read
     * the APK itself and leave isolated staged directories under build/ for the host smoke test.
     */
    @Test fun realUbuntuAndNodeArchivesUnpackWithExecutableCliPrerequisites() {
        val apk = System.getenv("BIX_TEST_APK")?.let { ZipFile(it) }
        val dir = if (apk != null) File("build/bix-smoke") else Files.createTempDirectory("bix-verify").toFile()
        try {
            if (apk != null) {
                val trusted = File(assets, "runtime.json").readBytes()
                apk.getInputStream(apk.getEntry("assets/bix-runtime/runtime.json")).use {
                    assertArrayEquals(trusted, it.readBytes())
                }
            }
            for ((arch, loader) in listOf("arm64" to "ld-linux-aarch64.so.1", "amd64" to "ld-linux-x86-64.so.2")) {
                val root = File(dir, arch)
                TarExtract.deleteTree(root)
                assertTrue(root.mkdirs())
                val installer = BixRuntime(arch, dir) { name ->
                    if (apk == null) File(assets, name).inputStream()
                    else apk.getInputStream(apk.getEntry("assets/bix-runtime/$name"))
                }
                val base = installer.extractUbuntu(root)
                assertTrue(base.files > 1000)
                BixRuntime.checkBase(root, loader)
                assertEquals("/opt/node/bin/node", installer.installTools(root, true))
                for (path in listOf("usr/bin/tar", "usr/bin/dpkg", "usr/bin/apt-get", "usr/bin/gzip", "bin/bash",
                        "opt/node/bin/node", "opt/node/bin/npm", "opt/node/bin/npx")) {
                    assertTrue(path, TarExtract.resolveInGuest(root, path)?.canExecute() == true)
                }
                assertTrue(File(root, "opt/node/LICENSE").length() > 1000)
                assertTrue(File(root, "etc/ssl/certs/ca-certificates.crt").readText().contains("BEGIN CERTIFICATE"))
                assertTrue(File(root, "etc/profile.d/bothive-node.sh").readText().contains("/opt/node/bin"))
                assertTrue(dir.listFiles()!!.none { it.name.endsWith(".stage") })
                assertFalse(File(root, ".opengrok-provision-pending").exists())
                if (apk != null) {
                    File(root, "workspace").mkdirs()
                    val bridge = File(root, "root/.bothive-cli").apply { mkdirs() }
                    listOf("cli-bridge.js", "bothive-http.js", "bothive-computer-mcp.js", "bothive-hive-mcp.js").forEach { name ->
                        apk.getInputStream(apk.getEntry("assets/cli/$name")).use { src ->
                            File(bridge, name).outputStream().use { src.copyTo(it) }
                        }
                    }
                }
            }
        } finally {
            if (apk == null) TarExtract.deleteTree(dir)
            apk?.close()
        }
    }
}
