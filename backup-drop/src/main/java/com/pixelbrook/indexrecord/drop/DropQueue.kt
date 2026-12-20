package com.pixelbrook.indexrecord.drop

import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** No path component ever comes from the user-supplied file name. */
internal class DropQueue(private val dir: File, val scope: String) {
    val root = "ir:$scope"
    private val folder = File(dir, scope)
    init {
        require(scope.matches(Regex("[a-f0-9]{32}")))
        check(folder.isDirectory || folder.mkdirs())
    }

    fun create(name: String): Delivery {
        if (name.length > 255 || !name.endsWith(".zip", true)) throw FileNotFoundException("只接收 ZIP 备份")
        val id = UUID.randomUUID().toString().replace("-","")
        val entry = File(folder, id)
        check(entry.mkdir())
        return Delivery(entry, "$root:$id").apply {
            File(entry, "name").writeText(name.filterNot { it.isISOControl() })
            check(waiting.createNewFile())
            status("等待写入")
        }
    }

    fun resolve(document: String): Delivery {
        val id = document.substringAfterLast(':')
        val entry = File(folder, id)
        if (!id.matches(Regex("[a-f0-9]{32}")) || document != "$root:$id" || !entry.isDirectory)
            throw FileNotFoundException("无效的备份目标")
        return Delivery(entry, document)
    }

    fun items(): List<Delivery> = folder.listFiles().orEmpty()
        .filter { it.isDirectory && it.name.matches(Regex("[a-f0-9]{32}")) }
        .map { Delivery(it,"$root:${it.name}") }.sortedBy { it.created }

    fun pending() = items().any { it.zip.isFile || it.partial.isFile || it.waiting.isFile }

    internal class Delivery(private val entry: File, val id: String) {
        val name get() = File(entry,"name").takeIf { it.exists() }?.readText() ?: "backup.zip"
        val created get() = File(entry,"name").lastModified()
        val partial = File(entry,"upload.part")
        val zip = File(entry,"ready.zip")
        val waiting = File(entry,"new")
        private val receipt = File(entry,"receipt")
        private val marker = File(entry,"status")
        val description get() = marker.takeIf { it.isFile }?.readText().orEmpty()

        fun status(message: String) {
            val temp = File.createTempFile("state", ".tmp",entry)
            temp.writeText(message)
            Files.move(temp.toPath(),marker.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }

        fun begin(): File {
            if (receipt.exists() || zip.exists() || !waiting.delete() || !partial.createNewFile())
                throw FileNotFoundException("备份已写入，请创建新文件")
            status("正在写入")
            return partial
        }

        fun seal(error: Boolean) {
            if (error) {
                status("写入中断，未投递")
                return
            }
            RandomAccessFile(partial, "rw").use { it.fd.sync() }
            Files.move(partial.toPath(), zip.toPath())
            status("手机已暂存，待投递")
        }

        // A provider process can die before the onClose callback. Recovery is explicit.
        fun recover(): Boolean {
            if (!partial.exists() || zip.exists() || receipt.exists()) return false
            archiveDigest(partial)
            seal(false)
            return true
        }

        fun transmit(client: DropClient): Boolean {
            if (!zip.isFile) return false
            if (receipt.exists()) {
                status("已导入，原包在 NAS")
                zip.delete()
                return false
            }
            return try {
                val digest = archiveDigest(zip)
                when(client.deliver(zip,digest)) {
                    "imported" -> {
                        receipt.writeText(digest)
                        status("已导入，原包在 NAS")
                        zip.delete()
                        false
                    }
                    "waiting" -> {status("NAS 已收，等待前序包"); true}
                    "failed" -> {status("NAS 已收，导入失败，请在控制中心检查"); false}
                    else -> {status("NAS 已收，正在导入"); true}
                }
            } catch (e: Refused) {
                status(e.message ?: "未送达")
                false
            } catch (_: Exception) {
                status("连接中断，已暂存待重试")
                true
            }
        }
    }
}
