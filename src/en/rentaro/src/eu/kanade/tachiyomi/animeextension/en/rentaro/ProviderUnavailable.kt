package eu.kanade.tachiyomi.animeextension.en.rentaro

/** An actionable backend failure which must not cancel other providers in an aggregate request. */
internal open class ProviderUnavailable(message: String) : Exception(message)
