package app.opengrok

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/**
 * Offline bootstrap. Read only the signed APK's manifest and asset paths, not the guest's cache.
 * Android and the unpack test both use this same code and the production TarExtract.
 */
internal class BixRuntime(
    private val abi: String,
    private val cache: File,
    private val open: (String) -> InputStream
) {
    companion object {
        fun arch(abis: List<String>): String? = when {
            "arm64-v8a" in abis -> "arm64"
            "x86_64" in abis -> "amd64"
            else -> null
        }

        val deviceArch get() = arch(Build.SUPPORTED_ABIS.toList())

        fun from(ctx: Context, abi: String) = BixRuntime(abi, ctx.cacheDir) { ctx.assets.open("bix-runtime/$it") }

        /** Add the guest cert.pem symlink when the CA bundle is already present. Leave any existing cert.pem untouched. */
        fun ensureCertPem(root: File) {
            if (Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return
            val ca = File(root, "etc/ssl/certs/ca-certificates.crt")
            if (!ca.isFile) return
            val pem = File(root, "etc/ssl/cert.pem")
            if (!Files.exists(pem.toPath(), NOFOLLOW_LINKS)) {
                runCatching { Files.createSymbolicLink(pem.toPath(), java.nio.file.Paths.get("certs/ca-certificates.crt")) }
            }
        }

        /** Validate the real interpreter location (x86_64 uses /lib64, not /lib). */
        fun checkBase(root: File, loader: String) {
            val loaderPath = if (loader == "ld-linux-x86-64.so.2") "lib64/$loader" else "lib/$loader"
            for (path in listOf("bin/sh", "bin/bash", "usr/bin/apt", "usr/bin/apt-get", "usr/bin/tar",
                    "usr/bin/gzip", "usr/bin/env", loaderPath)) {
                val file = TarExtract.resolveInGuest(root, path)
                if (file == null || !file.isFile || file.length() == 0L || !file.canExecute()) {
                    throw IOException("Ubuntu 基础文件缺失或不可执行: $path")
                }
            }
            val release = TarExtract.resolveInGuest(root, "etc/os-release")
            if (release == null || !release.isFile || !release.readText().contains("Ubuntu"))
                throw IOException("rootfs 不是 Ubuntu")
        }

        private fun ensureDir(parent: File, name: String): File {
            val dir = File(parent, name)
            if (Files.isSymbolicLink(dir.toPath()) || (!dir.isDirectory && !dir.mkdir())) {
                throw IOException("工作区目录异常，未改动原有文件: $name")
            }
            return dir
        }
    }

    init { require(abi == "arm64" || abi == "amd64") }

    private val manifest by lazy {
        val entries = open("runtime.json").bufferedReader().use { JSONObject(it.readText()) }.getJSONArray("inputs")
        (0 until entries.length()).map { entries.getJSONObject(it) }
    }

    /** Never extract anything until both digest and length have been checked. */
    private fun <T> checked(path: String, read: (File) -> T): T {
        val input = manifest.single { it.getString("target") == path }
        val expected = input.getLong("bytes")
        require(expected in 1L..(80L * 1024 * 1024))
        val digest = MessageDigest.getInstance("SHA-256")
        val tmp = File.createTempFile("bix-", ".stage", cache)
        try {
            var count = 0L
            open(path).use { stream ->
                tmp.outputStream().buffered().use { dst ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        count += n
                        if (count > expected) throw IOException("内置环境文件过长: $path")
                        digest.update(buf, 0, n)
                        dst.write(buf, 0, n)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (count != expected || actual != input.getString("sha256")) {
                throw IOException("内置环境校验失败: $path。请重新安装完整的 APK")
            }
            return read(tmp)
        } finally { tmp.delete() }
    }

    fun extractUbuntu(staging: File): TarExtract.Result =
        checked("$abi/ubuntu.bhpkg") { TarExtract.extractTarGz(it, staging) }

    /** Existing installations are upgraded additively: no writes through guest links, no clobbering. */
    fun installTools(root: File, fresh: Boolean): String {
        require(!Files.isSymbolicLink(root.toPath()) && root.isDirectory)
        val opt = ensureDir(root, "opt")
        val etc = ensureDir(root, "etc")
        val certs = ensureDir(ensureDir(etc, "ssl"), "certs")
        val ca = File(certs, "ca-certificates.crt")
        if (!Files.exists(ca.toPath(), NOFOLLOW_LINKS)) {
            checked("ca.bhpkg") { source ->
                val next = Files.createTempFile(certs.toPath(), ".ca-", ".crt").toFile()
                try {
                    source.inputStream().use { input -> next.outputStream().use { input.copyTo(it) } }
                    Files.move(next.toPath(), ca.toPath())
                } finally { next.delete() }
            }
        }
        ensureCertPem(root)
        var node = File(opt, "node")
        if (Files.exists(node.toPath(), NOFOLLOW_LINKS)) node = File(opt, "bothive-node")
        if (Files.exists(node.toPath(), NOFOLLOW_LINKS))
            throw IOException("已保留原有 Node.js 目录，无法安全安装。请到 CLI 舱检查")
        val stage = Files.createTempDirectory(opt.toPath(), ".node-").toFile()
        try {
            checked("$abi/node.bhpkg") { TarExtract.extractTarGz(it, stage) }
            val linux = if (abi == "amd64") "x64" else abi
            val full = File(stage, "node-v24.24.0-linux-$linux")
            for (name in listOf("node", "npm", "npx")) {
                val f = TarExtract.resolveInGuest(full, "bin/$name")
                if (f == null || !f.isFile || !f.canExecute()) throw IOException("内置 $name 无法执行")
            }
            File(full, ".bothive-node").writeText("v24.24.0\n")
            Files.move(full.toPath(), node.toPath())
        } finally { TarExtract.deleteTree(stage) }
        // Ubuntu resets PATH in /etc/profile for /bin/sh -lc. Never rewrite an old user's profile.
        if (fresh) {
            val profiles = ensureDir(etc, "profile.d")
            val file = File(profiles, "bothive-node.sh")
            check(file.createNewFile())
            file.writeText("export PATH=/opt/${node.name}/bin:\$PATH\n")
        }
        return "/opt/${node.name}/bin/node"
    }
}
