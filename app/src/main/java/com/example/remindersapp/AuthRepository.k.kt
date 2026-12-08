package com.example.remindersapp

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

interface AuthRepository {
    val currentUser: FirebaseUser?
    val authStateFlow: Flow<FirebaseUser?>
    suspend fun login(email: String, password: String): Result<FirebaseUser>
    suspend fun register(email: String, password: String): Result<FirebaseUser>
    fun logout()
}

class FirebaseAuthRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
) : AuthRepository {

    override val currentUser: FirebaseUser?
        get() = auth.currentUser

    override val authStateFlow: Flow<FirebaseUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            trySend(firebaseAuth.currentUser)
        }
        auth.addAuthStateListener(listener)
        awaitClose { auth.removeAuthStateListener(listener) }
    }

    override suspend fun login(email: String, password: String): Result<FirebaseUser> {
        return try {
            val result = auth.signInWithEmailAndPassword(email.trim(), password).await()
            val user = result.user
            if (user != null) Result.success(user)
            else Result.failure(Exception("No se pudo obtener el usuario autenticado."))
        } catch (e: Exception) {
            Result.failure(Exception(mapAuthError(e)))
        }
    }

    override suspend fun register(email: String, password: String): Result<FirebaseUser> {
        return try {
            val result = auth.createUserWithEmailAndPassword(email.trim(), password).await()
            val user = result.user
            if (user != null) Result.success(user)
            else Result.failure(Exception("Error al crear la cuenta de usuario."))
        } catch (e: Exception) {
            Result.failure(Exception(mapAuthError(e)))
        }
    }

    override fun logout() {
        auth.signOut()
    }

    private fun mapAuthError(e: Exception): String {
        val msg = e.localizedMessage ?: ""
        return when {
            msg.contains("badly formatted", ignoreCase = true) -> "El formato del correo electrónico no es válido."
            msg.contains("password is invalid", ignoreCase = true) || msg.contains("INVALID_LOGIN_CREDENTIALS", ignoreCase = true) -> "Correo o contraseña incorrectos."
            msg.contains("already in use", ignoreCase = true) -> "Este correo ya está registrado."
            msg.contains("at least 6 characters", ignoreCase = true) -> "La contraseña debe tener al menos 6 caracteres."
            msg.contains("network error", ignoreCase = true) -> "Error de red. Verificá tu conexión a internet."
            else -> "Error de autenticación: $msg"
        }
    }
}
