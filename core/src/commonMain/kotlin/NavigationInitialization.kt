package dev.inmo.navigation.core

import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.enableSavingHierarchy
import dev.inmo.navigation.core.repo.prepareHierarchy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The seeded hierarchy's pending default node, retained across owner changes until presented. */
internal class NavigationInitializationSeed<Base>(defaultNode: NavigationNode<out Base, Base>?) {
    val pendingDefaultNode = MutableStateFlow(defaultNode)
    val defaultNodeMutex = Mutex()
}

/** A running initialization's worker and persistence scope. */
class NavigationInitialization<Base> internal constructor(
    /** Completes when the owner's work for the chain has ended. */
    val lifetime: Job,
    private val seed: NavigationInitializationSeed<Base>,
) {
    /**
     * Presents the fallback node once for this hierarchy. Call [present]'s commit callback when the
     * initial content has been applied. A caller that leaves before committing releases its turn.
     */
    suspend fun presentPendingDefaultNode(
        present: suspend (node: NavigationNode<out Base, Base>, commit: () -> Unit) -> Unit,
    ) {
        seed.defaultNodeMutex.withLock {
            val defaultNode = seed.pendingDefaultNode.value ?: return
            present(defaultNode) {
                seed.pendingDefaultNode.compareAndSet(defaultNode, null)
            }
        }
    }
}

/** A live owner's binding and the result awaited by concurrent mounts. */
internal class NavigationOwnerBinding<Base>(val owner: Job) {
    val lifetime = SupervisorJob(owner)
    val ready = CompletableDeferred<NavigationInitialization<Base>?>()
}

/** Tracks the current owner independently of a hierarchy already seeded on this chain. */
internal class NavigationInitializationSlot<Base> {
    val binding = MutableStateFlow<NavigationOwnerBinding<Base>?>(null)
    val seed = MutableStateFlow<NavigationInitializationSeed<Base>?>(null)

    /** Drops initialization state when the chain is permanently disposed. */
    fun cancel() {
        binding.value?.lifetime?.cancel()
        seed.value = null
    }
}

/** Builds a complete saved graph before admitting its pushes to any chain worker. */
private fun <Base> NavigationChain<Base>.prepareNavigationSeed(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    defaultStartChain: ConfigHolder.Chain<Base>?,
    defaultNodeConfig: (() -> Base)?,
    dropRedundantChainsOnRestore: Boolean,
): NavigationInitializationSeed<Base>? {
    val holder = configsRepo.get() ?: defaultStartChain
    val pushes = mutableListOf<Pair<NavigationChain<Base>, NavigationNode<out Base, Base>>>()
    val preparePush: NavigationChain<Base>.(Base) -> NavigationNode<out Base, Base>? = { config ->
        createNodeForPush(config)?.also {
            pushes.add(this to it)
        }
    }
    val defaultNode = try {
        scope.coroutineContext.ensureActive()
        val node = if (holder == null) {
            defaultNodeConfig?.let { preparePush(this, it()) }
        } else {
            if (!holder.prepareHierarchy(this, dropRedundantChainsOnRestore, preparePush)) return null
            null
        }
        scope.coroutineContext.ensureActive()
        node
    } catch (failure: Throwable) {
        pushes.forEach { (_, node) -> node.lifetime.cancel() }
        throw failure
    }

    pushes.forEach { (chain, node) -> chain.enqueuePush(node) }
    return NavigationInitializationSeed(defaultNode)
}

/** Starts the first live binding or reuses the one with the same exact owner Job. */
private suspend fun <Base> NavigationChain<Base>.bindNavigation(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    defaultStartChain: ConfigHolder.Chain<Base>?,
    defaultNodeConfig: (() -> Base)?,
    dropRedundantChainsOnRestore: Boolean,
): NavigationOwnerBinding<Base>? {
    val owner = scope.coroutineContext[Job] ?: lifetime
    while (owner.isActive && lifetime.isActive) {
        currentCoroutineContext().ensureActive()
        val previous = initialization.binding.value
        if (previous != null) {
            if (previous.owner.isActive && previous.lifetime.isActive) {
                check(previous.owner === owner) { "Navigation chain already has a live initialization owner" }
                return previous
            }
            previous.lifetime.join()
            initialization.binding.compareAndSet(previous, null)
            continue
        }

        val binding = NavigationOwnerBinding<Base>(owner)
        if (!initialization.binding.compareAndSet(null, binding)) {
            binding.lifetime.cancel()
            continue
        }

        val chainDisposal = lifetime.invokeOnCompletion { binding.lifetime.cancel() }
        binding.lifetime.invokeOnCompletion {
            chainDisposal.dispose()
            initialization.binding.compareAndSet(binding, null)
            binding.ready.complete(null)
        }
        val navigationScope = CoroutineScope(scope.coroutineContext + binding.lifetime)
        navigationScope.launch {
            try {
                navigationScope.coroutineContext.ensureActive()

                val seed = initialization.seed.value ?: prepareNavigationSeed(
                    configsRepo = configsRepo,
                    scope = navigationScope,
                    defaultStartChain = defaultStartChain,
                    defaultNodeConfig = defaultNodeConfig,
                    dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
                )?.also { initialization.seed.value = it }
                if (seed == null || !lifetime.isActive) {
                    initialization.seed.compareAndSet(seed, null)
                    binding.ready.complete(null)
                    binding.lifetime.cancel()
                    return@launch
                }

                navigationScope.coroutineContext.ensureActive()
                configsRepo.enableSavingHierarchy(this@bindNavigation, navigationScope)
                start(navigationScope)
                binding.ready.complete(NavigationInitialization(binding.lifetime, seed))
            } catch (failure: Throwable) {
                binding.lifetime.cancel()
                if (owner.isActive && lifetime.isActive) {
                    binding.ready.completeExceptionally(failure)
                } else {
                    binding.ready.complete(null)
                }
            }
        }
        return binding
    }
    return null
}

/**
 * Initializes a chain for the [scope]'s Job and waits for its worker and saver to be started.
 * Calls with the same live chain and Job reuse the first initialization. Cancelling the owner
 * ends the binding. The next owner resumes the same hierarchy with a new worker and saver.
 *
 * @param configsRepo Source for the initial hierarchy and destination for saves for this owner.
 * @param scope Scope whose Job owns navigation work. For a scope without a Job, the chain owns the work.
 * @param defaultStartChain Hierarchy used when the repository has no saved state.
 * @param defaultNodeConfig Fallback config used when there is neither a saved nor a default chain.
 * @param dropRedundantChainsOnRestore Whether to drop redundant branches during restoration.
 * @return The live binding, or null when the chain or owner has ended or restoration yields no root.
 * @throws IllegalStateException if a different live Job already owns this chain.
 */
suspend fun <Base> NavigationChain<Base>.initializeNavigation(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    defaultStartChain: ConfigHolder.Chain<Base>? = null,
    defaultNodeConfig: (() -> Base)? = null,
    dropRedundantChainsOnRestore: Boolean = false,
): NavigationInitialization<Base>? {
    val binding = bindNavigation(
        configsRepo = configsRepo,
        scope = scope,
        defaultStartChain = defaultStartChain,
        defaultNodeConfig = defaultNodeConfig,
        dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
    ) ?: return null
    return try {
        binding.ready.await()
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (binding.owner.isActive && lifetime.isActive) throw failure
        null
    }
}

/** Returns a JS host job whose cancellation stops the shared navigation binding. */
@PublishedApi
internal fun <Base> NavigationChain<Base>.launchNavigation(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    startChain: ConfigHolder.Chain<Base>,
    dropRedundantChainsOnRestore: Boolean,
): Job {
    val controller = SupervisorJob(scope.coroutineContext[Job] ?: lifetime)
    return CoroutineScope(scope.coroutineContext + controller).launch {
        val binding = bindNavigation(
            configsRepo = configsRepo,
            scope = scope,
            defaultStartChain = startChain,
            defaultNodeConfig = null,
            dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
        ) ?: return@launch
        try {
            binding.ready.await()
            binding.lifetime.join()
            if (binding.lifetime.isCancelled) cancel()
        } finally {
            binding.lifetime.cancel()
        }
    }.also { job ->
        job.invokeOnCompletion { controller.cancel() }
    }
}
