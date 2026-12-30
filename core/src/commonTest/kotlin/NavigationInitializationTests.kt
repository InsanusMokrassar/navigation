package dev.inmo.navigation.core

import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.restoreHierarchy
import dev.inmo.navigation.core.repo.storeHierarchy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Verifies command delivery and resource ownership at initialization boundaries. */
@OptIn(ExperimentalCoroutinesApi::class)
class NavigationInitializationTests {
    /** Builds nodes without any platform UI. */
    private val factory = NavigationNodeFactory<String> { chain, config ->
        NavigationNode.Empty(
            chain = chain,
            config = config,
        )
    }

    /** A separately cancellable owner on the test scheduler. */
    private fun TestScope.owner() = CoroutineScope(
        context = SupervisorJob() + StandardTestDispatcher(scheduler = testScheduler),
    )

    /** A stored root with one child stack. */
    private fun hierarchy() = ConfigHolder.Chain(
        firstNodeConfig = ConfigHolder.Node(
            config = "root",
            subnode = null,
            subchains = listOf(
                ConfigHolder.Chain(
                    firstNodeConfig = ConfigHolder.Node(
                        config = "home",
                        subnode = null,
                        subchains = emptyList(),
                    ),
                ),
            ),
        ),
    )

    /** An app that has queued its own hierarchy supplies an empty restore to the host. */
    @Test
    fun preloadedGraphAndEarlyPushSurviveAnEmptyRestore() = runTest {
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )
        val repo = NavigationConfigsRepo.InMemory<String>(
            initial = ConfigHolder.Chain(firstNodeConfig = null),
        )
        try {
            val first = assertNotNull(
                actual = hierarchy().firstNodeConfig?.restoreHierarchy(chain = root),
            )
            val child = first.subchains.single()
            val pushed = root.push(config = "sign-in")
            root.initializeNavigation(
                configsRepo = repo,
                scope = backgroundScope,
            )
            runCurrent()

            assertEquals(
                expected = listOf(first, pushed),
                actual = root.stackFlow.value,
            )
            assertSame(
                expected = child,
                actual = root.stackFlow.value.first().subchains.single(),
            )
            assertEquals(
                expected = "home",
                actual = child.stackFlow.value.single().config,
            )
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
        } finally {
            root.dispose()
        }
    }

    /** A scheduled receiver can be cancelled before it resumes. Its commands must stay in order. */
    @Test
    fun ownerChangePreservesBothReservedAndQueuedPushes() = runTest {
        val old = owner()
        val repo = NavigationConfigsRepo.InMemory(initial = hierarchy())
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )
        try {
            val first = assertNotNull(
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = old,
                ),
            )
            runCurrent()
            val restored = root.stackFlow.value.single()
            val child = restored.subchains.single()
            val reserved = root.push(config = "reserved")
            val queued = root.push(config = "queued")
            old.cancel()
            runCurrent()
            assertFalse(actual = first.isActive)
            root.initializeNavigation(
                configsRepo = repo,
                scope = backgroundScope,
            )
            runCurrent()

            assertEquals(
                expected = listOf(restored, reserved, queued),
                actual = root.stackFlow.value,
            )
            assertSame(
                expected = child,
                actual = restored.subchains.single(),
            )
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = queued?.state,
            )
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
        } finally {
            root.dispose()
            old.cancel()
        }
    }

    /** Neither a second live owner nor a standalone start can take over a managed chain. */
    @Test
    fun standaloneStartCannotTakeOverManagedNavigation() = runTest {
        val repo = NavigationConfigsRepo.InMemory<String>()
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )
        try {
            val run = assertNotNull(
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = backgroundScope,
                ),
            )
            runCurrent()
            assertFailsWith<IllegalStateException> {
                root.initializeNavigation(
                    configsRepo = repo,
                    scope = this,
                )
            }
            val other = root.start(scope = this)
            runCurrent()
            other.cancelAndJoin()
            assertSame(
                expected = run,
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = backgroundScope,
                ),
            )

            val node = root.push(config = "next")
            runCurrent()
            assertTrue(actual = run.isActive)
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = node?.state,
            )
        } finally {
            root.dispose()
        }
    }

    /** A nullable factory result cannot turn an incomplete graph into a successful empty restore. */
    @Test
    fun failedNestedRestoreCanRetryWithoutPublishingPartialState() = runTest {
        val repo = NavigationConfigsRepo.InMemory(initial = hierarchy())
        var reject = true
        var staged: NavigationNode<out String, String>? = null
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = NavigationNodeFactory<String> { chain, config ->
                if (reject && config == "home") {
                    null
                } else {
                    factory.createNode(
                        navigationChain = chain,
                        config = config,
                    ).also {
                        staged = it
                    }
                }
            },
        )
        try {
            assertNull(
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = backgroundScope,
                ),
            )
            runCurrent()
            assertTrue(actual = root.stackFlow.value.isEmpty())
            assertTrue(actual = staged?.lifetime?.isCancelled == true)
            assertEquals(
                expected = hierarchy(),
                actual = repo.get(),
            )

            reject = false
            assertNotNull(
                actual = root.initializeNavigation(
                    configsRepo = repo,
                    scope = backgroundScope,
                ),
            )
            runCurrent()
            assertEquals(
                expected = hierarchy(),
                actual = root.storeHierarchy(),
            )
        } finally {
            root.dispose()
        }
    }

    /** The latest start keeps processing commands after a superseded caller cancels its handle. */
    @Test
    fun onlyTheLatestStandaloneStartOwnsTheWorker() = runTest {
        val chain = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )
        try {
            chain.start(scope = backgroundScope)
            chain.push(config = "first")
            runCurrent()
            val second = chain.start(scope = backgroundScope)
            val latest = chain.start(scope = backgroundScope)
            runCurrent()
            second.cancel()
            runCurrent()
            val next = chain.push(config = "next")
            runCurrent()
            assertTrue(actual = latest.isActive)
            assertSame(
                expected = next,
                actual = chain.stackFlow.value.lastOrNull(),
            )
        } finally {
            chain.dispose()
        }
    }

    /** A cancelled descendant destruction leaves the old branch in the root. */
    @Test
    fun ownerChangeDuringChildDestructionKeepsTheLiveBranchUsable() = runTest {
        val owner = owner()
        val repo = NavigationConfigsRepo.InMemory<String>()
        val entered = CompletableDeferred<Unit>()
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = NavigationNodeFactory<String> { current, config ->
                object : NavigationNode<String, String>() {
                    override val chain = current
                    override val configState = MutableStateFlow(value = config)

                    override suspend fun onBeforeDestroy() {
                        if (config == "home") {
                            entered.complete(value = Unit)
                            awaitCancellation()
                        }
                    }
                }
            },
        )
        try {
            root.initializeNavigation(
                configsRepo = repo,
                scope = owner,
            )
            val parent = checkNotNull(root.push(config = "layout"))
            val (home, child) = checkNotNull(parent.createSubChain(config = "home"))
            runCurrent()
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = home.state,
            )
            root.drop(node = parent)
            runCurrent()
            assertTrue(actual = entered.isCompleted)
            owner.cancel()
            runCurrent()
            root.initializeNavigation(
                configsRepo = repo,
                scope = backgroundScope,
            )
            runCurrent()
            assertSame(
                expected = parent,
                actual = root.stackFlow.value.single(),
            )
            assertSame(
                expected = child,
                actual = parent.subchains.single(),
            )
            val accepted = checkNotNull(child.push(config = "next"))
            runCurrent()
            assertSame(
                expected = accepted,
                actual = child.stackFlow.value.lastOrNull(),
                message = "Worker accepted push after restart but the live branch never applied it",
            )
        } finally {
            root.dispose()
            owner.cancel()
        }
    }
}
