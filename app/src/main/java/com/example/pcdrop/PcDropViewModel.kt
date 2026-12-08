package com.example.pcdrop

import android.app.Application
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

enum class Screen { WAITING, FOLDER, TRANSFER }
enum class ItemState { QUEUED, SENDING, DONE, ERROR, CANCELED }

data class TransferItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val size: Long,                 // -1 = desconocido hasta que se prepara el envío
    val state: ItemState = ItemState.QUEUED,
    val sent: Long = 0,
    val destPath: String = "",
    val savedAs: String? = null,
    val error: String? = null
)

data class UiState(
    val screen: Screen = Screen.WAITING,
    val pcs: List<Pc> = emptyList(),
    val connecting: Boolean = false,
    val connected: Pc? = null,
    val linkOk: Boolean = true,
    val home: String = "",
    val listing: RemoteListing? = null,
    val listingLoading: Boolean = false,
    val destination: String? = null,
    val folderFromTransfer: Boolean = false,
    val items: List<TransferItem> = emptyList(),
    val speedBps: Long = 0,
    val error: String? = null
)

class PcDropViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val prefs = app.getSharedPreferences("pcdrop", Context.MODE_PRIVATE)
    private val lock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val counter = AtomicLong(0)
    private val lastAuto = mutableMapOf<String, Long>()
    private var session: PcSession? = null
    private var sessionJob: Job? = null
    private var currentSend: Job? = null
    private var nextId = 1L
    @Volatile private var autoEnabled = true

    init {
        startDiscovery()
    }

    private fun startDiscovery() = viewModelScope.launch(Dispatchers.IO) {
        val wifi = getApplication<Application>().applicationContext
            .getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mlock = wifi.createMulticastLock("pcdrop").apply {
            setReferenceCounted(false)
            acquire()
        }
        val seen = mutableMapOf<String, Pair<Pc, Long>>()
        try {
            while (isActive) {
                try {
                    DatagramSocket(null).use { sock ->
                        sock.reuseAddress = true
                        sock.bind(InetSocketAddress(Net.BEACON_PORT))
                        sock.soTimeout = 1000
                        val buf = ByteArray(2048)
                        while (isActive) {
                            val p = DatagramPacket(buf, buf.size)
                            try {
                                sock.receive(p)
                                val j = JSONObject(String(p.data, 0, p.length, Charsets.UTF_8))
                                if (j.optString("app") == "pcdrop") {
                                    val host = p.address.hostAddress ?: continue
                                    val pc = Pc(
                                        j.optString("name", host), j.optString("os"),
                                        host, j.optInt("port", Net.TCP_PORT)
                                    )
                                    seen["$host:${pc.port}"] = pc to SystemClock.elapsedRealtime()
                                }
                            } catch (_: SocketTimeoutException) {
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                            val now = SystemClock.elapsedRealtime()
                            seen.entries.removeAll { now - it.value.second > 4000 }
                            val list = seen.values.map { it.first }.sortedBy { it.name }
                            _state.update { if (it.pcs != list) it.copy(pcs = list) else it }
                            maybeAutoConnect(list)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(2000) // p. ej. sin WiFi todavía
                }
            }
        } finally {
            mlock.release()
        }
    }

    private fun maybeAutoConnect(pcs: List<Pc>) {
        val st = _state.value
        if (!autoEnabled || st.connecting || st.connected != null) return
        val now = SystemClock.elapsedRealtime()
        for (pc in pcs) {
            val pin = prefs.getString("pin_${pc.name}", null) ?: continue
            if (now - (lastAuto[pc.name] ?: 0L) < 5000) continue
            lastAuto[pc.name] = now
            connect(pc, pin, auto = true)
            return
        }
    }

    fun connect(pc: Pc, pin: String, auto: Boolean = false) {
        synchronized(lock) {
            val st = _state.value
            if (st.connecting || st.connected != null) return
            _state.update { it.copy(connecting = true, error = null) }
        }
        if (!auto) autoEnabled = true
        viewModelScope.launch(Dispatchers.IO) {
            val s = PcSession(pc.host, pc.port, pin)
            try {
                val info = Net.hello(s)
                prefs.edit().putString("pin_${info.name}", pin).apply()
                session = s
                _state.update {
                    it.copy(
                        connecting = false,
                        connected = Pc(info.name, info.os, pc.host, pc.port),
                        linkOk = true, home = info.home,
                        screen = Screen.FOLDER, folderFromTransfer = false,
                        destination = null, items = emptyList(), listing = null
                    )
                }
                startSession(s)
                browse(info.home)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is RemoteException && e.code == "bad_pin") {
                    prefs.edit().remove("pin_${pc.name}").apply()
                }
                val show = !auto || e is RemoteException
                _state.update { it.copy(connecting = false, error = if (show) friendly(e) else null) }
            }
        }
    }

    fun disconnect(reason: String? = null, manual: Boolean = false) {
        if (manual) autoEnabled = false
        sessionJob?.cancel()
        sessionJob = null
        currentSend = null
        session = null
        _state.update { UiState(pcs = it.pcs, error = reason) }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun friendly(e: Throwable): String = when (e) {
        is RemoteException -> e.message ?: "Error del PC"
        is ConnectException, is SocketTimeoutException ->
            "No se pudo conectar con el PC. ¿Está receiver.py en marcha y el firewall lo permite?"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun startSession(s: PcSession) {
        sessionJob?.cancel()
        counter.set(0)
        sessionJob = viewModelScope.launch(Dispatchers.IO) {
            launch { heartbeat(s) }
            launch { worker(s) }
            launch { ticker() }
            wake.trySend(Unit)
        }
    }

    private suspend fun heartbeat(s: PcSession) {
        var fails = 0
        while (true) {
            delay(2000)
            try {
                Net.hello(s, 2500)
                fails = 0
                _state.update { if (!it.linkOk) it.copy(linkOk = true) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fails++
                _state.update { if (it.linkOk) it.copy(linkOk = false) else it }
                if (fails >= 3) {
                    disconnect("Se perdió la conexión con el PC")
                    return
                }
            }
        }
    }

    private suspend fun ticker() {
        var last = counter.get()
        var speed = 0.0
        while (true) {
            delay(500)
            val now = counter.get()
            speed = speed * 0.6 + (now - last) * 2.0 * 0.4
            last = now
            val v = if (speed < 1) 0L else speed.toLong()
            _state.update { if (it.speedBps != v) it.copy(speedBps = v) else it }
        }
    }

    fun browse(path: String) {
        val s = session ?: return
        _state.update { it.copy(listingLoading = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val l = Net.ls(s, path)
                _state.update { it.copy(listing = l, listingLoading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(listingLoading = false, error = friendly(e)) }
            }
        }
    }

    fun createFolder(name: String) {
        val s = session ?: return
        val parent = _state.value.listing?.path ?: return
        if (name.isBlank() || parent.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                Net.mkdir(s, parent, name.trim())
                browse(parent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = friendly(e)) }
            }
        }
    }

    fun useCurrentFolder() {
        val l = _state.value.listing ?: return
        if (l.path.isEmpty()) return
        _state.update { it.copy(destination = l.path, screen = Screen.TRANSFER, folderFromTransfer = false) }
        wake.trySend(Unit)
    }

    fun openFolderPicker() {
        val st = _state.value
        _state.update { it.copy(screen = Screen.FOLDER, folderFromTransfer = true) }
        browse(st.destination ?: st.home)
    }

    fun cancelFolderPicker() = _state.update { it.copy(screen = Screen.TRANSFER, folderFromTransfer = false) }

    fun addFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val cr = getApplication<Application>().contentResolver
        val added = uris.map { uri ->
            var name = uri.lastPathSegment ?: "archivo"
            var size = -1L
            runCatching {
                cr.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
                }
            }
            TransferItem(id = nextId++, uri = uri, name = name, size = size)
        }
        _state.update { it.copy(items = it.items + added) }
        wake.trySend(Unit)
    }

    private fun updateItem(id: Long, f: (TransferItem) -> TransferItem) {
        _state.update { st -> st.copy(items = st.items.map { if (it.id == id) f(it) else it }) }
    }

    fun cancelItem(id: Long) {
        val item = _state.value.items.firstOrNull { it.id == id } ?: return
        when (item.state) {
            ItemState.QUEUED -> updateItem(id) { it.copy(state = ItemState.CANCELED) }
            ItemState.SENDING -> currentSend?.cancel()
            else -> Unit
        }
    }

    fun cancelAll() {
        _state.update { st ->
            st.copy(items = st.items.map {
                if (it.state == ItemState.QUEUED) it.copy(state = ItemState.CANCELED) else it
            })
        }
        currentSend?.cancel()
    }

    fun retry(id: Long) {
        updateItem(id) { it.copy(state = ItemState.QUEUED, sent = 0, error = null) }
        wake.trySend(Unit)
    }

    fun clearFinished() {
        _state.update { st ->
            st.copy(items = st.items.filter {
                it.state == ItemState.QUEUED || it.state == ItemState.SENDING
            })
        }
    }

    private suspend fun worker(s: PcSession) {
        for (signal in wake) {
            while (true) {
                val next = _state.value.items.firstOrNull { it.state == ItemState.QUEUED } ?: break
                coroutineScope {
                    val job = launch { sendOne(s, next) }
                    currentSend = job
                    job.join()
                }
            }
        }
    }

    private suspend fun sendOne(s: PcSession, item: TransferItem) {
        // La carpeta se lee AQUÍ, al empezar cada archivo: si el usuario la cambia, los siguientes la usan.
        val dest = _state.value.destination
        if (dest == null) {
            updateItem(item.id) { it.copy(state = ItemState.ERROR, error = "Sin carpeta de destino") }
            return
        }
        val app = getApplication<Application>()
        updateItem(item.id) {
            it.copy(state = ItemState.SENDING, sent = 0, destPath = dest, error = null)
        }
        var tmp: File? = null
        try {
            var size = item.size
            val input: InputStream
            if (size < 0) {
                val t = File.createTempFile("pcdrop", ".tmp", app.cacheDir)
                tmp = t
                (app.contentResolver.openInputStream(item.uri)
                    ?: throw IOException("No se puede abrir el archivo")).use { i ->
                    t.outputStream().use { o -> i.copyTo(o) }
                }
                size = t.length()
                updateItem(item.id) { it.copy(size = size) }
                input = t.inputStream()
            } else {
                input = app.contentResolver.openInputStream(item.uri)
                    ?: throw IOException("No se puede abrir el archivo")
            }
            var sent = 0L
            var lastUi = 0L
            val total = size
            val saved = input.use {
                Net.put(s, dest, item.name, total, it) { n ->
                    counter.addAndGet(n.toLong())
                    sent += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUi >= 100) {
                        lastUi = now
                        val snapshot = sent
                        updateItem(item.id) { cur -> cur.copy(sent = snapshot) }
                    }
                }
            }
            updateItem(item.id) { it.copy(state = ItemState.DONE, sent = total, savedAs = saved) }
        } catch (e: CancellationException) {
            updateItem(item.id) { it.copy(state = ItemState.CANCELED) }
            throw e
        } catch (e: Exception) {
            updateItem(item.id) { it.copy(state = ItemState.ERROR, error = friendly(e)) }
        } finally {
            tmp?.delete()
        }
    }
}
