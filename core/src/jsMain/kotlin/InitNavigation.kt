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
): Job = initNavigation(
    startChain,
    configsRepo,
    scope,
    rootChain ?: NavigationChain<Base>(null, nodesFactory),
    dropRedundantChainsOnRestore,
    nodesFactory
)
