package dev.inmo.navigation.core

import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.enableSavingHierarchy
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    ) : NavigationNode<String, String>() {
        /** Allows changes after removal to detect stale repository writes. */
        override val configState = MutableStateFlow(value = config)
    }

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
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = NavigationNodeFactory<String> { chain, config ->
                MutableNode(
                    chain = chain,
                    config = config,
                )
            },
        )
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
        } finally {
            saver.cancel()
            root.dispose()
        }
    }
}
