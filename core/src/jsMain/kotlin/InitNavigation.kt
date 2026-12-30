package dev.inmo.navigation.core

import dev.inmo.navigation.core.configs.NavigationNodeDefaultConfig
import dev.inmo.navigation.core.repo.ConfigHolder
import dev.inmo.navigation.core.repo.NavigationConfigsRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/** Initializes the supplied root. The returned job owns both its worker and its saver. */
@OptIn(InternalSerializationApi::class)
@Suppress("UNUSED_PARAMETER")
inline fun <reified Base : NavigationNodeDefaultConfig> initNavigation(
    startChain: ConfigHolder.Chain<Base>,
    configsRepo: NavigationConfigsRepo<Base> = StorageNavigationConfigsRepo(
        Json { ignoreUnknownKeys = true },
        ConfigHolder.serializer(Base::class.serializer())
    ),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob()),
    rootChain: NavigationChain<Base>,
    dropRedundantChainsOnRestore: Boolean = false,
    nodesFactory: NavigationNodeFactory<Base>
): Job = rootChain.launchNavigation(
    configsRepo = configsRepo,
    scope = scope,
    startChain = startChain,
    dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
)

/**
 * Starts navigation on [rootChain] or creates a root owned by the returned job.
 * Completing the job disposes only a root created here. A supplied root can be restarted.
 */
@OptIn(InternalSerializationApi::class)
inline fun <reified Base : NavigationNodeDefaultConfig> initNavigation(
    startChain: ConfigHolder.Chain<Base>,
    configsRepo: NavigationConfigsRepo<Base> = StorageNavigationConfigsRepo(
        Json { ignoreUnknownKeys = true },
        ConfigHolder.serializer(Base::class.serializer())
    ),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob()),
    rootChain: NavigationChain<Base>? = null,
    dropRedundantChainsOnRestore: Boolean = false,
    nodesFactory: NavigationNodeFactory<Base>
): Job {
    val root = rootChain ?: NavigationChain(
        parentNode = null,
        nodeFactory = nodesFactory,
    )
    val job = initNavigation(
        startChain = startChain,
        configsRepo = configsRepo,
        scope = scope,
        rootChain = root,
        dropRedundantChainsOnRestore = dropRedundantChainsOnRestore,
        nodesFactory = nodesFactory,
    )
    if (rootChain == null) {
        job.invokeOnCompletion {
            root.dispose()
        }
    }

    return job
}
