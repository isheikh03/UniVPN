package app.univpn.application

import app.univpn.domain.FieldError

/** Expected failures, each with wording that can be shown to the user as is. */
sealed interface AppError {
    val message: String

    data class Invalid(val fields: List<FieldError>) : AppError {
        override val message = fields.firstOrNull()?.message ?: "Check the highlighted fields."
    }

    data class NotFound(override val message: String) : AppError
    data class Vault(override val message: String) : AppError
    data class Storage(override val message: String) : AppError
}

sealed interface Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>
    data class Failed(val error: AppError) : Outcome<Nothing>
}

inline fun <T> Outcome<T>.onOk(block: (T) -> Unit): Outcome<T> = also { if (it is Outcome.Ok) block(it.value) }
inline fun <T> Outcome<T>.onFailed(block: (AppError) -> Unit): Outcome<T> = also { if (it is Outcome.Failed) block(it.error) }
