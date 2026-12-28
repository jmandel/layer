package dev.mandel.layer.helm

import java.io.File
import java.security.MessageDigest
import org.json.JSONArray

internal class Bindings(private val root: File) {
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun file(pin: Binding): File =
        File(root, pin.sha256).also {
            check(it.isFile && it.length() == pin.size && digest(it.readBytes()) == pin.sha256) {
                "Missing or damaged binding: ${pin.name}"
            }
        }

    fun snapshot(items: JSONArray, chat: Chat, chats: Chats, skills: Skills): JSONArray {
        require(items.length() <= 8)
        var total = 0L
        root.mkdirs()
        return JSONArray().apply {
            repeat(items.length()) { index ->
                val item = items.getJSONObject(index)
                require(item.length() == 1)
                val (pin, bytes) =
                    if (item.has("skill")) {
                        val d = requireNotNull(skills.detail(item.text("skill")))
                        require(skills.conflicts().none { it.name == d.name })
                        val data = d.text.toByteArray()
                        Binding("skill", d.name, d.name, d.revision, digest(data), "text/markdown", data.size.toLong()) to data
                    } else {
                        val id = item.text("file")
                        val a = chat.path.flatMap { it.ownerFiles }.first { it.id == id }
                        val source = chats.attachment(id)
                        require(source.length() == a.size && a.size + total <= 16L shl 20)
                        val data = source.readBytes()
                        Binding("file", id, a.name, null, digest(data), a.mime, a.size) to data
                    }
                total += pin.size
                require(total <= 16L shl 20)
                val temp = File.createTempFile("pin", null, root)
                try {
                    temp.writeBytes(bytes)
                    check(temp.renameTo(File(root, pin.sha256)))
                    file(pin)
                } finally {
                    temp.delete()
                }
                put(pin.json())
            }
        }
    }

    fun sweep(live: List<Binding>) {
        val names = live.map { it.sha256 }.toSet()
        root.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
    }
}

internal fun Binding.attachment() = Attached(sha256, name, mime, size)
