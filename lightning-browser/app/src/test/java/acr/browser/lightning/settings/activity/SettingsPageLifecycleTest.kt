package acr.browser.lightning.settings.activity

import acr.browser.lightning.concurrency.FakeCoroutineDispatchers
import acr.browser.lightning.settings.framework.ClickableOnClick
import acr.browser.lightning.settings.framework.ClickableState
import acr.browser.lightning.settings.framework.SettingsFrameworkPresenter
import acr.browser.lightning.settings.framework.SettingsFrameworkState
import acr.browser.lightning.settings.licenses.DependenciesRepository
import acr.browser.lightning.settings.licenses.LicensesScreenPresenter
import acr.browser.lightning.settings.licenses.OpenSourceDependency
import acr.browser.lightning.settings.navigation.SettingsNavigation
import acr.browser.lightning.settings.navigation.SettingsNavigator
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsPageLifecycleTest {
    private val navigator = object : SettingsNavigator {
        override val events = emptyFlow<SettingsNavigation>()
        override fun navigateTo(settingsNavigation: SettingsNavigation) = Unit
    }

    @Test
    fun `repeated settings visits cancel all page work when leaving`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var activeLoads = 0
        try {
            repeat(30) {
                val owner = SettingsPageViewModelStoreOwner()
                val presenter = SettingsFrameworkPresenter(
                    SettingsFrameworkState(
                        title = "Settings",
                        content = listOf(
                            ClickableState(
                                title = "Option",
                                summary = {
                                    activeLoads++
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        activeLoads--
                                    }
                                },
                                onClick = ClickableOnClick.None,
                            )
                        ),
                    ),
                    navigator,
                )
                owner.viewModelStore.put("settings", presenter)
                runCurrent()
                assertEquals(1, activeLoads)

                owner.clear()
                runCurrent()

                assertEquals(0, activeLoads)
                assertFalse(presenter.viewModelScope.coroutineContext[Job]!!.isActive)
                assertEquals(emptySet<String>(), owner.viewModelStore.keys())
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `leaving licenses cancels dependency loading`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owner = SettingsPageViewModelStoreOwner()
        var activeLoads = 0
        val repository = object : DependenciesRepository {
            override suspend fun readDependencies(): List<OpenSourceDependency> {
                activeLoads++
                try {
                    awaitCancellation()
                } finally {
                    activeLoads--
                }
            }
        }
        try {
            val presenter = LicensesScreenPresenter(repository, FakeCoroutineDispatchers(testScheduler))
            owner.viewModelStore.put("licenses", presenter)
            runCurrent()
            assertEquals(1, activeLoads)

            owner.clear()
            runCurrent()

            assertEquals(0, activeLoads)
            assertFalse(presenter.viewModelScope.coroutineContext[Job]!!.isActive)
        } finally {
            owner.clear()
            Dispatchers.resetMain()
        }
    }
}
