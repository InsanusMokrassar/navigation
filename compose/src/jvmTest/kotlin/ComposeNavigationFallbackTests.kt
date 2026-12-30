package dev.inmo.navigation.compose

import dev.inmo.navigation.compose.ComposeNavigationFallback.Presentation
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.initializeNavigation
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Exercises the boundary between a first frame and the lifetime of a navigation owner. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeNavigationFallbackTests {
    /** Neither an abandoned frame nor a stale owner can take the next host's initial content. */
    @Test
    fun onlyTheCommittedHostConsumesTheInitialNode() = runTest {
        val owner = CoroutineScope(
            context = SupervisorJob() + StandardTestDispatcher(scheduler = testScheduler),
        )
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = NavigationNodeFactory<String> { chain, config ->
                NavigationNode.Empty(
                    chain = chain,
                    config = config,
                )
            },
        )
        val repo = NavigationConfigsRepo.InMemory<String>()
        val source = ComposeNavigationFallback(config = "first")
        try {
            val first = assertNotNull(
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = owner,
                    defaultNode = source,
                ),
            )
            runCurrent()
            val node = root.stackFlow.value.single()
            val abandoned = assertIs<Presentation.Host>(value = source.acquire(run = first))
            abandoned.onAbandoned()
            val stalled = assertIs<Presentation.Host>(value = source.acquire(run = first))
            owner.cancel()
            runCurrent()
            assertFalse(actual = first.isActive)
            assertNull(actual = first.fallback)

            val next = assertNotNull(
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = backgroundScope,
                ),
            )
            assertSame(
                expected = node,
                actual = next.fallback?.second,
            )
            val current = assertIs<Presentation.Host>(value = source.acquire(run = next))
            stalled.onRemembered()
            assertFalse(actual = stalled.installed)
            stalled.onForgotten()
            current.onRemembered()
            current.finishFrame()
            current.onForgotten()
            assertSame(
                expected = Presentation.Applied,
                actual = source.acquire(run = next),
            )

            root.pop()
            runCurrent()
            assertNull(actual = next.fallback)
        } finally {
            owner.cancel()
            root.dispose()
        }
    }
}
