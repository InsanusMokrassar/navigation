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
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.NavigationNodeState
import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    /** Drives a navigation composition with virtual time. */
    private class NavigationComposition(
        private val testScope: TestScope,
        animateFirstNode: Boolean,
        private val runOwner: () -> Unit = {},
        private val content: (@Composable (NavigationChain<String>, NavigationNodeFactory<String>) -> Unit)? = null,
    ) {
        private val frameClock = BroadcastFrameClock()
        private val scope = CoroutineScope(
            testScope.backgroundScope.coroutineContext +
                SupervisorJob(testScope.backgroundScope.coroutineContext[Job]) + frameClock
        )
        private val recomposer = Recomposer(scope.coroutineContext)
        private val composition = Composition(NoOpApplier(), recomposer)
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
            if (content == null) chain.start(scope)

            composition.setContent {
                if (content == null) {
                    doWithChainInLocalProvider(chain) {
                        DrawStackNodes<String>()
                    }
                } else {
                    content.invoke(chain, factory)
                }
            }
        }

        fun push(config: String): TestNode = chain.push(config) as TestNode

        fun awaitFrames(message: String, condition: () -> Boolean) {
            // Drive a real composition with virtual time; failures cannot hang the test runner.
            repeat(125) {
                testScope.runCurrent()
                runOwner()
                Snapshot.sendApplyNotifications()
                testScope.runCurrent()
                frameClock.sendFrame(testScope.testScheduler.currentTime * 1_000_000)
                testScope.runCurrent()
                if (condition()) return
                testScope.advanceTimeBy(16)
            }
            fail("$message; stack=${chain.stackFlow.value.map { it.config to it.state }}")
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

    private class RecordingConfigsRepo(initial: ConfigHolder<String>? = null) : NavigationConfigsRepo<String> {
        var snapshot = initial
            private set
        var reads = 0
            private set
        var writes = 0
            private set

        override fun get(): ConfigHolder<String>? {
            reads++
            return snapshot
        }

        override fun save(holder: ConfigHolder<String>) {
            writes++
            snapshot = holder
        }
    }

    /** Parks the idle receiver's dispatch while allowing new work on the same owner dispatcher. */
    private class ReceiverGate : CoroutineDispatcher() {
        val scheduler = TestCoroutineScheduler()
        private val ready = StandardTestDispatcher(scheduler)
        private val heldScheduler = TestCoroutineScheduler()
        private val held = StandardTestDispatcher(heldScheduler)
        var holdNext = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val dispatcher = if (holdNext) {
                holdNext = false
                held
            } else {
                ready
            }
            dispatcher.dispatch(context, block)
        }

        fun release() {
            heldScheduler.runCurrent()
            scheduler.runCurrent()
        }
    }

    /** The same restored chain, receiver and saver survive redraw and remount within one owner. */
    @Test
    fun initNavigationKeepsTheReservedPushAndSaverAcrossMounts() = runTest {
        val owner = SupervisorJob()
        val successor = SupervisorJob()
        val gate = ReceiverGate()
        val ownerScope = CoroutineScope(owner + gate)
        val selectedScope = mutableStateOf(ownerScope)
        val repo = RecordingConfigsRepo(
            ConfigHolder.Chain(ConfigHolder.Node("restored", null, emptyList())),
        )
        val renderVersion = mutableStateOf(0)
        val mountVersion = mutableStateOf(0)
        var committedRender = -1
        var committedMount = -1
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
            runOwner = gate.scheduler::runCurrent,
        ) { chain, factory ->
            val mount = mountVersion.value
            val render = renderVersion.value
            key(mount) {
                val renderFactory = remember(render) {
                    NavigationNodeFactory<String> { nodeChain, config -> factory.createNode(nodeChain, config) }
                }
                initNavigation(
                    defaultStartChain = ConfigHolder.Chain(null),
                    configsRepo = repo,
                    nodesFactory = renderFactory,
                    scope = selectedScope.value,
                    rootChain = chain,
                )
                SideEffect {
                    committedRender = render
                    committedMount = mount
                }
            }
        }

        try {
            navigation.awaitFrames("The restored node must be drawn") {
                (navigation.chain.stackFlow.value.singleOrNull() as? TestNode)?.composed == true
            }
            val restored = navigation.chain.stackFlow.value.single() as TestNode
            assertEquals("restored", restored.config)
            gate.scheduler.runCurrent()
            val ownerRuntime = owner.children.single()

            gate.holdNext = true
            val queued = navigation.push("queued")
            assertFalse(gate.holdNext, "The idle receiver must reserve the push")

            renderVersion.value++
            navigation.awaitFrames("The changed render must commit") { committedRender == 1 }
            mountVersion.value++
            navigation.awaitFrames("The replacement renderer must commit") { committedMount == 1 }
            assertSame(restored, navigation.chain.stackFlow.value.single())
            assertSame(ownerRuntime, owner.children.single())
            assertEquals(1, repo.reads)

            gate.release()

            navigation.awaitFrames("The reserved node must resume and draw") {
                queued.state == NavigationNodeState.RESUMED && queued.composed &&
                    (repo.snapshot as? ConfigHolder.Chain<String>)?.firstNodeConfig?.subnode?.config == "queued"
            }
            assertEquals(listOf(restored, queued), navigation.chain.stackFlow.value)
            assertEquals(1, queued.compositionCount)

            val writesBeforeChange = repo.writes
            restored.config = "changed"
            navigation.awaitFrames("The initialized saver must record the new config") {
                (repo.snapshot as? ConfigHolder.Chain<String>)?.firstNodeConfig?.config == "changed"
            }
            gate.scheduler.runCurrent()
            assertEquals(writesBeforeChange + 1, repo.writes)

            assertSame(queued, navigation.chain.pop())
            navigation.awaitFrames("The reserved node must also be removable") {
                navigation.chain.stackFlow.value == listOf(restored) && !queued.composed
            }
            gate.scheduler.runCurrent()
            val writesBeforeCancellation = repo.writes
            owner.cancel()
            gate.scheduler.runCurrent()
            restored.config = "after cancellation"
            gate.scheduler.runCurrent()
            assertEquals(writesBeforeCancellation, repo.writes)

            selectedScope.value = CoroutineScope(successor + gate)
            val next = navigation.push("next owner")
            navigation.awaitFrames("The new owner must resume the initialized chain") {
                next.state == NavigationNodeState.RESUMED && next.composed
            }
            assertEquals(listOf(restored, next), navigation.chain.stackFlow.value)
        } finally {
            navigation.close()
            ownerScope.cancel()
            successor.cancel()
            gate.release()
        }
    }

    /** A supplied default root node and its initial child survive a keyed remount. */
    @Test
    fun initNavigationKeepsTheDefaultNodeHierarchyAcrossMounts() = runTest {
        val owner = SupervisorJob()
        val ownerDispatcher = StandardTestDispatcher()
        val ownerScheduler = ownerDispatcher.scheduler
        val ownerScope = CoroutineScope(owner + ownerDispatcher)
        val repo = RecordingConfigsRepo()
        val mountVersion = mutableStateOf(0)
        var committedMount = -1
        var defaultNode: NavigationNode<out String, String>? = null
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
            runOwner = ownerScheduler::runCurrent,
        ) { chain, factory ->
            val mount = mountVersion.value
            key(mount) {
                initNavigation(
                    rootNodeConfig = "root",
                    configsRepo = repo,
                    nodesFactory = factory,
                    scope = ownerScope,
                    rootChain = chain,
                ) {
                    SideEffect { defaultNode = this }
                    InjectNavigationChain<String> {
                        InjectNavigationNode("child")
                    }
                }
                SideEffect { committedMount = mount }
            }
        }

        try {
            navigation.awaitFrames("The default init block must create the child hierarchy") {
                defaultNode?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull()?.config == "child"
            }
            val root = navigation.chain.stackFlow.value.single() as TestNode
            assertSame(root, defaultNode)
            assertEquals(1, root.compositionCount, "The fallback root must draw once on the first mount")
            val child = root.subchains.single()
            val childNode = child.stackFlow.value.single()

            mountVersion.value++
            navigation.awaitFrames("The replacement must draw the same default hierarchy") {
                committedMount == 1 && root.composed && (childNode as TestNode).composed
            }
            assertSame(root, navigation.chain.stackFlow.value.single())
            assertSame(child, root.subchains.single())
            assertSame(childNode, child.stackFlow.value.single())
            assertEquals(2, root.compositionCount)
            assertEquals(1, repo.reads)

            navigation.chain.dispose()
            ownerScheduler.runCurrent()
            runCurrent()
            assertTrue(owner.isActive)
            assertNull(navigation.chain.push("after disposal"))
            val writesBeforeChange = repo.writes
            root.config = "after disposal"
            ownerScheduler.runCurrent()
            assertEquals(writesBeforeChange, repo.writes)
        } finally {
            navigation.close()
            owner.cancel()
            ownerScheduler.runCurrent()
        }
    }

    @Test
    fun initNavigationDisposesDefaultContentWhenItsNodeIsPopped() = runTest {
        var initialContentMounted = false
        val repo = RecordingConfigsRepo()
        val navigation = NavigationComposition(this, animateFirstNode = true) { chain, factory ->
            initNavigation(
                rootNodeConfig = "first",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                DisposableEffect(Unit) {
                    initialContentMounted = true
                    onDispose { initialContentMounted = false }
                }
            }
        }

        try {
            navigation.awaitFrames("The fallback must mount its initial content") {
                initialContentMounted && (navigation.chain.stackFlow.value.singleOrNull() as? TestNode)?.composed == true
            }
            val fallback = navigation.chain.stackFlow.value.single() as TestNode
            assertSame(fallback, navigation.chain.pop())

            navigation.awaitFrames("Popping the fallback must finish its animation and dispose the initial content") {
                fallback.state == NavigationNodeState.NEW && !initialContentMounted
            }
            assertTrue(fallback.animationCompleted)
            assertFalse(fallback.composed)
            assertTrue(navigation.chain.stackFlow.value.isEmpty())
        } finally {
            navigation.close()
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
