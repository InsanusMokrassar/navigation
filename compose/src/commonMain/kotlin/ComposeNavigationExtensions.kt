package dev.inmo.navigation.compose

import androidx.compose.runtime.*
import dev.inmo.micro_utils.coroutines.subscribeLoggingDropExceptions
import dev.inmo.navigation.core.InternalNavigationApi
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationChainId
import dev.inmo.navigation.core.NavigationInjection
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.extensions.onChainRemovedFlow
import dev.inmo.navigation.core.onDestroyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take

private class DrawingChildren(private val parent: DrawingChildren?) {
    var count by mutableStateOf(0)
        private set

    fun changeCount(change: Int) {
        count += change
        parent?.changeCount(change)
    }
}

private val LocalDrawingChildren = compositionLocalOf<DrawingChildren?> { null }

/** A new renderer has no local counts yet. Include descendants still drawing on another host. */
@OptIn(InternalNavigationApi::class)
private fun NavigationNode<*, *>.hasDrawingDescendant(): Boolean = subchainsFlow.value.any { branch ->
    fun drawing(node: NavigationNode<*, *>): Boolean =
        (node is ComposeNode && node.drawerState.value != null) || node.hasDrawingDescendant()

    branch.outgoingNode.value?.let(::drawing) == true || branch.stackFlow.value.any(::drawing)
}

/** Tracks a drawer for exactly as long as its content is composed, including outgoing animations. */
@Composable
internal fun <Base> DrawNode(
    node: NavigationNode<out Base, Base>,
    drawSubchains: Boolean = true,
): Boolean {
    val parentDrawingChildren = LocalDrawingChildren.current
    val drawingChildren = remember(parentDrawingChildren, node) { DrawingChildren(parentDrawingChildren) }
    val requestedDrawer = if (node is ComposeNode) node.drawerState.collectAsState().value else null
    // During the first frame the previous host may be paused inside a child's animation.
    // After apply, use only this composition's counts so a frozen host cannot pin its parent.
    var inheritChildren by remember(key1 = node) {
        mutableStateOf(value = requestedDrawer == null && node.hasDrawingDescendant())
    }
    if (inheritChildren) {
        SideEffect {
            inheritChildren = false
        }
    }
    val hasChildren = inheritChildren || drawingChildren.count > 0
    val drawer = requestedDrawer ?: if (node is ComposeNode && hasChildren) node.onDrawLambda else null
    val drawing = if (node is ComposeNode) drawer != null else drawSubchains || hasChildren

    // Only requested Compose drawers contribute activity; empty containers and retained drawers do not.
    val activeDrawer = requestedDrawer != null
    DisposableEffect(parentDrawingChildren, node, activeDrawer) {
        if (activeDrawer) parentDrawingChildren?.changeCount(1)
        onDispose {
            if (activeDrawer) parentDrawingChildren?.changeCount(-1)
        }
    }
    CompositionLocalProvider(LocalDrawingChildren provides drawingChildren) {
        if (node is ComposeNode && drawer != null) {
            DisposableEffect(key1 = node) {
                node.attachDrawer()
                onDispose {
                    node.detachDrawer()
                }
            }
            drawer()
        } else if (drawing) {
            SubchainsHandling<Base>()
        }
    }
    return drawing
}

/**
 * Draws the latest node and keeps outgoing compositions until their drawers and descendants finish pausing.
 */
@OptIn(InternalNavigationApi::class)
@Composable
internal fun <Base> DrawStackNodes() {
    val chain = getChainFromLocalProvider<Base>() ?: return
    val stack = chain.stackFlow.collectAsState()
    val latestNode = stack.value.lastOrNull()
    val outgoing = chain.outgoingNode.collectAsState().value
    val provider = rememberComposeInjectedChainsAndNodes()
    var retainedNodes by remember(chain) { mutableStateOf(emptyList<NavigationNode<out Base, Base>>()) }
    val drawingNodes = mutableListOf<NavigationNode<out Base, Base>>()
    // A host attaching during a reversed replacement can finish an animation in the old subtree.
    (retainedNodes + listOfNotNull(outgoing) + stack.value).distinct().forEach { node ->
        key(node, node.hashCode()) {
            val drawSubchains = node === latestNode || node === outgoing
            if (node !in provider.nodes) {
                doWithNodeInLocalProvider(node = node) {
                    val drawn = DrawNode(
                        node = node,
                        drawSubchains = drawSubchains,
                    )
                    if (drawn) drawingNodes.add(node)
                }
            }
        }
    }
    SideEffect { retainedNodes = drawingNodes }
}

/**
 * Calls [DrawChain] on each [NavigationChain] in [NavigationNode.subchainsFlow] of [this]
 */
@Composable
internal fun <Base> SubchainsHandling(filter: (NavigationChain<Base>) -> Boolean = { true }) {
    val node = getNodeFromLocalProvider<Base>() ?: return
    val subchainsState = node.subchainsFlow.collectAsState()
    val rawSubchains = subchainsState.value
    val filteredSubchains = rawSubchains.filter(filter)

    val provider = rememberComposeInjectedChainsAndNodes()
    filteredSubchains.forEach {
        if (provider.chains.contains(it) == false) {
            doWithChainInLocalProvider(it) {
                DrawChain<Base>()
            }
        }
    }
}

/**
 * Main purpose of this function - is to call [DrawStackNodes] to provide stack drawing
 *
 * @param onDismiss Will be called when [this] [NavigationChain] must be dropped
 * @param beforeNodes Will be called **before** [DrawStackNodes] will be called
 */
@Composable
internal fun <Base> DrawChain(
    onDismiss: (suspend NavigationChain<Base>.() -> Unit)? = null,
    beforeNodes: @Composable NavigationChain<Base>.() -> Unit = {  }
) {
    val chain = getChainFromLocalProvider<Base>() ?: return
    key(onDismiss, chain.parentNode) {
        onDismiss ?.let {
            chain.parentNode ?.let { parentNode ->
                val scope = rememberCoroutineScope()

                remember {
                    parentNode.onChainRemovedFlow.filter { it.any { it.value === chain } }.subscribeLoggingDropExceptions(scope) {
                        onDismiss(chain)
                    }
                }
            }
        }
    }

    chain.beforeNodes()
    DrawStackNodes<Base>()
}

/**
 * Exclude an injected entry before this frame reaches the regular stack drawer. A discarded
 * frame never runs disposal effects, so release its temporary registration on abandonment too.
 */
@Composable
private fun <T> MutableSet<T>.RegisterInjection(entry: T) {
    remember(
        key1 = this,
        key2 = entry,
    ) {
        val added = add(element = entry)
        object : RememberObserver {
            override fun onRemembered() = Unit

            override fun onForgotten() {
                remove(element = entry)
            }

            override fun onAbandoned() {
                if (added) remove(element = entry)
            }
        }
    }
}

/**
 * Creates one branch on the current parent. A child inherits its parent’s factory, so a
 * replacement factory from the rendering composition cannot create an extra child.
 */
@OptIn(InternalNavigationApi::class)
@Composable
fun <Base> InjectNavigationChain(
    onDismiss: (suspend NavigationChain<Base>.() -> Unit)? = null,
    id: NavigationChainId? = null,
    beforeNodes: @Composable NavigationChain<Base>.() -> Unit
) {
    val rootNode = getNodeFromLocalProvider<Base>()
    val host = LocalInitialHost.current
    val chain = if (rootNode == null) {
        val factory = getNodesFactoryFromLocalProvider<Base>()
        remember(key1 = factory) {
            NavigationChain(
                parentNode = null,
                nodeFactory = factory,
                id = id,
            )
        }
    } else {
        remember(key1 = rootNode) {
            RememberedInjection(
                host = host,
                draft = NavigationInjection.branch(
                    parent = rootNode,
                    id = id,
                ),
            )
        }.value
    }
    val provider = rememberComposeInjectedChainsAndNodes()
    provider.chains.RegisterInjection(entry = chain)
    doWithComposeInjectedChainsAndNodesInLocalProvider(composeInjectedChainsAndNodes = provider) {
        doWithChainInLocalProvider(chain = chain) {
            DrawChain(
                onDismiss = onDismiss,
                beforeNodes = beforeNodes,
            )
        }
    }
}

/**
 * Just calls [InjectNavigationChain]
 */
@Composable
@Deprecated("Renamed", ReplaceWith("InjectNavigationChain(onDismiss, id, block)", "dev.inmo.navigation.compose.InjectNavigationChain"))
fun <Base> SubChain(
    onDismiss: (suspend NavigationChain<Base>.() -> Unit)? = null,
    id: NavigationChainId? = null,
    beforeNodes: @Composable NavigationChain<Base>.() -> Unit
) {
    InjectNavigationChain(onDismiss = onDismiss, id = id, beforeNodes = beforeNodes)
}

/**
 * **If [this] is [ComposeNode]** provides [this] with [doWithNodeInLocalProvider] for [actionInContext]
 *
 * @param onDismiss Will be called when [this] [InjectNavigationNode] will be removed from its [NavigationChain]
 */
@Composable
internal fun <Base> NavigationNode<*, Base>.Use(
    onDismiss: (suspend NavigationNode<*, Base>.() -> Unit)? = null,
    actionInContext: @Composable() (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    key(this) {
        doWithNodeInLocalProvider(this) {
            actionInContext ?.invoke(this)
        }
    }

    key(this, onDismiss) {
        onDismiss ?.let { onDismiss ->
            val scope = rememberCoroutineScope()

            onDestroyFlow.take(1).subscribeLoggingDropExceptions(scope) {
                onDismiss(this)
            }
        }
    }
}

/** Draws an existing injected node in its slot and excludes it from the normal stack drawer. */
@Composable
internal fun <Base> DrawInjectedNavigationNode(
    node: NavigationNode<out Base, Base>,
    onDismiss: (suspend NavigationNode<*, Base>.() -> Unit)? = null,
    additionalCodeInNodeContext: @Composable (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    val provider = rememberComposeInjectedChainsAndNodes()
    provider.nodes.RegisterInjection(entry = node)
    doWithNodeInLocalProvider(node = node) {
        DrawNode(node = node)
    }
    node.Use(
        onDismiss = onDismiss,
        actionInContext = additionalCodeInNodeContext,
    )
}

/**
 * Calls [NavigationChain.push] on [this] receiver and [Use] returned [NavigationNode] with passing of
 * [onDismiss] and [additionalCodeInNodeContext] to it
 */
@OptIn(InternalNavigationApi::class)
@Composable
internal fun <Base> PushAndDrawNodeInStack(
    config: Base,
    onDismiss: (suspend NavigationNode<*, Base>.() -> Unit)? = null,
    additionalCodeInNodeContext: @Composable() (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    val chain = getChainFromLocalProvider<Base>() ?: return
    val host = LocalInitialHost.current
    val previous = remember(key1 = chain) {
        mutableStateOf<NavigationNode<out Base, Base>?>(value = null)
    }
    // Compose the entire nested graph in one frame. An abandoned frame publishes nothing.
    val node = remember(
        key1 = chain,
        key2 = config,
    ) {
        NavigationInjection.node(
            chain = chain,
            config = config,
        )?.let {
            RememberedInjection(
                host = host,
                draft = it,
            )
        }
    }?.value

    SideEffect(key1 = node) {
        val old = previous.value
        previous.value = node
        if (old != null && old !== node) chain.drop(node = old)
    }
    node?.let {
        DrawInjectedNavigationNode(
            node = it,
            onDismiss = onDismiss,
            additionalCodeInNodeContext = additionalCodeInNodeContext,
        )
    }
}

/**
 * Trying to get current [NavigationChain] using [getChainFromLocalProvider] and calls [PushAndDrawNodeInStack] with
 * passing both [config], [onDismiss] and [additionalCodeInNodeContext]
 *
 * If [NavigationChain] is absent in context, will create new one with [InjectNavigationChain] and pass calling of [PushAndDrawNodeInStack]
 * as [PushAndDrawNodeInStack]
 */
@Composable
fun <Base> InjectNavigationNode(
    config: Base,
    onDismiss: (suspend NavigationNode<*, Base>.() -> Unit)? = null,
    additionalCodeInNodeContext: @Composable() (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    val existsChain = getChainFromLocalProvider<Base>()
    if (existsChain == null) {
        InjectNavigationChain<Base> {
            PushAndDrawNodeInStack(config, onDismiss, additionalCodeInNodeContext)
        }
    } else {
        PushAndDrawNodeInStack(config, onDismiss, additionalCodeInNodeContext)
    }
}

/**
 * Just calling [InjectNavigationNode] with passing arguments as is
 */
@Composable
@Deprecated("Renamed", ReplaceWith("InjectNavigationNode(config, onDismiss, additionalCodeInNodeContext)", "dev.inmo.navigation.compose.InjectNavigationNode"))
fun <Base> NavigationSubNode(
    config: Base,
    onDismiss: (suspend NavigationNode<*, Base>.() -> Unit)? = null,
    additionalCodeInNodeContext: @Composable() (NavigationNode<out Base, Base>.() -> Unit)? = null,
) {
    InjectNavigationNode(config, onDismiss, additionalCodeInNodeContext)
}
