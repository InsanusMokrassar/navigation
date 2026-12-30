package dev.inmo.navigation.compose

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import dev.inmo.navigation.core.InternalNavigationApi
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.NavigationNodeState
import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.storeHierarchy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

/** Identifies the actual renderer when multiple frame clocks share a node. */
private val LocalTestHost = staticCompositionLocalOf<Any> {
    error("Missing test host")
}

@OptIn(
    ExperimentalCoroutinesApi::class,
    InternalNavigationApi::class,
)
class ComposePauseAnimationTests {
    private class TestNode(
        config: String,
        // Exercise subclasses that own their chain property. It is unavailable during super construction.
        override val chain: NavigationChain<String>,
        private val animatePause: Boolean,
    ) : ComposeNode<String, String>(config, chain) {
        /** Hosts with live drawers, recorded during apply rather than at composition time. */
        val renderers = mutableSetOf<Any>()

        /** Counts live drawers independently of how many times this node has ever mounted. */
        var activeCompositions = 0
            private set
        /** A node remains composed when one of two hosts leaves. */
        val composed: Boolean
            get() = activeCompositions > 0
        var compositionCount = 0
            private set
        /** Which frame clocks have started the current animation. */
        val animationStartedBy = mutableSetOf<Any>()

        /** Only the first host to finish its animation can release the pause. */
        var animationCompletedBy: Any? = null
            private set
        val animationCompleted: Boolean
            get() = animationCompletedBy != null

        /** Optional application work whose lifetime is independent of the drawing composition. */
        var beforePause: (suspend () -> Unit)? = null

        override suspend fun onBeforePause() {
            super.onBeforePause()
            beforePause?.invoke()
        }

        override suspend fun useBeforePauseWait(): Boolean = animatePause

        /** An animation advances only when this renderer receives frames. */
        @Composable
        override fun onDraw() {
            val renderer = LocalTestHost.current
            DisposableEffect(key1 = renderer) {
                renderers.add(renderer)
                activeCompositions++
                compositionCount++
                onDispose {
                    renderers.remove(renderer)
                    activeCompositions--
                }
            }
            val pauseJob = beforePauseWaitJobState.collectAsState().value
            if (pauseJob != null) {
                LaunchedEffect(key1 = pauseJob) {
                    animationStartedBy.add(renderer)
                    repeat(times = 7) {
                        withFrameNanos {
                            Unit
                        }
                    }
                    if (pauseJob.complete()) animationCompletedBy = renderer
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
            mountHost()
        }

        /** Removes all renderer effects while leaving the shared root and owner alive. */
        fun detachHost() {
            composition.setContent {
            }
        }

        /** Attaches a fresh renderer to the same graph. */
        fun mountHost() {
            composition.setContent {
                CompositionLocalProvider(LocalTestHost provides this@NavigationComposition) {
                    if (content == null) {
                        doWithChainInLocalProvider(chain) {
                            DrawStackNodes<String>()
                        }
                    } else {
                        content.invoke(chain, factory)
                    }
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
        /** Every write must be a usable snapshot if the application stops immediately afterwards. */
        val history = mutableListOf<ConfigHolder<String>>()
        val writes: Int
            get() = history.size

        override fun get(): ConfigHolder<String>? {
            reads++
            return snapshot
        }

        override fun save(holder: ConfigHolder<String>) {
            history.add(holder)
            snapshot = holder
        }
    }

    /** Seeds a repository with a single restorable root. */
    private fun savedRoot(config: String) = RecordingConfigsRepo(
        initial = ConfigHolder.Chain(
            firstNodeConfig = ConfigHolder.Node(
                config = config,
                subnode = null,
                subchains = emptyList(),
            ),
        ),
    )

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

    /** A push in the first committed frame follows the restored stack, even before the worker runs. */
    @Test
    fun initNavigationRestoresHomeBeforeFirstFramePush() = runTest {
        val gate = ReceiverGate()
        val owner = CoroutineScope(context = SupervisorJob() + gate)
        val repo = savedRoot(config = "home")
        var pushed: NavigationNode<out String, String>? = null
        var branch: NavigationChain<String>? = null
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
            runOwner = gate.scheduler::runCurrent,
        ) { chain, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = owner,
                rootChain = chain,
            )
            SideEffect {
                if (pushed == null) {
                    pushed = chain.push(config = "detail")
                    branch = pushed?.createSubChain(config = "child")?.second
                }
            }
        }

        try {
            navigation.awaitFrames(message = "Both the restored home and the pushed detail must arrive") {
                navigation.chain.stackFlow.value.size >= 2
            }
            gate.scheduler.runCurrent()
            assertSame(
                expected = pushed,
                actual = navigation.chain.stackFlow.value.last(),
            )
            assertSame(
                expected = branch,
                actual = navigation.chain.stackFlow.value.last().subchains.single(),
            )
            assertEquals(
                expected = "child",
                actual = branch?.stackFlow?.value?.single()?.config,
            )
            assertEquals(
                expected = listOf("home", "detail"),
                actual = navigation.chain.stackFlow.value.map {
                    it.config
                },
            )
            assertEquals(
                expected = navigation.chain.storeHierarchy(),
                actual = repo.snapshot,
            )
        } finally {
            navigation.close()
            owner.cancel()
            gate.release()
        }
    }

    /** Cancelling the UI on either side of the first applied frame must create exactly one Home. */
    @Test
    fun replacingTheHostAroundTheFirstFrameKeepsOneInjectedHome() = runTest {
        val repo = RecordingConfigsRepo()
        lateinit var navigation: NavigationComposition
        var applied = 0
        var detached = false
        var branch: NavigationChain<String>? = null
        navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            initNavigation(
                rootNodeConfig = "empty",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                // This effect runs after apply but before any effect launched by the injected child.
                LaunchedEffect(key1 = Unit) {
                    navigation.detachHost()
                    detached = true
                }
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "home")
                    SideEffect {
                        branch = this
                        applied++
                    }
                }
            }
        }

        try {
            navigation.awaitFrames(message = "The root must be ready before applying the initial content") {
                navigation.chain.stackFlow.value.isNotEmpty()
            }
            val root = navigation.chain.stackFlow.value.single()
            assertEquals(
                expected = 0,
                actual = applied,
            )
            navigation.detachHost()
            runCurrent()
            navigation.mountHost()
            navigation.awaitFrames(message = "The next host must apply the initial content and immediately leave") {
                detached
            }

            navigation.mountHost()
            navigation.awaitFrames(message = "The next host must draw the original Home") {
                (branch?.stackFlow?.value?.singleOrNull() as? TestNode)?.composed == true
            }
            assertSame(
                expected = root,
                actual = navigation.chain.stackFlow.value.single(),
            )
            assertSame(
                expected = branch,
                actual = root.subchains.single(),
            )
            assertEquals(
                expected = "home",
                actual = branch?.stackFlow?.value?.single()?.config,
            )
            assertEquals(
                expected = navigation.chain.storeHierarchy(),
                actual = repo.snapshot,
            )
            assertEquals(
                expected = 1,
                actual = applied,
            )
            assertEquals(
                expected = 1,
                actual = repo.reads,
            )
        } finally {
            navigation.close()
        }
    }

    /** A user callback already running on the owner must survive a renderer replacement exactly once. */
    @Test
    fun remountDoesNotCancelAnApplicationPauseOrRecreateTheHomeBranch() = runTest {
        val version = mutableStateOf(value = 0)
        val repo = RecordingConfigsRepo()
        val release = CompletableDeferred<Unit>()
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            key(version.value) {
                initNavigation(
                    rootNodeConfig = "empty",
                    configsRepo = repo,
                    nodesFactory = factory,
                    scope = backgroundScope,
                    rootChain = chain,
                ) {
                    InjectNavigationChain<String> {
                        InjectNavigationNode(config = "home")
                    }
                }
            }
        }

        try {
            navigation.awaitFrames(message = "The initial graph must show Home") {
                val first = navigation.chain.stackFlow.value.singleOrNull()
                val child = first?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull()
                (child as? TestNode)?.composed == true
            }
            val root = navigation.chain.stackFlow.value.single()
            val branch = root.subchains.single()
            val home = branch.stackFlow.value.single() as TestNode
            val auth = navigation.push(config = "sign-in")
            navigation.awaitFrames(message = "The sign-in screen must be active") {
                auth.composed
            }

            var attempts = 0
            auth.beforePause = {
                attempts++
                release.await()
            }
            navigation.chain.drop(node = auth)
            navigation.awaitFrames(message = "The pause callback must start") {
                attempts == 1
            }
            version.value++
            navigation.awaitFrames(message = "The replacement host must still see the outgoing node") {
                auth.compositionCount == 2 && auth.composed
            }
            assertTrue(actual = auth.lifetime.isActive)
            release.complete(value = Unit)
            navigation.awaitFrames(message = "The same Home must resume after the application releases the pause") {
                home.composed && home.state == NavigationNodeState.RESUMED && auth.lifetime.isCompleted
            }
            assertEquals(
                expected = 1,
                actual = attempts,
            )
            assertSame(
                expected = branch,
                actual = navigation.chain.stackFlow.value.single().subchains.single(),
            )
            assertSame(
                expected = home,
                actual = branch.stackFlow.value.single(),
            )
            assertEquals(
                expected = navigation.chain.storeHierarchy(),
                actual = repo.snapshot,
            )
        } finally {
            release.complete(value = Unit)
            navigation.close()
        }
    }

    /** An incoming host draws the same root and finishes its pop animation after the first host leaves. */
    @Test
    fun overlappingHostsKeepTheRemainingRootDrawerAlive() = runTest {
        val hosts = mutableStateOf(value = 0..0)
        val repo = RecordingConfigsRepo()
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { chain, factory ->
            for (host in hosts.value) {
                key(host) {
                    initNavigation(
                        rootNodeConfig = "first",
                        configsRepo = repo,
                        nodesFactory = factory,
                        scope = backgroundScope,
                        rootChain = chain,
                    ) {
                    }
                }
            }
        }

        try {
            navigation.awaitFrames(message = "The initial host must draw the fallback root") {
                (navigation.chain.stackFlow.value.singleOrNull() as? TestNode)?.composed == true
            }
            val root = navigation.chain.stackFlow.value.single() as TestNode
            hosts.value = 0..1
            navigation.awaitFrames(message = "Both hosts must draw the same root") {
                root.activeCompositions == 2
            }

            navigation.chain.pop()
            navigation.awaitFrames(message = "The pop must start the pause animation") {
                root.beforePauseWaitJobState.value?.isActive == true
            }
            val pause = checkNotNull(root.beforePauseWaitJobState.value)
            hosts.value = 1..1
            navigation.awaitFrames(message = "Only the incoming host must remain") {
                root.activeCompositions == 1
            }
            assertEquals(
                expected = 2,
                actual = root.compositionCount,
            )
            assertTrue(actual = pause.isActive)
            navigation.awaitFrames(message = "The remaining drawer must finish the pop animation") {
                root.animationCompleted && !root.composed && root.state == NavigationNodeState.NEW
            }
        } finally {
            navigation.close()
        }
    }

    /** Replacing the factory during recomposition must preserve the injected branch without a reload. */
    @Test
    fun initNavigationKeepsOneInjectedBranchAcrossFactoryChanges() = runTest {
        val version = mutableStateOf(value = 0)
        val repo = object : NavigationConfigsRepo<String> {
            override fun get(): ConfigHolder<String>? = null
            override fun save(holder: ConfigHolder<String>) = Unit
        }
        var applied = -1
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            val render = version.value
            val renderFactory = remember(key1 = render) {
                NavigationNodeFactory<String> { nodeChain, config ->
                    factory.createNode(
                        navigationChain = nodeChain,
                        config = config,
                    )
                }
            }
            initNavigation(
                rootNodeConfig = "empty",
                configsRepo = repo,
                nodesFactory = renderFactory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "child")
                }
            }
            SideEffect {
                applied = render
            }
        }

        try {
            navigation.awaitFrames(message = "The injected branch must have a single child") {
                navigation.chain.stackFlow.value.singleOrNull()?.subchains?.singleOrNull()
                    ?.stackFlow?.value?.singleOrNull()?.config == "child"
            }
            val root = navigation.chain.stackFlow.value.single()
            val branch = root.subchains.single()
            val child = branch.stackFlow.value.single()

            repeat(times = 3) {
                version.value++
                navigation.awaitFrames(message = "The changed factory must be applied") {
                    applied == version.value
                }
                assertEquals(
                    expected = 1,
                    actual = root.subchains.size,
                )
                assertSame(
                    expected = branch,
                    actual = root.subchains.single(),
                )
                assertSame(
                    expected = child,
                    actual = branch.stackFlow.value.single(),
                )
            }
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

    /** A replacement can finish after remounting a stack that no longer contains its outgoing node. */
    @Test
    fun reversedReplacementReleasesThePauseWhenTheLastDrawerLeaves() = runTest {
        val version = mutableStateOf(value = 0)
        val repo = savedRoot(config = "first")
        var mounted = -1
        val navigation = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { chain, factory ->
            val mount = version.value
            key(mount) {
                initNavigation(
                    defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                    configsRepo = repo,
                    nodesFactory = factory,
                    scope = backgroundScope,
                    rootChain = chain,
                )
                SideEffect {
                    mounted = mount
                }
            }
        }

        try {
            navigation.awaitFrames(message = "The restored node must be drawn") {
                (navigation.chain.stackFlow.value.singleOrNull() as? TestNode)?.composed == true
            }
            val first = navigation.chain.stackFlow.value.single() as TestNode
            val replacement = navigation.chain.reversedReplace(
                node = first,
                config = "replacement",
            )!!.second
            navigation.awaitFrames(message = "The outgoing node must be waiting for its animation") {
                first.beforePauseWaitJobState.value?.isActive == true
            }
            val pause = checkNotNull(first.beforePauseWaitJobState.value)

            version.value++
            navigation.awaitFrames(message = "The new host must replace the outgoing drawer") {
                mounted == 1 && !first.composed
            }
            val next = navigation.push(config = "next")
            navigation.awaitFrames(message = "The queue must process the next push after remounting") {
                next.state == NavigationNodeState.RESUMED && next.composed
            }
            assertTrue(actual = pause.isCompleted)
            assertFalse(actual = first.animationCompleted)
            assertEquals(
                expected = listOf(replacement, next),
                actual = navigation.chain.stackFlow.value,
            )
        } finally {
            navigation.close()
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

    /** A newly created root must be able to finish a launch interrupted before the first frame. */
    @Test
    fun coldRestartBeforeFirstFrameStillAppliesInitialContent() = runTest {
        val repo = RecordingConfigsRepo()
        var applied = 0
        fun mount() = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            initNavigation(
                rootNodeConfig = "empty",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                SideEffect {
                    applied++
                }
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "home")
                }
            }
        }
        val first = mount()
        try {
            runCurrent()
            assertEquals(
                expected = 0,
                actual = applied,
            )
        } finally {
            first.close()
        }
        val saved = repo.snapshot
        val second = mount()
        try {
            second.awaitFrames(message = "Missing Home on cold restart, saved=$saved") {
                val top = second.chain.stackFlow.value.singleOrNull()
                (top?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull() as? TestNode)?.composed == true
            }
        } finally {
            second.close()
        }
    }

    /** The initial frame applies both the layout and its injected child before the host leaves. */
    @Test
    fun aSingleAppliedFramePreservesNestedInjectionsAcrossRemount() = runTest {
        val repo = RecordingConfigsRepo()
        lateinit var ui: NavigationComposition
        var detached = false
        ui = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            initNavigation(
                rootNodeConfig = "empty",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                LaunchedEffect(key1 = Unit) {
                    ui.detachHost()
                    detached = true
                }
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "layout") {
                        InjectNavigationChain<String> {
                            InjectNavigationNode(config = "home")
                        }
                    }
                }
            }
        }
        try {
            ui.awaitFrames(message = "The first host must leave") {
                detached
            }
            ui.mountHost()
            ui.awaitFrames(message = "Home missing under layout after remount, saved=${repo.snapshot}") {
                val root = ui.chain.stackFlow.value.singleOrNull()
                val layout = root?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull()
                (layout?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull() as? TestNode)?.composed == true
            }
        } finally {
            ui.close()
        }
    }

    /** A parameter captured by the first content lambda changes while Home itself is unchanged. */
    @Test
    fun recomposingCapturedInputPreservesTheInjectedBranch() = runTest {
        val revision = mutableStateOf(value = 0)
        val repo = RecordingConfigsRepo()
        var rendered = -1
        val ui = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            val value = revision.value
            initNavigation(
                rootNodeConfig = "empty",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                SideEffect {
                    rendered = value
                }
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "home")
                }
            }
        }
        try {
            ui.awaitFrames(message = "Expected Home") {
                val root = ui.chain.stackFlow.value.singleOrNull()
                (root?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull() as? TestNode)?.composed == true
            }
            val root = ui.chain.stackFlow.value.single()
            val branch = root.subchains.single()
            repeat(times = 3) {
                revision.value++
                ui.awaitFrames(message = "The changed parameter must reach the UI") {
                    rendered == revision.value
                }
            }
            assertEquals(
                expected = 1,
                actual = root.subchains.size,
                message = "Snapshot after recomposition: ${repo.snapshot}",
            )
            assertSame(
                expected = branch,
                actual = root.subchains.single(),
            )
        } finally {
            ui.close()
        }
    }

    /** Test the public injection API used with an explicit node provider and a standalone worker. */
    @Test
    fun standaloneInjectionDrawsEachChildOnce() = runTest {
        val ui = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, _ ->
            val root = remember(key1 = chain) {
                chain.start(scope = backgroundScope)
                checkNotNull(chain.push(config = "empty"))
            }
            doWithNodeInLocalProvider(node = root) {
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "home")
                }
            }
        }
        try {
            ui.awaitFrames(message = "Expected one visible Home") {
                val root = ui.chain.stackFlow.value.singleOrNull()
                (root?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull() as? TestNode)?.composed == true
            }
            val home = ui.chain.stackFlow.value.single().subchains.single().stackFlow.value.single() as TestNode
            repeat(times = 3) {
                ui.awaitFrames(message = "Settle") {
                    true
                }
            }
            assertEquals(
                expected = 1,
                actual = home.activeCompositions,
            )
        } finally {
            ui.close()
        }
    }

    /** Changing the owning Job mid-replacement cannot leave the removed screen alive. */
    @Test
    fun switchingOwnerFinishesTheRemovedNode() = runTest {
        val owner = SupervisorJob()
        val oldScope = CoroutineScope(context = owner + StandardTestDispatcher(scheduler = testScheduler))
        val current = mutableStateOf(value = oldScope)
        val repo = savedRoot(config = "first")
        val ui = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { chain, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = current.value,
                rootChain = chain,
            )
        }
        try {
            ui.awaitFrames(message = "Expected first") {
                (ui.chain.stackFlow.value.singleOrNull() as? TestNode)?.composed == true
            }
            val first = ui.chain.stackFlow.value.single() as TestNode
            val replacement = ui.chain.reversedReplace(
                node = first,
                config = "replacement",
            )!!.second as TestNode
            ui.awaitFrames(message = "Expected pause") {
                first.beforePauseWaitJobState.value?.isActive == true
            }
            owner.cancel()
            runCurrent()
            current.value = backgroundScope
            ui.awaitFrames(message = "The replacement must resume") {
                replacement.composed && replacement.state == NavigationNodeState.RESUMED
            }
            val next = ui.push(config = "next")
            ui.awaitFrames(message = "Expected next") {
                next.composed
            }
            assertFalse(
                actual = first.lifetime.isActive,
                message = "Removed node state=${first.state}, composed=${first.composed}, stack=${ui.chain.stackFlow.value.map { it.config }}",
            )
        } finally {
            owner.cancel()
            ui.close()
        }
    }

    /** Cancels the old owner either in an earlier disposal or from the initial content itself. */
    private fun TestScope.cancelOwnerDuringApply(earlyDisposal: Boolean) {
        val version = mutableStateOf(value = 0)
        val first = SupervisorJob()
        val scope = mutableStateOf(
            value = CoroutineScope(context = first + StandardTestDispatcher(scheduler = testScheduler)),
        )
        var applications = 0
        val repo = RecordingConfigsRepo()
        val ui = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            DisposableEffect(key1 = version.value) {
                onDispose {
                    if (earlyDisposal) first.cancel()
                }
            }
            initNavigation(
                rootNodeConfig = "empty",
                configsRepo = repo,
                nodesFactory = factory,
                scope = scope.value,
                rootChain = chain,
            ) {
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "layout") {
                        InjectNavigationChain<String> {
                            InjectNavigationNode(config = "home")
                        }
                    }
                }
                SideEffect(key1 = Unit) {
                    applications++
                    if (!earlyDisposal) first.cancel()
                }
            }
        }
        try {
            ui.awaitFrames(message = "Only the root is ready") {
                ui.chain.stackFlow.value.isNotEmpty()
            }
            assertEquals(
                expected = 0,
                actual = applications,
            )
            version.value++
            ui.awaitFrames(message = "Cancel in the first frame") {
                first.isCompleted
            }
            val root = ui.chain.stackFlow.value.single()
            val branch = root.subchains.single()
            scope.value = backgroundScope
            ui.awaitFrames(message = "The next host must show Home") {
                val layout = branch.stackFlow.value.singleOrNull()
                val home = layout?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull()
                (home as? TestNode)?.composed == true
            }
            assertEquals(
                expected = 1,
                actual = root.subchains.size,
                message = "Initial block applications=$applications, saved=${repo.snapshot}",
            )
            assertEquals(
                expected = 1,
                actual = applications,
            )
            assertTrue(actual = repo.history.isNotEmpty())
            repo.history.forEach { snapshot ->
                assertEquals<ConfigHolder<String>?>(
                    expected = ui.chain.storeHierarchy(),
                    actual = snapshot,
                    message = "Even the first save must restore the nested Home",
                )
            }
            assertSame(
                expected = branch,
                actual = root.subchains.single(),
            )
        } finally {
            first.cancel()
            ui.close()
        }
    }

    /** A disposal callback earlier in the same apply pass cannot duplicate the applied scene. */
    @Test
    fun ownerCancelledByEarlierDisposalKeepsOneAppliedHierarchy() = runTest {
        cancelOwnerDuringApply(earlyDisposal = true)
    }

    /** User side effects can cancel the owner before any queued child has been dispatched. */
    @Test
    fun ownerCancelledInSideEffectSavesOnlyTheCompleteHierarchy() = runTest {
        cancelOwnerDuringApply(earlyDisposal = false)
    }

    /** An outgoing node must not keep a live drawer when the worker changes under a stable host. */
    @Test
    fun restartingUnderTheSameHostHidesTheRemovedDrawer() = runTest {
        val owner = SupervisorJob()
        val worker = CoroutineScope(context = owner + StandardTestDispatcher(scheduler = testScheduler))
        val ui = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { chain, _ ->
            doWithChainInLocalProvider(chain = chain) {
                DrawStackNodes<String>()
            }
        }
        try {
            ui.chain.start(scope = worker)
            val first = ui.push(config = "first")
            ui.awaitFrames(message = "First visible") {
                first.composed
            }
            val next = ui.chain.reversedReplace(
                node = first,
                config = "replacement",
            )!!.second as TestNode
            ui.awaitFrames(message = "Pause entered") {
                first.beforePauseWaitJobState.value?.isActive == true
            }
            owner.cancel()
            runCurrent()
            ui.chain.start(scope = backgroundScope)
            ui.awaitFrames(message = "Replacement ready") {
                next.composed && next.state == NavigationNodeState.RESUMED
            }
            ui.awaitFrames(message = "Old drawer must leave, old=${first.state}, new=${next.state}") {
                !first.composed
            }
        } finally {
            owner.cancel()
            ui.close()
        }
    }

    /** Only the second composition receives frames after the first obtains its initial node. */
    @Test
    fun aHostWithoutFramesCannotReserveTheInitialContent() = runTest {
        val repo = RecordingConfigsRepo()
        var applications = 0
        val first = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            initNavigation(
                rootNodeConfig = "root",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            ) {
                SideEffect {
                    applications++
                }
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "home")
                }
            }
        }
        first.awaitFrames(message = "The initial node must be ready") {
            first.chain.stackFlow.value.isNotEmpty()
        }
        val root = first.chain.stackFlow.value.single() as TestNode
        val second = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { _, factory ->
            initNavigation(
                rootNodeConfig = "root",
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = first.chain,
            ) {
                SideEffect {
                    applications++
                }
                InjectNavigationChain<String> {
                    InjectNavigationNode(config = "home")
                }
            }
        }
        try {
            repeat(times = 60) {
                second.awaitFrames(message = "Another frame on the active host") {
                    true
                }
                advanceTimeBy(delayTimeMillis = 16)
            }
            val home = root.subchains.single().stackFlow.value.single() as TestNode
            assertTrue(actual = second in root.renderers && second in home.renderers)
            assertEquals(
                expected = 1,
                actual = applications,
            )
            first.awaitFrames(message = "A must reuse the Home applied by B") {
                first in home.renderers
            }
            assertEquals(
                expected = 1,
                actual = applications,
            )
            assertSame(
                expected = home,
                actual = root.subchains.single().stackFlow.value.single(),
            )
        } finally {
            second.close()
            first.close()
        }
    }

    /** A mounted but paused renderer cannot receive a frame to start an outgoing animation. */
    @Test
    fun replacementFinishesOnTheHostStillReceivingFrames() = runTest {
        val repo = savedRoot(config = "first")
        val first = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { chain, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            )
        }
        first.awaitFrames(message = "First host must draw the outgoing screen") {
            (first.chain.stackFlow.value.singleOrNull() as? TestNode)?.composed == true
        }
        val outgoing = first.chain.stackFlow.value.single() as TestNode
        val next = first.chain.reversedReplace(
            node = outgoing,
            config = "next",
        )!!.second as TestNode
        runCurrent()
        val second = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { _, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = first.chain,
            )
        }
        try {
            repeat(times = 60) {
                second.awaitFrames(message = "Only the second host receives frames") {
                    true
                }
                advanceTimeBy(delayTimeMillis = 16)
            }
            assertTrue(actual = second in next.renderers)
            assertTrue(actual = outgoing.lifetime.isCompleted)
            assertSame(
                expected = second,
                actual = outgoing.animationCompletedBy,
            )
            assertNull(actual = first.chain.outgoingNode.value)
            val marker = first.push(config = "marker")
            second.awaitFrames(message = "B must process another command before A gets a frame") {
                second in marker.renderers
            }
            first.awaitFrames(message = "A cannot revive the removed drawer") {
                first in marker.renderers && !outgoing.composed
            }
            assertEquals(
                expected = listOf(next, marker),
                actual = first.chain.stackFlow.value,
            )
        } finally {
            second.close()
            first.close()
        }
    }

    /** Drive the second clock through the pause of an outgoing or already covered parent. */
    private fun TestScope.finishChildAnimation(
        parentConfig: String,
        replace: Boolean,
        animateOnFirst: Boolean = false,
    ) {
        val repo = RecordingConfigsRepo(
            initial = ConfigHolder.Chain(
                firstNodeConfig = ConfigHolder.Node(
                    config = parentConfig,
                    subnode = null,
                    subchains = listOf(
                        ConfigHolder.Chain(
                            firstNodeConfig = ConfigHolder.Node(
                                config = "first",
                                subnode = null,
                                subchains = emptyList(),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val first = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { chain, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            )
        }
        first.awaitFrames(message = "The old container must show its child") {
            val container = first.chain.stackFlow.value.singleOrNull()
            val child = container?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull()
            (child as? TestNode)?.renderers?.contains(first) == true
        }
        val outgoing = first.chain.stackFlow.value.single()
        val child = outgoing.subchains.single().stackFlow.value.single() as TestNode
        val next = if (replace) {
            first.chain.reversedReplace(
                node = outgoing,
                config = "next",
            )!!.second as TestNode
        } else {
            first.push(config = "next").also {
                first.chain.drop(node = outgoing)
            }
        }
        runCurrent()
        if (animateOnFirst) {
            first.awaitFrames(message = "A starts the animation before B arrives") {
                first in child.animationStartedBy
            }
        }
        val second = NavigationComposition(
            testScope = this,
            animateFirstNode = true,
        ) { _, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = first.chain,
            )
        }
        try {
            second.awaitFrames(message = "The incoming host must reach the outgoing child") {
                second in child.renderers && second in child.animationStartedBy &&
                    child.beforePauseWaitJobState.value?.isActive == true
            }
            assertFalse(actual = child.animationCompleted)
            if (replace) {
                assertEquals(
                    expected = listOf(next),
                    actual = first.chain.stackFlow.value,
                )
            }
            if (animateOnFirst) {
                first.awaitFrames(message = "A must be able to finish its existing animation") {
                    child.animationCompleted
                }
            }
            second.awaitFrames(message = "B must render the replacement once the animation finishes") {
                second in next.renderers && outgoing.lifetime.isCompleted
            }
            assertSame(
                expected = if (animateOnFirst) first else second,
                actual = child.animationCompletedBy,
            )
            assertTrue(actual = child.lifetime.isCompleted)
            assertNull(actual = first.chain.outgoingNode.value)
            assertEquals(
                expected = first.chain.storeHierarchy(),
                actual = repo.snapshot,
            )
            first.awaitFrames(message = "Returning to the first host cannot revive the removed branch") {
                first in next.renderers && !child.composed
            }
        } finally {
            second.close()
            first.close()
        }
    }

    /** A new host reaches a departing child with or without a parent drawer. */
    @Test
    fun secondHostFinishesReversedReplacementOfBothContainerTypes() = runTest {
        finishChildAnimation(
            parentConfig = "empty",
            replace = true,
        )
        finishChildAnimation(
            parentConfig = "parent",
            replace = true,
        )
    }

    /** Non-top entries also need to finish their descendants' animations before removal. */
    @Test
    fun secondHostCanFinishDroppingACoveredParent() = runTest {
        finishChildAnimation(
            parentConfig = "empty",
            replace = false,
        )
        finishChildAnimation(
            parentConfig = "parent",
            replace = false,
        )
    }

    /** The first frame on B cannot bypass a running pause animation on A. */
    @Test
    fun aSecondRendererKeepsTheExistingAnimationAlive() = runTest {
        finishChildAnimation(
            parentConfig = "parent",
            replace = true,
            animateOnFirst = true,
        )
    }

    /** Both renderers share one application callback when the first stops receiving frames. */
    @Test
    fun pausedHostDoesNotOwnAnApplicationPauseOnTheSharedChain() = runTest {
        val repo = RecordingConfigsRepo(
            initial = ConfigHolder.Chain(
                firstNodeConfig = ConfigHolder.Node(
                    config = "empty",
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
            ),
        )
        val release = CompletableDeferred<Unit>()
        var calls = 0
        var returns = 0
        val first = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { chain, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = chain,
            )
        }
        first.awaitFrames(message = "A must own the first Home drawer") {
            val top = first.chain.stackFlow.value.singleOrNull()
            val home = top?.subchains?.singleOrNull()?.stackFlow?.value?.singleOrNull()
            (home as? TestNode)?.renderers?.contains(first) == true
        }
        val root = first.chain.stackFlow.value.single()
        val branch = root.subchains.single()
        val home = branch.stackFlow.value.single() as TestNode
        val auth = first.push(config = "auth")
        val second = NavigationComposition(
            testScope = this,
            animateFirstNode = false,
        ) { _, factory ->
            initNavigation(
                defaultStartChain = ConfigHolder.Chain(firstNodeConfig = null),
                configsRepo = repo,
                nodesFactory = factory,
                scope = backgroundScope,
                rootChain = first.chain,
            )
        }
        try {
            second.awaitFrames(message = "B must show Auth while A receives no frames") {
                second in auth.renderers
            }
            auth.beforePause = {
                calls++
                release.await()
                returns++
            }
            first.chain.drop(node = auth)
            second.awaitFrames(message = "The one application callback must begin") {
                calls == 1
            }
            repeat(times = 12) {
                second.awaitFrames(message = "B continues to draw the pending transition") {
                    true
                }
                advanceTimeBy(delayTimeMillis = 16)
            }
            assertTrue(actual = auth.lifetime.isActive && second in auth.renderers)
            assertEquals(
                expected = 0,
                actual = returns,
            )
            release.complete(value = Unit)
            second.awaitFrames(message = "B must resume the same Home before A leaves") {
                second in home.renderers && auth.lifetime.isCompleted && home.state == NavigationNodeState.RESUMED
            }
            assertSame(
                expected = branch,
                actual = first.chain.stackFlow.value.single().subchains.single(),
            )
            assertSame(
                expected = home,
                actual = branch.stackFlow.value.single(),
            )
            assertEquals(
                expected = 1,
                actual = calls,
            )
            assertEquals(
                expected = 1,
                actual = returns,
            )
            assertEquals(
                expected = first.chain.storeHierarchy(),
                actual = repo.snapshot,
            )
        } finally {
            release.complete(value = Unit)
            second.close()
            first.close()
        }
    }
}
