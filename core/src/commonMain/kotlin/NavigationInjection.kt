package dev.inmo.navigation.core

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * A new node or branch prepared for a renderer's apply pass. Preparation keeps the value out
 * of the live graph so the renderer can describe descendants and abandon the entire frame.
 * Resolving a draft once consumes its only operation, including any captured references.
 *
 * @property value The detached node or branch owned by this draft.
 */
@InternalNavigationApi
class NavigationInjection<out T> private constructor(
    val value: T,
    private val publication: Job? = null,
    resolve: (Boolean) -> Unit,
) {
    /** Guards against publishing a discarded value or releasing a published one. */
    private val pending = MutableStateFlow<((Boolean) -> Unit)?>(value = resolve)

    /**
     * Publishes only this new value on apply, or disposes it after abandonment. [onSettled] runs
     * after the entry reaches the live graph or its lifetime ends, even across worker restarts.
     */
    fun resolve(
        applied: Boolean,
        onSettled: (() -> Unit)? = null,
    ) {
        val action = pending.getAndUpdate {
            null
        } ?: return
        action(applied)
        if (onSettled == null) return

        if (publication == null) {
            onSettled()
        } else {
            publication.invokeOnCompletion {
                onSettled()
            }
        }
    }

    /** Creates drafts using the owning chain's factory. */
    companion object {
        /** A branch is invisible to stack observers and workers until its renderer applies it. */
        fun <Base> branch(
            parent: NavigationNode<out Base, Base>,
            id: NavigationChainId?,
        ): NavigationInjection<NavigationChain<Base>> {
            val chain = NavigationChain(
                parentNode = parent,
                nodeFactory = parent.chain.nodeFactory,
                id = id,
            )
            return NavigationInjection(value = chain) { applied ->
                if (applied && chain.lifetime.isActive) {
                    parent._subchainsFlow.value += chain
                } else {
                    chain.dispose()
                }
            }
        }

        /** A rejected config has no draft. Accepted nodes join the normal queue exactly once. */
        fun <Base> node(
            chain: NavigationChain<Base>,
            config: Base,
        ): NavigationInjection<NavigationNode<out Base, Base>>? {
            val node = chain.createNodeForPush(config = config) ?: return null
            val publication = Job(parent = node.lifetime)
            return NavigationInjection(
                value = node,
                publication = publication,
            ) { applied ->
                if (applied && node.lifetime.isActive) {
                    chain.enqueuePush(newNode = node) {
                        publication.complete()
                    }
                } else {
                    node.lifetime.cancel()
                }
            }
        }
    }
}
