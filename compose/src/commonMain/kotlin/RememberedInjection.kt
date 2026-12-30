package dev.inmo.navigation.compose

import androidx.compose.runtime.RememberObserver
import dev.inmo.navigation.core.InternalNavigationApi
import dev.inmo.navigation.core.NavigationInjection

/**
 * Publishes the prepared entry only if Compose applies its slot. Leaving an applied slot
 * keeps the entry in the session. An abandoned frame releases its unpublished resources.
 *
 * @param host The first-frame reservation, or null for an ordinary composition.
 * @param draft A detached entry from the current chain's factory.
 */
@OptIn(InternalNavigationApi::class)
internal class RememberedInjection<T>(
    private val host: ComposeNavigationFallback.Presentation.Host?,
    private val draft: NavigationInjection<T>,
) : RememberObserver {
    /** Available to nested composables during this frame, before navigation begins. */
    val value: T
        get() = draft.value

    /** Publishes the entry during apply, before any user side effects. */
    override fun onRemembered() {
        draft.resolve(
            applied = host == null || host.installed,
            onSettled = host?.trackPublication(),
        )
    }

    /** The graph owns a published entry independently of this slot. */
    override fun onForgotten() = Unit

    /** Releases an entry when no frame was applied. */
    override fun onAbandoned() {
        draft.resolve(applied = false)
    }
}
