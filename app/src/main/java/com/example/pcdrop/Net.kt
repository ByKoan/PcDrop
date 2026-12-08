package com.example.pcdrop

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

data class Pc(val name: String, val os: String, val host: String, val port: Int)
data class RemoteEntry(val name: String, val path: String)
data class RemoteListing(val path: String, val parent: String?, val entries: List<RemoteEntry>)
data class HelloInfo(val name: String, val os: String, val home: String)

class PcSession(val host: String, val port: Int, val pin: String)
class RemoteException(message: String, val code: String = "") : IOException(message)

/** Protocolo: una conexión TCP por petición. Primera línea = JSON; en "put" siguen los bytes del archivo. */
object Net {
    const val BEACON_PORT = 45454
    const val TCP_PORT = 45455

    private fun parse(line: String?): JSONObject {
        if (line == null) throw IOException("El PC cerró la conexión")
        val res = JSONObject(line)
        if (!res.optBoolean("ok")) {
            throw RemoteException(res.optString("error", "Error desconocido"), res.optString("code"))
        }
        return res
    }

    private fun header(s: PcSession, op: String, extra: Map<String, Any>): ByteArray {
        val req = JSONObject().put("op", op).put("pin", s.pin)
        extra.forEach { (k, v) -> req.put(k, v) }
        return (req.toString() + "\n").toByteArray(Charsets.UTF_8)
    }

    private fun call(
        s: PcSession,
        op: String,
        extra: Map<String, Any> = emptyMap(),
        timeoutMs: Int = 5000
    ): JSONObject {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(s.host, s.port), 3000)
            sock.soTimeout = timeoutMs
            sock.getOutputStream().apply { write(header(s, op, extra)); flush() }
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            return parse(reader.readLine())
        }
    }

    fun hello(s: PcSession, timeoutMs: Int = 3000): HelloInfo {
        val r = call(s, "hello", timeoutMs = timeoutMs)
        return HelloInfo(r.optString("name", s.host), r.optString("os"), r.optString("home"))
    }

    fun ls(s: PcSession, path: String): RemoteListing {
        val r = call(s, "ls", mapOf("path" to path))
        val arr = r.getJSONArray("entries")
        val entries = (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            RemoteEntry(o.getString("name"), o.getString("path"))
        }
        val parent = if (r.isNull("parent")) null else r.getString("parent")
        return RemoteListing(r.getString("path"), parent, entries)
    }

    fun mkdir(s: PcSession, parent: String, name: String) {
        call(s, "mkdir", mapOf("parent" to parent, "name" to name))
    }

    /** Envía un archivo. Devuelve el nombre con el que se guardó en el PC. */
    suspend fun put(
        s: PcSession,
        dest: String,
        name: String,
        size: Long,
        input: InputStream,
        onBytes: (Int) -> Unit
    ): String {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(s.host, s.port), 3000)
            sock.soTimeout = 30000
            val out = BufferedOutputStream(sock.getOutputStream(), 128 * 1024)
            out.write(header(s, "put", mapOf("dest" to dest, "name" to name, "size" to size)))
            val buf = ByteArray(128 * 1024)
            var remaining = size
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) throw IOException("El archivo terminó antes de lo esperado")
                out.write(buf, 0, n)
                remaining -= n
                onBytes(n)
            }
            out.flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            return parse(reader.readLine()).optString("saved_as", name)
        }
    }
}
