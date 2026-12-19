package uz.ochilgram.app.calls

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.github.pytgcalls.ConnectionChangeCallback
import io.github.pytgcalls.NTgCalls
import io.github.pytgcalls.NetworkInfo
import io.github.pytgcalls.SignalingDataCallback
import io.github.pytgcalls.media.AudioDescription
import io.github.pytgcalls.media.MediaDescription
import io.github.pytgcalls.media.MediaSource
import io.github.pytgcalls.media.StreamMode
import io.github.pytgcalls.p2p.RTCServer
import java.util.concurrent.Executors

class NTgCallsEngine(
    private val context: Context,
    private val onSendSignaling: (Int, ByteArray) -> Unit,
    private val onStatusText: (Int, String) -> Unit
) {
    companion object {
        private const val PREFS_NAME = "ochilgram_call_diag"
        private const val KEY_LOG = "last_call_log"

        @Volatile
        var lastLog: String = ""

        fun saveLog(context: Context, text: String) {
            lastLog = text.takeLast(4000)
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LOG, lastLog)
                    .commit()
            }
        }

        fun appendLog(context: Context, msg: String) {
            val cur = loadPersistedLog(context)
            saveLog(context, (if (cur.isBlank()) "" else "$cur\n") + msg)
        }

        fun loadPersistedLog(context: Context): String {
            if (lastLog.isNotBlank()) return lastLog
            return runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_LOG, "")
                    .orEmpty()
            }.getOrDefault("")
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var ntg: NTgCalls? = null
    @Volatile private var activeCallId: Int = 0
    @Volatile private var isStopping: Boolean = false
    private val logBuf = StringBuilder()

    private fun log(msg: String) {
        logBuf.append(msg).append('\n')
        if (logBuf.length > 4000) logBuf.delete(0, logBuf.length - 3000)
        saveLog(context, logBuf.toString())
    }

    private fun ensureInstance(): NTgCalls? {
        ntg?.let { return it }
        return try {
            val inst = NTgCalls()
            inst.setSignalingDataCallback(SignalingDataCallback { chatId, data ->
                if (isStopping) return@SignalingDataCallback
                val cid = if (chatId != 0L) chatId.toInt() else activeCallId
                if (cid != 0 && data != null && data.isNotEmpty()) {
                    onSendSignaling(cid, data)
                }
            })
            inst.setConnectionChangeCallback(ConnectionChangeCallback { chatId, info: NetworkInfo? ->
                val cid = if (chatId != 0L) chatId.toInt() else activeCallId
                val stateStr = runCatching {
                    val f = info?.javaClass?.declaredFields?.firstOrNull { it.type.isEnum && it.type.simpleName == "State" }
                    f?.isAccessible = true
                    f?.get(info)?.toString()
                }.getOrNull() ?: info?.toString().orEmpty()
                log("ConnChange($cid): $stateStr")
                if (stateStr.contains("CONNECTED", ignoreCase = true)) {
                    onStatusText(cid, "Qo‘ng‘iroq ulandi (ovoz oqimi faol)")
                } else if (stateStr.contains("FAILED", ignoreCase = true)) {
                    onStatusText(cid, "Ovozli ulanishda xatolik")
                } else if (stateStr.contains("CLOSED", ignoreCase = true)) {
                    onStatusText(cid, "Qo‘ng‘iroq yakunlandi")
                }
            })
            ntg = inst
            log("NTgCalls initialized OK")
            inst
        } catch (t: Throwable) {
            log("NTgCalls init error: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    fun startP2PCall(
        callId: Int,
        isOutgoing: Boolean,
        encryptionKey: ByteArray,
        servers: Array<*>?,
        protocolObj: Any?,
        allowP2p: Boolean
    ) {
        executor.execute {
            if (activeCallId == callId && activeCallId != 0) return@execute
            isStopping = false
            logBuf.setLength(0)
            val hasMicPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            log("startP2PCall id=$callId out=$isOutgoing keyLen=${encryptionKey.size} srv=${servers?.size ?: 0} allowP2p=$allowP2p micPerm=$hasMicPerm")
            if (!hasMicPerm) {
                log("WARNING: RECORD_AUDIO permission not granted!")
                onStatusText(callId, "Mikrofon ruxsatini bering (Sozlamalar -> Ilovalar)")
                return@execute
            }

            val inst = ensureInstance() ?: run {
                onStatusText(callId, "NTgCalls ishga tushmadi")
                return@execute
            }
            activeCallId = callId
            val cidLong = callId.toLong()
            try {
                inst.createP2PCall(cidLong)
                log("createP2PCall OK")
            } catch (t: Throwable) {
                log("createP2PCall err: ${t.javaClass.simpleName}: ${t.message}")
            }

            try {
                inst.skipExchange(cidLong, encryptionKey, isOutgoing)
                log("skipExchange OK")
            } catch (t: Throwable) {
                log("skipExchange err: ${t.javaClass.simpleName}: ${t.message}")
                onStatusText(callId, "Shifrlash kalitini ulashda xato")
                return@execute
            }

            // Configure exact MediaDescription(microphone, speaker, null, null) using real NTgCalls 2.0.6 classes
            try {
                val sources = MediaSource.values()
                val deviceSrc = sources.firstOrNull { it.name.equals("DEVICE", ignoreCase = true) }
                    ?: sources.firstOrNull { it.name.contains("DEV", ignoreCase = true) }
                    ?: sources.first()
                val modes = StreamMode.values()
                val captureMode = modes.firstOrNull { it.name.equals("CAPTURE", ignoreCase = true) }
                    ?: modes.first()

                val devices = NTgCalls.getMediaDevices()
                val lists = devices.javaClass.declaredFields
                    .filter { java.util.List::class.java.isAssignableFrom(it.type) }
                    .map { f ->
                        f.isAccessible = true
                        f.name to (f.get(devices) as? List<*>)
                    }
                val micObj = lists.firstOrNull { it.first.contains("mic", ignoreCase = true) }?.second?.firstOrNull()
                    ?: lists.getOrNull(0)?.second?.firstOrNull()
                val spkObj = lists.firstOrNull { it.first.contains("spk", ignoreCase = true) || it.first.contains("speak", ignoreCase = true) }?.second?.firstOrNull()
                    ?: lists.getOrNull(1)?.second?.firstOrNull()

                val micMeta = extractDeviceMetadata(micObj)
                val spkMeta = extractDeviceMetadata(spkObj)
                log("sources=${sources.joinToString { it.name }} modes=${modes.joinToString { it.name }}")
                log("picked src=$deviceSrc mode=$captureMode micMeta='$micMeta' spkMeta='$spkMeta'")

                val micDesc = AudioDescription(deviceSrc, micMeta, 48000, 1)
                val spkDesc = if (spkMeta.isNotEmpty()) AudioDescription(deviceSrc, spkMeta, 48000, 1) else null
                try {
                    inst.setStreamSources(cidLong, captureMode, MediaDescription(micDesc, spkDesc, null, null))
                    log("setStreamSources(mic+spk) OK")
                } catch (t: Throwable) {
                    log("setStreamSources(mic+spk) retry mic-only: ${t.message}")
                    inst.setStreamSources(cidLong, captureMode, MediaDescription(micDesc, null, null, null))
                    log("setStreamSources(mic-only) OK")
                }
            } catch (t: Throwable) {
                log("setStreamSources err: ${t.javaClass.simpleName}: ${t.message}")
            }

            // Build exact io.github.pytgcalls.p2p.RTCServer list
            val rtcServers = buildRtcServers(servers)
            val versions = extractLibraryVersions(protocolObj)
            log("rtcServers=${rtcServers.size} versions=$versions p2pAllowed=$allowP2p")

            try {
                // Fixed: 4th parameter is p2pAllowed (NOT inverted !allowP2p)
                inst.connectP2P(cidLong, rtcServers, versions, allowP2p)
                log("connectP2P OK")
                onStatusText(callId, "Qo‘ng‘iroq ulandi (ovoz oqimi faol)")
            } catch (t: Throwable) {
                log("connectP2P err: ${t.javaClass.simpleName}: ${t.message}")
                onStatusText(callId, "Ovozli ulanishda xato: ${t.message}")
            }
        }
    }

    fun onIncomingSignalingData(callId: Int, data: ByteArray) {
        executor.execute {
            if (isStopping || activeCallId == 0) return@execute
            val inst = ntg ?: return@execute
            try {
                inst.sendSignalingData(callId.toLong(), data)
            } catch (t: Throwable) {
                log("sendSignalingData err: ${t.message}")
            }
        }
    }

    fun setMuted(callId: Int, muted: Boolean) {
        executor.execute {
            if (isStopping || activeCallId == 0) return@execute
            val inst = ntg ?: return@execute
            try {
                if (muted) inst.mute(callId.toLong()) else inst.unmute(callId.toLong())
            } catch (t: Throwable) {
                log("mute/unmute err: ${t.message}")
            }
        }
    }

    fun stopCall(callId: Int) {
        executor.execute {
            val target = if (callId != 0) callId else activeCallId
            if (target == 0 || activeCallId == 0) return@execute
            isStopping = true
            val inst = ntg
            if (inst != null) {
                try {
                    inst.stop(target.toLong())
                    log("stop($target) OK")
                } catch (t: Throwable) {
                    log("stop err: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            if (activeCallId == target) activeCallId = 0
        }
    }

    private fun extractDeviceMetadata(obj: Any?): String {
        if (obj == null) return ""
        val fields = obj.javaClass.declaredFields.filter { it.type == String::class.java }
        for (f in fields) {
            if (f.name.contains("meta", ignoreCase = true)) {
                f.isAccessible = true
                return (f.get(obj) as? String).orEmpty()
            }
        }
        val firstStr = fields.lastOrNull()
        if (firstStr != null) {
            firstStr.isAccessible = true
            return (firstStr.get(obj) as? String).orEmpty()
        }
        return ""
    }

    private fun readField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            } catch (_: Throwable) {
                c = c.superclass
            }
        }
        return null
    }

    private fun extractLibraryVersions(protocolObj: Any?): List<String> {
        val raw = readField(protocolObj, "libraryVersions")
        val list = when (raw) {
            is Array<*> -> raw.filterIsInstance<String>()
            is List<*> -> raw.filterIsInstance<String>()
            else -> emptyList()
        }
        if (list.isNotEmpty()) return list
        return try {
            val p = NTgCalls.getProtocol()
            val listField = p.javaClass.declaredFields.firstOrNull { java.util.List::class.java.isAssignableFrom(it.type) }
            if (listField != null) {
                listField.isAccessible = true
                (listField.get(p) as? List<*>)?.filterIsInstance<String>().orEmpty().ifEmpty { listOf("8.0.0", "10.0.0") }
            } else {
                listOf("8.0.0", "10.0.0")
            }
        } catch (_: Throwable) {
            listOf("8.0.0", "10.0.0")
        }
    }

    private fun buildRtcServers(servers: Array<*>?): List<RTCServer> {
        if (servers.isNullOrEmpty()) return emptyList()
        val out = mutableListOf<RTCServer>()
        for (srv in servers) {
            if (srv == null) continue
            val id = (readField(srv, "id") as? Long) ?: 0L
            val ip = (readField(srv, "ipAddress") as? String).orEmpty()
            val ipv6 = (readField(srv, "ipv6Address") as? String).orEmpty()
            val port = (readField(srv, "port") as? Int) ?: 0
            val typeObj = readField(srv, "type")
            val typeName = typeObj?.javaClass?.simpleName.orEmpty()
            val isReflector = typeName.contains("TelegramReflector", ignoreCase = true)
            val peerTag = (readField(typeObj, "peerTag") as? ByteArray)
            val isTcp = (readField(typeObj, "isTcp") as? Boolean) ?: false
            val username = (readField(typeObj, "username") as? String).orEmpty()
            val password = (readField(typeObj, "password") as? String).orEmpty()
            val supportsTurn = (readField(typeObj, "supportsTurn") as? Boolean) ?: false
            val supportsStun = (readField(typeObj, "supportsStun") as? Boolean) ?: false

            val rtc = if (isReflector) {
                RTCServer(id, ip, ipv6, port, "", "", true, false, isTcp, peerTag ?: ByteArray(0))
            } else {
                RTCServer(id, ip, ipv6, port, username, password, supportsTurn, supportsStun, isTcp, ByteArray(0))
            }
            out.add(rtc)
        }
        return out
    }
}
