package dev.inmo.navigation.compose

import androidx.compose.runtime.Composable
import dev.inmo.micro_utils.coroutines.MutableRedeliverStateFlow
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeId
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.job
import kotlin.coroutines.coroutineContext

/**
 * Provides [onDraw] open function which will be called by the navigation system to draw content in the place it added
 */
abstract class ComposeNode<Config : Base, Base>(
    config: Config,
    override val chain: NavigationChain<Base>,
    id: NavigationNodeId = NavigationNodeId()
) : NavigationNode<Config, Base>(id) {
    protected val _configState = MutableStateFlow(config)
    override val configState: StateFlow<Config> = _configState.asStateFlow()
    override var config: Config
        get() = _configState.value
        set(value) { _configState.value = value }
    internal val drawerState: MutableRedeliverStateFlow<(@Composable () -> Unit)?> = MutableRedeliverStateFlow(null)

    /** Also draws a paused parent while its descendants finish an animation on a new host. */
    internal val onDrawLambda: @Composable () -> Unit by lazy {
        // lifetime reads the open chain property, so the subclass must be fully constructed.
        lifetime.invokeOnCompletion {
            drawerState.value = null
        }
        val draw: @Composable () -> Unit = {
            onDraw()
        }
        draw
    }

    override fun onResume() {
        super.onResume()
        drawerState.value = onDrawLambda
    }

    override fun onPause() {
        super.onPause()
        drawerState.value = null
    }

    /** The drawer count and its current wait change atomically across the UI and navigation threads. */
    private val drawers = MutableStateFlow<Pair<Int, CompletableJob?>>(value = 0 to null)

    /** Registers a committed composition that can run this node's pause animation. */
    internal fun attachDrawer() {
        drawers.update { (count, wait) ->
            count + 1 to wait
        }
    }

    /** Completes only the wait observed when the last drawer left, even if a new host mounts. */
    internal fun detachDrawer() {
        val (previousCount, wait) = drawers.getAndUpdate { (count, wait) ->
            count - 1 to wait
        }
        if (previousCount == 1) wait?.complete()
    }

    private val _beforePauseWaitJobState = MutableRedeliverStateFlow<CompletableJob?>(null)

    /**
     * The current pause animation's job. Complete it when the animation finishes.
     * Removing the last drawer also completes the job and lets navigation continue.
     */
    val beforePauseWaitJobState = _beforePauseWaitJobState.asStateFlow()

    /**
     * Return true to request a pause animation through [beforePauseWaitJobState] while drawn.
     */
    protected open suspend fun useBeforePauseWait(): Boolean = false

    /** Waits for a drawing composition to finish its animation or leave. */
    override suspend fun onBeforePause() {
        super.onBeforePause()
        if (!useBeforePauseWait()) return

        val completingJob = Job(parent = coroutineContext.job)
        val (drawerCount, _) = drawers.updateAndGet { (count, _) ->
            count to completingJob
        }
        try {
            if (drawerCount == 0) {
                completingJob.complete()
            } else {
                _beforePauseWaitJobState.value = completingJob
                completingJob.join()
            }
        } finally {
            _beforePauseWaitJobState.value = null
            drawers.update { (count, _) ->
                count to null
            }
        }
    }

    override suspend fun onBeforeStart() {
        super.onBeforeStart()
        _beforePauseWaitJobState.value = null
    }

    @Composable
    protected open fun onDraw() {}

    /**
     * Provides place for [NavigationChain] which placed in [subchainsFlow]
     */
    @Composable
    protected open fun SubchainsHost(filter: (NavigationChain<Base>) -> Boolean) {
        SubchainsHandling(filter)
    }

    @Composable
    protected fun SubchainsHost() = SubchainsHost { true }
}
