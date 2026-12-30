package dev.inmo.navigation.core

import kotlinx.coroutines.flow.StateFlow

/**
 * Provides the initial node configuration for a host without a saved or default hierarchy.
 * The original provider accompanies that node until it is destroyed, including across owner changes.
 */
fun interface NavigationFallback<out Base> {
    /** Called once when creating the initial node. */
    fun config(): Base

    /** Optional signal that the initial graph can be saved. A plain fallback is ready immediately. */
    @InternalNavigationApi
    val ready: StateFlow<Boolean>?
        get() = null
}
