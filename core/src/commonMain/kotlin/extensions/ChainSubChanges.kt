package dev.inmo.navigation.core.extensions

import dev.inmo.micro_utils.common.*
import dev.inmo.micro_utils.coroutines.LinkedSupervisorScope
import dev.inmo.micro_utils.coroutines.subscribeLoggingDropExceptions
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeId
import kotlinx.coroutines.*

/** Detaches old entries before attaching replacements, which may reuse their predecessors' IDs. */
internal inline fun <T> Diff<T>.forEachMembershipChange(
    onRemoved: (T) -> Unit,
    onAdded: (T) -> Unit,
) {
    removed.forEach {
        onRemoved(it.value)
    }
    replaced.forEach {
        onRemoved(it.first.value)
    }
    replaced.forEach {
        onAdded(it.second.value)
    }
    added.forEach {
        onAdded(it.value)
    }
}

/** Ends observation with either owner and unlinks a stopped observer from a still-live hierarchy. */
private fun CoroutineScope.subtreeScope(lifetime: Job): CoroutineScope {
    val observer = LinkedSupervisorScope()
    val link = lifetime.invokeOnCompletion {
        observer.cancel()
    }
    observer.coroutineContext.job.invokeOnCompletion {
        link.dispose()
    }
    return observer
}

/** Keeps each node's config and descendant subscriptions in the job removed with its stack entry. */
internal fun <Base> NavigationChain<Base>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit,
    onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit,
    onConfigChange: ((NavigationNode<out Base, Base>) -> Unit)?,
): Job {
    val subscope = scope.subtreeScope(lifetime = lifetime)
    val listeningJobs = mutableMapOf<NavigationNodeId, Job>()
    onNodesStackDiffFlow(initial = emptyList()).subscribeLoggingDropExceptions(scope = subscope) { diff ->
        diff.forEachMembershipChange(
            onRemoved = {
                listeningJobs.remove(it.id)?.cancel()
            },
            onAdded = { node ->
                listeningJobs[node.id] = node.onChangesInSubTree(
                    scope = subscope,
                    onChangeInSubNode = onChangeInSubNode,
                    onChangeInSubChain = onChangeInSubChain,
                    onConfigChange = onConfigChange,
                )
            },
        )
        onChangeInSubChain(
            this@onChangesInSubTree,
            diff,
        )
    }

    return subscope.coroutineContext.job
}

/** Observes nested chains and, for a saver, the current config and subsequent changes. */
private fun <Base> NavigationNode<out Base, Base>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit,
    onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit,
    onConfigChange: ((NavigationNode<out Base, Base>) -> Unit)?,
): Job {
    val subscope = scope.subtreeScope(lifetime = lifetime)
    val listeningJobs = mutableMapOf<NavigationChain<Base>, Job>()
    onChainsStackDiffFlow(initial = emptyList()).subscribeLoggingDropExceptions(scope = subscope) { diff ->
        diff.forEachMembershipChange(
            onRemoved = {
                listeningJobs.remove(it)?.cancel()
            },
            onAdded = { chain ->
                listeningJobs[chain] = chain.onChangesInSubTree(
                    scope = subscope,
                    onChangeInSubChain = onChangeInSubChain,
                    onChangeInSubNode = onChangeInSubNode,
                    onConfigChange = onConfigChange,
                )
            },
        )
        onChangeInSubNode(
            this@onChangesInSubTree,
            diff,
        )
    }

    if (onConfigChange != null) {
        configState.subscribeLoggingDropExceptions(scope = subscope) {
            onConfigChange(this@onChangesInSubTree)
        }
    }

    return subscope.coroutineContext.job
}

/** Observes structural changes below this chain until cancellation or disposal. */
fun <Base> NavigationChain<Base>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit,
    onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit,
): Job = onChangesInSubTree(
    scope = scope,
    onChangeInSubChain = onChangeInSubChain,
    onChangeInSubNode = onChangeInSubNode,
    onConfigChange = null,
)

/** Observes structural changes below this node until cancellation or the end of its lifetime. */
fun <Config : Base, Base> NavigationNode<Config, Base>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit,
    onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit,
): Job = onChangesInSubTree(
    scope = scope,
    onChangeInSubNode = onChangeInSubNode,
    onChangeInSubChain = onChangeInSubChain,
    onConfigChange = null,
)

/** Reports both the old and new entries of replacements in the combined tree view. */
fun <Base> Either<NavigationChain<Base>, NavigationNode<out Base, Base>>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubChainOrNode: suspend (Either<NavigationChain<Base>, NavigationNode<out Base, Base>>, Diff<Either<NavigationChain<Base>, NavigationNode<out Base, Base>>>) -> Unit
): Job {
    val onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit = { chain, diff ->
        onChangeInSubChainOrNode(
            chain.either(),
            Diff(
                removed = diff.removed.map {
                    IndexedValue(
                        it.index,
                        it.value.either()
                    )
                },
                added = diff.added.map {
                    IndexedValue(
                        it.index,
                        it.value.either()
                    )
                },
                replaced = diff.replaced.map {
                    Pair(
                        IndexedValue(
                            index = it.first.index,
                            value = it.first.value.either()
                        ),
                        IndexedValue(
                            it.second.index,
                            it.second.value.either()
                        )
                    )
                }
            )
        )
    }
    val onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit = { node, diff ->
        onChangeInSubChainOrNode(
            node.either(),
            Diff(
                removed = diff.removed.map {
                    IndexedValue(
                        it.index,
                        it.value.either()
                    )
                },
                added = diff.added.map {
                    IndexedValue(
                        it.index,
                        it.value.either()
                    )
                },
                replaced = diff.replaced.map {
                    Pair(
                        IndexedValue(
                            index = it.first.index,
                            value = it.first.value.either()
                        ),
                        IndexedValue(
                            it.second.index,
                            it.second.value.either()
                        )
                    )
                }
            )
        )
    }

    return mapOnFirst {
        it.onChangesInSubTree(scope, onChangeInSubChain, onChangeInSubNode)
    } ?: mapOnSecond {
        it.onChangesInSubTree(scope, onChangeInSubNode, onChangeInSubChain)
    } ?: error("$this must contains node or chain")
}

fun <Base> NavigationChain<Base>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubChainOrNode: suspend (Either<NavigationChain<Base>, NavigationNode<out Base, Base>>, Diff<Either<NavigationChain<Base>, NavigationNode<out Base, Base>>>) -> Unit
) = either<NavigationChain<Base>, NavigationNode<out Base, Base>>().onChangesInSubTree(
    scope,
    onChangeInSubChainOrNode
)

fun <Base> NavigationNode<out Base, Base>.onChangesInSubTree(
    scope: CoroutineScope,
    onChangeInSubChainOrNode: suspend (Either<NavigationChain<Base>, NavigationNode<out Base, Base>>, Diff<Either<NavigationChain<Base>, NavigationNode<out Base, Base>>>) -> Unit
) = this.either<NavigationChain<Base>, NavigationNode<out Base, Base>>().onChangesInSubTree(
    scope,
    onChangeInSubChainOrNode
)

fun <Base> NavigationChain<Base>.onChangesInSubChains(
    scope: CoroutineScope,
    onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit
) = onChangesInSubTree(scope, onChangeInSubChain, { _, _ -> /* do nothing */})

fun <Base> NavigationChain<Base>.onChangesInSubNodes(
    scope: CoroutineScope,
    onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit
) = onChangesInSubTree(scope, { _, _ -> /* do nothing */}, onChangeInSubNode)

fun <Base> NavigationNode<out Base, Base>.onChangesInSubChains(
    scope: CoroutineScope,
    onChangeInSubChain: suspend (NavigationChain<Base>, Diff<NavigationNode<out Base, Base>>) -> Unit
) = onChangesInSubTree(scope, { _, _ -> /* do nothing */}, onChangeInSubChain)

fun <Base> NavigationNode<out Base, Base>.onChangesInSubNodes(
    scope: CoroutineScope,
    onChangeInSubNode: suspend (NavigationNode<out Base, Base>, Diff<NavigationChain<Base>>) -> Unit
) = onChangesInSubTree(scope, onChangeInSubNode, { _, _ -> /* do nothing */})
