package acr.browser.lightning.settings.framework

import acr.browser.lightning.compose.StatusBar
import acr.browser.lightning.settings.framework.compose.SettingsBottomSheetChooser
import acr.browser.lightning.settings.framework.compose.SettingsBottomSheetInput
import acr.browser.lightning.settings.framework.compose.SettingsBottomSheetTextSizeChooser
import acr.browser.lightning.settings.framework.compose.SettingsClickable
import acr.browser.lightning.settings.framework.compose.SettingsLoader
import acr.browser.lightning.settings.framework.compose.SettingsToggle
import acr.browser.lightning.settings.framework.compose.SettingsUpButton
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsFrameworkScreen(
    useBlackStatusBarStateFlow: StateFlow<Boolean?>,
    presenter: SettingsFrameworkPresenter,
    onUp: () -> Unit
) {
    BackHandler { onUp() }
    val state by presenter.state.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    state.ephemeral?.let {
        LaunchedEffect(it.message) {
            when (snackbarHostState.showSnackbar(it.message)) {
                SnackbarResult.Dismissed -> presenter.onEvent(SettingsFrameworkUiEvent.SnackbarDismissed)
                SnackbarResult.ActionPerformed -> presenter.onEvent(SettingsFrameworkUiEvent.SnackbarDismissed)
            }
        }
    }
    state.chooseFile?.let { mimeType ->
        val launcher =
            rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {
                presenter.onEvent(SettingsFrameworkUiEvent.FileChosen(it))
            }
        LaunchedEffect(null) {
            launcher.launch(mimeType)
        }
    }
    state.createFile?.let { mimeType ->
        val launcher =
            rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
                presenter.onEvent(SettingsFrameworkUiEvent.FileChosen(it))
            }
        LaunchedEffect(null) {
            launcher.launch(mimeType)
        }
    }
    state.webLink?.let { webLink ->
        val current = LocalContext.current
        LaunchedEffect(webLink) {
            current.startActivity(Intent(Intent.ACTION_VIEW, webLink.toUri()))
        }
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        },
        topBar = {
            StatusBar(
                paintSurfaceColor = false,
                useBlackStatusBarStateFlow = useBlackStatusBarStateFlow,
            )
            MediumFlexibleTopAppBar(
                title = {
                    Text(state.title)
                },
                navigationIcon = { SettingsUpButton(onUp) },
                scrollBehavior = scrollBehavior,
            )
        }
    ) { innerPadding ->
        when (val content = state.content) {
            is SettingsUiState.Content.Actual -> {
                if (content.bottomSheetChooser != null) {
                    SettingsBottomSheetChooser(
                        innerPadding = innerPadding,
                        state = content.bottomSheetChooser,
                        onDismiss = {
                            presenter.onEvent(
                                SettingsFrameworkUiEvent.BottomSheetChoiceResult(null)
                            )
                        },
                        onSelected = {
                            presenter.onEvent(
                                SettingsFrameworkUiEvent.BottomSheetChoiceResult(it)
                            )
                        }
                    )
                }
                if (content.textSizeChooserState != null) {
                    SettingsBottomSheetTextSizeChooser(
                        innerPadding = innerPadding,
                        state = content.textSizeChooserState,
                        onDismiss = {
                            presenter.onEvent(
                                SettingsFrameworkUiEvent.TextSizeChosen(null)
                            )
                        },
                        onSelected = {
                            presenter.onEvent(SettingsFrameworkUiEvent.TextSizeChosen(it))
                        }
                    )
                }
                if (content.bottomSheetInput != null) {
                    SettingsBottomSheetInput(
                        innerPadding = innerPadding,
                        state = content.bottomSheetInput,
                        onDismiss = {
                            presenter.onEvent(
                                SettingsFrameworkUiEvent.BottomSheetInputResult(null)
                            )
                        },
                        onSelected = {
                            presenter.onEvent(
                                SettingsFrameworkUiEvent.BottomSheetInputResult(it.toString())
                            )
                        }
                    )
                }
                if (content.dialogConfirmation != null) {
                    AlertDialog(
                        onDismissRequest = {
                            presenter.onEvent(SettingsFrameworkUiEvent.DialogConfirmation(false))
                        },
                        title = { Text(content.dialogConfirmation.title) },
                        text = { Text(content.dialogConfirmation.message) },
                        dismissButton = {
                            TextButton(
                                shapes = ButtonDefaults.shapes(),
                                onClick = {
                                    presenter.onEvent(
                                        SettingsFrameworkUiEvent.DialogConfirmation(false)
                                    )
                                }
                            ) {
                                Text(content.dialogConfirmation.negativeAction)
                            }
                        },
                        confirmButton = {
                            Button(
                                shapes = ButtonDefaults.shapes(),
                                onClick = {
                                    presenter.onEvent(
                                        SettingsFrameworkUiEvent.DialogConfirmation(true)
                                    )
                                }
                            ) {
                                Text(content.dialogConfirmation.positiveAction)
                            }
                        },
                    )
                }

                val entries = content.entries
                LazyColumn(
                    modifier = Modifier
                        .padding(innerPadding)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    itemsIndexed(
                        items = entries,
                        contentType = { _, option -> option::class },
                    ) { index, option ->
                        when (option) {
                            is SettingsClickableState -> SettingsClickable(option) {
                                presenter.onEvent(SettingsFrameworkUiEvent.Click(index))
                            }

                            is SettingsToggleState -> SettingsToggle(option) {
                                presenter.onEvent(SettingsFrameworkUiEvent.Toggle(it, index))
                            }
                        }
                    }
                }
            }

            SettingsUiState.Content.Loading -> SettingsLoader(innerPadding)
        }
    }
}
