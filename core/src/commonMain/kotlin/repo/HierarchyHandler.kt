package dev.inmo.navigation.core.repo

import dev.inmo.navigation.core.*

private fun <Base> ConfigHolder.Chain<Base>.restoreHierarchy(
    node: NavigationNode<out Base, Base>,
    dropRedundantChainsOnRestores: Boolean,
    push: NavigationChain<Base>.(Base) -> NavigationNode<out Base, Base>?,
): NavigationChain<Base> {
    val subchain = node.createEmptySubChain(id)

    firstNodeConfig?.restoreHierarchy(subchain, dropRedundantChainsOnRestores, push)

    return subchain
}

fun <Base> ConfigHolder.Chain<Base>.restoreHierarchy(
    node: NavigationNode<out Base, Base>,
    dropRedundantChainsOnRestores: Boolean = false
): NavigationChain<Base> = restoreHierarchy(node, dropRedundantChainsOnRestores, NavigationChain<Base>::push)

fun <Base> ConfigHolder.Chain<Base>.restoreHierarchy(
    factory: NavigationNodeFactory<Base>,
    chainToRestore: NavigationChain<Base> = NavigationChain(null, factory, id),
    dropRedundantChainsOnRestores: Boolean = false
): NavigationChain<Base> {
    firstNodeConfig ?.restoreHierarchy(chainToRestore, dropRedundantChainsOnRestores)

    return chainToRestore
}

private fun <Base> ConfigHolder.Node<Base>.restoreHierarchy(
    chain: NavigationChain<Base>,
    dropRedundantChainsOnRestores: Boolean,
    push: NavigationChain<Base>.(Base) -> NavigationNode<out Base, Base>?,
): NavigationNode<out Base, Base>? {
    val node = push(chain, config) ?: return null

    val createdSubchains = subchains.map {
        it.restoreHierarchy(node, dropRedundantChainsOnRestores, push)
    }

    if (dropRedundantChainsOnRestores) {
        node.subchains.forEach { subchain ->
            if (createdSubchains.any { it === subchain }) {
                return@forEach
            } else {
                subchain.clear()
            }
        }
    }

    subnode?.restoreHierarchy(chain, dropRedundantChainsOnRestores, push)

    return node
}

fun <Base> ConfigHolder.Node<Base>.restoreHierarchy(
    chain: NavigationChain<Base>,
    dropRedundantChainsOnRestores: Boolean = false
): NavigationNode<out Base, Base>? = restoreHierarchy(chain, dropRedundantChainsOnRestores, NavigationChain<Base>::push)

/** Creates the saved hierarchy before publishing any pushes, so a failed factory can be retried. */
internal fun <Base> ConfigHolder<Base>.prepareHierarchy(
    rootChain: NavigationChain<Base>,
    dropRedundantChainsOnRestore: Boolean,
    push: NavigationChain<Base>.(Base) -> NavigationNode<out Base, Base>?,
) {
    val first = when (this) {
        is ConfigHolder.Chain -> firstNodeConfig
        is ConfigHolder.Node -> this
    }
    first?.restoreHierarchy(
        chain = rootChain,
        dropRedundantChainsOnRestores = dropRedundantChainsOnRestore,
        push = push,
    )
}

fun <Base> NavigationChain<Base>.restoreHierarchy(
    holder: ConfigHolder.Node<Base>,
    dropRedundantChainsOnRestores: Boolean = false
): NavigationNode<out Base, Base>? {
    return holder.restoreHierarchy(
        this,
        dropRedundantChainsOnRestores
    )
}

fun <Base> NavigationNode<out Base, Base>.restoreHierarchy(
    holder: ConfigHolder.Chain<Base>,
    dropRedundantChainsOnRestores: Boolean = false,
): NavigationChain<Base> {
    return holder.restoreHierarchy(
        this,
        dropRedundantChainsOnRestores
    )
}

fun <T> restoreHierarchy(
    holder: ConfigHolder<T>,
    factory: NavigationNodeFactory<T>,
    rootChain: NavigationChain<T> = NavigationChain(null, factory),
    dropRedundantChainsOnRestore: Boolean = false
): NavigationChain<T>? {
    return when (holder) {
        is ConfigHolder.Chain -> {
            holder.restoreHierarchy(
                factory,
                rootChain,
                dropRedundantChainsOnRestore
            )
        }
        is ConfigHolder.Node -> {
            holder.restoreHierarchy(
                rootChain,
                dropRedundantChainsOnRestore
            ) ?.chain
        }
    }
}

fun <T> NavigationChain<T>.storeHierarchy(): ConfigHolder.Chain<T>? {
    return ConfigHolder.Chain(
        stack.firstOrNull() ?.storeHierarchy() ?: return null, // skip empty chains
        id
    )
}

fun <Base> NavigationNode<out Base, Base>.storeHierarchy(): ConfigHolder.Node<Base>? {
    return if (storableInNavigationHierarchy) {
        ConfigHolder.Node(
            config,
            chain.stack.dropWhile { it != this }.drop(1).firstOrNull() ?.storeHierarchy(),
            subchainsFlow.value.mapNotNull {
                it.storeHierarchy()
            }
        )
    } else {
        null
    }
}
