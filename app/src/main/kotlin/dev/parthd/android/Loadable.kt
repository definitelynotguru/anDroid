package dev.parthd.android

/** Mutually exclusive load state for async screen and tab data. */
sealed interface Loadable<out T> {
    data object Loading : Loadable<Nothing>
    data class Offline<out T>(val cached: T? = null) : Loadable<T>
    data class Content<out T>(
        val data: T,
        val refreshing: Boolean = false,
        val refreshError: String? = null,
    ) : Loadable<T>
    data class Failed(val message: String?) : Loadable<Nothing>
}

val <T> Loadable<T>.dataOrNull: T?
    get() = when (this) {
        is Loadable.Content -> data
        is Loadable.Offline -> cached
        Loadable.Loading, is Loadable.Failed -> null
    }

val Loadable<*>.isLoading: Boolean
    get() = when (this) {
        Loadable.Loading -> true
        is Loadable.Content -> refreshing
        is Loadable.Offline, is Loadable.Failed -> false
    }

val Loadable<*>.errorOrNull: String?
    get() = when (this) {
        is Loadable.Failed -> message
        is Loadable.Content -> refreshError
        Loadable.Loading, is Loadable.Offline -> null
    }
