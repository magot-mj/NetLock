package com.netlock.app.data

import android.content.Context
import android.util.Log
import com.netlock.app.model.NetLockPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File

class PolicyRepository private constructor(context: Context) {

    private val storageContext: Context =
        context.applicationContext.createDeviceProtectedStorageContext()

    private val policyFile: File
        get() = File(storageContext.filesDir, POLICY_FILENAME)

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
        val file = policyFile
        if (!file.exists()) return NetLockPolicy()
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) NetLockPolicy()
            else json.decodeFromString(NetLockPolicy.serializer(), migrateLegacyJson(raw))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse persisted policy, falling back to defaults", e)
            NetLockPolicy()
        }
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
        val dir = storageContext.filesDir
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val target = policyFile
        val tmp = File(dir, "$POLICY_FILENAME.tmp")
        val serialized = json.encodeToString(NetLockPolicy.serializer(), policy)
        tmp.writeText(serialized, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private const val TAG = "PolicyRepository"
        private const val POLICY_FILENAME = "netlock_policy.json"

        @Volatile
        private var instance: PolicyRepository? = null

        fun getInstance(context: Context): PolicyRepository {
            return instance ?: synchronized(this) {
                instance ?: PolicyRepository(context).also { instance = it }
            }
        }
    }
}
