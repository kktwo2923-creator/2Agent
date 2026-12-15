package com.openminis.app.extensions

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

/** Skills are installed from the very bytes inspected in the dialog. The receipt is in
 * skills.db, never a file from the untrusted archive. A local edit blocks upgrades. */
internal object ExtensionFiles {
    fun slug(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    fun source(s: SkillListing) = "https://github.com/${s.repo}/tree/HEAD" +
        (if (s.path.isEmpty()) "" else "/" + s.path.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        })
    fun receipt(s: SkillListing) = source(s) + "#2agent-" + digest(s.files)
    fun owns(s: SkillListing, receipt: String?) = receipt?.substringBeforeLast("#2agent-", "") == source(s)

    private fun digest(files: Map<String, ByteArray>): String {
        val sha = MessageDigest.getInstance("SHA-256")
        for ((name, bytes) in files.toSortedMap()) {
            val key = name.toByteArray()
            sha.update("${key.size}:${bytes.size}:".toByteArray()); sha.update(key); sha.update(bytes)
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unchanged(old: File, expected: String): Boolean {
        val bytes = mutableMapOf<String, ByteArray>()
        var total = 0L
        var count = 0
        fun scan(dir: File, depth: Int): Boolean {
            if (depth > 32) return false
            for (file in dir.listFiles() ?: return false) {
                if (++count > 10000 || Files.isSymbolicLink(file.toPath())) return false
                if (file.isDirectory) {
                    if (!scan(file, depth + 1)) return false
                } else {
                    total += file.length()
                    if (!file.isFile || total > 32L * 1024 * 1024) return false
                    bytes[file.relativeTo(old).invariantSeparatorsPath] = file.readBytes()
                }
            }
            return true
        }
        return scan(old, 0) && digest(bytes) == expected
    }

    /** The staging area is outside skills/, so scans cannot discover partial content. */
    fun install(root: File, item: SkillListing, oldReceipt: String?, commit: () -> Unit) {
        val id = slug(item.name)
        require(id.length in 1..96 && item.files.containsKey("SKILL.md")) { "无效的技能目录或入口文件" }
        val target = File(root, id)
        require(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(target.toPath())) { "不支持链接目录" }
        check(root.isDirectory || root.mkdirs()) { "无法创建技能目录" }
        val work = Files.createTempDirectory(root.parentFile!!.toPath(), ".skill-").toFile()
        val staged = File(work, "new")
        val backup = File(work, "previous")
        var done = false
        try {
            check(staged.mkdir())
            for ((path, bytes) in item.files) {
                require(path.split('/').none { it.isBlank() || it == "." || it == ".." || it.contains('\\') || it.contains('\u0000') }) { "不安全的相对路径" }
                val out = File(staged, path)
                check(out.parentFile!!.isDirectory || out.parentFile!!.mkdirs())
                check(out.createNewFile()) { "技能文件名冲突" }
                out.writeBytes(bytes)
            }
            if (oldReceipt != null) {
                require(owns(item, oldReceipt) && target.isDirectory && unchanged(target, oldReceipt.substringAfterLast("#2agent-"))) {
                    "本地技能已修改或来源不同，已保留。请先在技能页备份并处理。"
                }
                Files.move(target.toPath(), backup.toPath(), ATOMIC_MOVE)
            }
            try {
                check(!target.exists() && !Files.isSymbolicLink(target.toPath())) { "同名技能已存在，不会覆盖" }
                Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE)
                try {
                    commit()
                    done = true
                } catch (e: Throwable) {
                    Files.move(target.toPath(), staged.toPath(), ATOMIC_MOVE)
                    throw e
                }
            } finally {
                if (!done && backup.exists() && !target.exists()) Files.move(backup.toPath(), target.toPath(), ATOMIC_MOVE)
            }
        } finally {
            // If even rollback failed, retain the only good copy for recovery.
            if (done || !backup.exists()) work.deleteRecursively()
        }
    }
}
