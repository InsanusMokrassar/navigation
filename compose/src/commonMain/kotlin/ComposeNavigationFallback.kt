package dev.inmo.navigation.compose

import dev.inmo.navigation.core.NavigationFallback
import dev.inmo.navigation.core.NavigationInitialization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/**
 * Keeps the first composition's place with the fallback node across renderer replacements.
 * A host owns the place only until its content is applied or its effect leaves. There is no
 * reference to a renderer, its content lambda or its Job after the first successful frame.
 *
 * @param config Initial configuration passed to the chain's node factory.
 */
internal class ComposeNavigationFallback<Base>(
    private val config: Base,
) : NavigationFallback<Base> {
    /** State shared by hosts drawing this particular node. */
    sealed interface Presentation {
        /** Another host has applied the initial content. Use the ordinary stack drawer. */
        data object Applied : Presentation

        /** A unique attempt to draw initial content for the current run. */
        class Host(val run: NavigationInitialization<*>) : Presentation
    }

    /** Null means any live host can try to draw the initial content. */
    private val presentation = MutableStateFlow<Presentation?>(value = null)

    /** Supplies the config without retaining a composable lambda. */
    override fun config(): Base = config

    /** Waits only for a competing live host. A stopped owner cannot block its successor. */
    suspend fun acquire(run: NavigationInitialization<*>): Presentation {
        val host = Presentation.Host(run = run)
        while (run.isActive) {
            val current = presentation.value
            when {
                current === Presentation.Applied -> return Presentation.Applied
                current is Presentation.Host && current.run.isActive -> presentation.first {
                    it !== current
                }
                presentation.compareAndSet(
                    expect = current,
                    update = host,
                ) -> return host
            }
        }
        return Presentation.Applied
    }

    /** Records the successful frame synchronously, before cancellation can resume an effect. */
    fun applied(host: Presentation.Host) {
        if (host.run.isActive) {
            presentation.compareAndSet(
                expect = host,
                update = Presentation.Applied,
            )
        }
    }

    /** Makes an abandoned attempt available without undoing a committed frame. */
    fun release(host: Presentation.Host) {
        presentation.compareAndSet(
            expect = host,
            update = null,
        )
    }
}
