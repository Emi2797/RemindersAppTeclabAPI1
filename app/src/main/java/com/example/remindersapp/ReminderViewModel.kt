package com.example.remindersapp

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class AuthUiState(
    val email: String = "",
    val password: String = "",
    val isRegisterMode: Boolean = false,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderViewModel(application: Application) : AndroidViewModel(application) {

    private val database = AppDatabase.getDatabase(application)
    private val repository: ReminderRepository = FirebaseOfflineFirstRepository(database.reminderDao())
    private val authRepository: AuthRepository = FirebaseAuthRepository()
    private val prefsManager = UserPreferencesManager(application)

    // Sesión persistente de Firebase Auth
    val currentUser: StateFlow<FirebaseUser?> = authRepository.authStateFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = authRepository.currentUser
        )

    private val _authUiState = MutableStateFlow(AuthUiState())
    val authUiState: StateFlow<AuthUiState> = _authUiState.asStateFlow()

    val userPreferences: StateFlow<UserPreferences> = prefsManager.userPreferencesFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = UserPreferences()
        )

    private val _syncMessage = MutableStateFlow<String?>(null)
    val syncMessage: StateFlow<String?> = _syncMessage.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    // Aislamiento automático por UID: si cambia de usuario, cambia la consulta de Room
    val listUiState: StateFlow<ListUiState> = combine(
        currentUser.flatMapLatest { user ->
            if (user == null) flowOf(emptyList())
            else repository.getRemindersFlow(user.uid)
        },
        userPreferences
    ) { reminders, prefs ->
        val filtered = if (prefs.showCompleted) reminders else reminders.filter { it.status is ReminderStatus.Pending }
        val sorted = when (prefs.sortOrder) {
            SortOrder.BY_ID -> filtered.sortedByDescending { it.id }
            SortOrder.BY_PRIORITY -> filtered.sortedBy { it.priority.ordinal }
            SortOrder.BY_TITLE -> filtered.sortedBy { it.title.lowercase() }
        }
        if (sorted.isEmpty()) ListUiState.Empty else ListUiState.Success(sorted)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ListUiState.Loading
    )

    private val _createUiState = MutableStateFlow(CreateUiState())
    val createUiState: StateFlow<CreateUiState> = _createUiState.asStateFlow()

    private val _detailUiState = MutableStateFlow<DetailUiState>(DetailUiState.Loading)
    val detailUiState: StateFlow<DetailUiState> = _detailUiState.asStateFlow()

    init {
        viewModelScope.launch {
            currentUser.collect { user ->
                if (user != null) syncNow()
            }
        }
    }

    // --- AUTENTICACIÓN ---
    fun onEmailChanged(email: String) {
        _authUiState.update { it.copy(email = email, errorMessage = null) }
    }

    fun onPasswordChanged(password: String) {
        _authUiState.update { it.copy(password = password, errorMessage = null) }
    }

    fun toggleAuthMode() {
        _authUiState.update { it.copy(isRegisterMode = !it.isRegisterMode, errorMessage = null) }
    }

    fun submitAuth() {
        val state = _authUiState.value
        if (state.email.isBlank() || state.password.length < 6) {
            _authUiState.update { it.copy(errorMessage = "Ingresá un correo válido y contraseña de al menos 6 caracteres.") }
            return
        }
        viewModelScope.launch {
            _authUiState.update { it.copy(isLoading = true, errorMessage = null) }
            val result = if (state.isRegisterMode) {
                authRepository.register(state.email, state.password)
            } else {
                authRepository.login(state.email, state.password)
            }
            _authUiState.update { it.copy(isLoading = false) }
            result.onSuccess {
                _authUiState.value = AuthUiState()
            }.onFailure { err ->
                _authUiState.update { it.copy(errorMessage = err.message) }
            }
        }
    }

    fun logout() {
        authRepository.logout()
        _syncMessage.value = null
    }

    // --- SINCRONIZACIÓN CON FIRESTORE ---
    fun syncNow() {
        val uid = currentUser.value?.uid ?: return
        viewModelScope.launch {
            _isSyncing.value = true
            val result = repository.syncWithFirestore(uid)
            _isSyncing.value = false
            result.onSuccess { _syncMessage.value = it }
                .onFailure { _syncMessage.value = it.message }
        }
    }

    fun clearSyncMessage() {
        _syncMessage.value = null
    }

    // --- PREFERENCIAS DATASTORE ---
    fun toggleDarkTheme(isDark: Boolean) {
        viewModelScope.launch { prefsManager.updateDarkTheme(isDark) }
    }

    fun toggleShowCompleted(show: Boolean) {
        viewModelScope.launch { prefsManager.updateShowCompleted(show) }
    }

    fun changeSortOrder(order: SortOrder) {
        viewModelScope.launch { prefsManager.updateSortOrder(order) }
    }

    // --- CRUD ---
    fun toggleReminderCompleted(id: Int) {
        val uid = currentUser.value?.uid ?: return
        viewModelScope.launch { repository.toggleCompleted(id, uid) }
    }

    fun deleteReminder(id: Int) {
        val uid = currentUser.value?.uid ?: return
        viewModelScope.launch { repository.deleteReminder(id, uid) }
    }

    fun onTitleChanged(newTitle: String) {
        _createUiState.update { it.copy(title = newTitle, titleError = null) }
    }

    fun onDescriptionChanged(newDesc: String) {
        _createUiState.update { it.copy(description = newDesc, descriptionError = null) }
    }

    fun onCategoryChanged(newCat: String) {
        _createUiState.update { it.copy(category = newCat) }
    }

    fun onPriorityChanged(newPriority: Priority) {
        _createUiState.update { it.copy(priority = newPriority) }
    }

    fun isFormValid(): Boolean {
        val current = _createUiState.value
        return current.title.trim().length >= 4 &&
                current.description.length <= 200 &&
                FirebaseOfflineFirstRepository.categories.contains(current.category) &&
                current.priority != null
    }

    fun saveNewReminder(onSuccessNavigation: () -> Unit) {
        val uid = currentUser.value?.uid ?: return
        if (!isFormValid()) return

        viewModelScope.launch {
            _createUiState.update { it.copy(isSaving = true) }
            val current = _createUiState.value
            val newReminder = Reminder(
                id = 0,
                title = current.title.trim(),
                category = current.category,
                priority = current.priority!!,
                status = ReminderStatus.Pending,
                description = current.description.trim().ifEmpty { null }
            )
            repository.saveReminder(newReminder, uid)
            _createUiState.value = CreateUiState()
            onSuccessNavigation()
        }
    }

    fun resetForm() {
        _createUiState.value = CreateUiState()
    }

    fun loadReminderDetail(id: Int) {
        val uid = currentUser.value?.uid ?: return
        viewModelScope.launch {
            _detailUiState.value = DetailUiState.Loading
            val reminder = repository.getReminderById(id, uid)
            if (reminder != null) {
                _detailUiState.value = DetailUiState.Success(reminder)
            } else {
                _detailUiState.value = DetailUiState.Error("No se encontró el recordatorio para este usuario.")
            }
        }
    }
}
