package dev.inmo.navigation.compose

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.NavigationNodeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@OptIn(ExperimentalCoroutinesApi::class)
class ComposePauseAnimationTests {
    private class TestNode(
        config: String,
        chain: NavigationChain<String>,
        private val animatePause: Boolean,
    ) : ComposeNode<String, String>(config, chain) {
        var composed = false
            private set
        var compositionCount = 0
            private set
        var animationCompleted = false
            private set

        override suspend fun useBeforePauseWait(): Boolean = animatePause

        @Composable
        override fun onDraw() {
            DisposableEffect(Unit) {
                composed = true
                compositionCount++
                onDispose { composed = false }
            }
            val pauseJob = beforePauseWaitJobState.collectAsState().value
            if (pauseJob != null) {
                LaunchedEffect(pauseJob) {
                    delay(100)
                    animationCompleted = true
                    pauseJob.complete()
                }
            }
            SubchainsHost()
        }
    }

    private class NoOpApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    /** Drives a navigation composition with virtual time and an optional separate worker scope. */
    private class NavigationComposition(
        private val testScope: TestScope,
        animateFirstNode: Boolean,
        ownerScope: CoroutineScope? = null,
    ) {
        private val frameClock = BroadcastFrameClock()
        private val scope = CoroutineScope(
            testScope.backgroundScope.coroutineContext +
                SupervisorJob(testScope.backgroundScope.coroutineContext[Job]) + frameClock
        )
        private val recomposer = Recomposer(scope.coroutineContext)
        private val composition = Composition(NoOpApplier(), recomposer)
        private val rendererKey = mutableStateOf(0)
        private var committedRendererKey = -1
        private val factory = NavigationNodeFactory<String> { chain, config ->
            if (config == "empty") {
                NavigationNode.Empty(
                    chain = chain,
                    config = config,
                )
            } else {
                TestNode(
                    config = config,
                    chain = chain,
                    animatePause = animateFirstNode && config == "first",
                )
            }
        }
        val chain = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )

        init {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            chain.start(ownerScope ?: scope)
            composition.setContent {
                val currentKey = rendererKey.value
                key(currentKey) {
                    DrawNavigation(
                        rootChain = chain,
                        nodesFactory = factory,
                    )
                    SideEffect {
                        committedRendererKey = currentKey
                    }
                }
            }
        }

        fun push(config: String): TestNode = chain.push(config) as TestNode

        fun awaitFrames(message: String, condition: () -> Boolean) {
            // Drive a real composition with virtual time; failures cannot hang the test runner.
            repeat(125) {
                testScope.runCurrent()
                Snapshot.sendApplyNotifications()
                testScope.runCurrent()
                frameClock.sendFrame(testScope.testScheduler.currentTime * 1_000_000)
                testScope.runCurrent()
                if (condition()) return
                testScope.advanceTimeBy(16)
            }
            fail("$message; stack=${chain.stackFlow.value.map { it.config to it.state }}")
        }

        /** Remounts the keyed renderer and waits for that replacement to commit. */
        fun replaceRenderer() {
            val nextKey = rendererKey.value + 1
            rendererKey.value = nextKey
            awaitFrames("The replacement renderer must commit") {
                committedRendererKey == nextKey
            }
        }

        fun close() {
            composition.dispose()
            recomposer.cancel()
            chain.dispose()
            scope.cancel()
            testScope.runCurrent()
        }
    }

    private inline fun TestScope.withNavigation(
        animateFirstNode: Boolean,
        block: NavigationComposition.() -> Unit,
    ) {
        val navigation = NavigationComposition(this, animateFirstNode)
        try {
            navigation.block()
        } finally {
            navigation.close()
        }
    }

    /** A keyed renderer replacement preserves a push already reserved by the owner's worker. */
    @Test
    fun replacingRendererDrawsReservedPushOnce() = runTest {
        val ownerScheduler = TestCoroutineScheduler()
        val ownerScope = CoroutineScope(
            context = SupervisorJob() + StandardTestDispatcher(scheduler = ownerScheduler),
        )
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
            ownerScope = ownerScope,
        )

        try {
            ownerScheduler.runCurrent()
            // The idle receiver reserves this push. Its scheduler stays paused through replacement.
            val queued = navigation.push("queued")
            assertTrue(navigation.chain.stackFlow.value.isEmpty())

            navigation.replaceRenderer()
            assertTrue(navigation.chain.stackFlow.value.isEmpty())

            ownerScheduler.runCurrent()
            navigation.awaitFrames("The reserved node must resume and draw") {
                queued.state == NavigationNodeState.RESUMED && queued.composed
            }
            assertSame(
                expected = queued,
                actual = navigation.chain.stackFlow.value.single(),
            )
            assertEquals(
                expected = 1,
                actual = queued.compositionCount,
            )

            assertSame(
                expected = queued,
                actual = navigation.chain.pop(),
            )
            ownerScheduler.runCurrent()
            navigation.awaitFrames("Popping the node must destroy it and dispose its composition") {
                queued.state == NavigationNodeState.NEW && !queued.composed
            }
            assertTrue(navigation.chain.stackFlow.value.isEmpty())
        } finally {
            navigation.close()
            ownerScope.cancel()
            ownerScheduler.runCurrent()
        }
    }

    @Test
    fun pushingNextNodeKeepsPauseAnimationAliveUntilNavigationCompletes() = runTest {
        withNavigation(animateFirstNode = true) {
            val first = push("first")
            awaitFrames("The initial node must be resumed and drawn") {
                first.state == NavigationNodeState.RESUMED && first.composed
            }

            val second = push("second")
            awaitFrames("The outgoing animation must complete and allow the next node to resume") {
                first.animationCompleted && !first.composed &&
                    second.state == NavigationNodeState.RESUMED && second.composed
            }
            assertEquals(NavigationNodeState.STARTED, first.state)
            assertEquals(1, first.compositionCount, "The outgoing composition must survive the push without restarting")
            assertFalse(first.composed)

            val third = push("third")
            awaitFrames("Navigation must continue processing pushes after the animation") {
                third.state == NavigationNodeState.RESUMED && third.composed
            }
            assertEquals(listOf("first", "second", "third"), chain.stackFlow.value.map { it.config })
        }
    }

    @Test
    fun pushingWithoutPauseAnimationResumesTheNextNode() = runTest {
        withNavigation(animateFirstNode = false) {
            val first = push("first")
            awaitFrames("The initial node must be resumed and drawn") {
                first.state == NavigationNodeState.RESUMED && first.composed
            }

            val second = push("second")
            awaitFrames("A push without an exit animation must resume the next node") {
                second.state == NavigationNodeState.RESUMED && second.composed
            }
            assertEquals(NavigationNodeState.STARTED, first.state)
        }
    }

    @Test
    fun poppingAnimatedNodeLetsItsCompositionCompleteThePause() = runTest {
        withNavigation(animateFirstNode = true) {
            val first = push("first")
            awaitFrames("The initial node must be resumed and drawn") {
                first.state == NavigationNodeState.RESUMED && first.composed
            }

            chain.pop()
            awaitFrames("A pop must finish the animation before destroying the node") {
                first.animationCompleted && first.state == NavigationNodeState.NEW
            }
            assertTrue(chain.stackFlow.value.isEmpty())
        }
    }

    @Test
    fun reversedReplacementKeepsRemovedNodesPauseAnimationAlive() = runTest {
        withNavigation(animateFirstNode = true) {
            val first = push("first")
            awaitFrames("The initial node must be resumed and drawn") {
                first.state == NavigationNodeState.RESUMED && first.composed
            }

            val replacement = chain.reversedReplace(first, "replacement")!!.second as TestNode
            awaitFrames("Replacing the stack entry must preserve its outgoing animation") {
                first.animationCompleted && first.state == NavigationNodeState.NEW && !first.composed &&
                    replacement.state == NavigationNodeState.RESUMED && replacement.composed
            }
            assertEquals(1, first.compositionCount)
            assertEquals(listOf(replacement), chain.stackFlow.value)
        }
    }

    @Test
    fun removingParentKeepsItsAnimatedChildComposedUntilDestructionCompletes() = runTest {
        listOf(false, true).forEach { throughEmptyNode ->
            withNavigation(animateFirstNode = true) {
                val parent = push("parent")
                awaitFrames("The parent must be resumed and drawn") {
                    parent.state == NavigationNodeState.RESUMED && parent.composed
                }
                val childParent = if (throughEmptyNode) parent.createSubChain("empty")!!.first else parent
                val child = childParent.createSubChain("first")!!.first as TestNode
                awaitFrames("The child must be resumed and drawn") {
                    child.state == NavigationNodeState.RESUMED && child.composed
                }

                chain.pop()
                awaitFrames("The parent's composition must survive until its child finishes pausing") {
                    child.animationCompleted && child.state == NavigationNodeState.NEW && !child.composed &&
                        parent.state == NavigationNodeState.NEW && !parent.composed
                }
                assertEquals(NavigationNodeState.NEW, childParent.state)
                assertEquals(1, parent.compositionCount)
                assertEquals(1, child.compositionCount)
                assertTrue(chain.stackFlow.value.isEmpty())

                val next = push("next")
                awaitFrames("The queue must continue after removing an animated subtree") {
                    next.state == NavigationNodeState.RESUMED && next.composed
                }
            }
        }
    }

    @Test
    fun removingParentWithEmptyDescendantsReleasesItsComposition() = runTest {
        withNavigation(animateFirstNode = false) {
            val parent = push("parent")
            awaitFrames("The parent must be resumed and drawn") {
                parent.state == NavigationNodeState.RESUMED && parent.composed
            }
            val child = parent.createSubChain("empty")!!.first
            val grandchild = child.createSubChain("empty")!!.first
            awaitFrames("The non-Compose descendants must be resumed") {
                child.state == NavigationNodeState.RESUMED && grandchild.state == NavigationNodeState.RESUMED
            }

            chain.pop()
            awaitFrames("Empty descendants must not retain the parent's composition after destruction") {
                parent.state == NavigationNodeState.NEW && !parent.composed &&
                    child.state == NavigationNodeState.NEW && grandchild.state == NavigationNodeState.NEW
            }
            assertEquals(1, parent.compositionCount)
            assertTrue(chain.stackFlow.value.isEmpty())
        }
    }
}
