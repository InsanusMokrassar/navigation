package dev.inmo.navigation.core

import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.enableSavingHierarchy
import dev.inmo.navigation.core.repo.storeHierarchy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Checks how the hierarchy saver releases config subscriptions during subtree removal. */
@OptIn(ExperimentalCoroutinesApi::class)
class HierarchySaverLifetimeTests {
    /**
     * Exposes the subscription count even after removal from [chain].
     *
     * @param chain The stack containing the node.
     * @param config Initial value saved by the repository.
     */
    private class MutableNode(
        override val chain: NavigationChain<String>,
        config: String,
    ) : NavigationNode<String, String>(
        id = if (config == "old" || config == "new") NavigationNodeId("same") else NavigationNodeId(),
    ) {
        /** Allows changes after removal to detect stale repository writes. */
        override val configState = MutableStateFlow(value = config)

        /** A transient screen hides all following entries from the saved stack. */
        override val storableInNavigationHierarchy = config != "transient"

        /** Lets a test delay or fail destruction after removal from the stack. */
        var destruction: CompletableDeferred<Unit>? = null

        /** Waits for the optional test-controlled result of destruction. */
        override suspend fun onBeforeDestroy() {
            destruction?.await()
        }
    }

    /** Builds a tree whose node subscriptions can be counted at every level. */
    private fun createRoot() = NavigationChain(
        parentNode = null,
        nodeFactory = NavigationNodeFactory<String> { chain, config ->
            MutableNode(
                chain = chain,
                config = config,
            )
        },
    )

    /** Popping a parent must stop saving its descendants and keep saving the remaining root. */
    @Test
    fun poppingParentReleasesDescendantConfigSubscription() = runTest {
        var saves = 0
        val repo = object : NavigationConfigsRepo<String> {
            override fun get(): ConfigHolder<String>? = null

            override fun save(holder: ConfigHolder<String>) {
                saves++
            }
        }
        val root = createRoot()
        val saver = repo.enableSavingHierarchy(
            listeningChain = root,
            scope = backgroundScope,
        )

        try {
            root.start(scope = backgroundScope)
            val home = root.push(config = "home") as MutableNode
            runCurrent()
            val parent = assertNotNull(actual = root.push(config = "parent"))
            runCurrent()
            val child = assertNotNull(actual = parent.createSubChain(config = "child")).first as MutableNode
            runCurrent()
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = child.state,
            )

            val beforeChange = saves
            child.configState.value = "attached"
            runCurrent()
            assertEquals(
                expected = beforeChange + 1,
                actual = saves,
            )

            root.pop()
            runCurrent()
            assertTrue(actual = child.lifetime.isCompleted)
            assertEquals(
                expected = 0,
                actual = child.configState.subscriptionCount.value,
            )

            val afterRemoval = saves
            child.configState.value = "removed"
            runCurrent()
            assertEquals(
                expected = afterRemoval,
                actual = saves,
            )

            home.configState.value = "updated"
            runCurrent()
            assertEquals(
                expected = afterRemoval + 1,
                actual = saves,
            )

            saver.cancelAndJoin()
            assertTrue(actual = home.lifetime.isActive)
            assertEquals(
                expected = 0,
                actual = home.configState.subscriptionCount.value,
            )
        } finally {
            saver.cancel()
            root.dispose()
        }
    }

    /** The saver follows a nested replacement, its config and its newly created descendants. */
    @Test
    fun replacementSavesNewNodeAndObservesItsSubtree() = runTest {
        val root = createRoot()
        val repo = NavigationConfigsRepo.InMemory<String>()
        try {
            root.start(scope = backgroundScope)
            root.enableSavingHierarchy(
                repo = repo,
                scope = backgroundScope,
            )
            val parent = assertNotNull(actual = root.push(config = "parent"))
            val (old, branch) = assertNotNull(actual = parent.createSubChain(config = "old"))
            runCurrent()

            val replacement = assertNotNull(
                actual = branch.replace(
                    node = old,
                    config = "new",
                ),
            ).second as MutableNode
            runCurrent()
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
            assertEquals(
                expected = 0,
                actual = (old as MutableNode).configState.subscriptionCount.value,
            )

            replacement.configState.value = "updated"
            runCurrent()
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
            val (leaf, child) = assertNotNull(actual = replacement.createSubChain(config = "leaf"))
            runCurrent()
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = leaf.state,
            )
            (leaf as MutableNode).configState.value = "updated leaf"
            runCurrent()
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )

            assertTrue(actual = child.dropItself())
            runCurrent()
            assertTrue(actual = replacement.subchains.isEmpty())
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
        } finally {
            root.dispose()
        }
    }

    /** Dropping a transient entry exposes the screens above it to the saver. */
    @Test
    fun removingTransientNodeSavesTheNewlyExposedStack() = runTest {
        val root = createRoot()
        val repo = NavigationConfigsRepo.InMemory<String>()
        try {
            root.initializeNavigation(
                configsRepo = repo,
                scope = backgroundScope,
            )
            root.push(config = "home")
            runCurrent()
            val homeOnly = assertNotNull(actual = repo.get())
            val transient = assertNotNull(actual = root.push(config = "transient"))
            runCurrent()
            val details = root.push(config = "details") as MutableNode
            runCurrent()
            assertEquals(
                expected = homeOnly,
                actual = repo.get(),
            )

            root.drop(node = transient)
            runCurrent()
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
            details.configState.value = "updated"
            runCurrent()
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
        } finally {
            root.dispose()
        }
    }

    /** Removal must stop saving before the pending destroy callback can fail. */
    @Test
    fun removalReleasesConfigBeforeFailedDestroy() = runTest {
        val root = createRoot()
        val repo = NavigationConfigsRepo.InMemory<String>()
        val destruction = CompletableDeferred<Unit>()
        try {
            root.start(scope = backgroundScope)
            root.enableSavingHierarchy(
                repo = repo,
                scope = backgroundScope,
            )
            root.push(config = "home")
            val outgoing = root.push(config = "outgoing") as MutableNode
            outgoing.destruction = destruction
            runCurrent()
            assertEquals(
                expected = 1,
                actual = outgoing.configState.subscriptionCount.value,
            )

            root.pop()
            runCurrent()
            assertTrue(actual = outgoing.lifetime.isActive)
            assertEquals(
                expected = 0,
                actual = outgoing.configState.subscriptionCount.value,
            )

            destruction.completeExceptionally(exception = IllegalStateException("destroy failed"))
            runCurrent()
            assertEquals(
                expected = 0,
                actual = outgoing.configState.subscriptionCount.value,
            )
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
        } finally {
            destruction.cancel()
            root.dispose()
        }
    }
}
