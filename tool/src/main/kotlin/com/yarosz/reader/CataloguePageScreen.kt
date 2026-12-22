package com.yarosz.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToDp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * One page of [catalogue]: a list of entries with search and "More", or one Book's detail page.
 * The page is fetched once; a failure shows its copy with Retry where retrying can help. A download
 * runs in [owner], so it goes on after the reader leaves the page, and the detail page follows it:
 * "downloading…", then "Read" once it lands, or the failure's copy.
 */
class CataloguePageViewModel(
    private val owner: ShelfOwner,
    val catalogue: Catalogue,
    val source: PageSource,
    private val connected: () -> Boolean? = { null },
) : LightViewModel<OpenFromShelf>() {
    val state = MutableStateFlow<PageState>(if (source is PageSource.Entry) PageState.Book(listOf(source.entry)) else PageState.Loading)
    val shipped = isShipped(catalogue.url)

    /** How this page's last download failed, for a failure the Shelf doesn't keep. */
    private val failure = MutableStateFlow<DownloadFailure?>(null)

    val detail: StateFlow<BookDetail?> = combine(owner.snapshot, state, failure) { snapshot, state, failure ->
        if (snapshot != null && state is PageState.Book) bookDetail(snapshot, state.entries, failure, shipped) else null
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The order of OPDShelf's Articles list when this page is it; null on any other page. */
    val articleOrder = MutableStateFlow<ArticleOrder?>(null)

    /** The labels of the two [ArticleOrder]s on this page ([articleOrderLabels]), and whether every article on it is unread. */
    var articleLabels = ARTICLES_ALL to ARTICLES_UNREAD_OLDEST_FIRST
        private set
    var onlyUnread = false
        private set

    private var loading: Job? = null
    private var paging: Job? = null

    init {
        load()
        owner.refresh()
    }

    /**
     * Fetches the page, or fetches it again after a failure. With [signIn], a Sign-in the reader just
     * gave after a 401, the page is fetched with it, and it is kept for the page's origin once it works.
     */
    fun load(signIn: SignIn? = null) {
        if (source is PageSource.Entry || loading?.isActive == true) return
        state.value = PageState.Loading
        loading = viewModelScope.launch {
            state.value = when (val url = pageUrl()) {
                is Fetched.Failed -> PageState.Failed(url.reason)
                is Fetched.Ok -> {
                    articleLabels = articleOrderLabels(url.value)
                    onlyUnread = isUnreadArticlesFeed(url.value)
                    val order = owner.articleOrder(url.value).also { articleOrder.value = it }
                    val fetching = order?.let { articlesUrl(url.value, it) } ?: url.value
                    when (val fetched = owner.fetchPage(fetching, search = source is PageSource.Search, trying = signIn)) {
                        is Fetched.Ok -> pageState(fetched.value, source, fetching).also { if (signIn != null) owner.signIn(url.value, signIn) }
                        is Fetched.Failed -> PageState.Failed(fetched.reason, signInRejected = signIn != null && fetched.reason == HttpError(401))
                    }
                }
            }
        }
    }

    /** Where the page is: for a search, the results URL its template makes from the terms. */
    private suspend fun pageUrl(): Fetched<HttpsUrl> = when (source) {
        PageSource.Root -> Fetched.Ok(catalogue.url)
        is PageSource.Feed -> Fetched.Ok(source.url)
        is PageSource.Search -> when (val template = searchTemplate(source.search)) {
            is Fetched.Ok -> Fetched.Ok(template.value.url(source.terms))
            is Fetched.Failed -> template
        }
        is PageSource.Entry -> error("an entry's page has nothing to fetch")
    }

    private suspend fun searchTemplate(search: CatalogueSearch): Fetched<SearchTemplate> = when (search) {
        is CatalogueSearch.Description -> owner.fetchSearch(search.url)
        is CatalogueSearch.Ready -> Fetched.Ok(search.template)
    }

    /** "More": fetches the next page and appends it, or again after a failure. */
    fun more() {
        val listing = state.value as? PageState.Listing ?: return
        val next = listing.next ?: return
        if (listing.more == More.Loading) return
        state.value = listing.copy(more = More.Loading)
        paging = viewModelScope.launch {
            val current = state.value as? PageState.Listing ?: return@launch
            state.value = when (val fetched = owner.fetchPage(next, search = source is PageSource.Search)) {
                is Fetched.Ok -> appendPage(current, fetched.value, next)
                is Fetched.Failed -> current.copy(more = More.Failed(fetched.reason))
            }
        }
    }

    /** Shows OPDShelf's Articles list in [order], kept for the next time it opens, fetching it afresh. */
    fun orderArticles(order: ArticleOrder) {
        if (articleOrder.value == null || articleOrder.value == order) return
        owner.setArticleOrder(order)
        articleOrder.value = order
        loading?.cancel()
        paging?.cancel()
        load()
    }

    /** "Add to Shelf", "Download again" or "Retry". */
    fun download(action: DetailAction.Download) {
        val entries = (state.value as? PageState.Book)?.entries ?: return
        failure.value = null
        val result = owner.download(action.link.url, entries.first().title, detailAuthor(entries, source.opener), action.replacing, connected)
        viewModelScope.launch {
            (result.await() as? DownloadResult.Failed)?.let { failure.value = it.reason }
        }
    }
}

class CataloguePageScreen(
    sealedActivity: SealedLightActivity,
    private val catalogue: Catalogue,
    private val source: PageSource,
) : LightScreen<OpenFromShelf, CataloguePageViewModel>(sealedActivity) {

    override val viewModelClass: Class<CataloguePageViewModel>
        get() = CataloguePageViewModel::class.java

    override fun createViewModel() = CataloguePageViewModel(ShelfOwner.of(lightContext.filesDir), catalogue, source, lightContext.connectivity.reporter())

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        val detail by viewModel.detail.collectAsState()
        val articleOrder by viewModel.articleOrder.collectAsState()
        BackScreen(title = pageTitle(catalogue, source), onBack = { goBack() }) {
            articleOrder?.let { ArticleOrderRow(it, viewModel.articleLabels, viewModel::orderArticles) }
            when (val shown = state) {
                PageState.Loading -> SecondaryLine(PAGE_LOADING, rowPadding())
                is PageState.Failed -> if (shown.reason == HttpError(401)) {
                    FailureText(if (shown.signInRejected) COPY_SIGN_IN_REJECTED else COPY_NEEDS_SIGN_IN, rowPadding())
                    ListRow(SIGN_IN, null, onClick = { askSignIn(viewModel::load) })
                } else {
                    FailureLine(feedFailureCopy(shown.reason, viewModel.shipped)) { viewModel.load() }
                }
                is PageState.Listing -> Listing(shown)
                is PageState.Book -> detail?.let { Detail(shown.entries, it) }
            }
        }
    }

    /** Opens another page of this Catalogue, which hands a Book opened there on down ([OpenFromShelf]). */
    private fun openPage(source: PageSource) {
        navigateTo({ CataloguePageScreen(it, catalogue, source) }, ::goBack)
    }

    @Composable
    private fun Listing(listing: PageState.Listing) {
        listing.search?.let { search ->
            SearchField(searchPlaceholder(catalogue)) {
                navigateTo({ TextEntryScreen(it, SEARCH, "", SEARCH) }) { terms ->
                    if (terms.isNotBlank()) openPage(PageSource.Search(search, terms.trim()))
                }
            }
        }
        if (listing.entries.isEmpty() && (viewModel.onlyUnread || viewModel.articleOrder.value == ArticleOrder.UnreadOldestFirst)) {
            SecondaryLine(ARTICLES_NONE_UNREAD, rowPadding())
        }
        listing.entries.forEach { entry ->
            val target = entryTarget(entry)
            ListRow(entry.title, entry.byline, onClick = target?.let { { openPage(target) } })
        }
        if (listing.next != null) {
            when (val more = listing.more) {
                More.Idle -> ListRow(PAGE_MORE, null, onClick = viewModel::more)
                More.Loading -> SecondaryLine(PAGE_LOADING, rowPadding())
                is More.Failed -> FailureLine(feedFailureCopy(more.reason, viewModel.shipped), viewModel::more)
            }
        }
    }

    @Composable
    private fun Detail(entries: List<CatalogueEntry>, detail: BookDetail) {
        Column(rowPadding()) {
            BookTitle(entries.first().title, maxLines = 4)
            detailAuthor(entries, source.opener)?.let { SecondaryLine(it, maxLines = 2) }
        }
        detail.problem?.let { LightText(text = it.text, variant = LightTextVariant.Copy, modifier = rowPadding()) }
        when (val action = detail.action) {
            is DetailAction.Read -> Action(DETAIL_READ, DETAIL_ON_SHELF) { goBack(OpenFromShelf(action.file)) }
            is DetailAction.Download -> Action(action.label, action.link.length?.let(::formatSize)) { viewModel.download(action) }
            DetailAction.Downloading -> SecondaryLine(DETAIL_DOWNLOADING, rowPadding())
            DetailAction.None -> Unit
        }
        detailSummary(entries, source.opener)?.let { LightText(text = it, variant = LightTextVariant.Detail, modifier = rowPadding()) }
    }

    /** The detail page's one button, with [note] (the size, or "On your Shelf") as secondary text beside it. */
    @Composable
    private fun Action(label: String, note: String?, onClick: () -> Unit) {
        Row(rowPadding(), verticalAlignment = Alignment.CenterVertically) {
            TextAction(label, onClick)
            note?.let { SecondaryLine(it, Modifier.padding(start = 1f.gridUnitsAsDp())) }
        }
    }
}

/**
 * The order of OPDShelf's Articles list, over a rule like the search field's: "All" and "Unread, oldest first", or on
 * its unread list "Newest first" and "Oldest first" ([labels]), the one showing in the content colour and the other in secondary text; a tap on the other shows the list that way.
 */
@Composable
private fun ArticleOrderRow(order: ArticleOrder, labels: Pair<String, String>, onOrder: (ArticleOrder) -> Unit) {
    Column(rowPadding()) {
        Row {
            listOf(ArticleOrder.All to labels.first, ArticleOrder.UnreadOldestFirst to labels.second).forEach { (choice, label) ->
                TextAction(
                    label,
                    { onOrder(choice) },
                    Modifier.padding(end = 2f.gridUnitsAsDp()).semantics { selected = choice == order },
                    lighten = choice != order,
                )
            }
        }
        Spacer(Modifier.height(0.5f.gridUnitsAsDp()))
        Spacer(Modifier.fillMaxWidth().height(3f.designVerticalPxToDp()).background(LightThemeTokens.colors.contentSecondary))
    }
}
