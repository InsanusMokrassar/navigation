package dev.inmo.navigation.core

import dev.inmo.navigation.core.configs.NavigationNodeDefaultConfig
import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.storeHierarchy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.Json
import org.w3c.dom.Storage
import kotlin.js.unsafeCast
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StorageNavigationRecoveryTests {
    @Serializable
    private sealed interface TestConfig : NavigationNodeDefaultConfig {
        @Serializable
        @SerialName("current")
        data class Current(override val id: String) : TestConfig
    }

    /** Allows config changes to exercise the saver independently of the worker. */
    private class MutableNode(
        override val chain: NavigationChain<TestConfig>,
        config: TestConfig,
    ) : NavigationNode<TestConfig, TestConfig>() {
        override val configState = MutableStateFlow(config)
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ConfigHolder.serializer(TestConfig.serializer())

    private fun holder(id: String): ConfigHolder.Chain<TestConfig> = ConfigHolder.Chain(
        ConfigHolder.Node(TestConfig.Current(id), null, emptyList())
    )

    private fun memoryStorage(): Storage {
        val values = mutableMapOf<String, String>()
        // Storage is an external browser class. Supply its API without depending on a DOM in Node.js.
        val storage = js("({})")
        storage.getItem = { key: String -> values[key] }
        storage.setItem = { key: String, value: String -> values[key] = value }
        storage.removeItem = { key: String -> values.remove(key); Unit }
        storage.clear = { values.clear() }
        storage.key = { index: Int -> values.keys.elementAtOrNull(index) }
        return storage.unsafeCast<Storage>()
    }

    private fun assertNavigationStarts(savedValue: String?, expectedId: String) = runTest {
        val storage = memoryStorage()
        val key = "navigation-recovery-test"
        if (savedValue != null) storage.setItem(key, savedValue)
        val repo = StorageNavigationConfigsRepo(json, serializer, key, storage)
        val failures = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            StandardTestDispatcher(testScheduler) + SupervisorJob() +
                CoroutineExceptionHandler { _, error -> failures.add(error) }
        )
        val factory = NavigationNodeFactory<TestConfig> { chain, config ->
            NavigationNode.Empty(chain, config)
        }
        val root = NavigationChain(null, factory)

        try {
            initNavigation(
                startChain = holder("default"),
                configsRepo = repo,
                scope = scope,
                rootChain = root,
                nodesFactory = factory,
            )

            val resumedNode = withTimeoutOrNull(1_000) {
                val node = root.stackFlow.first { it.isNotEmpty() }.single()
                node.stateFlow.first { it == NavigationNodeState.RESUMED }
                node
            }
            assertNotNull(
                resumedNode,
                "Navigation must start with '$expectedId'; startup failures: ${failures.joinToString()}",
            )
            assertEquals(expectedId, resumedNode.config.id)
            assertTrue(failures.isEmpty(), "Startup must recover without an uncaught exception: $failures")
        } finally {
            scope.cancel()
            runCurrent()
            storage.clear()
        }
    }

    @Test
    fun missingSavedStateStartsDefaultNavigation() = assertNavigationStarts(null, "default")

    @Test
    fun validSavedStateRestoresSavedNavigation() = assertNavigationStarts(
        json.encodeToString(serializer, holder("saved")),
        "saved",
    )

    @Test
    fun malformedSavedStateFallsBackToDefaultNavigation() = assertNavigationStarts(
        "{broken-json",
        "default",
    )

    @Test
    fun removedConfigTypeFallsBackToDefaultNavigation() = assertNavigationStarts(
        """
            {
                "type": "Chain",
                "firstNodeConfig": {
                    "config": {"type": "retired", "id": "old-screen"},
                    "subnode": null,
                    "subchains": []
                }
            }
        """.trimIndent(),
        "default",
    )

    @Test
    fun invalidSavedStateCanBeReadAgainAndReplacedBySave() {
        val storage = memoryStorage()
        val key = "navigation-recovery-test"
        val invalidState = "{broken-json"
        storage.setItem(key, invalidState)
        val repo = StorageNavigationConfigsRepo(json, serializer, key, storage)

        repeat(2) { assertNull(repo.get()) }
        assertEquals(invalidState, storage.getItem(key))

        val saved = holder("saved")
        repo.save(saved)
        assertEquals(saved, repo.get())
    }

    @Test
    fun storageAccessFailuresPropagate() {
        for (failure in listOf(IllegalStateException("storage unavailable"), SerializationException("storage failure"))) {
            val storage = memoryStorage()
            storage.asDynamic().getItem = { _: String -> throw failure }
            val repo = StorageNavigationConfigsRepo(json, serializer, storage = storage)

            assertSame(failure, assertFails { repo.get() })
        }
    }

    @Test
    fun cancellationAndUnexpectedDecoderFailuresPropagate() {
        val storage = memoryStorage()
        val key = "navigation-recovery-test"
        storage.setItem(key, json.encodeToString(serializer, holder("saved")))
        for (failure in listOf(
            CancellationException("cancelled"),
            IllegalArgumentException("invalid serializer argument"),
            IllegalStateException("unexpected serializer state"),
        )) {
            val failingSerializer = object : KSerializer<ConfigHolder<TestConfig>> by serializer {
                override fun deserialize(decoder: Decoder): ConfigHolder<TestConfig> = throw failure
            }
            val repo = StorageNavigationConfigsRepo(json, failingSerializer, key, storage)

            assertSame(failure, assertFails { repo.get() })
        }
    }

    /** Retains unexpected repository and factory failures on the public JS initializer's job. */
    @Test
    fun navigationJobReportsUnexpectedStartupFailures() = runTest {
        for (failsReading in listOf(true, false)) {
            val failure = if (failsReading) {
                IllegalStateException("repository read failed")
            } else {
                IllegalArgumentException("node factory failed")
            }
            val owner = SupervisorJob()
            val reported = mutableListOf<Throwable>()
            val scope = CoroutineScope(
                context = owner + StandardTestDispatcher(testScheduler) +
                    CoroutineExceptionHandler { _, cause -> reported.add(cause) },
            )
            val repo = object : NavigationConfigsRepo<TestConfig> by NavigationConfigsRepo.InMemory<TestConfig>() {
                override fun get(): ConfigHolder<TestConfig>? {
                    if (failsReading) throw failure
                    return null
                }
            }
            val factory = NavigationNodeFactory<TestConfig> { _, _ -> throw failure }
            val root = NavigationChain(
                parentNode = null,
                nodeFactory = factory,
            )

            try {
                val job = initNavigation(
                    startChain = holder("default"),
                    configsRepo = repo,
                    scope = scope,
                    rootChain = root,
                    nodesFactory = factory,
                )
                var completionCause: Throwable? = null
                job.invokeOnCompletion { completionCause = it }
                runCurrent()

                assertTrue(job.isCancelled)
                assertSame(failure, completionCause)
                assertSame(failure, reported.single())
                assertTrue(owner.isActive)
                assertTrue(owner.children.none())
                assertTrue(root.stackFlow.value.isEmpty())
            } finally {
                root.dispose()
                owner.cancel()
                runCurrent()
            }
        }
    }

    /** Cancelling a returned job stops the shared worker and saver while keeping the owner active. */
    @Test
    fun cancellingNavigationJobStopsWorkerAndSaver() = runTest {
        val owner = SupervisorJob()
        val scope = CoroutineScope(context = owner + StandardTestDispatcher(testScheduler))
        var reads = 0
        var saves = 0
        val repo = object : NavigationConfigsRepo<TestConfig> {
            override fun get(): ConfigHolder<TestConfig>? {
                reads++
                return null
            }

            override fun save(holder: ConfigHolder<TestConfig>) {
                saves++
            }
        }
        val factory = NavigationNodeFactory<TestConfig> { chain, config ->
            MutableNode(
                chain = chain,
                config = config,
            )
        }
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )

        fun mount() = initNavigation(
            startChain = holder("default"),
            configsRepo = repo,
            scope = scope,
            rootChain = root,
            nodesFactory = factory,
        )

        try {
            val first = mount()
            val second = mount()
            runCurrent()

            assertEquals(1, reads)
            val node = root.stackFlow.value.single() as MutableNode
            assertEquals(NavigationNodeState.RESUMED, node.state)
            val beforeChange = saves
            node.configState.value = TestConfig.Current("before cancelling")
            runCurrent()
            assertEquals(beforeChange + 1, saves)

            first.cancel()
            runCurrent()
            assertTrue(first.isCompleted)
            assertTrue(second.isCancelled)
            assertTrue(owner.isActive)
            assertTrue(owner.children.none())
            assertTrue(actual = node.lifetime.isActive)

            val beforeCancelledChange = saves
            node.configState.value = TestConfig.Current("after cancelling")
            assertNotNull(root.push(TestConfig.Current("queued without a worker")))
            runCurrent()

            assertEquals(beforeCancelledChange, saves)
            assertSame(node, root.stackFlow.value.single())
        } finally {
            root.dispose()
            owner.cancel()
            runCurrent()
        }
    }

    /** Exposes whether the current DOM observer is still attached to the node. */
    private class ObservedNode(
        chain: NavigationChain<TestConfig>,
        config: TestConfig,
    ) : JsNavigationNode<TestConfig, TestConfig>(
        chain = chain,
        config = config,
    ) {
        /** True between registering the observer and disconnecting it. */
        val observing: Boolean
            get() = observer != null
    }

    /** A library-owned root must release its resumed node and DOM observer when the JS job ends. */
    @Test
    fun cancellingNavigationJobDisposesPrivateRootAndObserver() = runTest {
        val global = js("globalThis")
        val needsDom = js("typeof document === 'undefined'") as Boolean
        val originalObserver = global.MutationObserver
        var activeObservers = 0
        var observed: ObservedNode? = null
        val factory = NavigationNodeFactory<TestConfig> { chain, config ->
            ObservedNode(
                chain = chain,
                config = config,
            ).also {
                observed = it
            }
        }

        try {
            if (needsDom) {
                // Node.js has no DOM. In the browser, exercise the native observer.
                global.document = js("({getElementById: function () { return null; }})")
                val stub = js("(function () {})")
                stub.prototype.observe = {
                    activeObservers++
                }
                stub.prototype.disconnect = {
                    activeObservers--
                }
                global.MutationObserver = stub
            }
            val job = initNavigation(
                startChain = holder(id = "home"),
                configsRepo = NavigationConfigsRepo.InMemory(),
                scope = backgroundScope,
                nodesFactory = factory,
            )
            runCurrent()
            val node = assertNotNull(actual = observed)
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = node.state,
            )
            assertTrue(actual = node.observing)
            if (needsDom) {
                assertEquals(
                    expected = 1,
                    actual = activeObservers,
                )
            }

            job.cancel()
            runCurrent()
            assertTrue(actual = job.isCompleted)
            assertTrue(actual = node.lifetime.isCompleted)
            assertFalse(actual = node.observing)
            if (needsDom) {
                assertEquals(
                    expected = 0,
                    actual = activeObservers,
                )
            }
        } finally {
            observed?.chain?.dispose()
            runCurrent()
            if (needsDom) {
                global.MutationObserver = originalObserver
                js("delete globalThis.document")
            }
        }
    }

    /** A second JS attachment cancelled before the next dispatcher turn must stop the shared run. */
    @Test
    fun cancellingSecondHostBeforeDispatchStopsSharedNavigation() = runTest {
        val owner = SupervisorJob()
        val scope = CoroutineScope(context = owner + StandardTestDispatcher(scheduler = testScheduler))
        val repo = NavigationConfigsRepo.InMemory<TestConfig>()
        val factory = NavigationNodeFactory<TestConfig> { chain, config ->
            MutableNode(
                chain = chain,
                config = config,
            )
        }
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )
        fun mount() = initNavigation(
            startChain = holder(id = "default"),
            configsRepo = repo,
            scope = scope,
            rootChain = root,
            nodesFactory = factory,
        )
        try {
            val first = mount()
            runCurrent()
            val second = mount()
            second.cancel()
            runCurrent()
            val saved = repo.get()
            root.push(config = TestConfig.Current(id = "extra"))
            runCurrent()
            assertEquals(
                expected = saved,
                actual = repo.get(),
                message = "First active=${first.isActive}, second cancelled=${second.isCancelled}",
            )
            assertTrue(actual = first.isCancelled)
            assertTrue(actual = owner.children.none())
        } finally {
            root.dispose()
            owner.cancel()
            runCurrent()
        }
    }

    /** A remount in the same turn must wait for the cancelled run and resume the existing stack. */
    private fun assertImmediateRemount(changeOwner: Boolean) = runTest {
        val owner = SupervisorJob()
        val scope = CoroutineScope(context = owner + StandardTestDispatcher(scheduler = testScheduler))
        val repo = NavigationConfigsRepo.InMemory<TestConfig>()
        val factory = NavigationNodeFactory<TestConfig>(::MutableNode)
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )

        fun mount(hostScope: CoroutineScope) = initNavigation(
            startChain = holder(id = "home"),
            configsRepo = repo,
            scope = hostScope,
            rootChain = root,
            nodesFactory = factory,
        )

        try {
            val first = mount(hostScope = scope)
            runCurrent()
            val home = root.stackFlow.value.single()

            first.cancel()
            val second = mount(hostScope = if (changeOwner) backgroundScope else scope)
            val next = assertNotNull(actual = root.push(config = TestConfig.Current(id = "next")))
            runCurrent()

            assertTrue(actual = first.isCompleted)
            assertTrue(actual = owner.isActive)
            assertTrue(actual = second.isActive)
            assertEquals(
                expected = listOf(home, next),
                actual = root.stackFlow.value,
            )
            assertEquals(
                expected = NavigationNodeState.RESUMED,
                actual = next.state,
            )
            assertEquals(
                expected = root.storeHierarchy(),
                actual = repo.get(),
            )
        } finally {
            root.dispose()
            owner.cancel()
            runCurrent()
        }
    }

    /** Reusing the owner must start a fresh run even before the first host finishes cancelling. */
    @Test
    fun immediateRemountWithSameOwnerResumesNavigation() = assertImmediateRemount(changeOwner = false)

    /** A different owner can take over immediately after the old host's job is cancelled. */
    @Test
    fun immediateRemountWithNewOwnerResumesNavigation() = assertImmediateRemount(changeOwner = true)

    /** The first frame can replace a restored stack using two queued commands. */
    @Test
    fun clearThenPushBeforeFirstDispatchReplacesRestoredStack() = runTest {
        val repo = NavigationConfigsRepo.InMemory<TestConfig>(initial = holder(id = "old"))
        val factory = NavigationNodeFactory<TestConfig> { chain, config ->
            MutableNode(
                chain = chain,
                config = config,
            )
        }
        val root = NavigationChain(
            parentNode = null,
            nodeFactory = factory,
        )
        try {
            initNavigation(
                startChain = holder(id = "default"),
                configsRepo = repo,
                scope = backgroundScope,
                rootChain = root,
                nodesFactory = factory,
            )
            root.clear()
            val next = root.push(config = TestConfig.Current(id = "new"))
            runCurrent()
            assertEquals(
                expected = listOf(next),
                actual = root.stackFlow.value,
            )
            assertEquals(
                expected = holder(id = "new"),
                actual = repo.get(),
            )
        } finally {
            root.dispose()
            runCurrent()
        }
    }
}
