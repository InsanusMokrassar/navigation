package dev.inmo.navigation.core.repo

import dev.inmo.kslog.common.TagLogger
import dev.inmo.kslog.common.d
import dev.inmo.kslog.common.i
import dev.inmo.micro_utils.coroutines.subscribeLoggingDropExceptions
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.configs.NavigationNodeDefaultConfig
import dev.inmo.navigation.core.extensions.*
import kotlinx.coroutines.*

/**
 * Saves [chainToSave] when a storable stack or config changes under [listeningChain].
 * Cancelling the returned job or [scope] stops saving. Each config subscription also ends
 * with its node, even when removing an ancestor produces no stack change for that node.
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

    return listeningChain.onChangesInSubChains(
        scope = scope
    ) { chain, diff ->
        if (!chain.recursivelyStorableInNavigationHierarchy()) {
            logger.i { "Skip saving of hierarchy on change $diff. Reason: chain unsavable" }
            return@onChangesInSubChains
        }
        val eventsForSave = mutableSetOf<String>()

        val chainScope = CoroutineScope(context = currentCoroutineContext())
        diff.added.forEach { (_, node) ->
            if (node.stackStorableInNavigationHierarchy()) {
                eventsForSave.add("node adding (${node.config})")
                val subscription = node.configState.subscribeLoggingDropExceptions(scope = chainScope) {
                    if (node.lifetime.isActive && node.stackStorableInNavigationHierarchy()) {
                        save("config change")
                    }
                }
                val lifetimeHandle = node.lifetime.invokeOnCompletion {
                    subscription.cancel()
                }
                subscription.invokeOnCompletion {
                    lifetimeHandle.dispose()
                }
            }
        }

        diff.removed.forEach { (_, it) ->
            if ((it.config as? NavigationNodeDefaultConfig) ?.storableInNavigationHierarchy != false) {
                eventsForSave.add("node removing (${it.config})")
            }
        }

        if (eventsForSave.isNotEmpty()) {
            save(eventsForSave.joinToString("|"))
        }
    }
}

fun <T> NavigationChain<T>.enableSavingHierarchy(
    repo: NavigationConfigsRepo<T>,
    scope: CoroutineScope,
    chainToSave: NavigationChain<T> = rootChain()
): Job = repo.enableSavingHierarchy(this, scope, chainToSave)
