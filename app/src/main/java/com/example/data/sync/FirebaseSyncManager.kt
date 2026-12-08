package com.example.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.R
import com.example.data.db.AppDatabase
import com.example.data.entity.DestinationEntity
import com.example.data.entity.ProductEntity
import com.example.data.entity.ProductVariantEntity
import com.example.data.entity.StockMovementEntity
import com.example.data.model.UserProfile
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class CloudSyncDiagnostic {
    object Idle : CloudSyncDiagnostic()
    object Checking : CloudSyncDiagnostic()
    object Connected : CloudSyncDiagnostic()
    data class DatabaseNotFound(val message: String, val technicalDetail: String) : CloudSyncDiagnostic()
    data class PermissionDenied(val message: String, val technicalDetail: String) : CloudSyncDiagnostic()
    data class NetworkError(val message: String, val technicalDetail: String) : CloudSyncDiagnostic()
    data class GeneralError(val message: String, val technicalDetail: String) : CloudSyncDiagnostic()
}

data class WarehouseInfo(
    val warehouseId: String,
    val name: String,
    val ownerId: String,
    val joinCode: String,
    val memberUids: List<String>
) {
    val shareCode: String get() = "$warehouseId:$joinCode"
}

data class FirestoreDiagnosticReport(
    val timestamp: Long = System.currentTimeMillis(),
    val isConnected: Boolean,
    val connectionEngine: String,
    val latencyMs: Long,
    val authenticatedUserId: String?,
    val isAuthAnonymous: Boolean,
    val readPermissionGranted: Boolean,
    val readErrorMessage: String? = null,
    val readSampleCount: Int = 0,
    val writePermissionGranted: Boolean,
    val writeErrorMessage: String? = null,
    val writeVerifiedWithCleanup: Boolean = false,
    val listenersCount: Int,
    val activeListeners: Map<String, Boolean>,
    val allListenersHealthy: Boolean,
    val diagnosticSummaryArabic: String,
    val logMessages: List<String>
)

internal data class RemoteProductRecord(
    val entity: ProductEntity,
    val updatedAt: Long
)

internal data class RemoteVariantRecord(
    val entity: ProductVariantEntity,
    val updatedAt: Long
)

internal data class RemoteMovementRecord(
    val entity: StockMovementEntity,
    val updatedAt: Long
)

internal data class RemoteDestinationRecord(
    val entity: DestinationEntity,
    val updatedAt: Long
)

class FirebaseSyncManager(
    private val database: AppDatabase,
    private val context: Context? = com.example.StockApplication.appContext,
    private val databaseId: String = context?.applicationContext?.getString(R.string.firestore_database_id) ?: "",
    private val injectedFirestore: FirebaseFirestore? = null,
    private val injectedAuth: FirebaseAuth? = null
) {

    @Volatile
    var isClearingInProgress = false

    internal val syncStore = SyncStateStore(context)
    private val syncMutex = Mutex()
    private val warehouseMutex = Mutex()
    private val listenerInitMutex = Mutex()
    private val memberBackfillMutex = Mutex()

    private val syncPrefs: SharedPreferences? = context?.applicationContext
        ?.getSharedPreferences("mushaf_warehouse_prefs", Context.MODE_PRIVATE)

    init {
        UniqueIdGenerator.init(context)
    }

    private val firestore: FirebaseFirestore
        get() {
            injectedFirestore?.let { return it }
            com.example.StockApplication.initializeFirebase(com.example.StockApplication.appContext)
            val resolvedDbId = databaseId.ifBlank {
                com.example.StockApplication.appContext?.getString(R.string.firestore_database_id) ?: ""
            }
            check(resolvedDbId.isNotBlank()) {
                "firestore_database_id is missing; pass Context or databaseId."
            }
            return FirebaseFirestore.getInstance(resolvedDbId)
        }

    private val auth: FirebaseAuth
        get() {
            injectedAuth?.let { return it }
            com.example.StockApplication.initializeFirebase(com.example.StockApplication.appContext)
            return Firebase.auth
        }

    private fun currentUidOrNull(): String? = auth.currentUser?.uid?.takeIf { it.isNotBlank() }

    private fun requireUserId(): String {
        return currentUidOrNull()
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
    }

    private fun sanitizeId(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(110).ifBlank { "default_wh" }
    }

    private fun defaultWarehouseIdFor(uid: String): String = "wh_${sanitizeId(uid)}"

    private fun generateJoinCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rng = SecureRandom()
        return buildString {
            append("MS")
            repeat(6) { append(chars[rng.nextInt(chars.length)]) }
        }
    }

    private fun userDoc(uid: String): DocumentReference = firestore.collection("users").document(uid)
    private fun warehouseDoc(warehouseId: String): DocumentReference = firestore.collection("warehouses").document(warehouseId)
    private fun warehouseMemberDoc(warehouseId: String, uid: String): DocumentReference =
        warehouseDoc(warehouseId).collection("members").document(uid)

    private fun productsCol(warehouseId: String): CollectionReference = warehouseDoc(warehouseId).collection("products")
    private fun variantsCol(warehouseId: String): CollectionReference = warehouseDoc(warehouseId).collection("variants")
    private fun movementsCol(warehouseId: String): CollectionReference = warehouseDoc(warehouseId).collection("movements")
    private fun destinationsCol(warehouseId: String): CollectionReference = warehouseDoc(warehouseId).collection("destinations")
    private fun healthProbesCol(warehouseId: String): CollectionReference = warehouseDoc(warehouseId).collection("health_probes")

    private fun productsQuery(warehouseId: String, uid: String): Query =
        productsCol(warehouseId).whereArrayContains("memberUids", uid)

    private fun variantsQuery(warehouseId: String, uid: String): Query =
        variantsCol(warehouseId).whereArrayContains("memberUids", uid)

    private fun movementsQuery(warehouseId: String, uid: String): Query =
        movementsCol(warehouseId).whereArrayContains("memberUids", uid)

    private fun destinationsQuery(warehouseId: String, uid: String): Query =
        destinationsCol(warehouseId).whereArrayContains("memberUids", uid)

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            Log.e("FirebaseSync", "Unhandled sync error caught safely", throwable)
        }
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + coroutineExceptionHandler)

    private val listenerLock = Any()
    private val collectionListeners = mutableListOf<ListenerRegistration>()
    private var userProfileListener: ListenerRegistration? = null
    private var warehouseDocListener: ListenerRegistration? = null
    @Volatile
    private var listenerGeneration: Long = 0L
    @Volatile
    private var listeningUid: String? = null
    @Volatile
    private var listeningWarehouseId: String? = null
    @Volatile
    private var resolvedUid: String? = null
    @Volatile
    private var resolvedWarehouseId: String? = null
    @Volatile
    private var resolvedFromServer: Boolean = false

    private val _activeWarehouseInfo = MutableStateFlow<WarehouseInfo?>(null)
    val activeWarehouseInfo: StateFlow<WarehouseInfo?> = _activeWarehouseInfo.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _lastSyncTimestamp = MutableStateFlow<Long?>(null)
    val lastSyncTimestamp: StateFlow<Long?> = _lastSyncTimestamp.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    private val _syncDiagnostic = MutableStateFlow<CloudSyncDiagnostic>(CloudSyncDiagnostic.Idle)
    val syncDiagnostic: StateFlow<CloudSyncDiagnostic> = _syncDiagnostic.asStateFlow()

    private val _activeListenersMap = MutableStateFlow(
        mapOf(
            "products" to false,
            "variants" to false,
            "movements" to false,
            "destinations" to false
        )
    )
    val activeListenersMap: StateFlow<Map<String, Boolean>> = _activeListenersMap.asStateFlow()

    private val _diagnosticReport = MutableStateFlow<FirestoreDiagnosticReport?>(null)
    val diagnosticReport: StateFlow<FirestoreDiagnosticReport?> = _diagnosticReport.asStateFlow()

    fun markLocalPendingPush(type: SyncEntityType, id: Long) {
        syncStore.markPendingPush(type, id)
    }

    fun markLocalPendingDelete(type: SyncEntityType, id: Long) {
        syncStore.markPendingDelete(type, id)
    }

    fun clearLocalSyncMetadata() {
        syncStore.clearAll()
    }

    private fun currentMemberUids(uid: String): List<String> {
        val fromInfo = _activeWarehouseInfo.value?.memberUids.orEmpty()
        return (listOf(uid) + fromInfo).filter { it.isNotBlank() }.distinct().take(50)
    }

    private fun cacheActiveWarehouse(uid: String, warehouseId: String, persist: Boolean = true) {
        resolvedUid = uid
        resolvedWarehouseId = warehouseId
        syncStore.setScope("${uid}_$warehouseId")
        if (persist) {
            syncPrefs?.edit()?.putString("active_warehouse_id_$uid", warehouseId)?.apply()
        }
    }

    private data class DocFetchResult(
        val snapshot: DocumentSnapshot?,
        val isFromServer: Boolean
    )

    private suspend fun getDocWithOrigin(ref: DocumentReference): DocFetchResult {
        return try {
            val serverSnap = withTimeoutOrNull(8000) { ref.get(Source.SERVER).await() }
            if (serverSnap != null) {
                DocFetchResult(serverSnap, isFromServer = true)
            } else {
                val cacheSnap = try {
                    withTimeoutOrNull(3000) { ref.get(Source.CACHE).await() }
                } catch (_: Exception) {
                    null
                }
                DocFetchResult(cacheSnap, isFromServer = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val cacheSnap = try {
                withTimeoutOrNull(3000) { ref.get(Source.CACHE).await() }
            } catch (_: Exception) {
                null
            }
            DocFetchResult(cacheSnap, isFromServer = false)
        }
    }

    private suspend fun getDocServerOrDefault(ref: DocumentReference): DocumentSnapshot? {
        return getDocWithOrigin(ref).snapshot
    }

    private fun parseWarehouseInfo(doc: DocumentSnapshot): WarehouseInfo? {
        if (!doc.exists()) return null
        val whId = doc.getString("warehouseId")?.takeIf { it.isNotBlank() } ?: doc.id
        val name = doc.getString("name")?.takeIf { it.isNotBlank() } ?: "مستودع المصاحف الشريفة"
        val ownerId = doc.getString("ownerId") ?: ""
        val joinCode = doc.getString("joinCode") ?: ""
        @Suppress("UNCHECKED_CAST")
        val rawMembers = (doc.get("memberUids") as? List<*>)?.mapNotNull { it as? String }?.filter { it.isNotBlank() }
            ?: emptyList()
        return WarehouseInfo(
            warehouseId = whId,
            name = name,
            ownerId = ownerId,
            joinCode = joinCode,
            memberUids = rawMembers
        )
    }

    suspend fun resetLocalStateForAccountSwitch() = withContext(Dispatchers.IO) {
        isClearingInProgress = true
        try {
            stopListeners()
            resolvedUid = null
            resolvedWarehouseId = null
            resolvedFromServer = false
            _activeWarehouseInfo.value = null
            syncStore.clearAll()
            database.stockMovementDao().clearAllMovements()
            database.productVariantDao().clearAllVariants()
            database.productDao().clearAllProducts()
            database.destinationDao().clearAllDestinations()
        } finally {
            isClearingInProgress = false
        }
    }

    private suspend fun ensureOwnerMemberDocExists(warehouseId: String, uid: String, info: WarehouseInfo, displayName: String) {
        if (info.ownerId != uid) return
        try {
            val memberRef = warehouseMemberDoc(warehouseId, uid)
            val memberRes = getDocWithOrigin(memberRef)
            if (memberRes.isFromServer && memberRes.snapshot != null && !memberRes.snapshot.exists()) {
                val safeName = normalizeNonEmpty(displayName, "المكلف بالمستودع", 120)
                memberRef.set(
                    mapOf(
                        "userId" to uid,
                        "warehouseId" to warehouseId,
                        "role" to "OWNER",
                        "fullName" to safeName,
                        "joinCode" to info.joinCode.ifBlank { generateJoinCode() },
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("FirebaseSync", "Owner member doc check notice: ${e.message}")
        }
    }

    /**
     * Resolves or creates the authenticated user's active warehouse workspace.
     * Never creates a new warehouse or overwrites `/users/{uid}.activeWarehouseId` on network timeout/failure.
     */
    suspend fun ensureActiveWarehouseInitialized(
        uid: String = requireUserId(),
        displayName: String = auth.currentUser?.displayName?.takeIf { it.isNotBlank() } ?: "المكلف بالمستودع"
    ): String = warehouseMutex.withLock {
        val currentResolved = resolvedWarehouseId
        if (resolvedUid == uid &&
            !currentResolved.isNullOrBlank() &&
            resolvedFromServer &&
            _activeWarehouseInfo.value?.warehouseId == currentResolved
        ) {
            syncStore.setScope("${uid}_$currentResolved")
            return@withLock currentResolved
        }

        val defaultWhId = defaultWarehouseIdFor(uid)
        val cachedLocalWhId = syncPrefs?.getString("active_warehouse_id_$uid", null)?.takeIf { it.isNotBlank() }

        // Check /users/{uid} on server so same-account devices always stay pointed at the same warehouse
        val userRes = getDocWithOrigin(userDoc(uid))
        val userSnap = userRes.snapshot
        val remoteWhId = userSnap?.getString("activeWarehouseId")?.takeIf { it.isNotBlank() }
        var targetWhId = remoteWhId ?: cachedLocalWhId ?: defaultWhId

        var whRes = getDocWithOrigin(warehouseDoc(targetWhId))
        var whInfo = whRes.snapshot?.let { parseWarehouseInfo(it) }
        var fallbackFromRemovedSharedWh = false

        // Only evaluate membership removal or missing shared warehouse when confirmed by server
        if (whRes.isFromServer) {
            if (whInfo != null && uid !in whInfo.memberUids && whInfo.ownerId != uid) {
                if (targetWhId != defaultWhId) {
                    fallbackFromRemovedSharedWh = true
                    targetWhId = defaultWhId
                    whRes = getDocWithOrigin(warehouseDoc(targetWhId))
                    whInfo = whRes.snapshot?.let { parseWarehouseInfo(it) }
                }
            } else if (whInfo == null && targetWhId != defaultWhId) {
                fallbackFromRemovedSharedWh = true
                targetWhId = defaultWhId
                whRes = getDocWithOrigin(warehouseDoc(targetWhId))
                whInfo = whRes.snapshot?.let { parseWarehouseInfo(it) }
            }
        }

        var createdOnServer = false
        if (whInfo == null) {
            if (!whRes.isFromServer) {
                // Offline / server timeout: NEVER create a blank warehouse or overwrite remote activeWarehouseId!
                resolvedFromServer = false
                if (_activeWarehouseInfo.value?.warehouseId != targetWhId) {
                    _activeWarehouseInfo.value = WarehouseInfo(
                        warehouseId = targetWhId,
                        name = "مستودع المصاحف الشريفة",
                        ownerId = uid,
                        joinCode = "",
                        memberUids = listOf(uid)
                    )
                }
                cacheActiveWarehouse(uid, targetWhId, persist = cachedLocalWhId == null)
                return@withLock targetWhId
            }

            // Server confirmed warehouseDoc(targetWhId) does not exist -> create warehouse + owner member atomically
            val code = generateJoinCode()
            val safeName = normalizeNonEmpty(displayName, "المكلف بالمستودع", 120)
            val batch = firestore.batch()
            val whRef = warehouseDoc(targetWhId)
            val memberRef = warehouseMemberDoc(targetWhId, uid)
            batch.set(
                whRef,
                mapOf(
                    "warehouseId" to targetWhId,
                    "name" to "مستودع المصاحف الشريفة",
                    "ownerId" to uid,
                    "joinCode" to code,
                    "memberUids" to listOf(uid),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.set(
                memberRef,
                mapOf(
                    "userId" to uid,
                    "warehouseId" to targetWhId,
                    "role" to "OWNER",
                    "fullName" to safeName,
                    "joinCode" to code,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            try {
                val committed = withTimeoutOrNull(10_000) {
                    batch.commit().await()
                    true
                } ?: false
                if (committed) {
                    createdOnServer = true
                    whInfo = WarehouseInfo(
                        warehouseId = targetWhId,
                        name = "مستودع المصاحف الشريفة",
                        ownerId = uid,
                        joinCode = code,
                        memberUids = listOf(uid)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val retryRes = getDocWithOrigin(whRef)
                val parsedRetry = retryRes.snapshot?.let { parseWarehouseInfo(it) }
                if (parsedRetry != null) {
                    whInfo = parsedRetry
                    createdOnServer = retryRes.isFromServer
                } else {
                    handleFirestoreError(e, OperationType.WRITE, whRef.path)
                }
            }
            if (whInfo == null) {
                resolvedFromServer = false
                if (_activeWarehouseInfo.value?.warehouseId != targetWhId) {
                    _activeWarehouseInfo.value = WarehouseInfo(
                        warehouseId = targetWhId,
                        name = "مستودع المصاحف الشريفة",
                        ownerId = uid,
                        joinCode = "",
                        memberUids = listOf(uid)
                    )
                }
                cacheActiveWarehouse(uid, targetWhId, persist = cachedLocalWhId == null)
                return@withLock targetWhId
            }
        } else {
            ensureOwnerMemberDocExists(targetWhId, uid, whInfo, displayName)
        }

        _activeWarehouseInfo.value = whInfo
        val isVerifiedByServer = (whRes.isFromServer || createdOnServer) &&
            (userRes.isFromServer || targetWhId != defaultWhId || !cachedLocalWhId.isNullOrBlank())
        resolvedFromServer = isVerifiedByServer
        cacheActiveWarehouse(uid, targetWhId, persist = isVerifiedByServer)

        // Only write /users/{uid}.activeWarehouseId if userDoc had none on server OR shared warehouse was confirmed removed
        if (userRes.isFromServer && userSnap != null && userSnap.exists()) {
            val currentServerWh = userSnap.getString("activeWarehouseId")?.takeIf { it.isNotBlank() }
            if (currentServerWh == null || fallbackFromRemovedSharedWh) {
                try {
                    withTimeoutOrNull(5000) {
                        userDoc(uid).update(
                            mapOf(
                                "activeWarehouseId" to targetWhId,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    }
                } catch (e: Exception) {
                    Log.w("FirebaseSync", "Could not update activeWarehouseId on user doc: ${e.message}")
                }
            }
        }

        migrateLegacyUserCollectionsIfNeeded(uid, targetWhId)
        targetWhId
    }

    private suspend fun migrateLegacyUserCollectionsIfNeeded(uid: String, warehouseId: String) {
        if (syncPrefs?.getBoolean("legacy_migrated_$uid", false) == true) return
        try {
            val legacyRoot = userDoc(uid)
            val prodSnap = withTimeoutOrNull(6000) { legacyRoot.collection("products").get(Source.SERVER).await() }
            val varSnap = withTimeoutOrNull(6000) { legacyRoot.collection("variants").get(Source.SERVER).await() }
            val moveSnap = withTimeoutOrNull(6000) { legacyRoot.collection("movements").get(Source.SERVER).await() }
            val destSnap = withTimeoutOrNull(6000) { legacyRoot.collection("destinations").get(Source.SERVER).await() }

            if (prodSnap == null || varSnap == null || moveSnap == null || destSnap == null) {
                // Retry next time instead of marking migrated prematurely
                return
            }

            // Never overwrite existing warehouse records with legacy /users/{uid} records
            val existingWhProdIds = withTimeoutOrNull(5000) {
                productsCol(warehouseId).get(Source.SERVER).await().documents.mapNotNull {
                    it.getLong("localId") ?: it.id.toLongOrNull()
                }.toSet()
            } ?: return
            val existingWhVarIds = withTimeoutOrNull(5000) {
                variantsCol(warehouseId).get(Source.SERVER).await().documents.mapNotNull {
                    it.getLong("localId") ?: it.id.toLongOrNull()
                }.toSet()
            } ?: return
            val existingWhMoveIds = withTimeoutOrNull(5000) {
                movementsCol(warehouseId).get(Source.SERVER).await().documents.mapNotNull {
                    it.getLong("localId") ?: it.id.toLongOrNull()
                }.toSet()
            } ?: return
            val existingWhDestIds = withTimeoutOrNull(5000) {
                destinationsCol(warehouseId).get(Source.SERVER).await().documents.mapNotNull {
                    it.getLong("localId") ?: it.id.toLongOrNull()
                }.toSet()
            } ?: return

            var migratedCount = 0
            val legacyProds = prodSnap.documents.mapNotNull { parseProductDoc(it) }
                .filter { it.entity.id !in existingWhProdIds }
            if (legacyProds.isNotEmpty()) {
                mergeRemoteProducts(legacyProds, isAuthoritativeServerSnapshot = false)
                legacyProds.forEach { if (it.entity.active) syncStore.markPendingPush(SyncEntityType.PRODUCT, it.entity.id) }
                migratedCount += legacyProds.size
            }

            val legacyVars = varSnap.documents.mapNotNull { parseVariantDoc(it) }
                .filter { it.entity.id !in existingWhVarIds }
            if (legacyVars.isNotEmpty()) {
                mergeRemoteVariants(legacyVars, isAuthoritativeServerSnapshot = false)
                legacyVars.forEach { if (it.entity.active) syncStore.markPendingPush(SyncEntityType.VARIANT, it.entity.id) }
                migratedCount += legacyVars.size
            }

            val legacyMoves = moveSnap.documents.mapNotNull { parseMovementDoc(it) }
                .filter { it.entity.id !in existingWhMoveIds }
            if (legacyMoves.isNotEmpty()) {
                mergeRemoteMovements(legacyMoves, isAuthoritativeServerSnapshot = false)
                legacyMoves.forEach { if (!it.entity.isDeleted) syncStore.markPendingPush(SyncEntityType.MOVEMENT, it.entity.id) }
                migratedCount += legacyMoves.size
            }

            val legacyDests = destSnap.documents.mapNotNull { parseDestinationDoc(it) }
                .filter { it.entity.id !in existingWhDestIds }
            if (legacyDests.isNotEmpty()) {
                mergeRemoteDestinations(legacyDests, isAuthoritativeServerSnapshot = false)
                legacyDests.forEach { syncStore.markPendingPush(SyncEntityType.DESTINATION, it.entity.id) }
                migratedCount += legacyDests.size
            }

            if (migratedCount > 0) {
                Log.i("FirebaseSync", "Migrated $migratedCount missing legacy records to shared warehouse $warehouseId")
            }
            syncPrefs?.edit()?.putBoolean("legacy_migrated_$uid", true)?.apply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("FirebaseSync", "Legacy migration notice: ${e.message}")
        }
    }

    /**
     * Joins a colleague's shared warehouse using a share code (`warehouseId:joinCode`).
     * Supports joining across completely different Google accounts with zero-trust server verification.
     */
    suspend fun joinWarehouseByShareCode(
        rawShareCode: String,
        displayName: String,
        mergeLocalData: Boolean = false
    ): Result<WarehouseInfo> = withContext(Dispatchers.IO) {
        try {
            val uid = requireUserId()
            val cleaned = rawShareCode.trim()
            val parts = cleaned.split(":", "|", " ").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size != 2) {
                return@withContext Result.failure(
                    IllegalArgumentException("صيغة رمز الربط غير صحيحة. يجب أن تكون بالشكل: معرف_المستودع:رمز_الانضمام")
                )
            }
            val targetWhId = parts[0]
            val targetJoinCode = parts[1].uppercase(Locale.US)
            val idRegex = Regex("^[a-zA-Z0-9_\\-]+$")
            if (!idRegex.matches(targetWhId) || targetWhId.length > 128) {
                return@withContext Result.failure(IllegalArgumentException("معرف المستودع غير صالح."))
            }
            if (targetJoinCode.length !in 4..32) {
                return@withContext Result.failure(IllegalArgumentException("رمز الانضمام يجب أن يتكون من 4 إلى 32 حرفاً."))
            }

            stopListeners()

            val batch = firestore.batch()
            val whRef = warehouseDoc(targetWhId)
            val memberRef = warehouseMemberDoc(targetWhId, uid)
            val safeName = normalizeNonEmpty(displayName, "مشرف المستودع", 120)

            batch.set(
                memberRef,
                mapOf(
                    "userId" to uid,
                    "warehouseId" to targetWhId,
                    "role" to "MEMBER",
                    "fullName" to safeName,
                    "joinCode" to targetJoinCode,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.update(
                whRef,
                mapOf(
                    "memberUids" to FieldValue.arrayUnion(uid),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            withTimeoutOrNull(12_000) { batch.commit().await() }
                ?: return@withContext Result.failure(IllegalStateException("انتهت مهلة الاتصال بالخادم أثناء الربط."))

            val userRef = userDoc(uid)
            val userSnap = getDocServerOrDefault(userRef)
            if (userSnap != null && userSnap.exists()) {
                userRef.update(
                    mapOf(
                        "activeWarehouseId" to targetWhId,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                userRef.set(
                    mapOf(
                        "userId" to uid,
                        "fullName" to safeName,
                        "activeWarehouseId" to targetWhId,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            if (!mergeLocalData) {
                isClearingInProgress = true
                try {
                    database.stockMovementDao().clearAllMovements()
                    database.productVariantDao().clearAllVariants()
                    database.productDao().clearAllProducts()
                    database.destinationDao().clearAllDestinations()
                } finally {
                    isClearingInProgress = false
                }
            }

            cacheActiveWarehouse(uid, targetWhId)
            resolvedFromServer = true
            syncStore.clearAll()

            if (mergeLocalData) {
                for (p in database.productDao().getActiveProductsList()) syncStore.markPendingPush(SyncEntityType.PRODUCT, p.id)
                for (v in database.productVariantDao().getAllVariantsList()) syncStore.markPendingPush(SyncEntityType.VARIANT, v.id)
                for (m in database.stockMovementDao().getAllActiveMovementsList()) syncStore.markPendingPush(SyncEntityType.MOVEMENT, m.id)
                for (d in database.destinationDao().getAllDestinationsList()) syncStore.markPendingPush(SyncEntityType.DESTINATION, d.id)
            }

            val updatedWhSnap = getDocServerOrDefault(whRef)
            val info = updatedWhSnap?.let { parseWarehouseInfo(it) } ?: WarehouseInfo(
                warehouseId = targetWhId,
                name = "المستودع المشترك",
                ownerId = "",
                joinCode = targetJoinCode,
                memberUids = listOf(uid)
            )
            _activeWarehouseInfo.value = info

            startRealtimeListenersSuspended(uid)
            fullBidirectionalSync()
            Result.success(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "warehouses/join")
            startRealtimeListeners()
            val friendly = if ((e.message ?: "").contains("PERMISSION_DENIED", ignoreCase = true)) {
                IllegalStateException("رمز الانضمام أو معرف المستودع غير صحيح، أو تعذر التحقق من الصلاحية.")
            } else {
                e
            }
            Result.failure(friendly)
        }
    }

    /**
     * Switches back to the user's personal default warehouse (or recreates it if needed).
     */
    suspend fun switchToPersonalWarehouse(displayName: String): Result<WarehouseInfo> = withContext(Dispatchers.IO) {
        try {
            val uid = requireUserId()
            val personalWhId = defaultWarehouseIdFor(uid)
            stopListeners()

            val userRef = userDoc(uid)
            val userSnap = getDocServerOrDefault(userRef)
            if (userSnap != null && userSnap.exists()) {
                userRef.update(
                    mapOf(
                        "activeWarehouseId" to personalWhId,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            isClearingInProgress = true
            try {
                database.stockMovementDao().clearAllMovements()
                database.productVariantDao().clearAllVariants()
                database.productDao().clearAllProducts()
                database.destinationDao().clearAllDestinations()
            } finally {
                isClearingInProgress = false
            }

            resolvedWarehouseId = null
            resolvedFromServer = false
            cacheActiveWarehouse(uid, personalWhId)
            syncStore.clearAll()
            val whId = ensureActiveWarehouseInitialized(uid, displayName)
            val info = _activeWarehouseInfo.value ?: WarehouseInfo(
                warehouseId = whId,
                name = "مستودع المصاحف الشريفة",
                ownerId = uid,
                joinCode = "",
                memberUids = listOf(uid)
            )
            startRealtimeListenersSuspended(uid)
            fullBidirectionalSync()
            Result.success(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            startRealtimeListeners()
            Result.failure(e)
        }
    }

    suspend fun regenerateWarehouseJoinCode(): Result<String> = withContext(Dispatchers.IO) {
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val newCode = generateJoinCode()
            warehouseDoc(whId).update(
                mapOf(
                    "joinCode" to newCode,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            _activeWarehouseInfo.value = _activeWarehouseInfo.value?.copy(joinCode = newCode)
            Result.success("$whId:$newCode")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * When a new member joins a warehouse, existing members synchronize `memberUids` across all
     * existing products, variants, movements, and destinations so the new device sees every record
     * immediately via `.whereArrayContains("memberUids", newUid)`.
     */
    suspend fun backfillMemberUidsAcrossWarehouse(warehouseId: String, uid: String, targetMemberUids: List<String>) {
        if (targetMemberUids.isEmpty() || isClearingInProgress) return
        memberBackfillMutex.withLock {
            val collections = listOf(
                productsCol(warehouseId),
                variantsCol(warehouseId),
                movementsCol(warehouseId),
                destinationsCol(warehouseId)
            )
            val snapshots = mutableListOf<List<DocumentSnapshot>>()
            for (query in collections) {
                try {
                    val snap = withTimeoutOrNull(10_000) { query.get(Source.SERVER).await() } ?: continue
                    snapshots.add(snap.documents)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("FirebaseSync", "memberUids backfill query notice: ${e.message}")
                }
            }
            backfillMissingMemberUidsFromDocs(snapshots.flatten(), targetMemberUids)
        }
    }

    private suspend fun backfillMissingMemberUidsFromDocs(
        docs: List<DocumentSnapshot>,
        targetMemberUids: List<String>
    ) {
        if (targetMemberUids.size <= 1 || isClearingInProgress || docs.isEmpty()) return
        val targetSet = targetMemberUids.toSet()
        val docsToUpdate = docs.filter { doc ->
            @Suppress("UNCHECKED_CAST")
            val existingMembers = (doc.get("memberUids") as? List<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?: emptySet()
            existingMembers != targetSet
        }
        if (docsToUpdate.isEmpty()) return

        docsToUpdate.chunked(400).forEach { chunk ->
            try {
                val batch = firestore.batch()
                for (doc in chunk) {
                    batch.update(
                        doc.reference,
                        mapOf(
                            "memberUids" to targetMemberUids.take(50),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
                withTimeoutOrNull(10_000) { batch.commit().await() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("FirebaseSync", "memberUids backfill write notice: ${e.message}")
            }
        }
    }

    fun parseErrorToDiagnostic(e: Throwable): CloudSyncDiagnostic {
        val msg = e.message ?: e.localizedMessage ?: "Unknown error"
        return when {
            msg.contains("does not exist", ignoreCase = true) && msg.contains("database", ignoreCase = true) ||
                (msg.contains("NOT_FOUND", ignoreCase = true) && msg.contains("database", ignoreCase = true)) -> {
                CloudSyncDiagnostic.DatabaseNotFound(
                    message = "تعذر العثور على قاعدة بيانات Firestore المحددة في مشروع Firebase.",
                    technicalDetail = msg
                )
            }
            msg.contains("PERMISSION_DENIED", ignoreCase = true) ||
                msg.contains("Missing or insufficient permissions", ignoreCase = true) ||
                msg.contains("must be signed in", ignoreCase = true) -> {
                CloudSyncDiagnostic.PermissionDenied(
                    message = "يلزم تسجيل الدخول بحساب Google أو التحقق من قواعد الأمان (Rules) وصلاحية الانضمام للمستودع.",
                    technicalDetail = msg
                )
            }
            msg.contains("UNAVAILABLE", ignoreCase = true) ||
                msg.contains("network", ignoreCase = true) ||
                msg.contains("offline", ignoreCase = true) ||
                msg.contains("Unable to resolve host", ignoreCase = true) -> {
                CloudSyncDiagnostic.NetworkError(
                    message = "تعذر الاتصال بخوادم Firebase (يرجى التحقق من اتصال الإنترنت).",
                    technicalDetail = msg
                )
            }
            else -> {
                CloudSyncDiagnostic.GeneralError(
                    message = "تنبيه أثناء الاتصال السحابي: $msg",
                    technicalDetail = msg
                )
            }
        }
    }

    suspend fun diagnoseConnection(): CloudSyncDiagnostic = withContext(Dispatchers.IO) {
        _syncDiagnostic.value = CloudSyncDiagnostic.Checking
        try {
            val uid = currentUidOrNull()
            if (uid == null) {
                val diag = CloudSyncDiagnostic.PermissionDenied(
                    message = "يلزم تسجيل الدخول بحساب Google للاتصال بالمزامنة السحابية.",
                    technicalDetail = "auth.currentUser == null"
                )
                _syncDiagnostic.value = diag
                _syncError.value = diag.message
                return@withContext diag
            }
            val whId = ensureActiveWarehouseInitialized(uid)
            val path = "warehouses/$whId/products"
            try {
                productsCol(whId).limit(1).get(Source.SERVER).await()
                _syncError.value = null
                _syncDiagnostic.value = CloudSyncDiagnostic.Connected
                CloudSyncDiagnostic.Connected
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.LIST, path)
                val diag = parseErrorToDiagnostic(e)
                _syncError.value = e.localizedMessage ?: e.message
                _syncDiagnostic.value = diag
                diag
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val diag = parseErrorToDiagnostic(e)
            _syncError.value = e.localizedMessage ?: e.message
            _syncDiagnostic.value = diag
            diag
        }
    }

    private fun handleCollectionListenerError(
        collection: String,
        warehouseId: String,
        uid: String,
        error: FirebaseFirestoreException
    ) {
        val path = "warehouses/$warehouseId/$collection"
        if (currentUidOrNull() == uid) {
            handleFirestoreError(error, OperationType.LIST, path)
            _syncDiagnostic.value = parseErrorToDiagnostic(error)
            _syncError.value = error.localizedMessage ?: error.message
        }
        _activeListenersMap.value = _activeListenersMap.value.toMutableMap().apply { put(collection, false) }
    }

    fun startRealtimeListeners() {
        val uid = currentUidOrNull() ?: return
        scope.launch {
            startRealtimeListenersSuspended(uid)
        }
    }

    private suspend fun switchToRemoteActiveWarehouse(uid: String, remoteWhId: String) {
        val whRes = getDocWithOrigin(warehouseDoc(remoteWhId))
        val remoteInfo = whRes.snapshot?.let { parseWarehouseInfo(it) }
        if (!whRes.isFromServer || remoteInfo == null || (uid !in remoteInfo.memberUids && remoteInfo.ownerId != uid)) {
            return
        }
        syncMutex.withLock {
            if (isClearingInProgress || currentUidOrNull() != uid) return@withLock
            if (resolvedWarehouseId == remoteWhId && listeningWarehouseId == remoteWhId) return@withLock
            isClearingInProgress = true
            try {
                stopListeners()
                database.stockMovementDao().clearAllMovements()
                database.productVariantDao().clearAllVariants()
                database.productDao().clearAllProducts()
                database.destinationDao().clearAllDestinations()
                resolvedWarehouseId = null
                resolvedFromServer = false
                _activeWarehouseInfo.value = remoteInfo
                cacheActiveWarehouse(uid, remoteWhId)
                syncStore.clearAll()
            } finally {
                isClearingInProgress = false
            }
        }
        startRealtimeListenersSuspended(uid)
        fullBidirectionalSync()
    }

    private suspend fun startRealtimeListenersSuspended(uid: String) {
        listenerInitMutex.withLock {
            try {
                if (isClearingInProgress || currentUidOrNull() != uid) return
                val whId = ensureActiveWarehouseInitialized(uid)
                if (isClearingInProgress || currentUidOrNull() != uid) return

                val alreadyListening = synchronized(listenerLock) {
                    listeningUid == uid &&
                        listeningWarehouseId == whId &&
                        collectionListeners.size == 4 &&
                        _activeListenersMap.value.values.all { it }
                }
                if (alreadyListening) return

                stopListeners()

                // Set listening state and generation token BEFORE attaching listeners so initial snapshots are never dropped
                val generation = synchronized(listenerLock) {
                    val gen = ++listenerGeneration
                    listeningUid = uid
                    listeningWarehouseId = whId
                    gen
                }

                // Listen to user's own profile so switching warehouse on one phone updates all devices on same Google account
                val profileReg = userDoc(uid).addSnapshotListener { snap, _ ->
                    if (isClearingInProgress ||
                        currentUidOrNull() != uid ||
                        listenerGeneration != generation ||
                        snap == null ||
                        !snap.exists() ||
                        snap.metadata.isFromCache
                    ) {
                        return@addSnapshotListener
                    }
                    val remoteWh = snap.getString("activeWarehouseId")?.takeIf { it.isNotBlank() }
                    if (remoteWh != null && remoteWh != listeningWarehouseId) {
                        scope.launch {
                            switchToRemoteActiveWarehouse(uid, remoteWh)
                        }
                    }
                }

                // Listen to active warehouse metadata so member joins immediately propagate `memberUids` to existing docs
                val whReg = warehouseDoc(whId).addSnapshotListener { snap, _ ->
                    if (isClearingInProgress ||
                        currentUidOrNull() != uid ||
                        listenerGeneration != generation ||
                        listeningWarehouseId != whId ||
                        snap == null ||
                        !snap.exists()
                    ) {
                        return@addSnapshotListener
                    }
                    val parsed = parseWarehouseInfo(snap) ?: return@addSnapshotListener
                    val previousMembers = _activeWarehouseInfo.value?.memberUids.orEmpty()
                    _activeWarehouseInfo.value = parsed
                    if (parsed.memberUids != previousMembers && uid in parsed.memberUids && parsed.memberUids.size > 1) {
                        scope.launch {
                            backfillMemberUidsAcrossWarehouse(whId, uid, parsed.memberUids)
                        }
                    }
                }

                val prodListener = productsCol(whId)
                    .addSnapshotListener { snapshot, error ->
                        if (isClearingInProgress ||
                            currentUidOrNull() != uid ||
                            listenerGeneration != generation ||
                            listeningWarehouseId != whId
                        ) {
                            return@addSnapshotListener
                        }
                        if (error != null) {
                            handleCollectionListenerError("products", whId, uid, error)
                            return@addSnapshotListener
                        }
                        _activeListenersMap.value = _activeListenersMap.value.toMutableMap().apply { put("products", true) }
                        _syncDiagnostic.value = CloudSyncDiagnostic.Connected
                        if (snapshot != null) {
                            val isFromCache = snapshot.metadata.isFromCache
                            val hasPending = snapshot.metadata.hasPendingWrites()
                            if (isFromCache && snapshot.isEmpty) return@addSnapshotListener

                            val records = snapshot.documents.mapNotNull { doc -> parseProductDoc(doc) }
                            val isAuthoritative = !isFromCache && !hasPending
                            scope.launch {
                                syncMutex.withLock {
                                    if (!isClearingInProgress &&
                                        currentUidOrNull() == uid &&
                                        listenerGeneration == generation &&
                                        listeningWarehouseId == whId
                                    ) {
                                        mergeRemoteProducts(records, isAuthoritative)
                                        _lastSyncTimestamp.value = System.currentTimeMillis()
                                    }
                                }
                            }
                        }
                    }

                val variantListener = variantsCol(whId)
                    .addSnapshotListener { snapshot, error ->
                        if (isClearingInProgress ||
                            currentUidOrNull() != uid ||
                            listenerGeneration != generation ||
                            listeningWarehouseId != whId
                        ) {
                            return@addSnapshotListener
                        }
                        if (error != null) {
                            handleCollectionListenerError("variants", whId, uid, error)
                            return@addSnapshotListener
                        }
                        _activeListenersMap.value = _activeListenersMap.value.toMutableMap().apply { put("variants", true) }
                        _syncDiagnostic.value = CloudSyncDiagnostic.Connected
                        if (snapshot != null) {
                            val isFromCache = snapshot.metadata.isFromCache
                            val hasPending = snapshot.metadata.hasPendingWrites()
                            if (isFromCache && snapshot.isEmpty) return@addSnapshotListener

                            val records = snapshot.documents.mapNotNull { doc -> parseVariantDoc(doc) }
                            val isAuthoritative = !isFromCache && !hasPending
                            scope.launch {
                                syncMutex.withLock {
                                    if (!isClearingInProgress &&
                                        currentUidOrNull() == uid &&
                                        listenerGeneration == generation &&
                                        listeningWarehouseId == whId
                                    ) {
                                        mergeRemoteVariants(records, isAuthoritative)
                                        _lastSyncTimestamp.value = System.currentTimeMillis()
                                    }
                                }
                            }
                        }
                    }

                val moveListener = movementsCol(whId)
                    .addSnapshotListener { snapshot, error ->
                        if (isClearingInProgress ||
                            currentUidOrNull() != uid ||
                            listenerGeneration != generation ||
                            listeningWarehouseId != whId
                        ) {
                            return@addSnapshotListener
                        }
                        if (error != null) {
                            handleCollectionListenerError("movements", whId, uid, error)
                            return@addSnapshotListener
                        }
                        _activeListenersMap.value = _activeListenersMap.value.toMutableMap().apply { put("movements", true) }
                        _syncDiagnostic.value = CloudSyncDiagnostic.Connected
                        if (snapshot != null) {
                            val isFromCache = snapshot.metadata.isFromCache
                            val hasPending = snapshot.metadata.hasPendingWrites()
                            if (isFromCache && snapshot.isEmpty) return@addSnapshotListener

                            val records = snapshot.documents.mapNotNull { doc -> parseMovementDoc(doc) }
                            val isAuthoritative = !isFromCache && !hasPending
                            scope.launch {
                                syncMutex.withLock {
                                    if (!isClearingInProgress &&
                                        currentUidOrNull() == uid &&
                                        listenerGeneration == generation &&
                                        listeningWarehouseId == whId
                                    ) {
                                        mergeRemoteMovements(records, isAuthoritative)
                                        _lastSyncTimestamp.value = System.currentTimeMillis()
                                    }
                                }
                            }
                        }
                    }

                val destListener = destinationsCol(whId)
                    .addSnapshotListener { snapshot, error ->
                        if (isClearingInProgress ||
                            currentUidOrNull() != uid ||
                            listenerGeneration != generation ||
                            listeningWarehouseId != whId
                        ) {
                            return@addSnapshotListener
                        }
                        if (error != null) {
                            handleCollectionListenerError("destinations", whId, uid, error)
                            return@addSnapshotListener
                        }
                        _activeListenersMap.value = _activeListenersMap.value.toMutableMap().apply { put("destinations", true) }
                        _syncDiagnostic.value = CloudSyncDiagnostic.Connected
                        if (snapshot != null) {
                            val isFromCache = snapshot.metadata.isFromCache
                            val hasPending = snapshot.metadata.hasPendingWrites()
                            if (isFromCache && snapshot.isEmpty) return@addSnapshotListener

                            val records = snapshot.documents.mapNotNull { doc -> parseDestinationDoc(doc) }
                            val isAuthoritative = !isFromCache && !hasPending
                            scope.launch {
                                syncMutex.withLock {
                                    if (!isClearingInProgress &&
                                        currentUidOrNull() == uid &&
                                        listenerGeneration == generation &&
                                        listeningWarehouseId == whId
                                    ) {
                                        mergeRemoteDestinations(records, isAuthoritative)
                                        _lastSyncTimestamp.value = System.currentTimeMillis()
                                    }
                                }
                            }
                        }
                    }

                var superseded = false
                synchronized(listenerLock) {
                    if (listenerGeneration != generation) {
                        superseded = true
                    } else {
                        userProfileListener = profileReg
                        warehouseDocListener = whReg
                        collectionListeners.add(prodListener)
                        collectionListeners.add(variantListener)
                        collectionListeners.add(moveListener)
                        collectionListeners.add(destListener)
                    }
                }
                if (superseded) {
                    profileReg.remove()
                    whReg.remove()
                    prodListener.remove()
                    variantListener.remove()
                    moveListener.remove()
                    destListener.remove()
                    return
                }

                _activeListenersMap.value = mapOf(
                    "products" to true,
                    "variants" to true,
                    "movements" to true,
                    "destinations" to true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("FirebaseSync", "Failed to start Firebase listeners", e)
            }
        }
    }

    fun stopListeners() {
        synchronized(listenerLock) {
            listenerGeneration++
            userProfileListener?.remove()
            userProfileListener = null
            warehouseDocListener?.remove()
            warehouseDocListener = null
            for (l in collectionListeners) {
                l.remove()
            }
            collectionListeners.clear()
            listeningUid = null
            listeningWarehouseId = null
        }
        _activeListenersMap.value = mapOf(
            "products" to false,
            "variants" to false,
            "movements" to false,
            "destinations" to false
        )
    }

    fun ensureCollectionListenersActive() {
        val uid = currentUidOrNull() ?: return
        val needsRestart = synchronized(listenerLock) {
            listeningUid != uid ||
                collectionListeners.size < 4 ||
                _activeListenersMap.value.values.any { !it }
        }
        if (needsRestart) {
            startRealtimeListeners()
        }
    }

    // ==================== Snapshot Parsers ====================

    private fun DocumentSnapshot.resolveUpdatedAtMillis(): Long {
        return getLong("updatedAtMillis")
            ?: getTimestamp("updatedAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)?.toDate()?.time
            ?: getLong("updatedAt")
            ?: System.currentTimeMillis()
    }

    private fun parseProductDoc(doc: DocumentSnapshot): RemoteProductRecord? {
        val id = doc.getLong("localId") ?: doc.getLong("id") ?: doc.id.toLongOrNull() ?: return null
        val isActive = doc.getBoolean("active") ?: true
        val updatedAt = doc.resolveUpdatedAtMillis()
        val entity = ProductEntity(
            id = id,
            nameArabic = doc.getString("nameArabic") ?: "",
            nameFrench = doc.getString("nameFrench") ?: "",
            category = doc.getString("category") ?: "مصحف شريف",
            formatType = doc.getString("formatType") ?: "عادي",
            unit = doc.getString("unit") ?: "نسخة",
            packageQuantity = (doc.getLong("packageQuantity") ?: 1L).toInt(),
            minimumStock = (doc.getLong("minimumStock") ?: 0L).toInt(),
            initialStock = (doc.getLong("initialStock") ?: 0L).toInt(),
            notes = doc.getString("notes") ?: "",
            active = isActive,
            updatedAt = updatedAt
        )
        return RemoteProductRecord(entity, updatedAt)
    }

    private fun parseVariantDoc(doc: DocumentSnapshot): RemoteVariantRecord? {
        val id = doc.getLong("localId") ?: doc.getLong("id") ?: doc.id.toLongOrNull() ?: return null
        val isActive = doc.getBoolean("active") ?: true
        val updatedAt = doc.resolveUpdatedAtMillis()
        val entity = ProductVariantEntity(
            id = id,
            productId = doc.getLong("productId") ?: 0L,
            nameArabic = doc.getString("nameArabic") ?: "",
            nameFrench = doc.getString("nameFrench") ?: "",
            code = doc.getString("code") ?: "",
            initialStock = (doc.getLong("initialStock") ?: 0L).toInt(),
            minimumStock = (doc.getLong("minimumStock") ?: 20L).toInt(),
            packageQuantity = (doc.getLong("packageQuantity") ?: 10L).toInt(),
            notes = doc.getString("notes") ?: "",
            active = isActive
        )
        return RemoteVariantRecord(entity, updatedAt)
    }

    private fun parseMovementDoc(doc: DocumentSnapshot): RemoteMovementRecord? {
        val id = doc.getLong("localId") ?: doc.getLong("id") ?: doc.id.toLongOrNull() ?: return null
        val isDel = doc.getBoolean("isDeleted") ?: false
        val updatedAt = doc.resolveUpdatedAtMillis()
        val vId = doc.getLong("variantId")
        val dId = doc.getLong("destinationId")
        val revId = doc.getLong("reversedByMovementId")
        val entity = StockMovementEntity(
            id = id,
            productId = doc.getLong("productId") ?: 0L,
            variantId = if (vId != null && vId > 0) vId else null,
            movementType = doc.getString("movementType") ?: "STOCK_IN",
            quantity = (doc.getLong("quantity") ?: 0L).toInt(),
            packageCount = (doc.getLong("packageCount") ?: 0L).toInt(),
            dateMillis = doc.getLong("dateMillis") ?: System.currentTimeMillis(),
            dateFormatted = doc.getString("dateFormatted") ?: "",
            source = doc.getString("source") ?: "",
            destinationId = if (dId != null && dId > 0) dId else null,
            destinationName = doc.getString("destinationName") ?: "",
            destinationType = doc.getString("destinationType") ?: "",
            reason = doc.getString("reason") ?: "",
            responsiblePerson = doc.getString("responsiblePerson") ?: "",
            referenceNumber = doc.getString("referenceNumber") ?: "",
            notes = doc.getString("notes") ?: "",
            isReversed = doc.getBoolean("isReversed") ?: false,
            reversedByMovementId = if (revId != null && revId > 0) revId else null,
            isDeleted = isDel,
            updatedAt = updatedAt
        )
        return RemoteMovementRecord(entity, updatedAt)
    }

    private fun parseDestinationDoc(doc: DocumentSnapshot): RemoteDestinationRecord? {
        val id = doc.getLong("localId") ?: doc.getLong("id") ?: doc.id.toLongOrNull() ?: return null
        val updatedAt = doc.resolveUpdatedAtMillis()
        val entity = DestinationEntity(
            id = id,
            name = doc.getString("name") ?: "",
            type = doc.getString("type") ?: "مسجد",
            commune = doc.getString("commune") ?: "",
            province = doc.getString("province") ?: "",
            address = doc.getString("address") ?: "",
            contactPerson = doc.getString("contactPerson") ?: "",
            phone = doc.getString("phone") ?: "",
            notes = doc.getString("notes") ?: ""
        )
        return RemoteDestinationRecord(entity, updatedAt)
    }

    // ==================== Safe Non-Destructive Merge Engine ====================

    internal suspend fun mergeRemoteProducts(
        remoteRecords: List<RemoteProductRecord>,
        isAuthoritativeServerSnapshot: Boolean
    ) {
        if (isClearingInProgress) return
        val localMap = database.productDao().getAllProductsList().associateBy { it.id }
        val remoteIds = mutableSetOf<Long>()

        for (rec in remoteRecords) {
            if (isClearingInProgress) return
            val id = rec.entity.id
            remoteIds.add(id)
            if (syncStore.isPendingDelete(SyncEntityType.PRODUCT, id)) {
                continue
            }

            val isPendingLocal = syncStore.isPendingPush(SyncEntityType.PRODUCT, id)
            val local = localMap[id]
            if (isPendingLocal && local != null) {
                if (rec.updatedAt <= local.updatedAt) {
                    continue
                }
            }

            if (rec.entity.active) {
                database.productDao().insertProduct(rec.entity)
                syncStore.markKnownCloud(SyncEntityType.PRODUCT, id)
                if (isPendingLocal && local != null && rec.updatedAt > local.updatedAt) {
                    syncStore.markPushSucceeded(SyncEntityType.PRODUCT, id)
                }
            } else {
                database.productDao().deleteProductById(id)
                syncStore.markRemovedFromCloud(SyncEntityType.PRODUCT, id)
            }
        }

        if (isAuthoritativeServerSnapshot) {
            for ((localId, _) in localMap) {
                if (!remoteIds.contains(localId)) {
                    if (syncStore.isKnownCloud(SyncEntityType.PRODUCT, localId) &&
                        !syncStore.isPendingPush(SyncEntityType.PRODUCT, localId)
                    ) {
                        database.productDao().deleteProductById(localId)
                        syncStore.markRemovedFromCloud(SyncEntityType.PRODUCT, localId)
                    }
                }
            }
        }
    }

    internal suspend fun mergeRemoteVariants(
        remoteRecords: List<RemoteVariantRecord>,
        isAuthoritativeServerSnapshot: Boolean
    ) {
        if (isClearingInProgress) return
        val localList = database.productVariantDao().getAllVariantsList()
        val localIds = localList.map { it.id }.toSet()
        val remoteIds = mutableSetOf<Long>()

        for (rec in remoteRecords) {
            if (isClearingInProgress) return
            val id = rec.entity.id
            remoteIds.add(id)
            if (syncStore.isPendingDelete(SyncEntityType.VARIANT, id)) {
                continue
            }
            if (syncStore.isPendingPush(SyncEntityType.VARIANT, id) && localIds.contains(id)) {
                continue
            }

            if (rec.entity.active) {
                database.productVariantDao().insertVariant(rec.entity)
                syncStore.markKnownCloud(SyncEntityType.VARIANT, id)
            } else {
                database.productVariantDao().deleteVariantById(id)
                syncStore.markRemovedFromCloud(SyncEntityType.VARIANT, id)
            }
        }

        if (isAuthoritativeServerSnapshot) {
            for (lv in localList) {
                if (!remoteIds.contains(lv.id)) {
                    if (syncStore.isKnownCloud(SyncEntityType.VARIANT, lv.id) &&
                        !syncStore.isPendingPush(SyncEntityType.VARIANT, lv.id)
                    ) {
                        database.productVariantDao().deleteVariantById(lv.id)
                        syncStore.markRemovedFromCloud(SyncEntityType.VARIANT, lv.id)
                    }
                }
            }
        }
    }

    internal suspend fun mergeRemoteMovements(
        remoteRecords: List<RemoteMovementRecord>,
        isAuthoritativeServerSnapshot: Boolean
    ) {
        if (isClearingInProgress) return
        val localMap = database.stockMovementDao().getAllMovementsList().associateBy { it.id }
        val remoteIds = mutableSetOf<Long>()

        for (rec in remoteRecords) {
            if (isClearingInProgress) return
            val id = rec.entity.id
            remoteIds.add(id)
            if (syncStore.isPendingDelete(SyncEntityType.MOVEMENT, id)) {
                continue
            }

            val isPendingLocal = syncStore.isPendingPush(SyncEntityType.MOVEMENT, id)
            val local = localMap[id]
            if (isPendingLocal && local != null) {
                if (rec.updatedAt <= local.updatedAt) {
                    continue
                }
            }

            if (!rec.entity.isDeleted) {
                database.stockMovementDao().insertMovement(rec.entity)
                syncStore.markKnownCloud(SyncEntityType.MOVEMENT, id)
                if (isPendingLocal && local != null && rec.updatedAt > local.updatedAt) {
                    syncStore.markPushSucceeded(SyncEntityType.MOVEMENT, id)
                }
            } else {
                database.stockMovementDao().deleteMovementById(id)
                syncStore.markRemovedFromCloud(SyncEntityType.MOVEMENT, id)
            }
        }

        if (isAuthoritativeServerSnapshot) {
            for ((localId, _) in localMap) {
                if (!remoteIds.contains(localId)) {
                    if (syncStore.isKnownCloud(SyncEntityType.MOVEMENT, localId) &&
                        !syncStore.isPendingPush(SyncEntityType.MOVEMENT, localId)
                    ) {
                        database.stockMovementDao().deleteMovementById(localId)
                        syncStore.markRemovedFromCloud(SyncEntityType.MOVEMENT, localId)
                    }
                }
            }
        }
    }

    internal suspend fun mergeRemoteDestinations(
        remoteRecords: List<RemoteDestinationRecord>,
        isAuthoritativeServerSnapshot: Boolean
    ) {
        if (isClearingInProgress) return
        val localList = database.destinationDao().getAllDestinationsList()
        val localIds = localList.map { it.id }.toSet()
        val remoteIds = mutableSetOf<Long>()

        for (rec in remoteRecords) {
            if (isClearingInProgress) return
            val id = rec.entity.id
            remoteIds.add(id)
            if (syncStore.isPendingDelete(SyncEntityType.DESTINATION, id)) {
                continue
            }
            if (syncStore.isPendingPush(SyncEntityType.DESTINATION, id) && localIds.contains(id)) {
                continue
            }
            database.destinationDao().insertDestination(rec.entity)
            syncStore.markKnownCloud(SyncEntityType.DESTINATION, id)
        }

        if (isAuthoritativeServerSnapshot) {
            for (ld in localList) {
                if (!remoteIds.contains(ld.id)) {
                    if (syncStore.isKnownCloud(SyncEntityType.DESTINATION, ld.id) &&
                        !syncStore.isPendingPush(SyncEntityType.DESTINATION, ld.id)
                    ) {
                        database.destinationDao().deleteDestinationById(ld.id)
                        syncStore.markRemovedFromCloud(SyncEntityType.DESTINATION, ld.id)
                    }
                }
            }
        }
    }

    // ==================== Diagnostic Utility ====================

    suspend fun runComprehensiveDiagnostic(): FirestoreDiagnosticReport = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val logList = mutableListOf<String>()
        fun log(msg: String, isError: Boolean = false) {
            val entry = "[${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())}] $msg"
            logList.add(entry)
            if (isError) {
                Log.e("FirestoreDiagnostic", msg)
            } else {
                Log.i("FirestoreDiagnostic", msg)
            }
        }

        log("========== بدء الفحص الشامل لاتصال وقواعد Firestore ==========")

        val user = auth.currentUser
        val authUid = user?.uid?.takeIf { it.isNotBlank() }
        val isAnonymous = user?.isAnonymous ?: true
        log("1. المصادقة (Google Auth): معرف المستخدم = ${authUid ?: "غير مسجل الدخول"} (مجهول: $isAnonymous)")

        if (authUid == null) {
            val totalLatency = System.currentTimeMillis() - startTime
            val errMsg = "يلزم تسجيل الدخول بحساب Google أولاً لتفعيل المزامنة السحابية."
            log("   ✗ $errMsg", isError = true)
            val report = FirestoreDiagnosticReport(
                timestamp = System.currentTimeMillis(),
                isConnected = false,
                connectionEngine = "None",
                latencyMs = totalLatency,
                authenticatedUserId = null,
                isAuthAnonymous = true,
                readPermissionGranted = false,
                readErrorMessage = errMsg,
                readSampleCount = 0,
                writePermissionGranted = false,
                writeErrorMessage = errMsg,
                writeVerifiedWithCleanup = false,
                listenersCount = 0,
                activeListeners = _activeListenersMap.value,
                allListenersHealthy = false,
                diagnosticSummaryArabic = errMsg,
                logMessages = logList
            )
            _diagnosticReport.value = report
            return@withContext report
        }

        val whId = try {
            ensureActiveWarehouseInitialized(authUid)
        } catch (e: Exception) {
            defaultWarehouseIdFor(authUid)
        }
        val memberCount = _activeWarehouseInfo.value?.memberUids?.size ?: 1
        log("   المستودع النشط: $whId (عدد الأعضاء المرتبطين: $memberCount)")

        var readSuccess = false
        var readErrMsg: String? = null
        var readCount = 0
        var engine = "None"
        val readPath = "warehouses/$whId/products"
        try {
            log("2. فحص صلاحية القراءة (Read Permission Test: $readPath)...")
            val snapshot = withTimeoutOrNull(8000) {
                productsCol(whId).limit(5).get(Source.SERVER).await()
            }
            if (snapshot != null) {
                readSuccess = true
                readCount = snapshot.size()
                engine = "Firestore SDK ($databaseId)"
                log("   ✓ نجحت القراءة عبر Firestore SDK. تم جلب $readCount مستندات.")
            } else {
                readErrMsg = "انتهت مهلة الاتصال بالخادم (Timeout)"
                log("   ✗ $readErrMsg", isError = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, readPath)
            val msg = e.localizedMessage ?: e.message ?: "Unknown Read Error"
            readSuccess = false
            readErrMsg = msg
            log("   ✗ خطأ أثناء فحص صلاحية القراءة: $msg", isError = true)
        }

        var writeSuccess = false
        var writeErrMsg: String? = null
        var writeVerifiedWithCleanup = false
        val probeId = "health_probe_${System.currentTimeMillis()}"
        val probePath = "warehouses/$whId/health_probes/$probeId"
        try {
            log("3. فحص صلاحية الكتابة والحذف (Write & Delete Test: $probePath)...")
            val probeData = mapOf(
                "userId" to authUid,
                "probeId" to probeId,
                "createdAt" to FieldValue.serverTimestamp()
            )
            withTimeoutOrNull(8000) {
                val probeRef = healthProbesCol(whId).document(probeId)
                probeRef.set(probeData).await()
                probeRef.delete().await()
                writeSuccess = true
                writeVerifiedWithCleanup = true
            }
            if (writeSuccess) {
                log("   ✓ نجحت الكتابة والحذف الفوري عبر Firestore SDK.")
            } else {
                writeErrMsg = "انتهت مهلة اختبار الكتابة (Timeout)"
                log("   ✗ $writeErrMsg", isError = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, probePath)
            val msg = e.localizedMessage ?: e.message ?: "Unknown Write Error"
            writeSuccess = false
            writeErrMsg = msg
            log("   ✗ خطأ أثناء فحص صلاحية الكتابة: $msg", isError = true)
        }

        log("4. فحص تهيئة مستمعات المجموعات في طبقة المستودع (Collection Listeners)...")
        startRealtimeListenersSuspended(authUid)
        val currentListeners = _activeListenersMap.value
        val activeCount = synchronized(listenerLock) { collectionListeners.size }
        val allListenersActive = currentListeners.values.all { it } && activeCount >= 4
        log("   مستمعات المجموعات المسجلة: $activeCount / 4")
        currentListeners.forEach { (col, active) ->
            log("   - مجموعة [$col]: ${if (active) "نشطة وتستمع للتحديثات ✓" else "غير نشطة ✗"}")
        }

        val totalLatency = System.currentTimeMillis() - startTime
        val isOverallHealthy = readSuccess && writeSuccess && writeVerifiedWithCleanup && allListenersActive

        val summaryArabic = buildString {
            if (isOverallHealthy) {
                append("جميع خدمات المزامنة التلقائية في Firestore تعمل بشكل سليم.\n")
                append("• المستودع النشط: $whId ($memberCount أجهزة/حسابات)\n")
                append("• الاتصال: متصل عبر $engine (زمن الاستجابة: ${totalLatency}ms)\n")
                append("• صلاحيات القراءة والكتابة: مفعلة ومؤكدة ($readCount أصناف)\n")
                append("• المستمعات اللحظية: 4 مجموعات نشطة ومسجلة.")
            } else {
                append("تم رصد بعض الملاحظات في الفحص:\n")
                if (!readSuccess) append("• مشكلة في القراءة: $readErrMsg\n")
                if (!writeSuccess) append("• مشكلة في الكتابة: $writeErrMsg\n")
                if (!allListenersActive) append("• بعض مستمعات المجموعات غير نشطة ($activeCount/4)\n")
            }
        }

        log("========== اكتمل الفحص الشامل في ${totalLatency}ms (الحالة: ${if (isOverallHealthy) "سليم" else "تنبيه"}) ==========")

        val report = FirestoreDiagnosticReport(
            timestamp = System.currentTimeMillis(),
            isConnected = readSuccess,
            connectionEngine = engine,
            latencyMs = totalLatency,
            authenticatedUserId = authUid,
            isAuthAnonymous = isAnonymous,
            readPermissionGranted = readSuccess,
            readErrorMessage = readErrMsg,
            readSampleCount = readCount,
            writePermissionGranted = writeSuccess,
            writeErrorMessage = writeErrMsg,
            writeVerifiedWithCleanup = writeVerifiedWithCleanup,
            listenersCount = activeCount,
            activeListeners = currentListeners,
            allListenersHealthy = allListenersActive,
            diagnosticSummaryArabic = summaryArabic,
            logMessages = logList
        )

        _diagnosticReport.value = report
        if (readSuccess) {
            _syncDiagnostic.value = CloudSyncDiagnostic.Connected
        }
        report
    }

    // ==================== SDK Pull Engine (Parallelized) ====================

    suspend fun pullAllFromCloud(): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        _isSyncing.value = true
        _syncError.value = null
        try {
            syncMutex.withLock {
                pullAllFromCloudLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val diag = parseErrorToDiagnostic(e)
            _syncDiagnostic.value = diag
            _syncError.value = e.localizedMessage ?: e.message
            Log.e("FirebaseSync", "pullAllFromCloud error", e)
            false
        } finally {
            _isSyncing.value = false
        }
    }

    private suspend fun pullAllFromCloudLocked(): Boolean {
        if (isClearingInProgress) return false
        val uid = requireUserId()
        val whId = ensureActiveWarehouseInitialized(uid)

        // Refresh warehouse info so memberUids is up-to-date
        val whSnap = getDocServerOrDefault(warehouseDoc(whId))
        val latestWhInfo = whSnap?.let { parseWarehouseInfo(it) }?.also { info ->
            _activeWarehouseInfo.value = info
        }

        val (prodDocs, varDocs, moveDocs, destDocs) = coroutineScope {
            val p = async { productsCol(whId).get(Source.SERVER).await() }
            val v = async { variantsCol(whId).get(Source.SERVER).await() }
            val m = async { movementsCol(whId).get(Source.SERVER).await() }
            val d = async { destinationsCol(whId).get(Source.SERVER).await() }
            listOf(p.await(), v.await(), m.await(), d.await())
        }.let { Quad(it[0], it[1], it[2], it[3]) }

        val prodRecords = prodDocs.documents.mapNotNull { parseProductDoc(it) }
        mergeRemoteProducts(prodRecords, isAuthoritativeServerSnapshot = !prodDocs.metadata.isFromCache && !prodDocs.metadata.hasPendingWrites())

        val varRecords = varDocs.documents.mapNotNull { parseVariantDoc(it) }
        mergeRemoteVariants(varRecords, isAuthoritativeServerSnapshot = !varDocs.metadata.isFromCache && !varDocs.metadata.hasPendingWrites())

        val moveRecords = moveDocs.documents.mapNotNull { parseMovementDoc(it) }
        mergeRemoteMovements(moveRecords, isAuthoritativeServerSnapshot = !moveDocs.metadata.isFromCache && !moveDocs.metadata.hasPendingWrites())

        val destRecords = destDocs.documents.mapNotNull { parseDestinationDoc(it) }
        mergeRemoteDestinations(destRecords, isAuthoritativeServerSnapshot = !destDocs.metadata.isFromCache && !destDocs.metadata.hasPendingWrites())

        if (latestWhInfo != null && uid in latestWhInfo.memberUids && latestWhInfo.memberUids.size > 1) {
            val allDocs = prodDocs.documents + varDocs.documents + moveDocs.documents + destDocs.documents
            val memberList = latestWhInfo.memberUids
            scope.launch {
                memberBackfillMutex.withLock {
                    backfillMissingMemberUidsFromDocs(allDocs, memberList)
                }
            }
        }

        _lastSyncTimestamp.value = System.currentTimeMillis()
        _syncDiagnostic.value = CloudSyncDiagnostic.Connected
        _syncError.value = null
        return true
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    // ==================== Push & Delete Operations (Create vs Partial Update) ====================

    private fun normalizeNonEmpty(value: String, fallback: String, maxLen: Int): String {
        val trimmed = value.trim()
        return (if (trimmed.isEmpty()) fallback else trimmed).take(maxLen)
    }

    private suspend fun upsertWarehouseDoc(
        docRef: DocumentReference,
        uid: String,
        memberUids: List<String>,
        mutableFields: Map<String, Any>,
        createOnlyFields: Map<String, Any>
    ): Boolean {
        val updatePayload = mutableFields + mapOf(
            "memberUids" to FieldValue.arrayUnion(*memberUids.toTypedArray())
        )
        val createPayload = mutableFields + createOnlyFields + mapOf(
            "userId" to uid,
            "memberUids" to memberUids,
            "createdAt" to FieldValue.serverTimestamp()
        )
        return withTimeoutOrNull(12_000) {
            val serverSnap = try {
                docRef.get(Source.SERVER).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                docRef.get(Source.DEFAULT).await()
            }

            if (serverSnap.exists()) {
                docRef.update(updatePayload).await()
            } else {
                try {
                    docRef.set(createPayload).await()
                } catch (e: FirebaseFirestoreException) {
                    if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                        // Retry as update in case another device created the same doc concurrently
                        val recheck = try { docRef.get(Source.SERVER).await() } catch (_: Exception) { null }
                        if (recheck?.exists() == true) {
                            docRef.update(updatePayload).await()
                        } else {
                            throw e
                        }
                    } else {
                        throw e
                    }
                }
            }
            true
        } ?: false
    }

    suspend fun pushProduct(product: ProductEntity): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingPush(SyncEntityType.PRODUCT, product.id)
        var docPath = "warehouses/unauthenticated/products/${product.id}"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val memberUids = currentMemberUids(uid)
            val docRef = productsCol(whId).document(product.id.toString())
            docPath = docRef.path
            val updatedAtMillis = if (product.updatedAt > 0L) product.updatedAt else System.currentTimeMillis()

            val mutableFields = mapOf<String, Any>(
                "nameArabic" to normalizeNonEmpty(product.nameArabic, "مصحف شريف", 200),
                "nameFrench" to product.nameFrench.trim().take(200),
                "category" to normalizeNonEmpty(product.category, "مصحف شريف", 100),
                "formatType" to normalizeNonEmpty(product.formatType, "عادي", 100),
                "unit" to normalizeNonEmpty(product.unit, "نسخة", 60),
                "packageQuantity" to product.packageQuantity.coerceIn(0, 1_000_000),
                "minimumStock" to product.minimumStock.coerceIn(0, 10_000_000),
                "initialStock" to product.initialStock.coerceIn(0, 100_000_000),
                "notes" to product.notes.trim().take(1000),
                "active" to product.active,
                "updatedAtMillis" to updatedAtMillis,
                "updatedAt" to FieldValue.serverTimestamp()
            )

            val ok = upsertWarehouseDoc(
                docRef = docRef,
                uid = uid,
                memberUids = memberUids,
                mutableFields = mutableFields,
                createOnlyFields = mapOf("localId" to product.id)
            )
            if (!ok) return@withContext false

            syncStore.markPushSucceeded(SyncEntityType.PRODUCT, product.id)
            _syncDiagnostic.value = CloudSyncDiagnostic.Connected
            _syncError.value = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            false
        }
    }

    suspend fun deleteProduct(productId: Long): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingDelete(SyncEntityType.PRODUCT, productId)
        var docPath = "warehouses/unauthenticated/products/$productId"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val docRef = productsCol(whId).document(productId.toString())
            docPath = docRef.path
            withTimeoutOrNull(8000) {
                docRef.delete().await()
                true
            } ?: return@withContext false
            syncStore.markDeleteSucceeded(SyncEntityType.PRODUCT, productId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            false
        }
    }

    suspend fun pushVariant(variant: ProductVariantEntity): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingPush(SyncEntityType.VARIANT, variant.id)
        var docPath = "warehouses/unauthenticated/variants/${variant.id}"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val memberUids = currentMemberUids(uid)
            val docRef = variantsCol(whId).document(variant.id.toString())
            docPath = docRef.path
            val updatedAtMillis = System.currentTimeMillis()

            val mutableFields = mapOf<String, Any>(
                "nameArabic" to normalizeNonEmpty(variant.nameArabic, "نسخة", 200),
                "nameFrench" to variant.nameFrench.trim().take(200),
                "code" to variant.code.trim().take(60),
                "initialStock" to variant.initialStock.coerceIn(0, 100_000_000),
                "minimumStock" to variant.minimumStock.coerceIn(0, 10_000_000),
                "packageQuantity" to variant.packageQuantity.coerceIn(0, 1_000_000),
                "notes" to variant.notes.trim().take(1000),
                "active" to variant.active,
                "updatedAtMillis" to updatedAtMillis,
                "updatedAt" to FieldValue.serverTimestamp()
            )

            val ok = upsertWarehouseDoc(
                docRef = docRef,
                uid = uid,
                memberUids = memberUids,
                mutableFields = mutableFields,
                createOnlyFields = mapOf("localId" to variant.id, "productId" to variant.productId)
            )
            if (!ok) return@withContext false

            syncStore.markPushSucceeded(SyncEntityType.VARIANT, variant.id)
            _syncDiagnostic.value = CloudSyncDiagnostic.Connected
            _syncError.value = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            false
        }
    }

    suspend fun deleteVariant(variantId: Long): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingDelete(SyncEntityType.VARIANT, variantId)
        var docPath = "warehouses/unauthenticated/variants/$variantId"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val docRef = variantsCol(whId).document(variantId.toString())
            docPath = docRef.path
            withTimeoutOrNull(8000) {
                docRef.delete().await()
                true
            } ?: return@withContext false
            syncStore.markDeleteSucceeded(SyncEntityType.VARIANT, variantId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            false
        }
    }

    suspend fun pushMovement(movement: StockMovementEntity): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingPush(SyncEntityType.MOVEMENT, movement.id)
        var docPath = "warehouses/unauthenticated/movements/${movement.id}"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val memberUids = currentMemberUids(uid)
            val docRef = movementsCol(whId).document(movement.id.toString())
            docPath = docRef.path
            val updatedAtMillis = if (movement.updatedAt > 0L) movement.updatedAt else System.currentTimeMillis()
            val safeMovementType = if (movement.movementType in setOf("STOCK_IN", "STOCK_OUT", "ADJUSTMENT", "OPENING_BALANCE")) {
                movement.movementType
            } else {
                "STOCK_IN"
            }

            @Suppress("UNCHECKED_CAST")
            val mutableFields = mapOf<String, Any?>(
                "variantId" to movement.variantId?.takeIf { it > 0L },
                "movementType" to safeMovementType,
                "quantity" to movement.quantity.coerceIn(-100_000_000, 100_000_000),
                "packageCount" to movement.packageCount.coerceIn(0, 10_000_000),
                "dateMillis" to movement.dateMillis.coerceAtLeast(0L),
                "dateFormatted" to movement.dateFormatted.trim().take(40),
                "source" to movement.source.trim().take(250),
                "destinationId" to movement.destinationId?.takeIf { it > 0L },
                "destinationName" to movement.destinationName.trim().take(250),
                "destinationType" to movement.destinationType.trim().take(100),
                "reason" to movement.reason.trim().take(400),
                "responsiblePerson" to movement.responsiblePerson.trim().take(200),
                "referenceNumber" to movement.referenceNumber.trim().take(120),
                "notes" to movement.notes.trim().take(1000),
                "isReversed" to movement.isReversed,
                "reversedByMovementId" to movement.reversedByMovementId?.takeIf { it > 0L },
                "isDeleted" to movement.isDeleted,
                "updatedAtMillis" to updatedAtMillis,
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null } as Map<String, Any>

            val ok = upsertWarehouseDoc(
                docRef = docRef,
                uid = uid,
                memberUids = memberUids,
                mutableFields = mutableFields,
                createOnlyFields = mapOf("localId" to movement.id, "productId" to movement.productId)
            )
            if (!ok) return@withContext false

            syncStore.markPushSucceeded(SyncEntityType.MOVEMENT, movement.id)
            _syncDiagnostic.value = CloudSyncDiagnostic.Connected
            _syncError.value = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            false
        }
    }

    suspend fun deleteMovement(movementId: Long): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingDelete(SyncEntityType.MOVEMENT, movementId)
        var docPath = "warehouses/unauthenticated/movements/$movementId"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val docRef = movementsCol(whId).document(movementId.toString())
            docPath = docRef.path
            withTimeoutOrNull(8000) {
                docRef.delete().await()
                true
            } ?: return@withContext false
            syncStore.markDeleteSucceeded(SyncEntityType.MOVEMENT, movementId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            false
        }
    }

    suspend fun pushDestination(destination: DestinationEntity): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingPush(SyncEntityType.DESTINATION, destination.id)
        var docPath = "warehouses/unauthenticated/destinations/${destination.id}"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val memberUids = currentMemberUids(uid)
            val docRef = destinationsCol(whId).document(destination.id.toString())
            docPath = docRef.path
            val updatedAtMillis = System.currentTimeMillis()

            val mutableFields = mapOf<String, Any>(
                "name" to normalizeNonEmpty(destination.name, "جهة توزيع", 250),
                "type" to normalizeNonEmpty(destination.type, "مسجد", 100),
                "commune" to destination.commune.trim().take(150),
                "province" to destination.province.trim().take(150),
                "address" to destination.address.trim().take(400),
                "contactPerson" to destination.contactPerson.trim().take(150),
                "phone" to destination.phone.trim().take(40),
                "notes" to destination.notes.trim().take(1000),
                "updatedAtMillis" to updatedAtMillis,
                "updatedAt" to FieldValue.serverTimestamp()
            )

            val ok = upsertWarehouseDoc(
                docRef = docRef,
                uid = uid,
                memberUids = memberUids,
                mutableFields = mutableFields,
                createOnlyFields = mapOf("localId" to destination.id)
            )
            if (!ok) return@withContext false

            syncStore.markPushSucceeded(SyncEntityType.DESTINATION, destination.id)
            _syncDiagnostic.value = CloudSyncDiagnostic.Connected
            _syncError.value = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            false
        }
    }

    suspend fun deleteDestination(destinationId: Long): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress) return@withContext false
        syncStore.markPendingDelete(SyncEntityType.DESTINATION, destinationId)
        var docPath = "warehouses/unauthenticated/destinations/$destinationId"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val docRef = destinationsCol(whId).document(destinationId.toString())
            docPath = docRef.path
            withTimeoutOrNull(8000) {
                docRef.delete().await()
                true
            } ?: return@withContext false
            syncStore.markDeleteSucceeded(SyncEntityType.DESTINATION, destinationId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            false
        }
    }

    suspend fun syncUserProfile(profile: UserProfile): Result<Unit> = withContext(Dispatchers.IO) {
        var docPath = "users/${currentUidOrNull() ?: "unauthenticated"}"
        try {
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid, profile.fullName)
            val docRef = userDoc(uid)
            docPath = docRef.path
            val safeName = normalizeNonEmpty(profile.fullName, "المكلف بالمستودع", 120)
            val snapRes = getDocWithOrigin(docRef)
            val snap = snapRes.snapshot
            if (snap != null && snap.exists()) {
                val updateFields = mutableMapOf<String, Any>(
                    "fullName" to safeName,
                    "jobTitle" to profile.role.trim().take(120),
                    "email" to profile.email.trim().take(160),
                    "phone" to profile.phone.trim().take(40),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                // NEVER overwrite an existing activeWarehouseId on /users/{uid} during profile sync!
                if (snap.getString("activeWarehouseId").isNullOrBlank()) {
                    updateFields["activeWarehouseId"] = whId
                }
                docRef.update(updateFields).await()
            } else if (snapRes.isFromServer) {
                val createPayload = mapOf(
                    "userId" to uid,
                    "fullName" to safeName,
                    "jobTitle" to profile.role.trim().take(120),
                    "email" to profile.email.trim().take(160),
                    "phone" to profile.phone.trim().take(40),
                    "activeWarehouseId" to whId,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createPayload).await()
            }
            // Keep member display name synced cleanly inside active warehouse
            try {
                val memberRef = warehouseMemberDoc(whId, uid)
                val memberSnap = getDocServerOrDefault(memberRef)
                if (memberSnap != null && memberSnap.exists() && memberSnap.getString("fullName") != safeName) {
                    memberRef.update(
                        mapOf(
                            "fullName" to safeName,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            } catch (_: Exception) {
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    private suspend fun pushPendingLocalChanges(allowUntracked: Boolean = true) {
        if (isClearingInProgress || currentUidOrNull() == null) return

        for (id in syncStore.getPendingDeleteIds(SyncEntityType.MOVEMENT)) {
            deleteMovement(id)
        }
        for (id in syncStore.getPendingDeleteIds(SyncEntityType.VARIANT)) {
            deleteVariant(id)
        }
        for (id in syncStore.getPendingDeleteIds(SyncEntityType.PRODUCT)) {
            deleteProduct(id)
        }
        for (id in syncStore.getPendingDeleteIds(SyncEntityType.DESTINATION)) {
            deleteDestination(id)
        }

        val products = database.productDao().getAllProductsList()
        for (p in products) {
            if (isClearingInProgress) return
            if (!syncStore.isPendingDelete(SyncEntityType.PRODUCT, p.id) &&
                (syncStore.isPendingPush(SyncEntityType.PRODUCT, p.id) || (allowUntracked && !syncStore.isKnownCloud(SyncEntityType.PRODUCT, p.id)))
            ) {
                if (p.active) pushProduct(p)
            }
        }

        val variants = database.productVariantDao().getAllVariantsList()
        for (v in variants) {
            if (isClearingInProgress) return
            if (!syncStore.isPendingDelete(SyncEntityType.VARIANT, v.id) &&
                (syncStore.isPendingPush(SyncEntityType.VARIANT, v.id) || (allowUntracked && !syncStore.isKnownCloud(SyncEntityType.VARIANT, v.id)))
            ) {
                if (v.active) pushVariant(v)
            }
        }

        val movements = database.stockMovementDao().getAllMovementsList()
        for (m in movements) {
            if (isClearingInProgress) return
            if (!syncStore.isPendingDelete(SyncEntityType.MOVEMENT, m.id) &&
                (syncStore.isPendingPush(SyncEntityType.MOVEMENT, m.id) || (allowUntracked && !syncStore.isKnownCloud(SyncEntityType.MOVEMENT, m.id)))
            ) {
                if (!m.isDeleted || syncStore.isPendingPush(SyncEntityType.MOVEMENT, m.id)) {
                    pushMovement(m)
                }
            }
        }

        val destinations = database.destinationDao().getAllDestinationsList()
        for (d in destinations) {
            if (isClearingInProgress) return
            if (!syncStore.isPendingDelete(SyncEntityType.DESTINATION, d.id) &&
                (syncStore.isPendingPush(SyncEntityType.DESTINATION, d.id) || (allowUntracked && !syncStore.isKnownCloud(SyncEntityType.DESTINATION, d.id)))
            ) {
                pushDestination(d)
            }
        }
    }

    suspend fun pushAllToCloud() = withContext(Dispatchers.IO) {
        if (currentUidOrNull() == null) return@withContext
        try {
            ensureActiveWarehouseInitialized()
            for (p in database.productDao().getActiveProductsList()) pushProduct(p)
            for (v in database.productVariantDao().getAllVariantsList()) pushVariant(v)
            for (m in database.stockMovementDao().getAllActiveMovementsList()) pushMovement(m)
            for (d in database.destinationDao().getAllDestinationsList()) pushDestination(d)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("FirebaseSync", "pushAllToCloud error", e)
        }
    }

    suspend fun clearAllCloudData() = withContext(Dispatchers.IO) {
        isClearingInProgress = true
        try {
            stopListeners()
            val uid = requireUserId()
            val whId = ensureActiveWarehouseInitialized(uid)
            val queries = listOf(
                "products" to productsCol(whId),
                "variants" to variantsCol(whId),
                "movements" to movementsCol(whId),
                "destinations" to destinationsCol(whId),
                "health_probes" to healthProbesCol(whId).whereEqualTo("userId", uid)
            )
            for ((col, query) in queries) {
                var attempts = 0
                while (attempts < 3) {
                    attempts++
                    val colPath = "warehouses/$whId/$col"
                    try {
                        val snapshot = query.get(Source.SERVER).await()
                        if (snapshot.isEmpty) break

                        val batch = firestore.batch()
                        for (doc in snapshot.documents) {
                            batch.delete(doc.reference)
                        }
                        batch.commit().await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.DELETE, colPath)
                    }
                }
            }
            syncStore.clearAll()
            _lastSyncTimestamp.value = System.currentTimeMillis()
            _syncDiagnostic.value = CloudSyncDiagnostic.Connected
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("FirebaseSync", "clearAllCloudData critical error", e)
            throw e
        } finally {
            delay(1000)
            isClearingInProgress = false
        }
    }

    suspend fun hardDeleteAllCollections() = clearAllCloudData()

    // ==================== Unit-Testable Merge Helper (Kept for FirebaseSyncProtectionTest) ====================

    private fun optFirestoreLong(fields: JSONObject, key: String): Long? {
        val obj = fields.optJSONObject(key) ?: return null
        if (obj.has("nullValue")) return null
        if (obj.has("integerValue")) {
            return obj.optString("integerValue").toLongOrNull() ?: obj.optLong("integerValue", 0L)
        }
        if (obj.has("doubleValue")) {
            return obj.optDouble("doubleValue").toLong()
        }
        return null
    }

    private fun optFirestoreInt(fields: JSONObject, key: String): Int? = optFirestoreLong(fields, key)?.toInt()

    private fun optFirestoreString(fields: JSONObject, key: String): String? {
        val obj = fields.optJSONObject(key) ?: return null
        if (obj.has("nullValue")) return null
        return if (obj.has("stringValue")) obj.optString("stringValue") else null
    }

    private fun optFirestoreBoolean(fields: JSONObject, key: String): Boolean? {
        val obj = fields.optJSONObject(key) ?: return null
        if (obj.has("nullValue")) return null
        return if (obj.has("booleanValue")) obj.optBoolean("booleanValue") else null
    }

    internal suspend fun pullAllFromRestApiWithFetcher(
        fetcher: suspend (String) -> List<JSONObject>?
    ): Boolean {
        if (isClearingInProgress) return false
        var allSucceeded = true

        try {
            val prodDocs = fetcher("products")
            if (prodDocs != null) {
                val remoteRecords = prodDocs.mapNotNull { doc ->
                    val fields = doc.optJSONObject("fields") ?: return@mapNotNull null
                    val idVal = optFirestoreLong(fields, "localId")
                        ?: optFirestoreLong(fields, "id")
                        ?: doc.optString("name").substringAfterLast("/").toLongOrNull()
                        ?: return@mapNotNull null
                    val active = optFirestoreBoolean(fields, "active") ?: true
                    val updatedAt = optFirestoreLong(fields, "updatedAtMillis")
                        ?: optFirestoreLong(fields, "updatedAt")
                        ?: 0L
                    RemoteProductRecord(
                        entity = ProductEntity(
                            id = idVal,
                            nameArabic = optFirestoreString(fields, "nameArabic") ?: "",
                            nameFrench = optFirestoreString(fields, "nameFrench") ?: "",
                            category = optFirestoreString(fields, "category") ?: "مصحف شريف",
                            formatType = optFirestoreString(fields, "formatType") ?: "عادي",
                            unit = optFirestoreString(fields, "unit") ?: "نسخة",
                            packageQuantity = optFirestoreInt(fields, "packageQuantity") ?: 1,
                            minimumStock = optFirestoreInt(fields, "minimumStock") ?: 0,
                            initialStock = optFirestoreInt(fields, "initialStock") ?: 0,
                            notes = optFirestoreString(fields, "notes") ?: "",
                            active = active,
                            updatedAt = if (updatedAt > 0L) updatedAt else System.currentTimeMillis()
                        ),
                        updatedAt = updatedAt
                    )
                }
                mergeRemoteProducts(remoteRecords, isAuthoritativeServerSnapshot = true)
            } else {
                allSucceeded = false
            }

            val varDocs = fetcher("variants")
            if (varDocs != null) {
                val remoteRecords = varDocs.mapNotNull { doc ->
                    val fields = doc.optJSONObject("fields") ?: return@mapNotNull null
                    val idVal = optFirestoreLong(fields, "localId")
                        ?: optFirestoreLong(fields, "id")
                        ?: doc.optString("name").substringAfterLast("/").toLongOrNull()
                        ?: return@mapNotNull null
                    val active = optFirestoreBoolean(fields, "active") ?: true
                    val updatedAt = optFirestoreLong(fields, "updatedAtMillis")
                        ?: optFirestoreLong(fields, "updatedAt")
                        ?: 0L
                    RemoteVariantRecord(
                        entity = ProductVariantEntity(
                            id = idVal,
                            productId = optFirestoreLong(fields, "productId") ?: 0L,
                            nameArabic = optFirestoreString(fields, "nameArabic") ?: "",
                            nameFrench = optFirestoreString(fields, "nameFrench") ?: "",
                            code = optFirestoreString(fields, "code") ?: "",
                            initialStock = optFirestoreInt(fields, "initialStock") ?: 0,
                            minimumStock = optFirestoreInt(fields, "minimumStock") ?: 20,
                            packageQuantity = optFirestoreInt(fields, "packageQuantity") ?: 10,
                            notes = optFirestoreString(fields, "notes") ?: "",
                            active = active
                        ),
                        updatedAt = updatedAt
                    )
                }
                mergeRemoteVariants(remoteRecords, isAuthoritativeServerSnapshot = true)
            } else {
                allSucceeded = false
            }

            val moveDocs = fetcher("movements")
            if (moveDocs != null) {
                val remoteRecords = moveDocs.mapNotNull { doc ->
                    val fields = doc.optJSONObject("fields") ?: return@mapNotNull null
                    val idVal = optFirestoreLong(fields, "localId")
                        ?: optFirestoreLong(fields, "id")
                        ?: doc.optString("name").substringAfterLast("/").toLongOrNull()
                        ?: return@mapNotNull null
                    val isDel = optFirestoreBoolean(fields, "isDeleted") ?: false
                    val updatedAt = optFirestoreLong(fields, "updatedAtMillis")
                        ?: optFirestoreLong(fields, "updatedAt")
                        ?: 0L
                    val vId = optFirestoreLong(fields, "variantId")
                    val dId = optFirestoreLong(fields, "destinationId")
                    val revId = optFirestoreLong(fields, "reversedByMovementId")
                    RemoteMovementRecord(
                        entity = StockMovementEntity(
                            id = idVal,
                            productId = optFirestoreLong(fields, "productId") ?: 0L,
                            variantId = if (vId != null && vId > 0) vId else null,
                            movementType = optFirestoreString(fields, "movementType") ?: "STOCK_IN",
                            quantity = optFirestoreInt(fields, "quantity") ?: 0,
                            packageCount = optFirestoreInt(fields, "packageCount") ?: 0,
                            dateMillis = optFirestoreLong(fields, "dateMillis") ?: System.currentTimeMillis(),
                            dateFormatted = optFirestoreString(fields, "dateFormatted") ?: "",
                            source = optFirestoreString(fields, "source") ?: "",
                            destinationId = if (dId != null && dId > 0) dId else null,
                            destinationName = optFirestoreString(fields, "destinationName") ?: "",
                            destinationType = optFirestoreString(fields, "destinationType") ?: "",
                            reason = optFirestoreString(fields, "reason") ?: "",
                            responsiblePerson = optFirestoreString(fields, "responsiblePerson") ?: "",
                            referenceNumber = optFirestoreString(fields, "referenceNumber") ?: "",
                            notes = optFirestoreString(fields, "notes") ?: "",
                            isReversed = optFirestoreBoolean(fields, "isReversed") ?: false,
                            reversedByMovementId = if (revId != null && revId > 0) revId else null,
                            isDeleted = isDel,
                            updatedAt = if (updatedAt > 0L) updatedAt else System.currentTimeMillis()
                        ),
                        updatedAt = updatedAt
                    )
                }
                mergeRemoteMovements(remoteRecords, isAuthoritativeServerSnapshot = true)
            } else {
                allSucceeded = false
            }

            val destDocs = fetcher("destinations")
            if (destDocs != null) {
                val remoteRecords = destDocs.mapNotNull { doc ->
                    val fields = doc.optJSONObject("fields") ?: return@mapNotNull null
                    val idVal = optFirestoreLong(fields, "localId")
                        ?: optFirestoreLong(fields, "id")
                        ?: doc.optString("name").substringAfterLast("/").toLongOrNull()
                        ?: return@mapNotNull null
                    val updatedAt = optFirestoreLong(fields, "updatedAtMillis")
                        ?: optFirestoreLong(fields, "updatedAt")
                        ?: 0L
                    RemoteDestinationRecord(
                        entity = DestinationEntity(
                            id = idVal,
                            name = optFirestoreString(fields, "name") ?: "",
                            type = optFirestoreString(fields, "type") ?: "مسجد",
                            commune = optFirestoreString(fields, "commune") ?: "",
                            province = optFirestoreString(fields, "province") ?: "",
                            address = optFirestoreString(fields, "address") ?: "",
                            contactPerson = optFirestoreString(fields, "contactPerson") ?: "",
                            phone = optFirestoreString(fields, "phone") ?: "",
                            notes = optFirestoreString(fields, "notes") ?: ""
                        ),
                        updatedAt = updatedAt
                    )
                }
                mergeRemoteDestinations(remoteRecords, isAuthoritativeServerSnapshot = true)
            } else {
                allSucceeded = false
            }

            if (allSucceeded) {
                _lastSyncTimestamp.value = System.currentTimeMillis()
                _syncDiagnostic.value = CloudSyncDiagnostic.Connected
                _syncError.value = null
            }
            return allSucceeded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("FirebaseSync", "pullAllFromRestApiWithFetcher error", e)
            return false
        }
    }

    // ==================== Bidirectional Sync ====================

    suspend fun fullBidirectionalSync(): Boolean = withContext(Dispatchers.IO) {
        if (isClearingInProgress || currentUidOrNull() == null) return@withContext false
        _isSyncing.value = true
        _syncError.value = null
        try {
            val uid = currentUidOrNull() ?: return@withContext false
            startRealtimeListenersSuspended(uid)
            syncMutex.withLock {
                if (isClearingInProgress || currentUidOrNull() == null) return@withLock false
                ensureActiveWarehouseInitialized(uid)
                val pullSucceeded = withTimeoutOrNull(25_000) {
                    pullAllFromCloudLocked()
                } ?: false
                pushPendingLocalChanges(allowUntracked = pullSucceeded)
                pullSucceeded
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val diag = parseErrorToDiagnostic(e)
            _syncDiagnostic.value = diag
            _syncError.value = e.localizedMessage ?: e.message
            Log.w("FirebaseSync", "fullBidirectionalSync notice: ${e.message}")
            false
        } finally {
            _isSyncing.value = false
        }
    }

    private var isAutoSyncRunning = false
    private var autoSyncJob: Job? = null

    fun startAutoSync() {
        if (isAutoSyncRunning && autoSyncJob?.isActive == true) return
        isAutoSyncRunning = true
        autoSyncJob = scope.launch {
            while (true) {
                delay(15_000)
                if (isClearingInProgress || currentUidOrNull() == null) continue
                try {
                    fullBidirectionalSync()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("FirebaseSync", "Auto sync cycle notice: ${e.message}")
                }
            }
        }
    }

    fun stopCloudSync() {
        autoSyncJob?.cancel()
        autoSyncJob = null
        isAutoSyncRunning = false
        stopListeners()
    }
}
