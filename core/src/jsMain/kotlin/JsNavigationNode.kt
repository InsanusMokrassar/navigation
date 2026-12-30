package dev.inmo.navigation.core

import dev.inmo.navigation.core.configs.NavigationNodeDefaultConfig
import kotlinx.browser.document
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.w3c.dom.HTMLElement
import org.w3c.dom.MutationObserver

abstract class JsNavigationNode<Config : Base, Base : NavigationNodeDefaultConfig>(
    override val chain: NavigationChain<Base>,
    config: Config,
) : NavigationNode<Config, Base>() {
    protected val _configState = MutableStateFlow(config)
    override val configState: StateFlow<Config> = _configState.asStateFlow()
    protected val htmlElementOrThrow
        get() = configState.value.htmlElementOrThrow
    private val _htmlElementStateFlow = MutableStateFlow<HTMLElement?>(null)
    protected val htmlElementStateFlow = _htmlElementStateFlow.asStateFlow()

    override var config: Config
        get() = _configState.value
        set(value) { _configState.value = value }

    protected var observer: MutationObserver? = null

    /** Removes the lifetime hook when a normal pause ends observation first. */
    private var observerCleanup: DisposableHandle? = null

    /** Releases the DOM references even when disposal skips [onPause]. */
    private fun disconnectObserver() {
        observer?.disconnect()
        observer = null
        _htmlElementStateFlow.value = null
    }

    /** Watches for changes to the target element until pause or permanent disposal. */
    override fun onResume() {
        super.onResume()
        inline fun refresh() {
            if (chain.stack.contains(this)) {
                _htmlElementStateFlow.value = runCatching {
                    htmlElementOrThrow
                }.getOrNull()
            }
        }
        observer = MutationObserver { _, _ ->
            refresh()
        }.apply {
            observe(document, js("({childList: true, subtree: true, attributes: true})"))
        }
        refresh()
        observerCleanup = lifetime.invokeOnCompletion {
            disconnectObserver()
        }
    }

    /** Ends the current observation so a later resume can install a new observer. */
    override fun onPause() {
        super.onPause()
        observerCleanup?.dispose()
        observerCleanup = null
        disconnectObserver()
    }

}
