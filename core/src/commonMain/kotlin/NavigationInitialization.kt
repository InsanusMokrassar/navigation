package dev.inmo.navigation.core

import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import dev.inmo.navigation.core.repo.enableSavingHierarchy
import dev.inmo.navigation.core.repo.prepareHierarchy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Read-only access to the current run. Only the owner or the chain can end it. */
class NavigationInitialization<Base> internal constructor(
    private val lifetime: Job,
    private val initial: StateFlow<Pair<NavigationFallback<Base>, NavigationNode<out Base, Base>>?>,
) {
    /** Whether this run still owns the chain. */
    val isActive: Boolean
        get() = lifetime.isActive

    /** The original fallback and its live node, absent for restored hierarchies or ended runs. */
    val fallback: Pair<NavigationFallback<Base>, NavigationNode<out Base, Base>>?
        get() = initial.value?.takeIf {
            isActive && it.second.lifetime.isActive
        }

    /** Waits for navigation and saving to stop without granting cancellation rights. */
    suspend fun awaitCompletion() {
        lifetime.join()
    }
}

/**
 * Builds the entire starting graph before publishing it. The root is installed last, before
 * starting the command consumer, so an early push cannot be overtaken by a later restore.
 */
private fun <Base> NavigationChain<Base>.restoreInitialHierarchy(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    defaultStartChain: ConfigHolder.Chain<Base>?,
    defaultNode: NavigationFallback<Base>?,
    dropRedundantChainsOnRestore: Boolean,
): Boolean {
    val holder = configsRepo.get() ?: defaultStartChain
    val prepared = mutableMapOf<NavigationChain<Base>, MutableList<NavigationNode<out Base, Base>>>()
    var rejected = false
    val prepare: NavigationChain<Base>.(Base) -> NavigationNode<out Base, Base>? = { config ->
        val node = createNodeForPush(config = config)
        if (node == null) {
            rejected = true
        } else {
            prepared.getOrPut(key = this) {
                mutableListOf()
            }.add(node)
        }
        node
    }

    var published = false
    try {
        scope.coroutineContext.ensureActive()
        val initial = when {
            holder != null -> {
                holder.prepareHierarchy(
                    rootChain = this,
                    dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
                    push = prepare,
                )
                null
            }
            defaultNode != null -> prepare(this, defaultNode.config())?.let {
                defaultNode to it
            }
            else -> null
        }
        if (rejected) return false
        scope.coroutineContext.ensureActive()

        prepared[this]?.let { roots ->
            prepared.forEach { (chain, nodes) ->
                if (chain !== this) chain.installRestoredNodes(nodes = nodes)
            }
            if (initial != null) {
                fallback.value = initial
                initial.second.lifetime.invokeOnCompletion {
                    fallback.value = null
                }
            }
            installRestoredNodes(nodes = roots)
        }
        published = true
        return true
    } finally {
        if (!published) {
            prepared.values.forEach { nodes ->
                nodes.forEach { it.lifetime.cancel() }
            }
        }
    }
}

/** Starts one managed run, reusing an existing run only for the very same live owner. */
@OptIn(InternalNavigationApi::class)
private suspend fun <Base> NavigationChain<Base>.bindNavigation(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    defaultStartChain: ConfigHolder.Chain<Base>?,
    defaultNode: NavigationFallback<Base>?,
    dropRedundantChainsOnRestore: Boolean,
): NavigationOwnerBinding<Base>? {
    val owner = scope.coroutineContext[Job] ?: lifetime
    while (owner.isActive && lifetime.isActive) {
        currentCoroutineContext().ensureActive()
        val previous = binding.value
        if (previous != null) {
            if (previous.managed && previous.owner.isActive && previous.lifetime.isActive) {
                check(previous.owner === owner) {
                    "Navigation chain already has a live initialization owner"
                }
                return previous
            }
            previous.lifetime.cancel()
            previous.lifetime.join()
            binding.compareAndSet(
                expect = previous,
                update = null,
            )
            continue
        }

        val run = NavigationOwnerBinding<Base>(
            owner = owner,
            managed = true,
        )
        val installed = installBinding(
            expected = null,
            binding = run,
        )
        if (!installed) continue

        val navigationScope = CoroutineScope(context = scope.coroutineContext + run.lifetime)
        navigationScope.launch {
            try {
                navigationScope.coroutineContext.ensureActive()
                if (!initialized) {
                    initialized = restoreInitialHierarchy(
                        configsRepo = configsRepo,
                        scope = navigationScope,
                        defaultStartChain = defaultStartChain,
                        defaultNode = defaultNode,
                        dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
                    )
                }
                if (!initialized || !lifetime.isActive) {
                    run.ready.complete(value = null)
                    run.lifetime.cancel()
                    return@launch
                }

                navigationScope.coroutineContext.ensureActive()
                val ready = fallback.value?.first?.ready
                navigationScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    // Never persist an incomplete initial graph. A popped fallback also ends the wait.
                    if (ready != null && !ready.value) {
                        ready.combine(fallback) { complete, initial ->
                            complete || initial == null
                        }.first {
                            it
                        }
                    }
                    configsRepo.enableSavingHierarchy(
                        listeningChain = this@bindNavigation,
                        scope = navigationScope,
                    )
                }
                startWorker(scope = navigationScope)
                run.ready.complete(
                    value = NavigationInitialization(
                        lifetime = run.lifetime,
                        initial = fallback,
                    ),
                )
            } catch (failure: Throwable) {
                run.lifetime.cancel()
                if (owner.isActive && lifetime.isActive) {
                    run.ready.completeExceptionally(exception = failure)
                } else {
                    run.ready.complete(value = null)
                }
            }
        }
        return run
    }
    return null
}

/**
 * Restores a hierarchy once and starts navigation and saving under the owner's Job.
 * Concurrent hosts sharing the same chain and Job wait for the same initialization.
 * After cancellation a new owner resumes the existing hierarchy and pending commands.
 *
 * @param configsRepo Source for the initial hierarchy and destination for this owner's saves.
 * @param scope Owner of navigation work. With no Job, the chain owns the work.
 * @param defaultStartChain Hierarchy used when no saved hierarchy exists.
 * @param defaultNode Source of a node when neither saved nor default hierarchy exists.
 * @param dropRedundantChainsOnRestore Whether to drop redundant branches during restoration.
 * @return The current run, or null when the owner ended or a node could not be created.
 * @throws IllegalStateException if a different live Job already owns this chain.
 */
suspend fun <Base> NavigationChain<Base>.initializeNavigation(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    defaultStartChain: ConfigHolder.Chain<Base>? = null,
    defaultNode: NavigationFallback<Base>? = null,
    dropRedundantChainsOnRestore: Boolean = false,
): NavigationInitialization<Base>? {
    val run = bindNavigation(
        configsRepo = configsRepo,
        scope = scope,
        defaultStartChain = defaultStartChain,
        defaultNode = defaultNode,
        dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
    ) ?: return null
    return try {
        run.ready.await()?.takeIf { it.isActive }
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (run.owner.isActive && lifetime.isActive) throw failure
        null
    }
}

/** Cancelling this JS host job starts stopping the shared binding before another host can join it. */
@PublishedApi
internal fun <Base> NavigationChain<Base>.launchNavigation(
    configsRepo: NavigationConfigsRepo<Base>,
    scope: CoroutineScope,
    startChain: ConfigHolder.Chain<Base>,
    dropRedundantChainsOnRestore: Boolean,
): Job {
    val controller = SupervisorJob(parent = scope.coroutineContext[Job] ?: lifetime)
    // Join an existing session before handing its cancellation handle to the caller.
    return CoroutineScope(context = scope.coroutineContext + controller).launch(start = CoroutineStart.UNDISPATCHED) {
        val run = bindNavigation(
            configsRepo = configsRepo,
            scope = scope,
            defaultStartChain = startChain,
            defaultNode = null,
            dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
        ) ?: return@launch

        // A child Job receives cancellation immediately, even when this coroutine's
        // finally block must wait for the next dispatcher turn.
        val cancellation = Job(parent = coroutineContext[Job])
        cancellation.invokeOnCompletion {
            run.lifetime.cancel()
        }
        try {
            run.ready.await()
            run.lifetime.join()
            if (run.lifetime.isCancelled) cancel()
        } finally {
            cancellation.cancel()
        }
    }.also { job ->
        job.invokeOnCompletion {
            controller.cancel()
        }
    }
}
