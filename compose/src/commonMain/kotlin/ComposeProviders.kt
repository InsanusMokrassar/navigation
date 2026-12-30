package dev.inmo.navigation.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory

val LocalNavigationNodeFactory = compositionLocalOf<NavigationNodeFactory<*>> { NavigationNodeFactory<Any> { _, _ -> null } }

internal val InternalLocalNavigationNodeFactory: ProvidableCompositionLocal<NavigationNodeFactory<*>> = compositionLocalOf<NavigationNodeFactory<*>> { NavigationNodeFactory<Any> { _, _ -> null } }
@Suppress("UNCHECKED_CAST")
private fun <Base> LocalNavigationNodeProvider(): ProvidableCompositionLocal<NavigationNode<out Base, Base>?> = InternalLocalNavigationNodeProvider as ProvidableCompositionLocal<NavigationNode<out Base, Base>?>
@Composable
fun <Base> getNodeFromLocalProvider(): NavigationNode<out Base, Base>? = LocalNavigationNodeProvider<Base>().current
@Composable
fun <Base> doWithNodeInLocalProvider(node: NavigationNode<out Base, Base>, block: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNavigationNodeProvider<Base>() provides node, block)
}

internal val InternalLocalNavigationChainProvider: ProvidableCompositionLocal<NavigationChain<*>?> = compositionLocalOf<NavigationChain<*>?> { NavigationChain<Any>(null, { _, _ -> null }) }
@Suppress("UNCHECKED_CAST")
private fun <Base> LocalNavigationChainProvider(): ProvidableCompositionLocal<NavigationChain<Base>?> = InternalLocalNavigationChainProvider as ProvidableCompositionLocal<NavigationChain<Base>?>
@Composable
fun <Base> getChainFromLocalProvider(): NavigationChain<Base>? = LocalNavigationChainProvider<Base>().current
@Composable
fun <Base> doWithChainInLocalProvider(chain: NavigationChain<Base>, block: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNavigationChainProvider<Base>() provides chain, block)
}

internal val InternalLocalNavigationNodeProvider: ProvidableCompositionLocal<NavigationNode<*, *>?> = compositionLocalOf {
    null
}
@Suppress("UNCHECKED_CAST")
private fun <Base> LocalNavigationNodeFactory(): ProvidableCompositionLocal<NavigationNodeFactory<Base>> = InternalLocalNavigationNodeFactory as ProvidableCompositionLocal<NavigationNodeFactory<Base>>
@Composable
fun <Base> getNodesFactoryFromLocalProvider(): NavigationNodeFactory<Base> = LocalNavigationNodeFactory<Base>().current
@Composable
fun <Base> doWithNodesFactoryInLocalProvider(factory: NavigationNodeFactory<Base>, block: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNavigationNodeFactory<Base>() provides factory, block)
}

/** Each host owns its exclusions, even while another composition is drawing the same root. */
private val InternalLocalComposeInjectedChainsAndNodesProvider = compositionLocalOf<ComposeInjectedChainsAndNodes?> {
    null
}

/** Inherit an explicit registration scope or create one for this composition. */
@Composable
internal fun rememberComposeInjectedChainsAndNodes(): ComposeInjectedChainsAndNodes =
    InternalLocalComposeInjectedChainsAndNodesProvider.current ?: remember {
        ComposeInjectedChainsAndNodes()
    }

@Composable
internal fun doWithComposeInjectedChainsAndNodesInLocalProvider(
    composeInjectedChainsAndNodes: ComposeInjectedChainsAndNodes,
    block: @Composable () -> Unit
) {
    CompositionLocalProvider(InternalLocalComposeInjectedChainsAndNodesProvider provides composeInjectedChainsAndNodes, block)
}
