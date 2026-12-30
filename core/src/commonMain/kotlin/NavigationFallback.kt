package dev.inmo.navigation.core

/**
 * Provides the initial node configuration for a host without a saved or default hierarchy.
 * The original provider accompanies that node until it is destroyed, including across owner changes.
 */
fun interface NavigationFallback<out Base> {
    /** Called once when creating the initial node. */
    fun config(): Base
}
