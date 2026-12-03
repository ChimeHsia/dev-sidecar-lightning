/*
 * Copyright 2014 A.C.R. Development
 */
package acr.browser.lightning.settings.activity

import acr.browser.lightning.ThemableActivity
import acr.browser.lightning.compose.BrowserTheme
import acr.browser.lightning.compose.slideInFrom
import acr.browser.lightning.di.injector
import acr.browser.lightning.settings.SettingsScreenStateProvider
import acr.browser.lightning.settings.framework.SettingsFrameworkPresenter
import acr.browser.lightning.settings.framework.SettingsFrameworkScreen
import acr.browser.lightning.settings.licenses.LicensesScreen
import acr.browser.lightning.settings.licenses.LicensesScreenPresenter
import acr.browser.lightning.settings.navigation.SettingsNavigation
import acr.browser.lightning.settings.navigation.SettingsNavigator
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.net.toUri
import androidx.lifecycle.viewmodel.compose.viewModel
import javax.inject.Inject

class SettingsActivity : ThemableActivity() {

    @Inject internal lateinit var settingsScreenStateProvider: SettingsScreenStateProvider
    @Inject internal lateinit var licensesScreenPresenterFactory: LicensesScreenPresenter.Factory
    @Inject internal lateinit var settingsNavigator: SettingsNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        injector.settingsComponentBuilder()
            .incognitoMode(false)
            .activity(this)
            .build()
            .inject(this)

        super.onCreate(savedInstanceState)

        setContent {
            BrowserTheme(appThemeStateFlow) {
                val navigationState by settingsNavigator.events.collectAsState(SettingsNavigation.ROOT)
                AnimatedContent(navigationState, transitionSpec = {
                    when {
                        targetState == initialState.parent -> slideInFrom { -it / 2 }
                        else -> slideInFrom { it / 2 }
                    }
                }) { state ->
                    val pageViewModelStoreOwner = remember(state) {
                        SettingsPageViewModelStoreOwner()
                    }
                    DisposableEffect(pageViewModelStoreOwner) {
                        onDispose { pageViewModelStoreOwner.clear() }
                    }
                    when (state) {
                        SettingsNavigation.LICENSES -> LicensesScreen(
                            useBlackStatusBarStateFlow,
                            viewModel(
                                viewModelStoreOwner = pageViewModelStoreOwner,
                                key = "licenses",
                                factory = licensesScreenPresenterFactory
                            ),
                            onClickUrl = {
                                startActivity(Intent(Intent.ACTION_VIEW, it.toUri()))
                            }
                        ) {
                            settingsNavigator.navigateTo(SettingsNavigation.ABOUT)
                        }

                        else -> {
                            val frameworkState = remember(state) {
                                settingsScreenStateProvider.provideState(state)
                            }
                            SettingsFrameworkScreen(
                                useBlackStatusBarStateFlow,
                                viewModel(
                                    viewModelStoreOwner = pageViewModelStoreOwner,
                                    key = state.name,
                                    factory = SettingsFrameworkPresenter.Factory(
                                        settingsFrameworkState = { frameworkState },
                                        settingsNavigator = settingsNavigator,
                                    )
                                )
                            ) {
                                if (state == SettingsNavigation.ROOT) {
                                    finish()
                                } else {
                                    settingsNavigator.navigateTo(SettingsNavigation.ROOT)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
