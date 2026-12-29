# Navigation Changelog

## 0.12.0

* `Versions`:
  * `MicroUtils`: `0.33.1` -> `0.34.0`

## 0.11.1

* `Versions`:
  * `KSLog`: `2.1.0` -> `3.0.0`
  * `Kotlin`: `2.4.21` -> `2.5.0`
  * `Serialization`: `1.11.0` -> `1.13.0`
  * `Dokka`: `2.2.0` -> `2.3.0`
  * `Versions Plugin`: `0.65.0` -> `0.67.0`
  * `Android Gradle Plugin`: `9.1.1` -> `9.4.1`
  * `Compose`: `1.12.1` -> `1.12.2`
  * `MicroUtils`: `0.32.0` -> `0.33.1`

## 0.11.0

* `Core`:
  * Fix `clear`, `removeSubChain` and `dropItself` to finish queued teardown before detaching chains, including last-child removal
  * Destroy descendants before completing `drop`, `replace` and `reversedReplace`, including suspended lifecycle callbacks
  * Log navigation command failures without stopping command processing and preserve coroutine cancellation
  * Reject recursive `changeState` calls for the same node with an informative error while serializing concurrent transitions
  * Add `NavigationChain.dispose()` for final resource cleanup and keep cancellation of the `start` job resumable
  * Cancel `NavigationNode.lifetime` on node or host final disposal
* `Compose`:
  * Retain outgoing compositions until pause callbacks finish for `push`, `reversedReplace` and nested pauses
* `Android`:
  * Add `AppCompatActivity.prepareNavigationRestore`, required before `super.onCreate` in plain activity hosts, while preserving unrelated restored fragments
  * Fail with an informative error when unbound `NodeFragment.node` or `NodeFragment.config` getters are accessed
  * Launch navigation startup in the activity `lifecycleScope` and reject destroyed hosts
* `MVVM`:
  * Prepare fragment restoration automatically in `NavigationMVVMSingleActivity`
  * Cancel `ViewModel` scopes on node or host final disposal, including queued and unattached models
* `JS` realizations:
  * Treat decoder `SerializationException` as missing saved state and use default initialization
  * Preserve storage errors, unexpected failures and cancellation, and replace invalid stored state on the next save
* `Tests`:
  * Add bounded regression tests for chain clearing, lifecycle callback failures, reentrant state changes and subtree destruction
  * Cover Compose pause animation disposal and JS saved-state recovery
  * Cover Android fragment restoration, delayed startup after host destruction and ViewModel scope cleanup

## 0.10.0

* `Core`:
  * Add `dropAndAwaitAbsence` and `dropAndAwaitDestroy` extensions with node, `NavigationNodeId` and `String` overloads to await stack removal or node destruction
  * Fix `NavigationChain.drop` to update the current stack when queued removals run and ignore nodes absent from the chain
* `Android`:
  * Add `onNavigation*` and suspending `onBeforeNavigation*` callbacks to `NodeFragment`
  * Fix nested fragment lifecycle stalls by reordering transactions, waiting for descendant effects and suppressing redundant child animations
  * Fix removal animation completion in `NavigationFragmentContainerView`
  * Fix `NavigationMVVMSingleActivity` recreation when restored fragments access unbound navigation nodes
* `MVVM`:
  * Forward navigation lifecycle callbacks to `ViewModel` through `ComposeView` and `ViewFragment`, including suspending `onBefore*` hooks
* `Sample`:
  * Restore the `NavigationMVVMSingleActivity` sample based on `ViewFragment`
  * Add a launcher screen for choosing between the Compose and fragment samples
* `Tests`:
  * Add Android instrumentation coverage for nested navigation, interrupted effects, activity recreation and awaited node removal
  * Run every Android navigation test with animations enabled and disabled

## 0.9.0

* `Versions`:
  * `Kotlin`: `2.4.10` -> `2.4.21`
  * `Compose`: `1.12.0` -> `1.12.1`
  * `Gradle`: `9.7.1` -> `9.7.0` (align with the officially supported Kotlin Gradle Plugin range)
  * `MicroUtils`: `0.31.0` -> `0.32.0`
  * `KSLog`: `2.0.0` -> `2.1.0`
  * `Android Core KTX`: `1.19.0` -> `1.19.1`
  * `Versions Plugin`: `0.61.0` -> `0.65.0`
  * `NMCP`: `1.6.1` -> `1.6.2`
* `Build`:
  * Regenerate Gradle wrapper scripts and JAR for `9.7.0` with the official distribution checksum
  * Refresh the generated JS Yarn lockfile after the Kotlin toolchain update

## 0.8.0

* `Versions`:
  * `Kotlin`: `2.3.21` -> `2.4.10`
  * `Android Gradle Plugin`: `8.13.+` -> `9.3.2`
  * `Android Compile SDK`: `36` -> `37`
  * `Android Build Tools`: `36.0.0` -> `37.0.0`
  * `Android AppCompat`: `1.7.1` -> `1.8.0`
  * `Gradle`: `8.14.2` -> `9.7.1`
* `Android`:
  * Migrate onto new Android DSL and built-in Kotlin

## 0.7.7

* `Versions`:
  * `Kotlin`: `2.3.20` -> `2.3.21`
  * `Coroutines`: `1.10.2` -> `1.11.0`
  * `MicroUtils`: `0.29.2` -> `0.30.1`
  * `KSLog`: `1.6.1` -> `1.7.0`
  * `Koin`: `4.2.1` -> `4.2.2`
  * `Compose`: `1.10.1` -> `1.11.1`
  * `Android Gradle Plugin`: `8.12.+` -> `8.13.+`
  * `Android Core KTX`: `1.17.0` -> `1.19.0`
  * `Android Material`: `1.13.0` -> `1.14.0`
  * `Android Compose Activity`: `1.12.4` -> `1.13.0`
  * `Versions Plugin`: `0.53.0` -> `0.61.0`
  * `NMCP`: `1.4.4` -> `1.6.1`

## 0.7.5

* `Core`:
  * Rework states in `NavigationNode` - now they are based on `StateFlow`
  * Force `NavigationChain` to actualize states in synchronized manner with other places of stack schanges
* `Compose`:
  * Fix of bug when root chain do not draw its stack in case of default drawing requirement

## 0.7.4

* `Versions`:
  * `Kotlin`: `2.3.10` -> `2.3.20`
  * `Serialization`: `1.10.0` -> `1.11.0`
  * `MicroUtils`: `0.29.0` -> `0.29.2`
  * `KSLog`: `1.6.0` -> `1.6.1`
  * `Koin`: `4.1.1` -> `4.2.1`
  * `Dokka`: `2.1.0` -> `2.2.0`

## 0.7.3

* `Compose`:
  * Add tracking of injected chains and nodes to fix double rendering issue
  * Refactor composition local providers organization
* `Core`:
  * Add `toString()` methods to `NavigationChain` and `NavigationNode` for better debugging

## 0.7.2

* `JS` realizations:
  * Fix usages of `MutationObserverInit` (see [KT-84029](https://youtrack.jetbrains.com/issue/KT-84029/))

## 0.7.1

* `Versions`:
  * `Kotlin`: `2.3.0` -> `2.3.10`
  * `MicroUtils`: `0.28.0` -> `0.29.0`
  * `Compose`: `1.10.0` -> `1.10.1`
  * `Android Gradle Plugin`: `8.10.+` -> `8.12.+`
  * `Android Compose Activity`: `1.11.0` -> `1.12.4`
  * `NMCP`: `1.2.0` -> `1.4.4`

## 0.7.0

* `Versions`:
  * `Kotlin`: `2.2.20` -> `2.3.0`
  * `Serialization`: `1.9.0` -> `1.10.0`
  * `KSLog`: `1.5.1` -> `1.6.0`
  * `Compose`: `1.8.2` -> `1.10.0`
  * `Compose Material3`: `1.8.2` -> `1.9.0`
  * `MicroUtils`: `0.26.6` -> `0.28.0`

## 0.6.6

* `Versions`:
  * `MicroUtils`: `0.26.5` -> `0.26.6`
  * `Dokka`: `2.0.0` -> `2.1.0`
  * `Android Material`: `1.12.0` -> `1.13.0`
  * `Android Compose Activity`: `1.10.1` -> `1.11.0`
  * `JUnit`: `4.12` -> `4.13.2`
  * `Versions Plugin`: `0.51.0` -> `0.53.0`

## 0.6.5

* `Versions`:
  * `Kotlin`: `2.2.10` -> `2.2.20`
  * `MicroUtils`: `0.26.3` -> `0.26.5`
  * `KSLog`: `1.5.0` -> `1.5.1`
  * `Koin`: `4.1.0` -> `4.1.1`

## 0.6.4

* `Versions`:
  * `Kotlin`: `2.1.20` -> `2.2.10`
  * `Serialization`: `1.8.1` -> `1.9.0`
  * `MicroUtils`: `0.25.7` -> `0.26.3`
  * `KSLog`: `1.4.2` -> `1.5.0`
  * `Koin`: `4.0.4` -> `4.1.0`
  * `Compose`: `1.8.0` -> `1.8.2`
  * `Android Core KTX`: `1.16.0` -> `1.17.0`
  * `Android Compile SDK`: `35` -> `36`
* `Core`:
  * Replace `SpecialMutableStateFlow` with `MutableRedeliverStateFlow` for internal flows
* `Compose`:
  * Use `MutableRedeliverStateFlow` for drawer and before-pause state handling in `ComposeNode`
* `Android`:
  * Use `MutableRedeliverStateFlow` for before-pause state in `AndroidFragmentNode`
* `Sample`:
  * Migrate to `MutableRedeliverStateFlow`

## 0.6.3

* `Versions`:
  * `Serialization`: `1.8.0` -> `1.8.1`
  * `MicroUtils`: `0.25.3` -> `0.25.7`
  * `Android AppCompat`: `1.7.0` -> `1.7.1`

## 0.6.2

* `Compose`:
  * Add opportunity to pass `id: NavigationChainId` in subchains creation

## 0.6.1

* `Versions`:
  * `Kotlin`: `2.1.10` -> `2.1.20`
  * `MicroUtils`: `0.24.5` -> `0.25.3`
  * `Koin`: `4.0.2` -> `4.0.3`

## 0.6.0

* `Versions`:
  * `Kotlin`: `2.0.20` -> `2.1.10`
  * `Coroutines`: `1.9.0` -> `1.10.1`
  * `Serialization`: `1.7.3` -> `1.8.0`
  * `MicroUtils`: `0.22.4` -> `0.24.5`
  * `KSLog`: `1.3.6` -> `1.4.1`
  * `Koin`: `4.0.0` -> `4.0.2`
  * `Compose`: `1.7.0-beta02` -> `1.7.3`
  * `Android Core KTX`: `1.13.1` -> `1.15.0`
  * `Android Compose Activity`: `1.9.2` -> `1.10.0`
* `Core`:
  * `NodeFragment` node and config now setting up with synchronization

## 0.5.7

**THIS UPDATE CONTAINS BREAKING CHANGES RELATED TO `NavigationNodeFactory` things**

* `Code`:
  * Replace `NavigationNodeFactory.Companion.Typed` factory into `NavigationNodeFactory.Typed`
  * Change order of `NavigationNodeFactory.Typed` type args
  * Add default aggregator for `NavigationNodeFactory`
  * Add extension `changesInSubtreeFlow` for either chains and nodes

## 0.5.6

* `Versions`:
  * `MicroUtils`: `0.22.3` -> `0.22.4`
* `Core`:
  * Add default config for `Empty` node (just empty config object)
  * Add default factory for `Empty` node, based on default config
  * Add `NavigationNodeFactory.Typed` default node factory with inline factory fun
* `Compose`:
  * Add opportunity to setup initial chains and nodes in `initNavigation`
  * A lot of fixes in Compose Navigation Extensions

## 0.5.5

* `Compose`:
  * Fixes in handling of non-`ComposeView`
* `Sample`:
  * Add opportunity to see 

## 0.5.4

* `Versions`:
  * `Coroutines`: `1.8.1` -> `1.9.0`
  * `Serialization`: `1.7.2` -> `1.7.3`
  * `MicroUtils`: `0.22.2` -> `0.22.3`
  * `Koin`: `3.5.6` -> `4.0.0`
  * `Compose`: `1.7.0-alpha03` -> `1.7.0-beta02`
  * `androidx.compose.material3:material3` has been replaced with `org.jetbrains.compose.material3:material3`

## 0.5.3

* `Versions`:
  * `Kotlin`: `1.9.23` -> `2.0.20`
  * `Serialization`: `1.6.3` -> `1.7.2`
  * `KSLog`: `1.3.4` -> `1.3.6`
  * `Compose`: `1.6.2` -> `1.7.0-alpha03`
  * `MicroUtils`: `0.21.0` -> `0.22.2`
  * `Android Compile SDK`: `34` -> `35`

## 0.5.2

* Add support for native targets

## 0.5.1

* `Versions`:
  * `MicroUtils`: `0.20.53` -> `0.21.0`

## 0.5.0

* `Versions`:
  * `Coroutines`: `1.8.0` -> `1.8.1`
  * `MicroUtils`: `0.20.43` -> `0.20.53`
  * `KSLog`: `1.3.3` -> `1.3.4`
  * `Koin`: `3.5.4` -> `3.5.6`
* `Core`:
  * Drop redundant `inline`s from extensions like `findInSubTree` to avoid efficiency degrading
* `Compose`:
  * Module has been created to provide support of `Compose`-oriented navigation
* `Sample`:
  * Sample has been fully rewritten to work with `Compose`-oriented way

## 0.4.1

* `Versions`:
  * `Kotlin`: `1.9.22` -> `1.9.23`
  * `MicroUtils`: `0.20.38` -> `0.20.43`
  * `KSLog`: `1.3.2` -> `1.3.3`
  * `UUID`: `0.8.2` -> `0.8.4`
  * `Koin`: `3.5.3` -> `3.5.4`

## 0.4.0

* `Versions`:
  * `Coroutines`: `1.7.3` -> `1.8.0`
  * `Serialization`: `1.6.2` -> `1.6.3`
  * `MicroUtils`: `0.20.31` -> `0.20.38`
* `Core`:
  * `Android`:
    * Add opportunity to configure `FragmentTransaction`

## 0.3.9

* `Versions`:
  * `Kotlin`: `1.9.21` -> `1.9.22`
  * `MicroUtils`: `0.20.22` -> `0.20.31`
  * `KSLog`: `1.3.1` -> `1.3.2`
* `Core`:
  * Rename `CookiesNavigationConfigsRepo` to `StorageNavigationConfigsRepo`
  * Add opportunity to set the `Storage` in `StorageNavigationConfigsRepo`
  * New configs repo `UrlParametersNavigationConfigsRepo`

## 0.3.8

* `Core`:
  * Fixes in saving of hierarchy: now changes in configs taking in care

## 0.3.7

* `Core`:
  * All callbacks in `onChangesInSubTree`/`onChangesInSubChains`/`onChangesInSubNodes` suspendable

## 0.3.6

* `Versions`:
  * `Serialization`: `1.6.1` -> `1.6.2`
  * `MicroUtils`: `0.20.15` -> `0.20.22`
* `Core`:
  * Add opportunity to use `onChangesInSubTree`/`onChangesInSubChains`/`onChangesInSubNodes`
  * Rewrite saving algorithm basing 

## 0.3.5

* `Core`:
  * A lot of different urgent fixes in `Chain`/`Node` flow extensions
    * Also added `fun`ctional variants of flow getter which allow to setup initial value of result
    flow

## 0.3.4

* `Core`:
  * `Common`:
    * Fixes in hierarchy saver/loader
    * All `restoreHierarchy` extensions now not suspendable
  * `JS`:
    * Experimentally added `OneParameterUrlNavigationConfigsRepo`

## 0.3.3

* `MVVM`:
  * New `ViewFragment#onSetNode` hook

## 0.3.2

* `Versions`:
  * `Kotlin`: `1.9.20` -> `1.9.21`
  * `Serialization`: `1.6.0` -> `1.6.1`
  * `MicroUtils`: `0.20.12` -> `0.20.15`
  * `KSLog`: `1.2.4` -> `1.3.1`
  * `UUID`: `0.8.1` -> `0.8.2`
  * `Compose`: `1.5.10` -> `1.5.11`

## 0.3.1

**This update contains upgrade up to gradle 8+. Be careful during to use of this library**

**This update have set up `compatibility` and `target` JDK versions to 17**

* `Versions`:
  * `Kotlin`: `1.9.0` -> `1.9.20`
  * `MicroUtils`: `0.20.0` -> `0.20.11`
  * `KSLog`: `1.2.0` -> `1.2.3`
  * `Koin`: `3.4.3` -> `3.5.0`
  * `Compose`: `1.5.1` -> `1.5.10`

## 0.3.0

* `Versions`:
    * `Kotlin`: `1.8.22` -> `1.9.0`
    * `MicroUtils`: `0.19.8` -> `0.20.0`
    * `KSLog`: `1.1.1` -> `1.2.0`
    * `UUID`: `0.7.1` -> `0.8.0`
    * `Koin`: `3.4.2` -> `3.4.3`

## 0.2.5

* `Versions`:
  * `Kotlin`: `1.8.22`
  * `Coroutines`: `1.7.3`
  * `MicroUtils`: `0.19.8`
  * `Compose`: `1.4.3`

## 0.2.4

* Fixes in part of non-storable nodes in hierarchy saving

## 0.2.3

* `Versions`:
  * `Coroutines`: `1.7.2`
  * `MicroUtils`: `0.19.7`
  * `Compose`: `1.4.1`
* Fix in `NavigationChain` saving

## 0.2.2

* `Versions`:
  * `Kotlin`: `1.8.20`
  * `Serialization`: `1.5.1`
  * `MicroUtils`: `0.19.5`
  * `UUID`: `0.7.1`
* `MVVM`:
  * Add `NavigationMVVMSingleActivity` as abstract class for single-activity oriented way of navigation
  * All `initNavigation` variants uses coroutine scope with supervisor job to avoid redundant navigation fails
    * Add `NavigationFragmentInfoProvider`. Realizations of `NavigationFragmentInfoProvider` can be used for passing in
      a list into `initNavigation` function for automatization of its parts registration

## 0.2.1

* Fixes in updates listening of chains and nodes

## 0.2.0

* `Versions`:
  * `MicroUtils`: `0.17.6` -> `0.18.3`
* Get back `mvvm` module with filled abstractions
* Improve Sample

## 0.1.0

* Fix of bug in start of chain
* `Versions`:
  * `Kotlin`: `1.8.20`
  * `MicroUtils`: `0.17.6`
  * `KSLog`: `1.1.1`

## 0.0.19

**THIS UPDATE CONTAINS DEPRECATIONS REMOVING**

* Fixes for android
* Add find extensions for chains and nodes

## 0.0.18

* `NavigationChain.parentNode` now is public
* Improvements in CRUD operations in navigation tree
* Improvements in replacing of nodes and chain diffs handlings

## 0.0.17

* Fixes in `restoreHierarchy`
* Fixes in `createSubChain`

## 0.0.16

* `Versions`:
  * `MicroUtils`: `0.17.5`
* `NavigationChain` got its own optional id
* `NavigationChain` and `NavigationNode` got `findChain` extension
* `NavigationChain` and `NavigationNode` got `findNode` extension
* On restoring of hierarchy it is possible to remove the chains which do not fit restoring one
* Add opportunity to walk across whole navigation tree

## 0.0.15

* `Versions`:
  * `MicroUtils`: `0.17.2`

## 0.0.14

* `Versions`:
  * `Kotlin`: `1.8.10`
  * `Serialization`: `1.5.0`
  * `MicroUtils`: `0.17.0`
  * `KSLog`: `1.0.0`
  * `UUID`: `0.7.0`

## 0.0.13

* `Common`:
  * `NavigationChain` now have more useful logs for different methods
  * Reworked `push`, `drop` and `start` methods of `NavigationChain`
  * `NavigationNode` now have more useful logs object
  * Fixes in `NavigationNode.start`
  * Fixes in `NavigationChain#onNodesStackDiffFlow` and all subsequent diff flows
  * Fixes in `NavigationNode#onChainsStackDiffFlow` and all subsequent diff flows
* `Android`:
  * `AndroidFragmentNode` now will automatically attach to any found view with its navigation tag equal to `Config#id`

## 0.0.12

* Rewrite chain lists with immutable stacks

## 0.0.11

* `JS`:
  * `JsNavigationNode` got `htmlElementStateFlow` which is automatically updated when node is in resume state

## 0.0.10

* `Versions`:
  * `MicroUtils`: `0.16.5`
* Fixes in using of `rootChain` in `restoreHierarchy`
* `JS`:
  * Add more logs in `initNavigation`

## 0.0.9

* `JS`:
  * `initNavigation` got variant with opportunity to pass root chain

## 0.0.8

* Extended support of JS platform:
  * Extensions `NavigationNodeDefaultConfig#htmlElement` (`orNull`/`orThrow`)
  * `CookiesNavigationConfigsRepo`
  * `initNavigation` function for simple navigation enabling
  * `JsNavigationNode` abstraction as an analogue of android navigation node

## 0.0.7

* `NevigationChain` now uses regular mutable list instead of array deque
* `Versions`:
  * `Kotlin`: `1.7.21`
  * `MicroUtils`: `0.14.4`
  * `UUID`: `0.6.0`

## 0.0.6

* `Versions`:
  * `Kotlin`: `1.7.20`
  * `Serialization`: `1.4.1`
  * `MicroUtils`: `0.13.2`
  * `KSLog`: `0.5.3`
* Internal optimizations

## 0.0.5

**THIS RELEASE CONTAINS BREAKING CHANGES**

* `NavigationNode` now use two types: `Config : Base` and `Base`

## 0.0.4

* All `NavigationNode`s now have `configState` with type `StateFlow`. Under the hood any node may implement mutability
  of this flow as it is required

## 0.0.3

* `Versions`:
  * `MicroUtils`: `0.13.1`
* Fixes and improvements in android part

## 0.0.2

* `Versions`:
  * `MicroUtils`: `0.13.0`
  * `KSLog`: `0.5.2`
* Several tools for android navigation have been added
* Small sample for android have been added

## 0.0.1

Project inited
