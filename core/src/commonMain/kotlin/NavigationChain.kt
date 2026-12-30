package dev.inmo.navigation.core

import dev.inmo.kslog.common.*
import dev.inmo.micro_utils.common.diff
import dev.inmo.micro_utils.common.withReplacedAt
import dev.inmo.micro_utils.coroutines.*
import dev.inmo.navigation.core.extensions.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class NavigationChain<Base>(
    val parentNode: NavigationNode<out Base, Base>?,
    internal val nodeFactory: NavigationNodeFactory<Base>,
    val id: NavigationChainId? = null
) {
    internal val lifetime: Job = SupervisorJob(parentNode?.lifetime)

    /** The sole owner of this chain's worker, installed before either startup path dispatches. */
    internal val binding = MutableStateFlow<NavigationOwnerBinding<Base>?>(value = null)

    /** Remains true across worker restarts once the initial hierarchy has been installed. */
    internal var initialized = false

    /** The original fallback provider and node, cleared when that node is destroyed. */
    internal val fallback = MutableStateFlow<Pair<NavigationFallback<Base>, NavigationNode<out Base, Base>>?>(value = null)

    private val log by lazy {
        TagLogger(toString())
    }
    private val nodesIds = mutableMapOf<NavigationNodeId, NavigationNode<out Base, Base>>()

    private val parentNodeState: NavigationNodeState
        get() = parentNode ?.state ?: NavigationNodeState.RESUMED

    private val _stackFlow = MutableRedeliverStateFlow<List<NavigationNode<out Base, Base>>>(emptyList())
    val stackFlow: StateFlow<List<NavigationNode<out Base, Base>>> = _stackFlow.asStateFlow()
    internal val stack
        get() = stackFlow.value

    /** Commands stay in this FIFO until a worker holds the mutation lock and can run them. */
    private val nodesChangesChannel = Channel<suspend () -> Unit>(capacity = Channel.UNLIMITED)

    /** Only the wakeup can be lost when a suspended receiver is cancelled. */
    private val changesAvailable = Channel<Unit>(capacity = Channel.CONFLATED)
    private val nodesChangesMutex = Mutex()
    private var isDestroyingSubtree = false

    /** Signals the worker after publishing a command. Returns false if the queue is closed. */
    private fun enqueueChange(change: suspend () -> Unit): Boolean {
        if (nodesChangesChannel.trySend(element = change).isFailure) return false
        changesAvailable.trySend(element = Unit)
        return true
    }

    private fun actualizeStackStates() {
        val parentState = parentNodeState.also {
            log.d {
                "Chain state (parent $parentNode) now is $it"
            }
        }
        enqueueChange {
            log.d { "Start actualization of stack $stack" }
            runCatchingLogging(logger = log) {
                stack.forEachIndexed { i, node ->
                    node.changeState(
                        minOf(
                            parentState,
                            if (i == stack.lastIndex) {
                                NavigationNodeState.RESUMED
                            } else {
                                NavigationNodeState.STARTED
                            }
                        )
                    )

                    log.d { "$node actual state now is ${node.state}" }
                }
            }.onFailure {
                log.e(it) { "Unable to actualize stack of $this" }
            }
        }
    }

    /** Releases the current binding and its fallback on permanent disposal. */
    private fun cancelBinding() {
        binding.value?.lifetime?.cancel()
        fallback.value = null
    }

    init {
        lifetime.invokeOnCompletion {
            cancelBinding()
            nodesChangesChannel.cancel()
            changesAvailable.cancel()
        }
    }

    /**
     * Permanently releases this hierarchy's resources and cancels its navigation workers, including
     * nodes whose pushes are still queued. This is idempotent and does not run UI lifecycle callbacks
     * or wait for animations. Use it when the owner is destroyed, after saving any required state.
     *
     * For a resumable stop, cancel the standalone [start] job or the initialization owner's
     * job. A disposed chain cannot restart.
     */
    fun dispose() {
        lifetime.cancel()
        cancelBinding()
    }

    private suspend fun destroySubtree() {
        nodesChangesMutex.withLock {
            // Run in the removing ancestor's scope, even if this chain has no
            // worker. Queued updates must not revive an explicitly removed subtree.
            isDestroyingSubtree = true
            stack.forEach { node ->
                node.changeState(minOf(node.state, NavigationNodeState.STARTED))
                node.subchains.forEach { it.destroySubtree() }
                node.changeState(NavigationNodeState.NEW)
                node.lifetime.cancel()
            }
        }
    }

    /** Creates a node before publishing its push to the chain worker. */
    internal fun createNodeForPush(config: Base): NavigationNode<out Base, Base>? {
        if (!lifetime.isActive) return null
        return nodeFactory.createNode(this, config) ?: let {
            log.d { "Unable to create node for $config" }
            null
        }
    }

    /** Publishes the prepared stack before the first worker can consume queued user commands. */
    internal fun installRestoredNodes(nodes: List<NavigationNode<out Base, Base>>) {
        nodes.forEach { node ->
            nodesIds[node.id] = node
        }
        _stackFlow.value += nodes
    }

    /** Publishes a node that has already been created for this chain. */
    private fun enqueuePush(newNode: NavigationNode<out Base, Base>) {
        enqueueChange {
            log.d { "Adding node $newNode with config ${newNode.config}" }
            nodesIds[newNode.id] = newNode
            _stackFlow.value += newNode
            log.d { "$newNode now in stack: $stack" }
        }
    }

    fun push(config: Base): NavigationNode<out Base, Base>? = createNodeForPush(config)?.also(::enqueuePush)

    fun pop(): NavigationNode<out Base, Base>? {
        return stack.lastOrNull() ?.apply {
            drop(id)
        }
    }

    fun drop(node: NavigationNode<*, Base>): NavigationNode<out Base, Base>? {
        if (!lifetime.isActive) return null
        val contains = stack.any { it === node }
        if (!contains) {
            return null
        }

        enqueueChange {
            removeNode(node)
            if (stack.isEmpty()) {
                detachFromParent()
            }
        }
        return node
    }

    private suspend fun removeNode(node: NavigationNode<*, Base>) {
        if (stack.none { it === node }) return
        node.changeState(minOf(node.state, NavigationNodeState.STARTED))
        // Removing the parent cancels its descendants' jobs. Await their
        // serialized teardown first, including suspending lifecycle callbacks.
        node.subchains.forEach { it.destroySubtree() }

        log.d { "Stack before removing of $node: ${stackFlow.value.joinToString("; ") { it.toString() }}" }
        _stackFlow.value = _stackFlow.value.filterNot { currentNode ->
            (currentNode === node).also {
                log.d { "$currentNode (${currentNode.id}) is equal to ${node}: $it" }
            }
        }
        log.d { "Stack after removing of $node: ${stackFlow.value.joinToString("; ") { it.toString() }}" }

        node.changeState(NavigationNodeState.NEW)
        node.lifetime.cancel()
        nodesIds.remove(node.id)
    }

    private fun detachFromParent() {
        // Detaching cancels this chain's scope, so finish destruction first.
        parentNode?._subchainsFlow?.let { subchains ->
            subchains.value = subchains.value.filterNot { it === this }
            dispose()
        }
    }

    fun drop(id: NavigationNodeId): NavigationNode<out Base, Base>? {
        return drop(nodesIds[id] ?: return null)
    }
    fun drop(id: String) = drop(NavigationNodeId(id))

    fun replace(
        node: NavigationNode<*, Base>,
        config: Base
    ): Pair<NavigationNode<out Base, Base>, NavigationNode<out Base, Base>>? {
        if (!lifetime.isActive) return null
        val i = stack.indexOfFirst { it === node }.takeIf { it > -1 } ?: return null

        val newNode = nodeFactory.createNode(this, config) ?: return null

        enqueueChange {
            val i = stack.indexOfFirst { it === node }.takeIf { it > -1 } ?: return@enqueueChange
            node.changeState(minOf(node.state, NavigationNodeState.STARTED))
            node.subchains.forEach { it.destroySubtree() }
            node.changeState(NavigationNodeState.NEW)
            node.lifetime.cancel()

            nodesIds.remove(node.id)
            _stackFlow.value = stack.withReplacedAt(i) { newNode }
            nodesIds[newNode.id] = newNode
        }

        return node to newNode
    }

    fun reversedReplace(
        node: NavigationNode<*, Base>,
        config: Base
    ): Pair<NavigationNode<out Base, Base>, NavigationNode<out Base, Base>>? {
        if (!lifetime.isActive) return null
        val i = stack.indexOfFirst { it === node }.takeIf { it > -1 } ?: return null
        val newNode = nodeFactory.createNode(this, config) ?: return null

        enqueueChange {
            val i = stack.indexOfFirst { it === node }.takeIf { it > -1 } ?: return@enqueueChange
            _stackFlow.value = stack.withReplacedAt(i) { newNode }
            nodesIds.remove(node.id)
            nodesIds[newNode.id] = newNode

            node.changeState(minOf(node.state, NavigationNodeState.STARTED))
            node.subchains.forEach { it.destroySubtree() }
            node.changeState(NavigationNodeState.NEW)
            node.lifetime.cancel()
        }

        return node to newNode
    }

    fun replace(
        id: NavigationNodeId,
        config: Base
    ): Pair<NavigationNode<out Base, Base>, NavigationNode<out Base, Base>>? {
        return replace(stack.firstOrNull { it.id == id } ?: return null, config)
    }

    fun replace(
        id: String,
        config: Base
    ) = replace(NavigationNodeId(id), config)

    /** Enqueues removal of all nodes present when this command runs. */
    fun clear() {
        enqueueClear(detachEmptyChain = false)
    }

    internal fun clearAndDetach(): Boolean = enqueueClear(detachEmptyChain = true)

    private fun enqueueClear(detachEmptyChain: Boolean): Boolean = enqueueChange {
        // Take the snapshot in the worker so earlier queued pushes are included.
        val nodes = stack.asReversed()
        nodes.forEach { removeNode(it) }
        if (nodes.isNotEmpty() || detachEmptyChain) {
            detachFromParent()
        }
    }

    /** Returns whether removal from the parent was accepted; teardown completes asynchronously. */
    fun dropItself(): Boolean {
        return parentNode ?.removeSubChain(this) == true
    }

    /** Takes a command only when it can start immediately. In-progress callbacks remain cancellable. */
    private suspend fun drainChanges() {
        while (true) {
            try {
                nodesChangesMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    val change = nodesChangesChannel.tryReceive().getOrNull() ?: return
                    if (!isDestroyingSubtree) change()
                }
            } catch (failure: Throwable) {
                // A callback may throw CancellationException without cancelling this worker.
                currentCoroutineContext().ensureActive()
                log.e(failure) {
                    "Unable to apply navigation chain update"
                }
            }
        }
    }

    /** Starts subscriptions and a single consumer in the admitted binding's own scope. */
    internal fun startWorker(scope: CoroutineScope) {
        log.d { "Starting chain" }

        parentNode ?.run {
            stateFlow.subscribeLoggingDropExceptions(scope = scope) {
                log.d { "Start update of state due to parent state update to $it" }
                actualizeStackStates()
            }
        }

        parentNode ?.subchainsFlow ?.dropWhile { this in it } ?.subscribeLoggingDropExceptions(scope = scope) {
            scope.cancel()
        }

        val nodeToJob = mutableMapOf<NavigationNodeId, Job>()
        val nodeToJobMutex = Mutex()

        onNodesStackDiffFlow(emptyList())
            .filter {
                !it.isEmpty()
            }
            .subscribeLoggingDropExceptions(scope = scope) {
                actualizeStackStates()
                nodeToJobMutex.withLock {
                    it.removed.forEach { (_, it) ->
                        nodeToJob.remove(it.id) ?.cancel()
                    }
                    it.replaced.forEach { (old, new) ->
                        nodeToJob.remove(new.value.id) ?.cancel()
                        nodeToJob[new.value.id] = new.value.start(scope = scope)
                        nodeToJob.remove(old.value.id) ?.cancel()
                    }
                    it.added.forEach { (_, it) ->
                        nodeToJob.remove(it.id) ?.cancel()
                        nodeToJob[it.id] = it.start(scope = scope)
                    }
                }
            }

        scope.launch {
            while (isActive) {
                // A previous owner may have consumed a wakeup just before being cancelled.
                drainChanges()
                changesAvailable.receive()
            }
        }.invokeOnCompletion {
            scope.cancel()
        }
    }

    /** Starts only if the slot still matches the completed run or empty slot we observed. */
    private fun tryStartStandalone(
        scope: CoroutineScope,
        previous: NavigationOwnerBinding<Base>?,
    ): Job? {
        val run = NavigationOwnerBinding<Base>(
            owner = scope.coroutineContext[Job] ?: lifetime,
            managed = false,
        )
        val installed = installBinding(
            expected = previous,
            binding = run,
        )
        if (!installed) return null

        startWorker(scope = CoroutineScope(context = scope.coroutineContext + run.lifetime))
        return run.lifetime
    }

    /**
     * Starts a standalone worker, replacing an earlier standalone run after it stops.
     * Cancelling the returned job stops that worker while keeping the hierarchy restartable.
     * When [initializeNavigation] owns this chain, the returned job only waits for that run.
     * Cancelling the observer leaves navigation and saving active.
     *
     * @throws IllegalStateException if this chain has been disposed.
     */
    fun start(scope: CoroutineScope): Job {
        check(lifetime.isActive) {
            "Cannot start a disposed navigation chain"
        }
        while (scope.isActive) {
            val previous = binding.value
            if (previous != null && !previous.lifetime.isCompleted) {
                if (previous.managed) {
                    return scope.launch {
                        previous.lifetime.join()
                    }
                }
                previous.lifetime.cancel()
                if (!previous.lifetime.isCompleted) {
                    // Leave the old run registered until all its subscriptions have stopped.
                    return scope.launch {
                        previous.lifetime.join()
                        if (lifetime.isActive) {
                            tryStartStandalone(
                                scope = this,
                                previous = null,
                            )
                        }
                    }
                }
            }

            return tryStartStandalone(
                scope = scope,
                previous = previous,
            ) ?: continue
        }
        return Job(parent = scope.coroutineContext[Job])
    }

    override fun toString(): String {
        return "NavigationChain(id=$id, stack=$stack)"
    }

    companion object {
        operator fun <Base> invoke(
            parentNode: NavigationNode<out Base, Base>?,
            nodeFactory: NavigationNodeFactory<Base>,
            scope: CoroutineScope,
            id: NavigationChainId? = null
        ) = NavigationChain(parentNode = parentNode, nodeFactory = nodeFactory, id = id).apply {
            start(scope)
        }
    }
}
