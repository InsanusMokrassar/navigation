package dev.inmo.navigation.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationInitialization
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.initializeNavigation
import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/** Keeps the composition-created root stable and disposes it when its host leaves. */
@Composable
internal fun <Base> rememberNavigationRoot(nodesFactory: NavigationNodeFactory<Base>): NavigationChain<Base> {
    val rootChain = remember {
        NavigationChain(
            parentNode = null,
            nodeFactory = nodesFactory,
        )
    }
    DisposableEffect(rootChain) {
        onDispose(rootChain::dispose)
    }
    return rootChain
}

/** Signals that the initial fallback content was successfully applied by its first host. */
private class DefaultNavigationMount<Base>(
    val node: NavigationNode<out Base, Base>,
    private val commit: () -> Unit,
) {
    val applied = CompletableDeferred<Unit>()

    fun onApplied() {
        commit()
        applied.complete(Unit)
    }
}

/** A renderer whose claim to the initial node has resolved. */
private class NavigationRenderState<Base>(val fallback: DefaultNavigationMount<Base>?)

/** Resolves the fallback slot before allowing any node in this stack to draw. */
@Composable
private fun <Base> DrawNavigationWithInitialContent(
    initialization: NavigationInitialization<Base>,
    defaultInitBlock: @Composable NavigationNode<out Base, Base>.() -> Unit,
) {
    var renderState by remember(initialization) { mutableStateOf<NavigationRenderState<Base>?>(null) }
    LaunchedEffect(initialization) {
        initialization.presentPendingDefaultNode { node, commit ->
            val initialMount = DefaultNavigationMount(
                node = node,
                commit = commit,
            )
            renderState = NavigationRenderState(fallback = initialMount)
            initialMount.applied.await()
        }
        if (renderState == null) {
            renderState = NavigationRenderState(fallback = null)
        }
    }
    val state = renderState ?: return
    state.fallback?.let { initialMount ->
        val node = initialMount.node
        LaunchedEffect(initialMount) {
            // A pending push and an outgoing node can both be absent from the stack while live.
            node.lifetime.join()
            initialMount.onApplied()
            renderState = NavigationRenderState(fallback = null)
        }
        if (node.lifetime.isActive) {
            doWithNodeInLocalProvider(node) {
                DrawInjectedNavigationNode(
                    node = node,
                    additionalCodeInNodeContext = defaultInitBlock,
                )
            }
            SideEffect(initialMount::onApplied)
        }
    }
    DrawStackNodes<Base>()
}

/** Attaches this composition to the chain's owner and draws its current navigation stack. */
@Composable
private fun <Base> InitNavigationContent(
    defaultStartChain: ConfigHolder.Chain<Base>?,
    configsRepo: NavigationConfigsRepo<Base>,
    nodesFactory: NavigationNodeFactory<Base>,
    scope: CoroutineScope,
    dropRedundantChainsOnRestore: Boolean,
    rootChain: NavigationChain<Base>,
    defaultNodeConfig: (() -> Base)? = null,
    defaultInitBlock: @Composable (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    val owner = scope.coroutineContext[Job]
    var initialization by remember(rootChain, owner) { mutableStateOf<NavigationInitialization<Base>?>(null) }
    LaunchedEffect(rootChain, owner) {
        val attached = rootChain.initializeNavigation(
            configsRepo = configsRepo,
            scope = scope,
            defaultStartChain = defaultStartChain,
            defaultNodeConfig = defaultNodeConfig,
            dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
        )
        initialization = attached
        attached?.lifetime?.join()
        initialization = null
    }
    val attached = initialization ?: return
    val injected = InternalLocalComposeInjectedChainsAndNodesProvider.current
    doWithComposeInjectedChainsAndNodesInLocalProvider(injected) {
        doWithNodesFactoryInLocalProvider(nodesFactory) {
            doWithChainInLocalProvider(rootChain) {
                if (defaultInitBlock != null) {
                    DrawNavigationWithInitialContent(
                        initialization = attached,
                        defaultInitBlock = defaultInitBlock,
                    )
                } else {
                    DrawStackNodes<Base>()
                }
            }
        }
    }
}

/**
 * Restores and draws [rootChain] using a navigation worker and saver owned by [scope]'s Job.
 * Repeated mounts of the same chain with the same live Job reuse the existing initialization.
 *
 * @param defaultStartChain Config used when the repository has no saved navigation.
 * @param configsRepo Supplies the initial hierarchy and stores changes while the owner is active.
 * @param nodesFactory Creates navigation nodes from their configs.
 * @param scope Scope whose Job owns navigation independently of a renderer mount.
 * @param dropRedundantChainsOnRestore Drops chains with empty content on restore.
 * @param rootChain The chain to initialize and draw. The default chain belongs to the composition.
 */
@Composable
fun <Base> initNavigation(
    defaultStartChain: ConfigHolder.Chain<Base>,
    configsRepo: NavigationConfigsRepo<Base>,
    nodesFactory: NavigationNodeFactory<Base>,
    scope: CoroutineScope = rememberCoroutineScope(),
    dropRedundantChainsOnRestore: Boolean = false,
    rootChain: NavigationChain<Base> = rememberNavigationRoot(nodesFactory),
) = InitNavigationContent(
    defaultStartChain = defaultStartChain,
    configsRepo = configsRepo,
    nodesFactory = nodesFactory,
    scope = scope,
    dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
    rootChain = rootChain,
)

/**
 * Restores and draws [rootChain] using a navigation worker and saver owned by [scope]'s Job.
 * When there is no saved hierarchy, the first committed host runs [defaultInitBlock] in the
 * context of the fallback node. Later mounts draw that hierarchy through the ordinary stack.
 *
 * @param rootNodeConfig Config of the fallback node used when there is no saved hierarchy.
 * @param configsRepo Supplies the initial hierarchy and stores changes while the owner is active.
 * @param nodesFactory Creates navigation nodes from their configs.
 * @param scope Scope whose Job owns navigation independently of a renderer mount.
 * @param dropRedundantChainsOnRestore Drops chains with empty content on restore.
 * @param rootChain The chain to initialize and draw. The default chain belongs to the composition.
 * @param defaultInitBlock Initial content in the fallback node's context.
 */
@Composable
fun <Base> initNavigation(
    rootNodeConfig: Base,
    configsRepo: NavigationConfigsRepo<Base>,
    nodesFactory: NavigationNodeFactory<Base>,
    scope: CoroutineScope = rememberCoroutineScope(),
    dropRedundantChainsOnRestore: Boolean = false,
    rootChain: NavigationChain<Base> = rememberNavigationRoot(nodesFactory),
    defaultInitBlock: @Composable NavigationNode<out Base, Base>.() -> Unit
) = InitNavigationContent(
    defaultStartChain = null,
    configsRepo = configsRepo,
    nodesFactory = nodesFactory,
    scope = scope,
    dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
    rootChain = rootChain,
    defaultNodeConfig = { rootNodeConfig },
    defaultInitBlock = defaultInitBlock,
)
