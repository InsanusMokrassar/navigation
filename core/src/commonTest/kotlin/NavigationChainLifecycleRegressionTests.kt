import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.invoke
import dev.inmo.navigation.core.InternalNavigationApi
import dev.inmo.navigation.core.NavigationChain
import dev.inmo.navigation.core.NavigationNode
import dev.inmo.navigation.core.NavigationNodeFactory
import dev.inmo.navigation.core.NavigationNodeState
import dev.inmo.navigation.core.extensions.dropAndAwaitDestroy
import dev.inmo.navigation.core.initializeNavigation
import dev.inmo.navigation.core.invokeOnAsync
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(
    ExperimentalCoroutinesApi::class,
    InternalNavigationApi::class,
)
class NavigationChainLifecycleRegressionTests : NavigationTest() {
    private class RecordingNode(
        override val chain: NavigationChain<String>,
        label: String,
    ) : NavigationNode<String, String>() {
        override val configState = MutableStateFlow(label)
        val teardownCallbacks = mutableListOf<String>()
        var beforePause: suspend () -> Unit = {}
        var beforeDestroy: suspend () -> Unit = {}
        lateinit var navigationJob: Job

        override fun start(scope: CoroutineScope): Job = super.start(scope).also { navigationJob = it }

        override suspend fun onBeforePause() {
            teardownCallbacks += "beforePause"
            beforePause()
        }

        override fun onPause() { teardownCallbacks += "pause" }
        override suspend fun onBeforeStop() { teardownCallbacks += "beforeStop" }
        override fun onStop() { teardownCallbacks += "stop" }

        override suspend fun onBeforeDestroy() {
            teardownCallbacks += "beforeDestroy"
            beforeDestroy()
        }

        override fun onDestroy() { teardownCallbacks += "destroy" }
    }

    private class DestroyGate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var completed = false
        var cancelled = false

        suspend fun awaitRelease() {
            entered.complete(Unit)
            try {
                release.await()
                completed = true
            } catch (failure: CancellationException) {
                cancelled = true
                throw failure
            }
        }
    }

    private class Fixture(
        private val scheduler: TestCoroutineScheduler,
        val reportedErrors: MutableList<Throwable>,
    ) {
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(scheduler) +
                CoroutineExceptionHandler { _, failure -> reportedErrors += failure }
        )
        val root = NavigationChain(null, NavigationNodeFactory<String> { chain, label ->
            RecordingNode(chain, label)
        })
        val rootJob = root.start(scope)

        fun push(label: String, chain: NavigationChain<String> = root): RecordingNode {
            val node = assertNotNull(chain.push(label)) as RecordingNode
            scheduler.runCurrent()
            assertTrue(node in chain.stackFlow.value, "Setup must add $label to its chain")
            assertEquals(NavigationNodeState.RESUMED, node.state, "Setup must resume $label")
            return node
        }

        fun child(parent: RecordingNode, label: String): Pair<RecordingNode, NavigationChain<String>> {
            val (node, chain) = assertNotNull(parent.createSubChain(label))
            scheduler.runCurrent()
            assertTrue(chain in parent.subchains, "Setup must attach the child chain")
            assertEquals(NavigationNodeState.RESUMED, node.state, "Setup must resume $label")
            return (node as RecordingNode) to chain
        }
    }

    private fun runNavigationTest(block: suspend TestScope.(Fixture) -> Unit) = runTest(timeout = 5.seconds) {
        val previousLogger = KSLog.default
        val reportedErrors = mutableListOf<Throwable>()
        // Accept error reporting through either the logger or the coroutine exception handler.
        KSLog.default = KSLog { _, _, _, failure -> failure?.let(reportedErrors::add) }
        val fixture = Fixture(testScheduler, reportedErrors)
        try {
            block(fixture)
        } finally {
            fixture.scope.cancel()
            runCurrent()
            KSLog.default = previousLogger
        }
    }

    @Test
    fun successfulDropAllowsTheNextPushToRun() = runNavigationTest { fixture ->
        val first = fixture.push("first")
        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(first) }
        runCurrent()
        val next = fixture.push("next")

        assertTrue(dropping.isCompleted && !dropping.isCancelled)
        assertEquals(NavigationNodeState.NEW, first.state)
        assertEquals(listOf(next), fixture.root.stackFlow.value)
        assertTrue(fixture.rootJob.isActive)
        assertTrue(fixture.reportedErrors.isEmpty())
    }

    @Test
    fun clearUsesTheStackAtItsPlaceInTheNavigationQueue() = runNavigationTest { fixture ->
        val first = assertNotNull(fixture.root.push("first"))
        val second = assertNotNull(fixture.root.push("second"))
        assertTrue(fixture.root.stackFlow.value.isEmpty(), "Both pushes must still be queued")
        fixture.root.clear()
        val next = assertNotNull(fixture.root.push("next")) as RecordingNode
        runCurrent()

        assertEquals(listOf(next), fixture.root.stackFlow.value)
        assertEquals(NavigationNodeState.NEW, first.state)
        assertEquals(NavigationNodeState.NEW, second.state)
        assertEquals(NavigationNodeState.RESUMED, next.state)

        // Both pop calls observe the same node before the worker runs. Clear must
        // use the stack left by the first pop, and the stale drop must be harmless.
        assertSame(next, fixture.root.pop())
        fixture.root.clear()
        assertSame(next, fixture.root.pop())
        runCurrent()

        assertTrue(fixture.root.stackFlow.value.isEmpty())
        assertEquals(NavigationNodeState.NEW, next.state)
        assertEquals(1, next.teardownCallbacks.count { it == "destroy" })
        assertTrue(fixture.rootJob.isActive)
        assertTrue(fixture.reportedErrors.isEmpty())
    }

    @Test
    fun removingASubchainWaitsForTheWholeClearBatchToFinish() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (first, subchain) = fixture.child(parent, "first")
        val second = fixture.push("second", subchain)
        val gate = DestroyGate()
        second.beforeDestroy = gate::awaitRelease

        assertTrue(parent.removeSubChain(subchain))
        runCurrent()

        assertTrue(gate.entered.isCompleted)
        assertTrue(subchain in parent.subchains, "Detachment must wait for the clear batch")
        assertFalse(gate.cancelled)
        assertEquals(listOf(first), subchain.stackFlow.value)

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(gate.completed && !gate.cancelled)
        assertTrue(subchain.stackFlow.value.isEmpty())
        assertFalse(subchain in parent.subchains)
        listOf(first, second).forEach { node ->
            assertEquals(NavigationNodeState.NEW, node.state)
            assertEquals(1, node.teardownCallbacks.count { it == "destroy" })
        }
        assertFalse(parent.removeSubChain(subchain), "An already detached chain cannot be removed")
        assertTrue(fixture.reportedErrors.isEmpty())
    }

    @Test
    fun removingAnEmptySubchainFinishesWhenItsWorkerStarts() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val subchain = parent.createEmptySubChain()

        assertTrue(subchain.stackFlow.value.isEmpty())
        assertTrue(subchain.dropItself())
        assertTrue(subchain in parent.subchains, "Removal is accepted before the new worker starts")
        runCurrent()

        assertFalse(subchain in parent.subchains)
        assertTrue(fixture.reportedErrors.isEmpty())
    }

    @Test
    fun failingDropCallbackReportsTheErrorAndAllowsTheNextPushToRun() =
        dropCallbackFailureReportsTheErrorAndAllowsTheNextPushToRun(
            IllegalStateException("onBeforePause failed for first")
        )

    @Test
    fun cancellingDropCallbackReportsTheErrorAndAllowsTheNextPushToRun() =
        dropCallbackFailureReportsTheErrorAndAllowsTheNextPushToRun(
            CancellationException("onBeforePause cancelled its own operation")
        )

    private fun dropCallbackFailureReportsTheErrorAndAllowsTheNextPushToRun(failure: Throwable) = runNavigationTest { fixture ->
        val first = fixture.push("first")
        first.beforePause = {
            // Fail only this drop; a later state actualization must be able to succeed.
            first.beforePause = {}
            throw failure
        }

        assertSame(first, fixture.root.drop(first))
        runCurrent()
        assertTrue("beforePause" in first.teardownCallbacks, "The failing callback must have run")
        assertTrue(
            fixture.reportedErrors.any { it === failure },
            "A failed lifecycle callback must report its original exception"
        )

        val next = assertNotNull(fixture.root.push("next"))
        runCurrent()

        assertTrue(
            next in fixture.root.stackFlow.value,
            "A lifecycle failure must not strand later commands; chain job active=${fixture.rootJob.isActive}"
        )
        assertEquals(NavigationNodeState.RESUMED, next.state)
        assertTrue(fixture.rootJob.isActive, "A usable chain must retain its running job")
    }

    @Test
    fun cancellingTheChainStopsItsCallbackAndLeavesQueuedCommandsForRestart() = runNavigationTest { fixture ->
        val first = fixture.push("first")
        val gate = DestroyGate()
        first.beforePause = gate::awaitRelease
        fixture.root.drop(first)
        runCurrent()
        assertTrue(gate.entered.isCompleted)

        val next = assertNotNull(fixture.root.push("next"))
        fixture.rootJob.cancel()
        runCurrent()

        assertTrue(fixture.rootJob.isCancelled)
        assertTrue(gate.cancelled)
        assertFalse(gate.completed)
        assertEquals(listOf(first), fixture.root.stackFlow.value, "Cancelled workers must not run queued commands")
        assertTrue(fixture.reportedErrors.isEmpty(), "Job cancellation must not be reported as a callback failure")

        first.beforePause = {}
        val restartedJob = fixture.root.start(fixture.scope)
        runCurrent()

        assertTrue(restartedJob.isActive)
        assertEquals(listOf(first, next), fixture.root.stackFlow.value)
        assertEquals(NavigationNodeState.RESUMED, next.state)
        assertTrue(fixture.reportedErrors.isEmpty())
    }

    /** A cancelled managed owner can still be draining its subscriptions when start is called. */
    @Test
    fun standaloneStartTakesOverAnAlreadyCancelledManagedRun() = runNavigationTest { fixture ->
        val owner = SupervisorJob(parent = fixture.scope.coroutineContext[Job])
        fixture.root.initializeNavigation(
            configsRepo = NavigationConfigsRepo.InMemory(),
            scope = CoroutineScope(context = fixture.scope.coroutineContext + owner),
        )
        val first = fixture.push(label = "first")

        owner.cancel()
        val latest = fixture.root.start(scope = fixture.scope)
        val queued = assertNotNull(actual = fixture.root.push(config = "next"))
        runCurrent()

        assertTrue(actual = latest.isActive)
        assertEquals(
            expected = listOf(first, queued),
            actual = fixture.root.stackFlow.value,
        )
        assertEquals(
            expected = NavigationNodeState.RESUMED,
            actual = queued.state,
        )
    }

    /** A rapid second restart must supersede the pending worker without replaying the old pause. */
    @Test
    fun latestStartFinishesAnInterruptedReversedReplacement() = runNavigationTest { fixture ->
        val outgoing = fixture.push(label = "outgoing")
        val gate = DestroyGate()
        outgoing.beforePause = gate::awaitRelease
        val replacement = assertNotNull(
            actual = fixture.root.reversedReplace(
                node = outgoing,
                config = "replacement",
            ),
        ).second
        runCurrent()

        assertTrue(actual = gate.entered.isCompleted)
        assertSame(
            expected = outgoing,
            actual = fixture.root.outgoingNode.value,
        )
        assertSame(
            expected = replacement,
            actual = fixture.root.stackFlow.value.single(),
        )

        val inactiveScheduler = TestCoroutineScheduler()
        val inactiveScope = CoroutineScope(
            context = fixture.scope.coroutineContext + StandardTestDispatcher(scheduler = inactiveScheduler),
        )
        val pending = fixture.root.start(scope = inactiveScope)
        val latest = fixture.root.start(scope = fixture.scope)
        try {
            runCurrent()
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = replacement.state,
                message = "The superseded requester receives no dispatches",
            )
        } finally {
            inactiveScheduler.runCurrent()
        }

        assertTrue(actual = pending.isCancelled)
        assertTrue(actual = latest.isActive)
        assertTrue(actual = gate.cancelled)
        assertNull(actual = fixture.root.outgoingNode.value)
        assertTrue(actual = outgoing.lifetime.isCancelled)
        assertEquals(
            expected = NavigationNodeState.NEW,
            actual = outgoing.state,
        )
        assertEquals(
            expected = listOf("beforePause"),
            actual = outgoing.teardownCallbacks,
        )
    }

    /** Interrupted teardown of an outgoing subtree must also release descendant state listeners. */
    @Test
    fun restartingDuringReversedReplacementCompletesDescendantRemoval() = runNavigationTest { fixture ->
        val parent = fixture.push(label = "parent")
        val child = fixture.child(
            parent = parent,
            label = "child",
        ).first
        val grandchild = fixture.child(
            parent = child,
            label = "grandchild",
        ).first
        val gate = DestroyGate()
        child.beforePause = gate::awaitRelease
        val destroyed = child.invokeOnAsync(
            state = NavigationNodeState.NEW,
            scope = fixture.scope,
        ) {
            it
        }
        val replacement = assertNotNull(
            actual = fixture.root.reversedReplace(
                node = parent,
                config = "replacement",
            ),
        ).second
        runCurrent()

        assertTrue(actual = gate.entered.isCompleted)
        assertFalse(actual = destroyed.isCompleted)
        fixture.rootJob.cancel()
        fixture.root.initializeNavigation(
            configsRepo = NavigationConfigsRepo.InMemory(),
            scope = fixture.scope,
        )
        runCurrent()

        assertTrue(actual = gate.cancelled)
        assertTrue(actual = destroyed.isCompleted)
        assertSame(
            expected = child,
            actual = destroyed.await(),
        )
        assertEquals(
            expected = listOf("beforePause"),
            actual = child.teardownCallbacks,
        )
        listOf(parent, child, grandchild).forEach { removed ->
            assertTrue(actual = removed.lifetime.isCancelled)
            assertEquals(
                expected = NavigationNodeState.NEW,
                actual = removed.state,
            )
        }
        assertEquals(
            expected = NavigationNodeState.RESUMED,
            actual = replacement.state,
        )
    }

    /** Removal has committed before destruction starts, so a cancelled callback must release waiters. */
    @Test
    fun cancellingDestroyAfterStackRemovalReleasesTheNode() = runNavigationTest { fixture ->
        val removed = fixture.push(label = "removed")
        val gate = DestroyGate()
        removed.beforeDestroy = gate::awaitRelease
        val dropping = fixture.scope.async {
            fixture.root.dropAndAwaitDestroy(node = removed)
        }
        runCurrent()

        assertTrue(actual = gate.entered.isCompleted)
        assertTrue(actual = fixture.root.stackFlow.value.isEmpty())
        fixture.rootJob.cancel()
        runCurrent()

        assertTrue(actual = gate.cancelled)
        assertTrue(actual = removed.lifetime.isCancelled)
        assertTrue(actual = dropping.isCompleted && !dropping.isCancelled)
        assertEquals(
            expected = NavigationNodeState.NEW,
            actual = removed.state,
        )
    }

    /** A partially destroyed branch keeps its queued push without reviving a destroyed sibling. */
    @Test
    fun restartingDuringChildDestructionPreservesRemainingNodesAndCommands() = runNavigationTest { fixture ->
        val parent = fixture.push(label = "parent")
        val (destroyed, branch) = fixture.child(
            parent = parent,
            label = "destroyed",
        )
        val interrupted = fixture.push(
            label = "interrupted",
            chain = branch,
        )
        val gate = DestroyGate()
        interrupted.beforeDestroy = gate::awaitRelease
        fixture.root.drop(node = parent)
        runCurrent()

        assertTrue(actual = gate.entered.isCompleted)
        assertTrue(actual = destroyed.lifetime.isCancelled)
        val queued = assertNotNull(actual = branch.push(config = "queued"))
        fixture.root.start(scope = fixture.scope)
        runCurrent()

        assertTrue(actual = gate.cancelled)
        assertSame(
            expected = branch,
            actual = parent.subchains.single(),
        )
        assertEquals(
            expected = listOf(interrupted, queued),
            actual = branch.stackFlow.value,
        )
        assertEquals(
            expected = NavigationNodeState.NEW,
            actual = destroyed.state,
        )
        assertEquals(
            expected = NavigationNodeState.RESUMED,
            actual = queued.state,
        )
    }

    @Test
    fun rootDropWaitsForASuspendingDestroyCallback() = runNavigationTest { fixture ->
        val node = fixture.push("root child")
        val gate = DestroyGate()
        node.beforeDestroy = gate::awaitRelease
        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(node) }
        runCurrent()

        assertTrue(gate.entered.isCompleted)
        assertEquals(NavigationNodeState.CREATED, node.state)
        assertFalse(dropping.isCompleted, "Destroy must remain pending while the callback is suspended")
        assertFalse(gate.cancelled)

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(gate.completed)
        assertEquals(NavigationNodeState.NEW, node.state)
        assertTrue(dropping.isCompleted && !dropping.isCancelled)
        assertEquals(1, node.teardownCallbacks.count { it == "destroy" })
    }

    @Test
    fun nonLastChildDropWaitsForASuspendingDestroyCallback() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (remaining, subchain) = fixture.child(parent, "remaining")
        val removed = fixture.push("removed", subchain)
        val gate = DestroyGate()
        removed.beforeDestroy = gate::awaitRelease
        val dropping = fixture.scope.async { subchain.dropAndAwaitDestroy(removed) }
        runCurrent()

        assertTrue(gate.entered.isCompleted)
        assertFalse(dropping.isCompleted)
        assertFalse(gate.cancelled)

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(gate.completed)
        assertEquals(NavigationNodeState.NEW, removed.state)
        assertTrue(dropping.isCompleted && !dropping.isCancelled)
        assertEquals(listOf(remaining), subchain.stackFlow.value)
        assertTrue(subchain in parent.subchains)
        assertEquals(NavigationNodeState.RESUMED, remaining.state)
    }

    @Test
    fun lastChildDropFinishesDestructionAndReleasesItsWaiter() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (child, subchain) = fixture.child(parent, "last child")
        val gate = DestroyGate()
        child.beforeDestroy = gate::awaitRelease
        val dropping = fixture.scope.async { subchain.dropAndAwaitDestroy(child) }
        runCurrent()

        assertTrue(gate.entered.isCompleted, "The last child's destroy callback must be entered")
        assertFalse(dropping.isCompleted, "The waiter must not return before destruction completes")

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(
            gate.completed && !gate.cancelled,
            "Removing the last child must not cancel its destroy callback; state=${child.state}, " +
                "attached=${subchain in parent.subchains}, waiter active=${dropping.isActive}"
        )
        assertEquals(NavigationNodeState.NEW, child.state)
        assertTrue(dropping.isCompleted && !dropping.isCancelled, "dropAndAwaitDestroy must return")
        assertTrue(subchain.stackFlow.value.isEmpty())
        assertFalse(subchain in parent.subchains)
        assertEquals(1, child.teardownCallbacks.count { it == "destroy" })
    }

    @Test
    fun droppingAParentDestroysAllChildrenAndGrandchildren() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (firstChild, _) = fixture.child(parent, "first child")
        val (grandchild, _) = fixture.child(firstChild, "grandchild")
        val (secondChild, _) = fixture.child(parent, "second child")
        val nodes = listOf(parent, firstChild, grandchild, secondChild)

        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(parent) }
        runCurrent()

        assertEquals(
            nodes.map { it.config to NavigationNodeState.NEW },
            nodes.map { it.config to it.state },
            "Dropping a parent must destroy every node in its subtree before cancelling their jobs"
        )
        val expectedCallbacks = listOf("beforePause", "pause", "beforeStop", "stop", "beforeDestroy", "destroy")
        nodes.forEach { node ->
            assertEquals(expectedCallbacks, node.teardownCallbacks, "Teardown callbacks for ${node.config}")
        }
        assertTrue(dropping.isCompleted && !dropping.isCancelled)
    }

    @Test
    fun droppingAParentAllowsASuspendingDescendantDestroyToFinish() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (child, _) = fixture.child(parent, "child")
        val (grandchild, _) = fixture.child(child, "grandchild")
        val gate = DestroyGate()
        grandchild.beforeDestroy = gate::awaitRelease
        fixture.root.drop(parent)
        runCurrent()

        assertTrue(gate.entered.isCompleted, "Dropping a parent must enter its descendant's destroy callback")
        gate.release.complete(Unit)
        runCurrent()

        assertTrue(gate.completed && !gate.cancelled, "Subtree cancellation must wait for descendant destruction")
        listOf(parent, child, grandchild).forEach { node ->
            assertEquals(NavigationNodeState.NEW, node.state, "Final state of ${node.config}")
            assertEquals(1, node.teardownCallbacks.count { it == "destroy" }, "Destruction of ${node.config}")
        }
    }

    @Test
    fun droppingAParentDoesNotReviveDestroyedSiblingsDuringSuspendingTeardown() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (firstChild, _) = fixture.child(parent, "first child")
        val (secondChild, _) = fixture.child(parent, "second child")
        val gate = DestroyGate()
        secondChild.beforeDestroy = gate::awaitRelease
        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(parent) }
        runCurrent()

        assertTrue(gate.entered.isCompleted)
        assertEquals(NavigationNodeState.NEW, firstChild.state, "Queued parent updates must not revive a destroyed sibling")
        assertFalse(dropping.isCompleted, "Parent destruction must await every descendant")
        assertFalse(gate.cancelled)

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(gate.completed)
        assertTrue(dropping.isCompleted && !dropping.isCancelled)
        listOf(parent, firstChild, secondChild).forEach { node ->
            assertEquals(NavigationNodeState.NEW, node.state)
            assertEquals(1, node.teardownCallbacks.count { it == "destroy" })
        }
    }

    @Test
    fun droppingAParentDestroysDescendantsWhoseWorkersWereCancelled() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (child, _) = fixture.child(parent, "child")
        val (grandchild, _) = fixture.child(child, "grandchild")
        parent.navigationJob.cancel()
        runCurrent()

        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(parent) }
        runCurrent()

        assertTrue(dropping.isCompleted && !dropping.isCancelled)
        listOf(parent, child, grandchild).forEach { node ->
            assertEquals(NavigationNodeState.NEW, node.state)
            assertEquals(1, node.teardownCallbacks.count { it == "destroy" })
        }
        fixture.push("next")
    }

    @Test
    fun droppingAParentDoesNotWaitForAnUnstartedChildChain() = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        parent.navigationJob.cancel()
        runCurrent()
        val (child, _) = assertNotNull(parent.createSubChain("unstarted child"))

        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(parent) }
        runCurrent()

        assertTrue(dropping.isCompleted && !dropping.isCancelled)
        assertEquals(NavigationNodeState.NEW, parent.state)
        assertEquals(NavigationNodeState.NEW, child.state)
        fixture.push("next")
    }

    private fun replacingAParentDestroysDescendants(reversed: Boolean) = runNavigationTest { fixture ->
        val parent = fixture.push("parent")
        val (child, _) = fixture.child(parent, "child")
        val (grandchild, _) = fixture.child(child, "grandchild")
        val gate = DestroyGate()
        grandchild.beforeDestroy = gate::awaitRelease

        val replacement = assertNotNull(
            if (reversed) fixture.root.reversedReplace(parent, "replacement")
            else fixture.root.replace(parent, "replacement")
        ).second
        runCurrent()

        assertTrue(gate.entered.isCompleted)
        assertFalse(gate.cancelled)
        assertEquals(listOf(if (reversed) replacement else parent), fixture.root.stackFlow.value)

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(gate.completed && !gate.cancelled)
        listOf(parent, child, grandchild).forEach { node ->
            assertEquals(NavigationNodeState.NEW, node.state)
            assertEquals(1, node.teardownCallbacks.count { it == "destroy" })
        }
        assertEquals(listOf(replacement), fixture.root.stackFlow.value)
        assertEquals(NavigationNodeState.RESUMED, replacement.state)
    }

    @Test
    fun replacingAParentAllowsASuspendingDescendantDestroyToFinish() = replacingAParentDestroysDescendants(false)

    @Test
    fun reverseReplacingAParentAllowsASuspendingDescendantDestroyToFinish() = replacingAParentDestroysDescendants(true)

    @Test
    fun reentrantStateChangeIsRejectedOrCompletesWithoutStrandingCommands() = runNavigationTest { fixture ->
        val first = fixture.push("first")
        var rejection: Throwable? = null
        first.beforePause = {
            first.beforePause = {}
            try {
                first.changeState(NavigationNodeState.CREATED)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                // Both explicit rejection and deferred completion are valid reentrancy policies.
                rejection = failure
            }
        }

        val dropping = fixture.scope.async { fixture.root.dropAndAwaitDestroy(first) }
        runCurrent()
        assertTrue("beforePause" in first.teardownCallbacks, "The reentrant callback must have run")
        val next = assertNotNull(fixture.root.push("next"))
        runCurrent()

        assertTrue(
            dropping.isCompleted && !dropping.isCancelled,
            "A reentrant changeState from onBeforePause must finish or reject explicitly, not wait on its own mutex"
        )
        assertTrue(next in fixture.root.stackFlow.value, "Reentrancy must not stall the next queued push")
        assertEquals(NavigationNodeState.RESUMED, next.state)
        rejection?.let {
            assertFalse(it.message.isNullOrBlank(), "Reentrancy rejection must explain the invalid call")
        }
    }

    @Test
    fun concurrentStateChangesWaitForTheActiveTransition() = runNavigationTest { fixture ->
        val node = RecordingNode(fixture.root, "standalone")
        node.changeState(NavigationNodeState.RESUMED)
        val gate = DestroyGate()
        node.beforePause = gate::awaitRelease

        val firstChange = fixture.scope.async { node.changeState(NavigationNodeState.CREATED) }
        runCurrent()
        assertTrue(gate.entered.isCompleted)
        val secondChange = fixture.scope.async { node.changeState(NavigationNodeState.NEW) }
        runCurrent()

        assertFalse(firstChange.isCompleted)
        assertFalse(secondChange.isCompleted, "An unrelated caller must wait, not reject or overlap")
        assertEquals(NavigationNodeState.RESUMED, node.state)
        assertEquals(listOf("beforePause"), node.teardownCallbacks)

        gate.release.complete(Unit)
        runCurrent()

        assertTrue(firstChange.isCompleted && secondChange.isCompleted)
        firstChange.await()
        secondChange.await()
        assertEquals(NavigationNodeState.NEW, node.state)
        assertEquals(
            listOf("beforePause", "pause", "beforeStop", "stop", "beforeDestroy", "destroy"),
            node.teardownCallbacks,
        )
    }

    @Test
    fun nestedTransitionsRetainReentrancyDetectionAcrossCoroutineContexts() = runNavigationTest { fixture ->
        val first = RecordingNode(fixture.root, "first standalone")
        val second = RecordingNode(fixture.root, "second standalone")
        first.changeState(NavigationNodeState.RESUMED)
        second.changeState(NavigationNodeState.RESUMED)
        var rejection: IllegalStateException? = null
        first.beforePause = { second.changeState(NavigationNodeState.CREATED) }
        second.beforePause = {
            withContext(CoroutineName("nested state change")) {
                yield()
                try {
                    first.changeState(NavigationNodeState.NEW)
                } catch (failure: IllegalStateException) {
                    rejection = failure
                }
            }
        }

        val changing = fixture.scope.async { first.changeState(NavigationNodeState.CREATED) }
        runCurrent()

        assertTrue(changing.isCompleted, "A nested transition must not hide the first node's active transition")
        changing.await()
        assertFalse(assertNotNull(rejection).message.isNullOrBlank())
        assertEquals(NavigationNodeState.CREATED, first.state)
        assertEquals(NavigationNodeState.CREATED, second.state)
    }

    @Test
    fun inheritedContextAllowsStateChangesAfterItsOriginalTransitionCompletes() = runNavigationTest { fixture ->
        val node = RecordingNode(fixture.root, "standalone")
        node.changeState(NavigationNodeState.RESUMED)
        val release = CompletableDeferred<Unit>()
        lateinit var inheritedChange: Deferred<Unit>
        node.beforePause = {
            // Keep the callback's context, but give this task an independent lifetime.
            inheritedChange = fixture.scope.async(currentCoroutineContext().minusKey(Job)) {
                release.await()
                node.changeState(NavigationNodeState.NEW)
            }
        }

        val originalChange = fixture.scope.async { node.changeState(NavigationNodeState.STARTED) }
        runCurrent()
        assertTrue(originalChange.isCompleted)
        originalChange.await()
        assertFalse(inheritedChange.isCompleted)
        assertEquals(NavigationNodeState.STARTED, node.state)

        release.complete(Unit)
        runCurrent()

        assertTrue(inheritedChange.isCompleted)
        inheritedChange.await()
        assertEquals(NavigationNodeState.NEW, node.state)
    }
}
