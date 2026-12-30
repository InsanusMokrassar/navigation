package dev.inmo.navigation.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * Owns the subscriptions and queue consumer for one run of a chain.
 *
 * @property owner Job supplied by the caller, or the lifetime of the chain.
 * @property managed Whether initialization also owns hierarchy loading and saving.
 */
internal class NavigationOwnerBinding<Base>(
    val owner: Job,
    val managed: Boolean,
) {
    /** Ends all work for this run without cancelling its owner. */
    val lifetime = SupervisorJob(parent = owner)

    /** Shares the result of an in-flight initialization with concurrent hosts. */
    val ready = CompletableDeferred<NavigationInitialization<Base>?>()
}

/**
 * Reserves a chain before starting any work and releases it after all children stop.
 * [retainOnConflict] lets a pending standalone request retry with its original cancellable job.
 */
internal fun <Base> NavigationChain<Base>.installBinding(
    expected: NavigationOwnerBinding<Base>?,
    binding: NavigationOwnerBinding<Base>,
    retainOnConflict: Boolean = false,
): Boolean {
    val installed = this.binding.compareAndSet(
        expect = expected,
        update = binding,
    )
    if (!installed) {
        if (!retainOnConflict) binding.lifetime.cancel()
        return false
    }

    binding.lifetime.invokeOnCompletion {
        this.binding.compareAndSet(
            expect = binding,
            update = null,
        )
        binding.ready.complete(value = null)
    }
    // Disposal can race the reservation after checking the chain in the caller.
    if (!lifetime.isActive) {
        binding.lifetime.cancel()
    }
    return true
}
