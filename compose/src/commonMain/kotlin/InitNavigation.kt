package dev.inmo.navigation.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.inmo.navigation.compose.ComposeNavigationFallback.Presentation
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationInitialization
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.initializeNavigation
import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first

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

/** Keeps the initial content mounted until its node finishes pausing and is destroyed. */
@Composable
private fun <Base> DrawNavigationWithInitialContent(
    initialization: NavigationInitialization<Base>,
    defaultInitBlock: @Composable NavigationNode<out Base, Base>.() -> Unit,
) {
    val initial = initialization.fallback
    val source = initial?.first as? ComposeNavigationFallback<*>
    if (source != null) {
        val node = initial.second
        var ready by remember {
            mutableStateOf(value = false)
        }
        LaunchedEffect(key1 = node) {
            // No host reserves the initial node while waiting for its next frame.
            ready = true
            node.lifetime.join()
            ready = false
        }
        if (!ready) return

        var retry by remember {
            mutableIntStateOf(value = 0)
        }
        val attempt = remember(key1 = retry) {
            source.acquire(run = initialization)
        }
        if (attempt == null) {
            LaunchedEffect(key1 = retry) {
                source.presentation.first {
                    it !is Presentation.Host || !it.run.isActive
                }
                retry++
            }
            return
        }
        if (attempt is Presentation.Host && initialization.isActive && node.lifetime.isActive) {
            CompositionLocalProvider(LocalInitialHost provides attempt) {
                DrawInjectedNavigationNode(
                    node = node,
                    additionalCodeInNodeContext = defaultInitBlock,
                )
            }
            SideEffect(key1 = attempt) {
                attempt.finishFrame()
            }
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
    defaultNode: ComposeNavigationFallback<Base>? = null,
    defaultInitBlock: @Composable (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    val owner = scope.coroutineContext[Job]
    var initialization by remember(
        key1 = rootChain,
        key2 = owner,
    ) {
        mutableStateOf<NavigationInitialization<Base>?>(value = null)
    }
    LaunchedEffect(
        key1 = rootChain,
        key2 = owner,
    ) {
        val attached = rootChain.initializeNavigation(
            configsRepo = configsRepo,
            scope = scope,
            defaultStartChain = defaultStartChain,
            defaultNode = defaultNode,
            dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
        )
        initialization = attached
        attached?.awaitCompletion()
        initialization = null
    }
    val attached = initialization ?: return
    key(attached) {
        val injected = rememberComposeInjectedChainsAndNodes()
        doWithComposeInjectedChainsAndNodesInLocalProvider(composeInjectedChainsAndNodes = injected) {
            doWithNodesFactoryInLocalProvider(factory = nodesFactory) {
                doWithChainInLocalProvider(chain = rootChain) {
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
    defaultNode = ComposeNavigationFallback(config = rootNodeConfig),
    defaultInitBlock = defaultInitBlock,
)
