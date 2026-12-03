package acr.browser.lightning.browser.compose

import acr.browser.lightning.BrowserUiEvent
import acr.browser.lightning.R
import acr.browser.lightning.browser.BrowserComposeState
import acr.browser.lightning.browser.BrowserPresenter
import acr.browser.lightning.compose.browserListItemColors
import acr.browser.lightning.compose.browserListItemShapes
import acr.browser.lightning.database.Bookmark
import acr.browser.lightning.database.HistoryEntry
import acr.browser.lightning.database.SearchSuggestion
import acr.browser.lightning.search.SuggestionsModel
import acr.browser.lightning.ssl.SslState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExpandedFullScreenSearchBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBar
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarState
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserSearchSuggestions(
    browserViewState: BrowserComposeState,
    presenter: BrowserPresenter,
    suggestionsModel: SuggestionsModel,
    searchBarState: SearchBarState,
) {
    LaunchedEffect(browserViewState.isSearchBarExpanded) {
        if (browserViewState.isSearchBarExpanded) {
            searchBarState.animateToExpanded()
        } else {
            searchBarState.animateToCollapsed()
        }
    }
    // Back gestures can collapse Material's search state independently of presenter events.
    LaunchedEffect(searchBarState) {
        androidx.compose.runtime.snapshotFlow { searchBarState.targetValue }.collect { target ->
            if (target == SearchBarValue.Collapsed) {
                presenter.onEvent(BrowserUiEvent.SearchBarExpandedOrCollapsed(expanded = false))
            }
        }
    }
    ExpandedFullScreenSearchBar(
        modifier = Modifier.preferredFrameRate(FrameRateCategory.High),
        collapsedShape = CircleShape,
        colors = SearchBarDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        state = searchBarState,
        inputField = {
            val state = TextFieldValue(
                text = browserViewState.searchQuery,
                selection = TextRange(
                    browserViewState.searchQuerySelection.first,
                    browserViewState.searchQuerySelection.second
                )
            )
            LaunchedEffect(Unit) {
                suggestionsModel.updateQuery(state.text)
            }
            Row(
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    presenter.onEvent(BrowserUiEvent.SearchBarExpandedOrCollapsed(expanded = false))
                }) {
                    Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back))
                }
                BasicTextField(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp)
                        .wrapContentHeight(),
                    value = state,
                    onValueChange = {
                        // Updating the state mid-animation can cause cursor selection bugs
                        if (searchBarState.targetValue != SearchBarValue.Collapsed) {
                            suggestionsModel.updateQuery(it.text)
                            presenter.onEvent(
                                BrowserUiEvent.SearchQueryChanged(
                                    query = it.text,
                                    selectionStart = it.selection.min,
                                    selectionEnd = it.selection.max
                                )
                            )
                        }
                    },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        presenter.onEvent(BrowserUiEvent.SearchBarExpandedOrCollapsed(expanded = false))
                        presenter.onEvent(BrowserUiEvent.SearchConfirmed(state.text))
                    }),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    decorationBox = {
                        Box {
                            if (state.text.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.search_hint),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            it()
                        }
                    }
                )
                IconButton(
                    enabled = state.text.isNotEmpty(),
                    onClick = {
                        suggestionsModel.updateQuery("")
                        presenter.onEvent(BrowserUiEvent.SearchQueryChanged("", 0, 0))
                    }
                ) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear_search_query))
                }
            }
        }
    ) {
        val suggestionResults = remember { suggestionsModel.results() }
        val suggestions = suggestionResults.collectAsState(emptyList())
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(if (browserViewState.searchQuery.isBlank()) emptyList() else suggestions.value) { suggestion ->
                val resource = when (suggestion) {
                    is Bookmark -> R.drawable.ic_bookmark
                    is HistoryEntry -> R.drawable.ic_history
                    is SearchSuggestion -> R.drawable.ic_search
                }
                SegmentedListItem(
                    onClick = {
                        presenter.onEvent(BrowserUiEvent.SearchSuggestionClick(suggestion))
                        presenter.onEvent(BrowserUiEvent.SearchBarExpandedOrCollapsed(expanded = false))
                    },
                    shapes = browserListItemShapes(),
                    colors = browserListItemColors(),
                    leadingContent = {
                        Icon(
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            painter = painterResource(resource),
                            contentDescription = null
                        )
                    },
                    supportingContent = {
                        Text(
                            text = suggestion.displayUrl,
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1
                        )
                    },
                    trailingContent = {
                        IconButton(
                            shapes = IconButtonDefaults.shapes(),
                            onClick = {
                                presenter.onEvent(BrowserUiEvent.SearchSuggestionInsertClick(suggestion))
                            }
                        ) {
                            Icon(
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                painter = painterResource(R.drawable.ic_insert),
                                contentDescription = null
                            )
                        }
                    },
                ) {
                    Text(
                        text = suggestion.title,
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RowScope.BrowserSearchBar(
    browserViewState: BrowserComposeState,
    presenter: BrowserPresenter,
    suggestionsModel: SuggestionsModel,
) {
    val searchBarState = rememberSearchBarState()
    SearchBar(
        shape = CircleShape,
        state = searchBarState,
        colors = SearchBarDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .height(44.dp)
            .weight(1f, false),
        inputField = {
            BrowserSearchBarInputField(browserViewState, presenter, searchBarState)
        }
    )
    BrowserSearchSuggestions(browserViewState, presenter, suggestionsModel, searchBarState)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserSearchBarInputField(
    browserViewState: BrowserComposeState,
    presenter: BrowserPresenter,
    searchBarState: SearchBarState,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                presenter.onEvent(BrowserUiEvent.SearchBarExpandedOrCollapsed(expanded = true))
            },
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (browserViewState.sslState) {
            is SslState.Invalid -> IconButton(
                modifier = Modifier
                    .padding(start = 4.dp)
                    .size(36.dp),
                shapes = IconButtonDefaults.shapes(),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ),
                onClick = { presenter.onEvent(BrowserUiEvent.SslIconClick) }
            ) {
                Icon(
                    modifier = Modifier.size(20.dp),
                    tint = null,
                    painter = painterResource(R.drawable.ic_unsecured),
                    contentDescription = "SSL Cert is Invalid"
                )
            }

            SslState.None -> if (browserViewState.displayUrl.isNotEmpty()) {
                Spacer(modifier = Modifier.padding(start = 16.dp))
            } else {
                Icon(
                    modifier = Modifier
                        .padding(start = 14.dp, end = 6.dp)
                        .size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    painter = painterResource(R.drawable.ic_search),
                    contentDescription = null
                )
            }

            SslState.Valid -> IconButton(
                modifier = Modifier
                    .padding(start = 4.dp)
                    .size(36.dp),
                shapes = IconButtonDefaults.shapes(),
                onClick = { presenter.onEvent(BrowserUiEvent.SslIconClick) }
            ) {
                Icon(
                    modifier = Modifier.size(20.dp),
                    tint = null,
                    painter = painterResource(R.drawable.ic_secured),
                    contentDescription = "SSL Cert is Valid"
                )
            }
        }
        if (browserViewState.displayUrl.isEmpty()) {
            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (browserViewState.sslState == SslState.None) 4.dp else 12.dp,
                        end = 8.dp
                    )
                    .weight(1f, false),
                maxLines = 1,
                overflow = TextOverflow.Clip,
                softWrap = false,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                text = stringResource(R.string.search_hint),
                style = MaterialTheme.typography.bodyLarge
            )
        } else {
            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = if (browserViewState.sslState == SslState.None) 0.dp else 8.dp)
                    .weight(1f, false),
                maxLines = 1,
                overflow = TextOverflow.Clip,
                softWrap = false,
                text = browserViewState.displayUrl,
                style = MaterialTheme.typography.bodyLarge
            )
        }
        IconButton(
            shapes = IconButtonDefaults.shapes(),
            onClick = { presenter.onEvent(BrowserUiEvent.RefreshOrStopClick) }
        ) {
            val motion = MaterialTheme.motionScheme
            AnimatedContent(
                targetState = browserViewState.isRefresh,
                transitionSpec = {
                    (scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()))
                        .togetherWith(scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()))
                },
                label = "RefreshOrStop",
            ) { isRefresh ->
                Icon(
                    modifier = Modifier.size(24.dp),
                    painter = when (isRefresh) {
                        true -> painterResource(R.drawable.ic_action_refresh)
                        false -> painterResource(R.drawable.ic_action_delete)
                    },
                    contentDescription = "refresh"
                )
            }
        }
    }
}
