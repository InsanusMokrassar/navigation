package dev.inmo.navigation.core.repo

import dev.inmo.kslog.common.TagLogger
import dev.inmo.kslog.common.d
import dev.inmo.kslog.common.i
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.extensions.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/**
 * Saves [chainToSave] when a storable stack or config changes under [listeningChain].
 * Cancelling the returned job or [scope] stops saving. A config subscription ends on removal,
 * replacement or the end of the node's lifetime, even if destruction fails after removal.
 */
fun <T> NavigationConfigsRepo<T>.enableSavingHierarchy(
    listeningChain: NavigationChain<T>,
    scope: CoroutineScope,
    chainToSave: NavigationChain<T> = listeningChain.rootChain()
): Job {
    val logger = TagLogger("HierarchySaver")
    fun save(event: String) {
        logger.d { "Start saving of hierarchy on $event" }
        save(chainToSave.storeHierarchy() ?: return)
        logger.d { "Completed saving of hierarchy on $event" }
    }

    fun NavigationNode<out T, T>.canSave(): Boolean =
        lifetime.isActive && chain.recursivelyStorableInNavigationHierarchy() && stackStorableInNavigationHierarchy()

    return listeningChain.onChangesInSubTree(
        scope = scope,
        onChangeInSubChain = { chain, diff ->
            if (!chain.recursivelyStorableInNavigationHierarchy()) {
                logger.i {
                    "Skip saving of hierarchy on change $diff. Reason: chain unsavable"
                }
                return@onChangesInSubTree
            }

            // A removed transient entry may have hidden the rest of the stack from storage.
            // Recompute the visible prefix even when the removed node itself was never saved.
            val removed = diff.removed.isNotEmpty() || diff.replaced.isNotEmpty()
            if (removed || diff.added.any { it.value.stackStorableInNavigationHierarchy() }) {
                save(event = "stack change")
            }
        },
        onChangeInSubNode = { node, diff ->
            // A detached chain can be disposed before its final stack update is collected.
            if ((diff.removed.isNotEmpty() || diff.replaced.isNotEmpty()) && node.canSave()) {
                save(event = "subchain removal")
            }
        },
        onConfigChange = { node ->
            if (node.canSave()) {
                save(event = "config change")
            }
        },
    )
}

fun <T> NavigationChain<T>.enableSavingHierarchy(
    repo: NavigationConfigsRepo<T>,
    scope: CoroutineScope,
    chainToSave: NavigationChain<T> = rootChain()
): Job = repo.enableSavingHierarchy(this, scope, chainToSave)
