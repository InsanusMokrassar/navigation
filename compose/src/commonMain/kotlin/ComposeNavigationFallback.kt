package dev.inmo.navigation.compose

import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.staticCompositionLocalOf
import dev.inmo.navigation.core.InternalNavigationApi
import dev.inmo.navigation.core.NavigationFallback
import dev.inmo.navigation.core.NavigationInitialization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/** Connects nested injections to the same initial frame without exposing its controls to callers. */
internal val LocalInitialHost = staticCompositionLocalOf<ComposeNavigationFallback.Presentation.Host?> {
    null
}

/**
 * Lets the first host actually composing initial content install the graph. A host waiting
 * for a frame owns nothing, so a paused renderer cannot block a second renderer.
 *
 * @param config Initial configuration passed to the chain's node factory.
 */
@OptIn(InternalNavigationApi::class)
internal class ComposeNavigationFallback<Base>(
    private val config: Base,
) : NavigationFallback<Base> {
    /** State shared by hosts drawing this particular node. */
    sealed interface Presentation {
        /** Initial content has already been installed. Later hosts use the stack drawer. */
        data object Applied : Presentation

        /** A reservation exists only during composition and is released if the frame is abandoned. */
        class Host(
            val run: NavigationInitialization<*>,
            private val source: ComposeNavigationFallback<*>,
        ) : Presentation, RememberObserver {
            /** Only the host that actually installed the content keeps drawing its injected slots. */
            var installed = false
                private set

            /**
             * Apply can itself cancel the owner, for example in an earlier disposal callback.
             * The frame still runs its effects. Only a newer reservation can supersede it.
             */
            override fun onRemembered() {
                installed = source.current.compareAndSet(
                    expect = this,
                    update = Applied,
                )
            }

            /** Counts each injection in the first frame until its stack entry is published. */
            fun trackPublication(): (() -> Unit)? {
                if (!installed || source.ready.value) return null
                source.pending.update {
                    it + 1
                }
                return source::settled
            }

            /** All remember callbacks have run. A queued child may still be waiting for a worker. */
            fun finishFrame() {
                if (installed) source.settled()
            }

            /** Abandonment must leave the next host free to try. */
            override fun onAbandoned() {
                source.release(host = this)
            }

            /** Forgetting an applied frame never rolls back its commands. */
            override fun onForgotten() {
                source.release(host = this)
            }
        }
    }

    /** Null means any live host can try to draw the initial content. */
    private val current = MutableStateFlow<Presentation?>(value = null)

    /** A competing host observes this only while the initial frame is in flight. */
    val presentation = current.asStateFlow()

    /** One initial count keeps the gate closed while new injections can still join this frame. */
    private val pending = MutableStateFlow(value = 1)

    /** Saving starts when all child injections in the first frame have reached their stacks. */
    private val complete = MutableStateFlow(value = false)

    /** Read-only signal for the hierarchy saver. */
    override val ready = complete.asStateFlow()

    /** Supplies the config without retaining a composable lambda. */
    override fun config(): Base = config

    /** Acquires only in the frame that will draw the initial content. Null means another frame is in flight. */
    fun acquire(run: NavigationInitialization<*>): Presentation? {
        val host = Presentation.Host(
            run = run,
            source = this,
        )
        while (run.isActive) {
            val previous = current.value
            when {
                previous === Presentation.Applied -> return Presentation.Applied
                previous is Presentation.Host && previous.run.isActive -> return null
                current.compareAndSet(
                    expect = previous,
                    update = host,
                ) -> return host
            }
        }
        return Presentation.Applied
    }

    /** The frame and every accepted command release their own count once. */
    private fun settled() {
        val remaining = pending.updateAndGet {
            it - 1
        }
        if (remaining == 0) complete.value = true
    }

    /** Makes an abandoned attempt available without undoing a committed frame. */
    private fun release(host: Presentation.Host) {
        current.compareAndSet(
            expect = host,
            update = null,
        )
    }
}
