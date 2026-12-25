package com.netlock.app.data

import android.content.Context
import android.util.Log
import com.netlock.app.model.NetLockPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream

class PolicyRepository internal constructor(
    private val storageDir: File
) {

    private constructor(context: Context) : this(
        context.applicationContext.createDeviceProtectedStorageContext().filesDir
    )

    private val policyFile: File
        get() = File(storageDir, POLICY_FILENAME)

    private val backupFile: File
        get() = File(storageDir, BACKUP_FILENAME)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val lock = Any()
    private val _policyFlow = MutableStateFlow(loadInternal())
    val policyFlow: StateFlow<NetLockPolicy> = _policyFlow.asStateFlow()

    fun getCurrent(): NetLockPolicy = synchronized(lock) { _policyFlow.value }

    fun save(policy: NetLockPolicy) {
        synchronized(lock) {
            saveInternal(policy)
            _policyFlow.value = policy
        }
    }

    fun update(transform: (NetLockPolicy) -> NetLockPolicy): NetLockPolicy {
        return synchronized(lock) {
            val next = transform(_policyFlow.value)
            if (next != _policyFlow.value) {
                saveInternal(next)
                _policyFlow.value = next
            }
            next
        }
    }

    private fun loadInternal(): NetLockPolicy {
        val primary = tryReadPolicy(policyFile)
        if (primary != null) return primary

        val backup = tryReadPolicy(backupFile)
        if (backup != null) {
            runCatching { Log.w(TAG, "Recovered policy from backup file $BACKUP_FILENAME") }
            return backup
        }

        return NetLockPolicy()
    }

    private fun tryReadPolicy(file: File): NetLockPolicy? {
        if (!file.exists()) return null
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return null
            val migrated = migrateLegacyJson(raw)
            if (!migrated.contains("loosen_policy_scope")) {
                json.decodeFromString(NetLockPolicy.serializer(), migrated)
            } else {
                val cleaned = stripRemovedLegacyPendingActions(migrated)
                json.decodeFromJsonElement(NetLockPolicy.serializer(), cleaned)
            }
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed to parse ${file.name}", e) }
            null
        }
    }

    private fun stripRemovedLegacyPendingActions(migrated: String): JsonObject {
        val root = json.parseToJsonElement(migrated).jsonObject
        val pending = root["pendingChanges"] as? JsonArray ?: return root
        val filtered = pending.filterNot { elem ->
            val obj = elem as? JsonObject ?: return@filterNot false
            val action = obj["action"] as? JsonObject ?: return@filterNot false
            action["type"]?.jsonPrimitive?.contentOrNull == "loosen_policy_scope"
        }
        return JsonObject(root.toMutableMap().apply { put("pendingChanges", JsonArray(filtered)) })
    }

    internal fun migrateLegacyJson(raw: String): String {
        return raw
            .replace("\"startMinuteOfDay\":", "\"startMin\":")
            .replace("\"endMinuteOfDay\":", "\"endMin\":")
            .replace("\"updatedAtEpochMs\":", "\"updatedAtMs\":")
            .replace("\"privateDns\":", "\"dns\":")
            .replace("\"allowedInternetPackages\":", "\"allowedPackages\":")
            .replace("\"updatedPrivateDns\":", "\"updatedDns\":")
            .replace("\"createdAtEpochMs\":", "\"createdAtMs\":")
            .replace("\"effectiveAtEpochMs\":", "\"effectiveAtMs\":")
            .replace("\"type\":\"loosen_private_dns\"", "\"type\":\"loosen_dns\"")
            .replace("\"type\": \"loosen_private_dns\"", "\"type\":\"loosen_dns\"")
            .replace("\"type\":\"loosen_allowed_internet_apps\"", "\"type\":\"loosen_allowed_apps\"")
            .replace("\"type\": \"loosen_allowed_internet_apps\"", "\"type\":\"loosen_allowed_apps\"")
    }

    private fun saveInternal(policy: NetLockPolicy) {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        val serialized = json.encodeToString(NetLockPolicy.serializer(), policy).toByteArray(Charsets.UTF_8)
        val target = policyFile
        val tmp = File(storageDir, "$POLICY_FILENAME.tmp")
        writeFileFsynced(tmp, serialized)

        // Snapshot current valid primary to .bak (fsynced) before replacing primary.
        if (target.exists() && target.length() > 0L) {
            val bakTmp = File(storageDir, "$BACKUP_FILENAME.tmp")
            val prevBytes = runCatching { target.readBytes() }.getOrNull()
            if (prevBytes != null && prevBytes.isNotEmpty()) {
                runCatching {
                    writeFileFsynced(bakTmp, prevBytes)
                    if (!bakTmp.renameTo(backupFile)) {
                        bakTmp.copyTo(backupFile, overwrite = true)
                        bakTmp.delete()
                    }
                }.onFailure {
                    runCatching { Log.w(TAG, "Failed to update backup policy file", it) }
                }
            }
        }

        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun writeFileFsynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    companion object {
        private const val TAG = "PolicyRepository"
        private const val POLICY_FILENAME = "netlock_policy.json"
        private const val BACKUP_FILENAME = "netlock_policy.json.bak"

        @Volatile
        private var instance: PolicyRepository? = null

        fun getInstance(context: Context): PolicyRepository {
            return instance ?: synchronized(this) {
                instance ?: PolicyRepository(context).also { instance = it }
            }
        }
    }
}
