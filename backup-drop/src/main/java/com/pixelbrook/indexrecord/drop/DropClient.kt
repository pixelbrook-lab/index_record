package com.pixelbrook.indexrecord.drop

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

internal const val MAX_BYTES = 512L * 1024 * 1024
internal class Refused(message: String) : IOException(message)
internal class Pairing private constructor(val origin: String, private val token: String) {
    val scope = digestBytes((origin + "|" + token).toByteArray()).take(32)

    fun connect(path: String): HttpURLConnection {
        require(path in listOf("self","zip") || Regex("receipts/[0-9a-f]{64}").matches(path))
        return (URI("$origin/api/v1/drop/$path").toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 90000
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer $token")
        }
    }

    companion object {
        fun parse(text: String): Pairing {
            require(text.length <= 2048)
            val json = JsonParser.parseString(text).asJsonObject
            val url = URI(json.get("url").asString.trim().trimEnd('/'))
            val host = requireNotNull(url.host)
            require(url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null &&
                url.rawPath.isEmpty() && url.port in -1..65535 && url.port != 0 && !url.rawAuthority.endsWith(":"))
            val octets = host.split('.').mapNotNull { it.toIntOrNull() }
            val local = octets.size == 4 && octets.all { it in 0..255 } && octets.joinToString(".")==host &&
                (octets[0] in listOf(10,127) || (octets[0]==192 && octets[1]==168) ||
                    (octets[0]==172 && octets[1] in 16..31))
            require(url.scheme == "https" || (url.scheme == "http" && local))
            val token = json.get("token").asString
            require(Regex("ird_[a-zA-Z0-9_-]{43}").matches(token))
            return Pairing(url.toASCIIString(),token)
        }
    }
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
private fun digestBytes(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

internal fun archiveDigest(file: File): String {
    if (file.length() !in 1..MAX_BYTES) throw Refused("备份必须为非空 ZIP，最大 512 MiB")
    try {
        ZipFile(file).use { z ->
            val manifest = z.getEntry("manifest.json") ?: throw Refused("缺少小茵备份清单")
            if (manifest.size !in 1..2097152 || (z.getEntry("records.jsonl")==null && z.getEntry("snapshots.jsonl")==null)) {
                throw Refused("请选择数据库备份，不支持 Markdown 导出包")
            }
            val doc = z.getInputStream(manifest).bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
            if (doc.get("format")?.asString!="index_record_backup" || doc.get("version")?.asInt!=1)
                throw Refused("只接受小茵 v1 备份")
        }
    } catch (e: Refused) {
        throw e
    } catch (_: Exception) {
        throw Refused("文件未完整写入或格式不符，请重新导出")
    }
    val sha = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buf = ByteArray(128 * 1024)
        while (true) {
            val size = input.read(buf)
            if (size < 0) break
            sha.update(buf,0,size)
        }
    }
    return sha.digest().hex()
}

internal class DropClient(private val pairing: Pairing) {
    private fun request(path: String, upload: File? = null, sha: String? = null): JsonObject? {
        val conn = pairing.connect(path)
        try {
            if (upload != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(upload.length())
                conn.setRequestProperty("Content-Type", "application/zip")
                conn.setRequestProperty("X-Archive-SHA256", requireNotNull(sha))
                conn.outputStream.use { out -> upload.inputStream().use { it.copyTo(out,128 * 1024) } }
            }
            when (val code = conn.responseCode) {
                in 200..299 -> return conn.inputStream.bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
                404 -> if (path.startsWith("receipts/")) return null else throw Refused("请检查 NAS 地址和版本")
                401,403 -> throw Refused("凭据失效，请检查配对信息")
                408,429,in 500..599 -> throw IOException("服务暂不可用")
                413 -> throw Refused("超过上传限制，请检查文件和反向代理")
                in 300..399 -> throw Refused("不跟随重定向，请填写最终地址")
                else -> throw Refused("接收端拒绝了备份（HTTP $code）")
            }
        } finally {
            conn.disconnect()
        }
    }

    fun verify() {
        val info = requireNotNull(request("self"))
        require(info.get("service").asString=="index-record-drop" && info.get("protocol").asInt==1)
    }

    fun deliver(file: File, digest: String): String {
        val receipt = request("receipts/$digest") ?: requireNotNull(request("zip",file,digest))
        if (receipt.get("sha")?.asString!=digest || receipt.get("size")?.asLong!=file.length())
            throw Refused("回执校验失败，已保留手机副本")
        return when(val state=receipt.get("state")?.asString) {
            "queued","processing","waiting","imported","failed" -> state
            else -> throw Refused("无法确认导入结果")
        }
    }
}
