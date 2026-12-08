package com.example.ui

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.db.AppDatabase
import com.example.data.entity.AuditLogEntity
import com.example.data.entity.DestinationEntity
import com.example.data.entity.ProductEntity
import com.example.data.entity.ProductVariantEntity
import com.example.data.entity.StockMovementEntity
import com.example.data.model.CalculatedProductStock
import com.example.data.model.CloudSyncState
import com.example.data.model.DashboardSummary
import com.example.data.model.PeriodStockResult
import com.example.data.model.StockCalculator
import com.example.data.model.StockHistoryPoint
import com.example.data.model.UserProfile
import com.example.data.repository.StockRepository
import com.example.data.sync.CloudSyncDiagnostic
import com.example.utils.BackupHelper
import com.example.utils.ExcelImportHelper
import com.example.utils.ImportRowRaw
import com.example.utils.ReportExporter
import com.example.utils.ValidatedImportRow
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class AppScreen {
    DASHBOARD,
    STOCK,
    MOVEMENTS,
    REPORTS,
    SETTINGS,
    PRODUCT_DETAIL,
    STOCK_IN_FORM,
    STOCK_OUT_FORM,
    ADJUSTMENT_FORM,
    EXCEL_IMPORT_WIZARD,
    AUDIT_LOG_VIEW,
    ADD_PRODUCT_FORM,
    DESTINATIONS_MANAGE,
    USER_PROFILE_MANAGE,
    SIGN_UP_ONBOARDING
}

class StockViewModel(
    val repository: StockRepository,
    private val database: AppDatabase,
    private val prefs: SharedPreferences,
    private val currentUserId: String
) : ViewModel() {

    companion object {
        val MASTER_ADMIN_CODES = setOf("2026", "ADMIN2026", "MUSHAF2026", "ADMIN@2026")
    }

    private val previousSavedUid: String = prefs.getString("user_id", "") ?: ""
    @Volatile
    private var initialStartupCompleted = false
    @Volatile
    private var lastForegroundSyncMs: Long = 0L

    private val _currentUser = MutableStateFlow(buildInitialUserProfile())
    val currentUser: StateFlow<UserProfile> = _currentUser.asStateFlow()

    private fun buildInitialUserProfile(): UserProfile {
        val authUser = try { Firebase.auth.currentUser } catch (_: Exception) { null }
        val savedUid = prefs.getString("user_id", "") ?: ""
        val isSameUser = savedUid == currentUserId

        val pendingName = prefs.getString("pending_full_name", "")?.trim().orEmpty()
        val pendingRole = prefs.getString("pending_job_title", "")?.trim().orEmpty()
        val pendingPhone = prefs.getString("pending_phone", "")?.trim().orEmpty()
        val pendingAdminCode = prefs.getString("pending_admin_code", "")?.trim().orEmpty()

        val resolvedName = pendingName.ifBlank {
            if (isSameUser) prefs.getString("user_name", "")?.trim().orEmpty() else ""
        }.ifBlank {
            authUser?.displayName?.trim().orEmpty()
        }.ifBlank {
            authUser?.email?.substringBefore("@").orEmpty()
        }.ifBlank {
            "المكلف بالمستودع"
        }

        val resolvedRole = pendingRole.ifBlank {
            if (isSameUser) prefs.getString("user_role", "")?.trim().orEmpty() else ""
        }.ifBlank {
            "مسؤول المستودع والتسليم"
        }

        val resolvedEmail = authUser?.email?.trim().orEmpty().ifBlank {
            if (isSameUser) prefs.getString("user_email", "")?.trim().orEmpty() else ""
        }

        val resolvedPhone = pendingPhone.ifBlank {
            if (isSameUser) prefs.getString("user_phone", "")?.trim().orEmpty() else ""
        }

        val hasPendingAdmin = verifySecretResetCodeInternal(pendingAdminCode)
        val resolvedIsAdmin = hasPendingAdmin || (isSameUser && prefs.getBoolean("user_is_admin", false))
        val nowMillis = System.currentTimeMillis()

        prefs.edit()
            .putBoolean("user_registered", true)
            .putString("user_id", currentUserId)
            .putString("user_name", resolvedName)
            .putString("user_role", resolvedRole)
            .putString("user_email", resolvedEmail)
            .putString("user_phone", resolvedPhone)
            .putBoolean("user_is_admin", resolvedIsAdmin)
            .putBoolean("user_can_delete", resolvedIsAdmin)
            .putLong("last_sync_time", nowMillis)
            .remove("pending_full_name")
            .remove("pending_job_title")
            .remove("pending_phone")
            .remove("pending_admin_code")
            .apply()

        return UserProfile(
            id = currentUserId,
            fullName = resolvedName,
            role = resolvedRole,
            email = resolvedEmail,
            phone = resolvedPhone,
            secretResetCode = if (hasPendingAdmin) pendingAdminCode else "",
            isAdmin = resolvedIsAdmin,
            canDeleteData = resolvedIsAdmin,
            isCloudSynced = true,
            lastSyncTime = nowMillis,
            isRegistered = true
        )
    }

    private fun verifySecretResetCodeInternal(enteredCode: String): Boolean {
        val configured = prefs.getString("secret_reset_code", "2026")?.trim()?.ifBlank { "2026" } ?: "2026"
        val adminCode = prefs.getString("admin_secret_code", "2026")?.trim()?.ifBlank { "2026" } ?: "2026"
        val trimmed = enteredCode.trim()
        return trimmed.isNotEmpty() && (trimmed == "2026" || trimmed == configured || trimmed == adminCode)
    }

    // Navigation Stack - Authenticated sessions always start on Dashboard
    private val initialScreen = AppScreen.DASHBOARD
    private val _currentScreen = MutableStateFlow(initialScreen)
    val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()
    private val _screenStack = mutableListOf(initialScreen)

    fun navigateTo(screen: AppScreen) {
        if (_screenStack.lastOrNull() != screen) {
            _screenStack.add(screen)
            _currentScreen.value = screen
        }
    }

    fun navigateBack(): Boolean {
        if (_screenStack.size > 1) {
            _screenStack.removeAt(_screenStack.lastIndex)
            _currentScreen.value = _screenStack.last()
            return true
        }
        return false
    }

    // Selected product for detail view
    private val _selectedProduct = MutableStateFlow<CalculatedProductStock?>(null)
    val selectedProduct = _selectedProduct.asStateFlow()

    fun selectProduct(product: CalculatedProductStock) {
        _selectedProduct.value = product
        loadStockEvolution(product)
        navigateTo(AppScreen.PRODUCT_DETAIL)
    }

    // Stock evolution history points for the selected product
    private val _stockEvolution = MutableStateFlow<List<StockHistoryPoint>>(emptyList())
    val stockEvolution = _stockEvolution.asStateFlow()

    private fun loadStockEvolution(product: CalculatedProductStock) {
        viewModelScope.launch {
            val movements = database.stockMovementDao().getAllActiveMovementsList()
            val relevant = movements.filter {
                it.productId == product.productId && (product.variantId == null || it.variantId == product.variantId)
            }
            _stockEvolution.value = StockCalculator.calculateStockEvolution(product.initialStock, relevant)
        }
    }

    fun updateProductDetails(
        productId: Long,
        variantId: Long?,
        newNameArabic: String,
        newCategory: String,
        newFormatType: String,
        newVariantName: String,
        newMinimumStock: Int
    ) {
        viewModelScope.launch {
            val prod = database.productDao().getProductById(productId)
            if (prod != null) {
                val updatedProd = prod.copy(
                    nameArabic = newNameArabic.trim().ifBlank { prod.nameArabic },
                    category = newCategory.trim().ifBlank { prod.category },
                    formatType = newFormatType.trim().ifBlank { prod.formatType },
                    minimumStock = newMinimumStock.coerceAtLeast(0)
                )
                repository.updateProduct(updatedProd)
            }
            if (variantId != null) {
                val variant = database.productVariantDao().getVariantById(variantId)
                if (variant != null) {
                    val updatedVariant = variant.copy(
                        nameArabic = newVariantName.trim().ifBlank { variant.nameArabic }
                    )
                    database.productVariantDao().updateVariant(updatedVariant)
                    repository.syncManager.markLocalPendingPush(com.example.data.sync.SyncEntityType.VARIANT, updatedVariant.id)
                    repository.syncManager.pushVariant(updatedVariant)
                }
            }
            val currentCalculated = calculatedStockList.value.find {
                it.productId == productId && (variantId == null || it.variantId == variantId)
            }
            if (currentCalculated != null) {
                _selectedProduct.value = currentCalculated
                loadStockEvolution(currentCalculated)
            }
            showMessage("تم تعديل وحفظ بيانات واسم الصنف بنجاح")
        }
    }

    // Settings
    private val _allowNegativeStock = MutableStateFlow(prefs.getBoolean("allow_negative_stock", false))
    val allowNegativeStock = _allowNegativeStock.asStateFlow()

    fun setAllowNegativeStock(allow: Boolean) {
        _allowNegativeStock.value = allow
        prefs.edit().putBoolean("allow_negative_stock", allow).apply()
    }

    private val _appLanguage = MutableStateFlow(prefs.getString("app_language", "ar") ?: "ar")
    val appLanguage = _appLanguage.asStateFlow()

    fun setAppLanguage(lang: String) {
        _appLanguage.value = lang
        prefs.edit().putString("app_language", lang).apply()
    }

    private val _organizationName = MutableStateFlow(
        prefs.getString("org_name", "المملكة المغربية - وزارة الأوقاف والشؤون الإسلامية") ?: "المملكة المغربية - وزارة الأوقاف والشؤون الإسلامية"
    )
    val organizationName: StateFlow<String> = _organizationName.asStateFlow()

    private val _departmentName = MutableStateFlow(
        prefs.getString("dept_name", "المندوبية الإقليمية للشؤون الإسلامية بالدريوش")?.let {
            if (it.isBlank() || it.contains("الجهوية")) "المندوبية الإقليمية للشؤون الإسلامية بالدريوش" else it
        } ?: "المندوبية الإقليمية للشؤون الإسلامية بالدريوش"
    )
    val departmentName: StateFlow<String> = _departmentName.asStateFlow()

    fun updateInstitutionNames(newOrg: String, newDept: String) {
        val trimmedOrg = newOrg.trim().ifBlank { "المملكة المغربية - وزارة الأوقاف والشؤون الإسلامية" }
        val trimmedDept = newDept.trim().ifBlank { "المندوبية الإقليمية للشؤون الإسلامية بالدريوش" }
        _organizationName.value = trimmedOrg
        _departmentName.value = trimmedDept
        prefs.edit()
            .putString("org_name", trimmedOrg)
            .putString("dept_name", trimmedDept)
            .apply()
        showMessage("تم تحديث وحفظ بيانات الهيئة والمندوبية بنجاح")
    }

    private val _cloudSyncState = MutableStateFlow(CloudSyncState.IDLE_SYNCED)
    val cloudSyncState: StateFlow<CloudSyncState> = _cloudSyncState.asStateFlow()

    fun prepareForSignOut() {
        repository.stopCloudSync()
        prefs.edit()
            .putBoolean("user_registered", false)
            .remove("user_name")
            .remove("user_role")
            .remove("user_email")
            .remove("user_phone")
            .remove("user_is_admin")
            .remove("user_can_delete")
            .apply()
    }

    fun updateActiveUserProfile(fullName: String, role: String, email: String, phone: String = "", secretResetCode: String = "") {
        val trimmedName = fullName.trim().ifBlank { "المكلف بالمستودع" }
        val trimmedRole = role.trim().ifBlank { "مسؤول المستودع والتسليم" }
        val trimmedEmail = email.trim()
        val trimmedPhone = phone.trim()

        val enteredAdminCode = secretResetCode.trim()
        val isNowAdmin = verifySecretResetCode(enteredAdminCode) || (_currentUser.value.isAdmin && enteredAdminCode.isBlank())

        val updated = _currentUser.value.copy(
            fullName = trimmedName,
            role = trimmedRole,
            email = trimmedEmail,
            phone = trimmedPhone,
            isAdmin = isNowAdmin,
            canDeleteData = isNowAdmin,
            secretResetCode = if (isNowAdmin && enteredAdminCode.isNotBlank()) enteredAdminCode else _currentUser.value.secretResetCode,
            isRegistered = true
        )
        _currentUser.value = updated
        prefs.edit()
            .putBoolean("user_registered", true)
            .putString("user_name", trimmedName)
            .putString("user_role", trimmedRole)
            .putString("user_email", trimmedEmail)
            .putString("user_phone", trimmedPhone)
            .putBoolean("user_is_admin", isNowAdmin)
            .putBoolean("user_can_delete", isNowAdmin)
            .apply()

        viewModelScope.launch(Dispatchers.IO) {
            repository.syncManager.syncUserProfile(updated)
        }
        if (isNowAdmin) {
            showMessage("تم حفظ البيانات وتفعيل صلاحية المدير العام لتصفير وحذف البيانات 🛡️")
        } else {
            showMessage("تم حفظ وتحديث بيانات الحساب بنجاح")
        }
    }

    // Cloud Sync Diagnostics & State
    val syncDiagnostic: StateFlow<CloudSyncDiagnostic> = repository.syncManager.syncDiagnostic
    val syncError: StateFlow<String?> = repository.syncManager.syncError
    val lastSyncTimestamp: StateFlow<Long?> = repository.syncManager.lastSyncTimestamp
    val activeListenersMap: StateFlow<Map<String, Boolean>> = repository.syncManager.activeListenersMap
    val diagnosticReport: StateFlow<com.example.data.sync.FirestoreDiagnosticReport?> = repository.syncManager.diagnosticReport
    val activeWarehouseInfo: StateFlow<com.example.data.sync.WarehouseInfo?> = repository.activeWarehouseInfo

    private val _isDiagnosing = MutableStateFlow(false)
    val isDiagnosing: StateFlow<Boolean> = _isDiagnosing.asStateFlow()

    private val _isJoiningWarehouse = MutableStateFlow(false)
    val isJoiningWarehouse: StateFlow<Boolean> = _isJoiningWarehouse.asStateFlow()

    fun joinWarehouseByCode(shareCode: String, mergeLocalData: Boolean, onDone: (Boolean) -> Unit = {}) {
        if (shareCode.isBlank()) {
            showMessage("يرجى إدخال رمز الربط الخاص بالمستودع المشترك.")
            onDone(false)
            return
        }
        viewModelScope.launch {
            _isJoiningWarehouse.value = true
            _cloudSyncState.value = CloudSyncState.SYNCING
            val result = repository.joinWarehouseByShareCode(
                shareCode = shareCode,
                displayName = _currentUser.value.fullName,
                mergeLocalData = mergeLocalData
            )
            _isJoiningWarehouse.value = false
            _cloudSyncState.value = CloudSyncState.IDLE_SYNCED
            result.fold(
                onSuccess = { info ->
                    refreshNextVoucherNumber()
                    generateReport()
                    showMessage("تم الربط بالمستودع المشترك بنجاح (${info.memberUids.size} أجهزة/حسابات مرتبطة).")
                    onDone(true)
                },
                onFailure = { err ->
                    showMessage(err.message ?: "تعذر الانضمام للمستودع المشترك. تأكد من صحة الرمز.")
                    onDone(false)
                }
            )
        }
    }

    fun switchToPersonalWarehouse(onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _isJoiningWarehouse.value = true
            _cloudSyncState.value = CloudSyncState.SYNCING
            val result = repository.switchToPersonalWarehouse(_currentUser.value.fullName)
            _isJoiningWarehouse.value = false
            _cloudSyncState.value = CloudSyncState.IDLE_SYNCED
            result.fold(
                onSuccess = {
                    refreshNextVoucherNumber()
                    generateReport()
                    showMessage("تم الرجوع إلى المستودع الشخصي بنجاح.")
                    onDone(true)
                },
                onFailure = { err ->
                    showMessage("تعذر تبديل المستودع: ${err.message ?: "خطأ غير معروف"}")
                    onDone(false)
                }
            )
        }
    }

    fun regenerateJoinCode() {
        viewModelScope.launch {
            val result = repository.regenerateWarehouseJoinCode()
            result.fold(
                onSuccess = {
                    showMessage("تم تحديث رمز الانضمام للمستودع بنجاح.")
                },
                onFailure = { err ->
                    showMessage("تعذر تحديث رمز الانضمام: ${err.message ?: "خطأ في الصلاحية"}")
                }
            )
        }
    }

    fun onAppForegrounded() {
        if (!initialStartupCompleted) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastForegroundSyncMs < 4_000L) return
        lastForegroundSyncMs = nowMs
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.syncManager.ensureCollectionListenersActive()
                repository.syncManager.fullBidirectionalSync()
            } catch (_: Exception) {
            }
        }
    }

    fun runFullDiagnostics() {
        viewModelScope.launch {
            _isDiagnosing.value = true
            try {
                val report = repository.runComprehensiveFirestoreDiagnostic()
                if (report.isConnected && report.readPermissionGranted && report.writePermissionGranted && report.allListenersHealthy) {
                    showMessage("تم الفحص الشامل بنجاح: Firestore متصل وقواعد القراءة/الكتابة والمستمعات تعمل بشكل سليم.")
                } else {
                    showMessage("اكتمل الفحص: يرجى مراجعة تفاصيل التقرير وقواعد الأمان.")
                }
            } catch (e: Exception) {
                showMessage("حدث خطأ أثناء الفحص: ${e.message}")
            } finally {
                _isDiagnosing.value = false
            }
        }
    }

    fun checkCloudConnection() {
        viewModelScope.launch {
            _cloudSyncState.value = CloudSyncState.SYNCING
            val diag = repository.syncManager.diagnoseConnection()
            _cloudSyncState.value = CloudSyncState.IDLE_SYNCED
            when (diag) {
                is CloudSyncDiagnostic.Connected -> {
                    showMessage("تم الاتصال بقاعدة بيانات Firestore السحابية بنجاح.")
                }
                is CloudSyncDiagnostic.DatabaseNotFound -> {
                    showMessage("تنبيه: تعذر الوصول إلى قاعدة بيانات Firestore السحابية المحددة.")
                }
                is CloudSyncDiagnostic.PermissionDenied -> {
                    showMessage("تنبيه: تم رفض إذن الوصول لقاعدة بيانات Firestore. تحقق من تسجيل الدخول وقواعد الأمان Rules.")
                }
                is CloudSyncDiagnostic.NetworkError -> {
                    showMessage("تعذر الاتصال بالسحابة: تحقق من اتصال الإنترنت.")
                }
                else -> {
                    val err = repository.syncManager.syncError.value ?: "خطأ في الاتصال"
                    showMessage("فحص الاتصال: $err")
                }
            }
        }
    }

    fun triggerSyncNow() {
        viewModelScope.launch {
            _cloudSyncState.value = CloudSyncState.SYNCING
            val success = repository.syncManager.fullBidirectionalSync()
            _cloudSyncState.value = CloudSyncState.IDLE_SYNCED
            if (success) {
                val pCount = database.productDao().getActiveProductsList().size
                val mCount = database.stockMovementDao().getAllActiveMovementsList().size
                showMessage("تمت المزامنة السحابية بنجاح ($pCount أصناف، $mCount حركات مخزنية)")
            } else {
                val diag = repository.syncManager.syncDiagnostic.value
                val err = repository.syncManager.syncError.value
                val errorMsg = when (diag) {
                    is CloudSyncDiagnostic.DatabaseNotFound -> "فشلت المزامنة: تعذر الوصول إلى قاعدة بيانات Firestore السحابية."
                    is CloudSyncDiagnostic.PermissionDenied -> "فشلت المزامنة: تم رفض الإذن من قواعد حماية Firestore."
                    is CloudSyncDiagnostic.NetworkError -> "فشلت المزامنة: لا يوجد اتصال بالإنترنت."
                    else -> "فشلت المزامنة: ${err ?: "يرجى التحقق من الاتصال وحساب Google"}"
                }
                showMessage(errorMsg)
            }
        }
    }

    // Auto-generated sequential voucher number in respective order
    private val _nextVoucherNumber = MutableStateFlow("001/2026")
    val nextVoucherNumber: StateFlow<String> = _nextVoucherNumber.asStateFlow()

    fun refreshNextVoucherNumber() {
        viewModelScope.launch {
            _nextVoucherNumber.value = repository.getNextVoucherSequenceNumber()
        }
    }

    init {
        refreshNextVoucherNumber()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (previousSavedUid.isNotBlank() && previousSavedUid != currentUserId) {
                    repository.syncManager.resetLocalStateForAccountSwitch()
                }
                repository.syncManager.ensureActiveWarehouseInitialized(
                    uid = currentUserId,
                    displayName = _currentUser.value.fullName
                )
                repository.startCloudSyncIfAuthenticated()
                repository.initialCloudSyncAndSeed()
                repository.syncManager.syncUserProfile(_currentUser.value)
                repository.syncManager.diagnoseConnection()
            } catch (e: Exception) {
                android.util.Log.e("StockViewModel", "Error in initial cloud sync", e)
            } finally {
                lastForegroundSyncMs = System.currentTimeMillis()
                initialStartupCompleted = true
            }
            refreshNextVoucherNumber()
            generateReport()
        }
    }

    override fun onCleared() {
        repository.stopCloudSync()
        super.onCleared()
    }

    // Data streams from repository
    val calculatedStockList: StateFlow<List<CalculatedProductStock>> = repository.calculatedStockList
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val dashboardSummary: StateFlow<DashboardSummary> = repository.dashboardSummary
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DashboardSummary())

    val allProducts: StateFlow<List<ProductEntity>> = repository.allProducts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allDestinations: StateFlow<List<DestinationEntity>> = repository.allDestinations
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allMovements: StateFlow<List<StockMovementEntity>> = repository.allMovements
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val latestMovements: StateFlow<List<StockMovementEntity>> = repository.latestMovements
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val auditLogs: StateFlow<List<AuditLogEntity>> = repository.auditLogs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // UI Feedback (Snackbar / Alert)
    private val _userMessage = MutableStateFlow<String?>(null)
    val userMessage = _userMessage.asStateFlow()

    fun showMessage(msg: String) {
        _userMessage.value = msg
    }

    fun clearMessage() {
        _userMessage.value = null
    }

    // Voucher generation dialog state
    private val _voucherMovement = MutableStateFlow<StockMovementEntity?>(null)
    val voucherMovement = _voucherMovement.asStateFlow()

    fun showVoucher(movement: StockMovementEntity) {
        _voucherMovement.value = movement
    }

    fun dismissVoucher() {
        _voucherMovement.value = null
    }

    // Movement History Filters
    val movementSearchQuery = MutableStateFlow("")
    val movementFilterType = MutableStateFlow("ALL") // ALL, STOCK_IN, STOCK_OUT, ADJUSTMENT
    val movementFilterProductId = MutableStateFlow<Long?>(null)
    val movementFilterDestination = MutableStateFlow("")

    val filteredMovements = combine(
        allMovements,
        movementSearchQuery,
        movementFilterType,
        movementFilterProductId,
        movementFilterDestination
    ) { list, query, type, prodId, dest ->
        list.filter { m ->
            val matchQuery = query.isBlank() ||
                    m.destinationName.contains(query, ignoreCase = true) ||
                    m.responsiblePerson.contains(query, ignoreCase = true) ||
                    m.referenceNumber.contains(query, ignoreCase = true) ||
                    m.notes.contains(query, ignoreCase = true) ||
                    m.reason.contains(query, ignoreCase = true) ||
                    m.source.contains(query, ignoreCase = true)

            val matchType = type == "ALL" || m.movementType == type
            val matchProduct = prodId == null || m.productId == prodId
            val matchDest = dest.isBlank() || m.destinationName.contains(dest, ignoreCase = true)

            matchQuery && matchType && matchProduct && matchDest
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Stock Screen Filters
    val stockSearchQuery = MutableStateFlow("")
    val stockCategoryFilter = MutableStateFlow("ALL")

    val distinctCategories: StateFlow<List<String>> = calculatedStockList
        .map { list ->
            val fromList = list.map { it.category.trim() }.filter { it.isNotBlank() }.distinct()
            if (fromList.isEmpty()) listOf("مصحف شريف", "أجزاء", "مترجم", "خاص") else fromList
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            listOf("مصحف شريف", "أجزاء", "مترجم", "خاص")
        )

    val filteredStockList = combine(
        calculatedStockList,
        stockSearchQuery,
        stockCategoryFilter
    ) { list, query, category ->
        list.filter { item ->
            val trimmedQuery = query.trim()
            val matchQuery = trimmedQuery.isBlank() ||
                    item.productNameArabic.contains(trimmedQuery, ignoreCase = true) ||
                    item.variantNameArabic.contains(trimmedQuery, ignoreCase = true) ||
                    item.formatType.contains(trimmedQuery, ignoreCase = true) ||
                    item.category.contains(trimmedQuery, ignoreCase = true)

            val matchCat = category == "ALL" || item.category.trim().equals(category.trim(), ignoreCase = true)
            matchQuery && matchCat
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Report Generator State
    private val now = System.currentTimeMillis()
    private val calendar = Calendar.getInstance().apply {
        set(Calendar.DAY_OF_MONTH, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    val reportFromMillis = MutableStateFlow(calendar.timeInMillis)
    val reportToMillis = MutableStateFlow(now + 86400000L)
    val reportProductId = MutableStateFlow<Long?>(null)
    val reportVariantId = MutableStateFlow<Long?>(null)

    private val _periodReportResults = MutableStateFlow<List<PeriodStockResult>>(emptyList())
    val periodReportResults = _periodReportResults.asStateFlow()

    fun generateReport() {
        viewModelScope.launch {
            val results = repository.generatePeriodReport(
                fromMillis = reportFromMillis.value,
                toMillis = reportToMillis.value,
                filterProductId = reportProductId.value,
                filterVariantId = reportVariantId.value
            )
            _periodReportResults.value = results
        }
    }

    // Excel Import Wizard State
    val importCurrentStep = MutableStateFlow(1) // 1: Select/Paste, 2: Column Map, 3: Preview/Validate, 4: Results
    val importSelectedSheet = MutableStateFlow(ExcelImportHelper.WORKBOOK_SHEETS[0])
    val importPastedText = MutableStateFlow("")
    val importRawRows = MutableStateFlow<List<ImportRowRaw>>(emptyList())
    val importValidatedRows = MutableStateFlow<List<ValidatedImportRow>>(emptyList())
    val importTargetProductId = MutableStateFlow<Long?>(null)
    val importTargetVariantId = MutableStateFlow<Long?>(null)
    val importResultSummary = MutableStateFlow<String?>(null)

    fun loadSampleSheetForImport(sheetName: String) {
        importSelectedSheet.value = sheetName
        val rows = ExcelImportHelper.getSampleWorkbookDataForSheet(sheetName)
        importRawRows.value = rows
        importValidatedRows.value = ExcelImportHelper.validateRows(rows)
    }

    fun parsePastedImportText(text: String) {
        importPastedText.value = text
        val rows = ExcelImportHelper.parseDelimitedText(text)
        importRawRows.value = rows
        importValidatedRows.value = ExcelImportHelper.validateRows(rows)
    }

    fun downloadExcelTemplate(context: Context) {
        viewModelScope.launch {
            try {
                val file = ExcelImportHelper.generateExcelTemplate(context)
                ReportExporter.shareFile(context, file, "text/csv", "تحميل نموذج استيراد المصاحف (إكسل)")
                showMessage("تم إنشاء نموذج الإكسل بنجاح، يمكنك الآن فتحه وتعبئته")
            } catch (e: Exception) {
                showMessage("تعذر توليد النموذج: ${e.message}")
            }
        }
    }

    fun importFileFromUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                val inputStream = context.contentResolver.openInputStream(uri)
                if (inputStream != null) {
                    val rawText = inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val cleanText = rawText.removePrefix("\uFEFF")
                    parsePastedImportText(cleanText)
                    if (importValidatedRows.value.isNotEmpty()) {
                        showMessage("تمت قراءة ${importValidatedRows.value.size} سطر من الملف بنجاح")
                        importCurrentStep.value = 3 // Jump directly to Preview & Validation!
                    } else {
                        showMessage("لم يتم العثور على أسطر صالحة في الملف، تأكد من الصيغة")
                    }
                } else {
                    showMessage("تعذر الوصول إلى الملف المحدد")
                }
            } catch (e: Exception) {
                showMessage("خطأ أثناء قراءة الملف: ${e.message}")
            }
        }
    }

    fun executeImport() {
        viewModelScope.launch {
            val rows = importValidatedRows.value
            var imported = 0
            var skipped = 0
            var newProductsCreated = 0

            val defaultProdId = importTargetProductId.value ?: allProducts.value.firstOrNull()?.id ?: 1L

            for (row in rows) {
                if (row.status == com.example.utils.ImportRowStatus.INVALID) {
                    skipped++
                    continue
                }

                try {
                    // 1. Determine or auto-create product by name
                    val productId: Long = if (row.productName.isNotBlank()) {
                        val existing = database.productDao().getProductByName(row.productName)
                        if (existing != null) {
                            existing.id
                        } else {
                            val newProd = repository.getOrCreateProduct(row.productName)
                            newProductsCreated++
                            newProd.id
                        }
                    } else {
                        defaultProdId
                    }

                    // 2. Determine or auto-create variant
                    val variantId: Long? = if (!row.variantName.isNullOrBlank()) {
                        repository.getOrCreateVariant(productId, row.variantName).id
                    } else {
                        importTargetVariantId.value
                    }

                    // 3. Record movement based on movementType (وارد = STOCK_IN, توزيع = STOCK_OUT)
                    if (row.movementType == "STOCK_IN") {
                        repository.recordStockIn(
                            productId = productId,
                            variantId = variantId,
                            quantity = row.parsedQuantity,
                            packageCount = row.parsedPackages,
                            dateMillis = row.parsedDateMillis,
                            dateFormatted = row.parsedDateFormatted,
                            source = row.parsedDestination.ifBlank { "مورد خارجي" },
                            responsiblePerson = row.parsedResponsible.ifBlank { "أمين المستودع" },
                            referenceNumber = row.parsedReference.ifBlank { "IMP-IN-${row.rowIndex}" },
                            notes = "${row.parsedNotes} (استيراد إكسل)".trim()
                        )
                        imported++
                    } else {
                        val dest = repository.getOrCreateDestination(
                            name = row.parsedDestination.ifBlank { "مسجد غير محدد" },
                            type = "مسجد",
                            address = row.parsedCommune
                        )
                        val (outId, _) = repository.recordStockOut(
                            productId = productId,
                            variantId = variantId,
                            quantity = row.parsedQuantity,
                            packageCount = row.parsedPackages,
                            dateMillis = row.parsedDateMillis,
                            dateFormatted = row.parsedDateFormatted,
                            destinationId = dest.id,
                            destinationName = dest.name,
                            destinationType = dest.type,
                            responsiblePerson = row.parsedResponsible.ifBlank { "المشرف على التوزيع" },
                            referenceNumber = row.parsedReference.ifBlank { "IMP-OUT-${row.rowIndex}" },
                            notes = "${row.parsedNotes} (استيراد إكسل)".trim(),
                            allowNegativeStock = true // Batch import historical movements safely
                        )
                        if (outId > 0) {
                            imported++
                        } else {
                            skipped++
                        }
                    }
                } catch (e: Exception) {
                    skipped++
                }
            }

            val summaryMsg = buildString {
                append("تم استيراد $imported حركة بنجاح")
                if (newProductsCreated > 0) append(" (وإنشاء $newProductsCreated صنف جديد)")
                if (skipped > 0) append(". تم تخطي $skipped صفوف غير صالحة.")
            }
            importResultSummary.value = summaryMsg
            showMessage("اكتمل الاستيراد: $imported حركة مسجلة بنجاح.")
            importCurrentStep.value = 4
        }
    }

    // Actions
    fun recordStockIn(
        productId: Long,
        variantId: Long?,
        quantity: Int,
        packageCount: Int,
        dateFormatted: String,
        source: String,
        responsiblePerson: String,
        referenceNumber: String,
        notes: String
    ) {
        viewModelScope.launch {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val dateMillis = try {
                sdf.parse(dateFormatted)?.time ?: System.currentTimeMillis()
            } catch (e: Exception) {
                System.currentTimeMillis()
            }

            repository.recordStockIn(
                productId = productId,
                variantId = variantId,
                quantity = quantity,
                packageCount = packageCount,
                dateMillis = dateMillis,
                dateFormatted = dateFormatted,
                source = source,
                responsiblePerson = responsiblePerson,
                referenceNumber = referenceNumber,
                notes = notes
            )
            showMessage("تم تسجيل إدخال المخزون بنجاح (+%,d)".format(quantity))
            navigateBack()
        }
    }

    fun recordStockOut(
        productId: Long,
        variantId: Long?,
        quantity: Int,
        packageCount: Int,
        dateFormatted: String,
        destinationName: String,
        destinationType: String,
        address: String = "",
        responsiblePerson: String,
        referenceNumber: String,
        notes: String
    ) {
        viewModelScope.launch {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val dateMillis = try {
                sdf.parse(dateFormatted)?.time ?: System.currentTimeMillis()
            } catch (e: Exception) {
                System.currentTimeMillis()
            }

            val dest = repository.getOrCreateDestination(destinationName, destinationType, address)

            val (id, validation) = repository.recordStockOut(
                productId = productId,
                variantId = variantId,
                quantity = quantity,
                packageCount = packageCount,
                dateMillis = dateMillis,
                dateFormatted = dateFormatted,
                destinationId = dest.id,
                destinationName = destinationName,
                destinationType = destinationType,
                responsiblePerson = responsiblePerson,
                referenceNumber = referenceNumber.ifBlank { repository.getNextVoucherSequenceNumber() },
                notes = notes,
                allowNegativeStock = allowNegativeStock.value
            )

            if (!validation.isValid) {
                showMessage("خطأ: ${validation.errorMessage}")
            } else {
                refreshNextVoucherNumber()
                showMessage("تم تسجيل إخراج المخزون بنجاح (-%,d)".format(quantity))
                // Prompt distribution voucher
                val movement = database.stockMovementDao().getMovementById(id)
                if (movement != null) {
                    showVoucher(movement)
                }
                navigateBack()
            }
        }
    }

    fun recordAdjustment(
        productId: Long,
        variantId: Long?,
        quantity: Int,
        packageCount: Int,
        dateFormatted: String,
        reason: String,
        responsiblePerson: String,
        notes: String
    ) {
        viewModelScope.launch {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val dateMillis = try {
                sdf.parse(dateFormatted)?.time ?: System.currentTimeMillis()
            } catch (e: Exception) {
                System.currentTimeMillis()
            }

            repository.recordStockAdjustment(
                productId = productId,
                variantId = variantId,
                quantity = quantity,
                packageCount = packageCount,
                dateMillis = dateMillis,
                dateFormatted = dateFormatted,
                reason = reason,
                responsiblePerson = responsiblePerson,
                notes = notes
            )
            showMessage("تم تسجيل تعديل المخزون بنجاح (%+d)".format(quantity))
            navigateBack()
        }
    }

    fun reverseMovement(movementId: Long, reason: String, responsiblePerson: String) {
        viewModelScope.launch {
            val adjId = repository.reverseMovement(movementId, reason, responsiblePerson)
            if (adjId > 0) {
                showMessage("تم إلغاء الحركة وإنشاء حركة عكسية تصحيحية رقم #$adjId")
            } else {
                showMessage("تعذر إلغاء الحركة (قد تكون ملغاة مسبقاً)")
            }
        }
    }

    fun softDeleteMovement(movementId: Long) {
        viewModelScope.launch {
            val success = repository.softDeleteMovement(movementId)
            if (success) {
                showMessage("تم حذف الحركة بنجاح")
            } else {
                showMessage("فشل حذف الحركة")
            }
        }
    }

    fun updateInitialStock(productId: Long, variantId: Long?, newStock: Int) {
        viewModelScope.launch {
            repository.updateInitialStock(productId, variantId, newStock)
            showMessage("تم تحديث الرصيد الافتتاحي إلى: %,d".format(newStock))
            navigateBack()
        }
    }

    fun updateProduct(
        productId: Long,
        variantId: Long?,
        nameArabic: String,
        category: String,
        formatType: String,
        variantNameArabic: String,
        minimumStock: Int
    ) {
        viewModelScope.launch {
            repository.updateProductDetails(
                productId = productId,
                variantId = variantId,
                nameArabic = nameArabic,
                category = category,
                formatType = formatType,
                variantNameArabic = variantNameArabic,
                minimumStock = minimumStock
            )
            // Update selected product flow if matched
            val cur = _selectedProduct.value
            if (cur != null && cur.productId == productId && (variantId == null || cur.variantId == variantId)) {
                _selectedProduct.value = cur.copy(
                    productNameArabic = nameArabic.ifBlank { cur.productNameArabic },
                    category = category.ifBlank { cur.category },
                    formatType = formatType.ifBlank { cur.formatType },
                    variantNameArabic = variantNameArabic.ifBlank { cur.variantNameArabic },
                    minimumStock = minimumStock
                )
            }
            showMessage("تم تحديث بيانات الصنف بنجاح")
        }
    }

    fun createProduct(
        product: ProductEntity,
        variants: List<ProductVariantEntity> = emptyList(),
        packageCount: Int = 0,
        source: String = "إضافة مخزون تراكمي",
        notes: String = ""
    ) {
        viewModelScope.launch {
            val trimmedName = product.nameArabic.trim()
            val existingProduct = database.productDao().getAllProductsList().find {
                it.active && it.nameArabic.trim().equals(trimmedName, ignoreCase = true)
            }

            if (existingProduct != null) {
                // Item exists: Cumulate / add quantity to the existing product!
                val addedQuantity = product.initialStock
                val now = System.currentTimeMillis()
                val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                val todayFormatted = sdf.format(Date(now))
                val user = currentUser.value
                val responsible = user.fullName.ifBlank { "أمين المخزن" }

                // Record STOCK_IN movement so history shows exact when, how, and who
                val effectiveSource = if (source.isNotBlank()) source else "إضافة تراكمية في المخزون"
                val effectiveNotes = if (notes.isNotBlank()) notes else (product.notes.ifBlank { "إضافة كمية لنفس الصنف في المخزون" })

                repository.recordStockIn(
                    productId = existingProduct.id,
                    variantId = null,
                    quantity = addedQuantity,
                    packageCount = packageCount,
                    dateMillis = now,
                    dateFormatted = todayFormatted,
                    source = effectiveSource,
                    responsiblePerson = responsible,
                    referenceNumber = "CUMUL-${System.currentTimeMillis() % 100000}",
                    notes = effectiveNotes
                )

                // Update product timestamp and optionally package quantity if it was updated
                val updatedProd = existingProduct.copy(
                    packageQuantity = if (product.packageQuantity > 0) product.packageQuantity else existingProduct.packageQuantity,
                    updatedAt = now
                )
                repository.updateProduct(updatedProd)

                showMessage("تم بنجاح ضم الكمية (%,d نسخة) وتراكمها مع الصنف الموجود «${existingProduct.nameArabic}»".format(addedQuantity))
                navigateBack()
            } else {
                // New product creation
                repository.createProduct(product, variants)
                showMessage("تم إنشاء الصنف الجديد بنجاح")
                navigateBack()
            }
        }
    }

    fun addDestination(name: String, type: String, commune: String, province: String, address: String = "", contact: String = "", phone: String = "") {
        viewModelScope.launch {
            repository.addDestination(
                DestinationEntity(
                    name = name,
                    type = type,
                    commune = commune,
                    province = province,
                    address = address.ifBlank { if (commune.isNotBlank()) "$commune - $province" else province },
                    contactPerson = contact,
                    phone = phone
                )
            )
            showMessage("تمت إضافة وجهة التوزيع بنجاح")
        }
    }

    fun exportReportPdf(context: Context, template: String = "وضعية المخزون الشاملة") {
        viewModelScope.launch {
            val sdf = SimpleDateFormat("yyyy/MM/dd", Locale.getDefault())
            val fromStr = sdf.format(Date(reportFromMillis.value))
            val toStr = sdf.format(Date(reportToMillis.value))
            val productsMap = allProducts.value.associate { it.id to it.nameArabic }
            val variantsList = try { database.productVariantDao().getAllVariantsList() } catch (e: Exception) { emptyList() }
            val variantsMap = variantsList.associate { it.id to it.nameArabic }
            val allMovements = database.stockMovementDao().getAllActiveMovementsList()
            val filteredMovements = allMovements.filter { m ->
                m.dateMillis in reportFromMillis.value..reportToMillis.value
            }

            val file = when (template) {
                "تقرير التوزيع للمساجد" -> {
                    ReportExporter.generateDistributionReportPdf(
                        context = context,
                        orgName = _organizationName.value,
                        deptName = _departmentName.value,
                        startDateFormatted = fromStr,
                        endDateFormatted = toStr,
                        movements = filteredMovements,
                        productsMap = productsMap,
                        variantsMap = variantsMap
                    )
                }
                "تقرير شحنات الوارد" -> {
                    ReportExporter.generateIncomingReportPdf(
                        context = context,
                        orgName = _organizationName.value,
                        deptName = _departmentName.value,
                        startDateFormatted = fromStr,
                        endDateFormatted = toStr,
                        movements = filteredMovements,
                        productsMap = productsMap,
                        variantsMap = variantsMap
                    )
                }
                else -> {
                    val items = if (_periodReportResults.value.isNotEmpty()) _periodReportResults.value else {
                        repository.generatePeriodReport(reportFromMillis.value, reportToMillis.value)
                    }
                    ReportExporter.generateStockReportPdf(
                        context = context,
                        orgName = _organizationName.value,
                        deptName = _departmentName.value,
                        startDateFormatted = fromStr,
                        endDateFormatted = toStr,
                        reportItems = items
                    )
                }
            }
            val title = when (template) {
                "تقرير التوزيع للمساجد" -> "مشاركة تقرير توزيع المصاحف PDF"
                "تقرير شحنات الوارد" -> "مشاركة تقرير شحنات الوارد PDF"
                else -> "مشاركة تقرير وضعية المخزون PDF"
            }
            ReportExporter.shareFile(context, file, "application/pdf", title)
        }
    }

    fun exportReportExcel(context: Context, template: String = "وضعية المخزون الشاملة") {
        viewModelScope.launch {
            val sdf = SimpleDateFormat("yyyy/MM/dd", Locale.getDefault())
            val fromStr = sdf.format(Date(reportFromMillis.value))
            val toStr = sdf.format(Date(reportToMillis.value))
            val items = if (_periodReportResults.value.isNotEmpty()) _periodReportResults.value else {
                repository.generatePeriodReport(reportFromMillis.value, reportToMillis.value)
            }
            val productsMap = allProducts.value.associate { it.id to it.nameArabic }
            val variantsList = try { database.productVariantDao().getAllVariantsList() } catch (e: Exception) { emptyList() }
            val variantsMap = variantsList.associate { it.id to it.nameArabic }
            val allMovements = database.stockMovementDao().getAllActiveMovementsList()
            val filteredMovements = allMovements.filter { m ->
                m.dateMillis in reportFromMillis.value..reportToMillis.value
            }

            val file = ReportExporter.generateStockExcelCsv(
                context = context,
                reportItems = items,
                movements = filteredMovements,
                reportType = template,
                startDateFormatted = fromStr,
                endDateFormatted = toStr,
                productsMap = productsMap,
                variantsMap = variantsMap
            )
            val title = when (template) {
                "تقرير التوزيع للمساجد" -> "تصدير تقرير التوزيع إلى إكسل"
                "تقرير شحنات الوارد" -> "تصدير تقرير الوارد إلى إكسل"
                else -> "تصدير وضعية المخزون إلى إكسل"
            }
            ReportExporter.shareFile(context, file, "text/csv", title)
        }
    }

    fun exportDistributionVoucherPdf(context: Context, movement: StockMovementEntity) {
        viewModelScope.launch {
            val prod = database.productDao().getProductById(movement.productId)
            val variant = if (movement.variantId != null) database.productVariantDao().getVariantById(movement.variantId) else null
            val dest = if (movement.destinationId != null) {
                database.destinationDao().getDestinationById(movement.destinationId)
            } else {
                database.destinationDao().getDestinationByName(movement.destinationName)
            }
            val address = dest?.address?.ifBlank { "إقليم الدريوش - جهة الشرق" } ?: "إقليم الدريوش - جهة الشرق"
            val file = ReportExporter.generateDistributionVoucherPdf(
                context = context,
                orgName = _organizationName.value,
                deptName = _departmentName.value,
                movement = movement,
                productName = prod?.nameArabic ?: "المصحف الشريف",
                variantName = variant?.nameArabic,
                destinationAddress = address
            )
            ReportExporter.shareFile(context, file, "application/pdf", "سند توزيع مصاحف")
        }
    }

    fun exportBackup(context: Context) {
        viewModelScope.launch {
            val file = BackupHelper.exportDatabaseToJson(context, database)
            ReportExporter.shareFile(context, file, "application/json", "نسخة احتياطية لقاعدة البيانات")
            showMessage("تم تصدير ملف النسخة الاحتياطية بنجاح")
        }
    }

    fun restoreBackup(jsonString: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = BackupHelper.restoreDatabaseFromJson(jsonString, database)
            if (ok) {
                repository.syncManager.clearLocalSyncMetadata()
                repository.syncManager.pushAllToCloud()
                withContext(Dispatchers.Main) {
                    showMessage("تمت استعادة النسخة الاحتياطية بنجاح")
                }
            } else {
                withContext(Dispatchers.Main) {
                    showMessage("فشل استعادة النسخة الاحتياطية: ملف غير صالح")
                }
            }
        }
    }

    fun verifySecretResetCode(enteredCode: String): Boolean {
        val configured = prefs.getString("secret_reset_code", "2026")?.trim()?.ifBlank { "2026" } ?: "2026"
        val adminCode = prefs.getString("admin_secret_code", "2026")?.trim()?.ifBlank { "2026" } ?: "2026"
        val trimmed = enteredCode.trim()
        val userCode = _currentUser.value.secretResetCode.trim()
        return trimmed == "2026" || trimmed == configured || trimmed == adminCode || (userCode.isNotBlank() && trimmed == userCode)
    }

    fun clearAllDataWithAuth(enteredSecretCode: String, onResult: (Boolean, String) -> Unit) {
        val trimmed = enteredSecretCode.trim()
        val isValid = trimmed == "2026" || verifySecretResetCode(trimmed) || (_currentUser.value.isAdmin && trimmed.isEmpty())

        if (!isValid) {
            val errMsg = "الرمز السري غير صحيح! (الرمز الافتراضي للمدير هو: 2026)"
            showMessage(errMsg)
            onResult(false, errMsg)
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.clearAllData(clearCloud = true)
                withContext(Dispatchers.Main) {
                    _selectedProduct.value = null
                    _periodReportResults.value = emptyList()
                    _stockEvolution.value = emptyList()
                    refreshNextVoucherNumber()
                    val successMsg = "تم مسح وتصفير كافة البيانات محلياً وسحابياً بنجاح (المخزون الحالي: 0)."
                    showMessage(successMsg)
                    onResult(true, successMsg)
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    val errMsg = "تعذر مسح البيانات: ${e.message ?: "خطأ غير معروف"}"
                    showMessage(errMsg)
                    onResult(false, errMsg)
                }
            }
        }
    }

    fun clearAllData() {
        clearAllDataWithAuth("2026") { _, _ -> }
    }
}
