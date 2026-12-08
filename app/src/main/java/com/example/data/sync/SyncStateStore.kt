package com.example.data.sync

import android.content.Context
import android.content.SharedPreferences

enum class SyncEntityType(val keyPrefix: String) {
    PRODUCT("products"),
    VARIANT("variants"),
    MOVEMENT("movements"),
    DESTINATION("destinations")
}

/**
 * Persists lightweight sync ownership & pending state per collection and workspace scope
 * so sync merges can distinguish:
 * 1) Records previously synced with Firestore (safe to prune if deleted on server by another user)
 * 2) Records created/modified locally that have NOT yet been confirmed uploaded (NEVER prune locally)
 * 3) Records deleted locally whose cloud deletion is still pending retry
 */
class SyncStateStore(context: Context?) {

    private val prefs: SharedPreferences? = context?.applicationContext
        ?.getSharedPreferences("mushaf_sync_state", Context.MODE_PRIVATE)

    private val lock = Any()
    private val inMemorySets = mutableMapOf<String, MutableSet<Long>>()
    private var currentScope: String = "default"

    fun setScope(scope: String) {
        val sanitized = scope.trim().ifBlank { "default" }
        synchronized(lock) {
            if (sanitized != "default" && prefs != null && !prefs.getBoolean("migrated_default_scope", false)) {
                val editor = prefs.edit()
                for (type in SyncEntityType.entries) {
                    val legacyKeys = listOf(
                        "known_${type.keyPrefix}" to "${sanitized}_known_${type.keyPrefix}",
                        "pending_push_${type.keyPrefix}" to "${sanitized}_pending_push_${type.keyPrefix}",
                        "pending_delete_${type.keyPrefix}" to "${sanitized}_pending_delete_${type.keyPrefix}"
                    )
                    for ((legacyKey, targetKey) in legacyKeys) {
                        val legacySet = loadSetLocked(legacyKey)
                        if (legacySet.isNotEmpty()) {
                            val targetSet = loadSetLocked(targetKey)
                            if (targetSet.addAll(legacySet)) {
                                editor.putStringSet(targetKey, targetSet.map { it.toString() }.toSet())
                            }
                            inMemorySets[legacyKey]?.clear()
                            editor.remove(legacyKey)
                        }
                    }
                }
                editor.putBoolean("migrated_default_scope", true).apply()
            }
            currentScope = sanitized
        }
    }

    fun getScope(): String = synchronized(lock) { currentScope }

    private fun scopedPrefix(): String = if (currentScope == "default") "" else "${currentScope}_"

    private fun loadSetLocked(key: String): MutableSet<Long> {
        val current = inMemorySets[key]
        if (current != null) return current

        val loaded = mutableSetOf<Long>()
        val raw = prefs?.getStringSet(key, emptySet()) ?: emptySet()
        for (item in raw) {
            item.toLongOrNull()?.let { loaded.add(it) }
        }
        inMemorySets[key] = loaded
        return loaded
    }

    private fun saveSetLocked(key: String, set: Set<Long>) {
        prefs?.edit()?.putStringSet(key, set.map { it.toString() }.toSet())?.apply()
    }

    private fun knownKey(type: SyncEntityType) = "${scopedPrefix()}known_${type.keyPrefix}"
    private fun pendingPushKey(type: SyncEntityType) = "${scopedPrefix()}pending_push_${type.keyPrefix}"
    private fun pendingDeleteKey(type: SyncEntityType) = "${scopedPrefix()}pending_delete_${type.keyPrefix}"

    fun markPendingPush(type: SyncEntityType, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            val pKey = pendingPushKey(type)
            val pushSet = loadSetLocked(pKey)
            if (pushSet.add(id)) {
                saveSetLocked(pKey, pushSet)
            }
            val dKey = pendingDeleteKey(type)
            val delSet = loadSetLocked(dKey)
            if (delSet.remove(id)) {
                saveSetLocked(dKey, delSet)
            }
        }
    }

    fun markPushSucceeded(type: SyncEntityType, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            val pKey = pendingPushKey(type)
            val pushSet = loadSetLocked(pKey)
            if (pushSet.remove(id)) {
                saveSetLocked(pKey, pushSet)
            }
            val kKey = knownKey(type)
            val knownSet = loadSetLocked(kKey)
            if (knownSet.add(id)) {
                saveSetLocked(kKey, knownSet)
            }
        }
    }

    fun markKnownCloud(type: SyncEntityType, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            val kKey = knownKey(type)
            val knownSet = loadSetLocked(kKey)
            if (knownSet.add(id)) {
                saveSetLocked(kKey, knownSet)
            }
        }
    }

    fun markRemovedFromCloud(type: SyncEntityType, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            val kKey = knownKey(type)
            val knownSet = loadSetLocked(kKey)
            if (knownSet.remove(id)) {
                saveSetLocked(kKey, knownSet)
            }
            val pKey = pendingPushKey(type)
            val pushSet = loadSetLocked(pKey)
            if (pushSet.remove(id)) {
                saveSetLocked(pKey, pushSet)
            }
        }
    }

    fun markPendingDelete(type: SyncEntityType, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            val pKey = pendingPushKey(type)
            val pushSet = loadSetLocked(pKey)
            if (pushSet.remove(id)) {
                saveSetLocked(pKey, pushSet)
            }
            val kKey = knownKey(type)
            val knownSet = loadSetLocked(kKey)
            if (knownSet.remove(id)) {
                saveSetLocked(kKey, knownSet)
            }
            val dKey = pendingDeleteKey(type)
            val delSet = loadSetLocked(dKey)
            if (delSet.add(id)) {
                saveSetLocked(dKey, delSet)
            }
        }
    }

    fun markDeleteSucceeded(type: SyncEntityType, id: Long) {
        if (id <= 0L) return
        synchronized(lock) {
            val dKey = pendingDeleteKey(type)
            val delSet = loadSetLocked(dKey)
            if (delSet.remove(id)) {
                saveSetLocked(dKey, delSet)
            }
            val kKey = knownKey(type)
            val knownSet = loadSetLocked(kKey)
            if (knownSet.remove(id)) {
                saveSetLocked(kKey, knownSet)
            }
        }
    }

    fun isKnownCloud(type: SyncEntityType, id: Long): Boolean = synchronized(lock) {
        loadSetLocked(knownKey(type)).contains(id)
    }

    fun isPendingPush(type: SyncEntityType, id: Long): Boolean = synchronized(lock) {
        loadSetLocked(pendingPushKey(type)).contains(id)
    }

    fun isPendingDelete(type: SyncEntityType, id: Long): Boolean = synchronized(lock) {
        loadSetLocked(pendingDeleteKey(type)).contains(id)
    }

    fun getPendingPushIds(type: SyncEntityType): Set<Long> = synchronized(lock) {
        loadSetLocked(pendingPushKey(type)).toSet()
    }

    fun getPendingDeleteIds(type: SyncEntityType): Set<Long> = synchronized(lock) {
        loadSetLocked(pendingDeleteKey(type)).toSet()
    }

    fun clearAll() {
        synchronized(lock) {
            val editor = prefs?.edit()
            for (type in SyncEntityType.entries) {
                val keys = listOf(knownKey(type), pendingPushKey(type), pendingDeleteKey(type))
                for (k in keys) {
                    inMemorySets[k]?.clear()
                    editor?.remove(k)
                }
            }
            editor?.apply()
        }
    }
}
