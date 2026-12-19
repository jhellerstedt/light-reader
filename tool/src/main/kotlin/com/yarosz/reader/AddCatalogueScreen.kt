package com.yarosz.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToDp
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** How adding the typed address is going. */
sealed interface AddStatus {
    data object Idle : AddStatus

    data object Checking : AddStatus

    /** Adding the address failed; the copy says why, and whether trying it again can help. */
    data class Failed(val copy: FailureCopy) : AddStatus

    /** The Catalogue answered 401: "Sign in" asks for a username and password. [rejected] when the Sign-in tried was refused. */
    data class NeedsSignIn(val rejected: Boolean) : AddStatus

    data object Added : AddStatus
}

/**
 * "Add a Catalogue": the typed address and how adding it is going. The feed is fetched before
 * anything is saved, and only a page that parses as a Catalogue is added, named by its title. The
 * status is always the current address's: a new address ends a check still running for the old one,
 * so its answer can't land on the new address or add a Catalogue the reader typed over. [connected]
 * is whether the phone reports a connection, null when it can't say: a host that doesn't resolve is
 * a misspelling only when it does.
 *
 * A Catalogue that answers 401 asks for a Sign-in ([signIn]), and a scanned code may carry one
 * ([scanned]). The Sign-in is tried with the address and kept (ADR 0010) only once the Catalogue
 * accepts it, so a wrong password is never stored.
 */
class AddCatalogueViewModel(private val owner: ShelfOwner, private val connected: () -> Boolean? = { null }) : LightViewModel<Unit>() {
    val address = MutableStateFlow("")
    val status = MutableStateFlow<AddStatus>(AddStatus.Idle)
    val removedShipped: StateFlow<List<Catalogue>> =
        owner.snapshot.map { it?.data?.removedShipped().orEmpty() }.stateIn(viewModelScope, SharingStarted.Eagerly, owner.snapshot.value?.data?.removedShipped().orEmpty())

    private var checking: Job? = null

    /** The Sign-in tried with the current address, from the reader or a scanned code. */
    private var trying: SignIn? = null

    /**
     * Sets the address typed in the editor and adds it at once: the editor's button is "Add". A
     * changed or cleared address starts over from Idle, ending a check of the old one and dropping
     * the Sign-in tried with it.
     */
    fun typed(text: String) {
        val typed = text.trim()
        if (typed != address.value) {
            checking?.cancel()
            address.value = typed
            trying = null
            status.value = AddStatus.Idle
        }
        if (typed.isNotEmpty()) add()
    }

    /** A code the scanner read: its address, with the Sign-in it carries, is added at once ([parseScannedCode]). */
    fun scanned(code: String) {
        checking?.cancel()
        val read = parseScannedCode(code)
        if (read == null) {
            status.value = AddStatus.Failed(FailureCopy(COPY_UNREADABLE, retry = false))
            return
        }
        address.value = read.address
        trying = read.signIn
        status.value = AddStatus.Idle
        add()
    }

    /** Tries the current address again with [signIn]. */
    fun signIn(signIn: SignIn) {
        checking?.cancel()
        trying = signIn
        status.value = AddStatus.Idle
        add()
    }

    fun add() {
        val typed = address.value
        val data = owner.snapshot.value?.data ?: return
        if (status.value == AddStatus.Checking) return
        val signIn = trying
        when (val plan = data.planAdd(typed)) {
            is AddPlan.Invalid -> status.value = AddStatus.Failed(feedFailureCopy(plan.reason, shipped = false))
            AddPlan.Duplicate -> {
                val url = (catalogueAddress(typed) as? Fetched.Ok)?.value
                // Signing in to a Catalogue already listed checks and keeps the new Sign-in.
                if (signIn != null && url != null) check(url, signIn, add = false)
                else status.value = AddStatus.Failed(FailureCopy(ADD_CATALOGUE_DUPLICATE, retry = false))
            }
            is AddPlan.AddBack -> addBack(plan.catalogue)
            is AddPlan.Fetch -> check(plan.url, signIn, add = true)
        }
    }

    private fun check(url: HttpsUrl, signIn: SignIn?, add: Boolean) {
        status.value = AddStatus.Checking
        checking = viewModelScope.launch {
            status.value = when (val fetched = owner.fetchPage(url, trying = signIn)) {
                is Fetched.Ok -> AddStatus.Added.also {
                    if (signIn != null) owner.signIn(url, signIn)
                    if (add) owner.addCatalogue(catalogueFrom(fetched.value, url))
                }
                is Fetched.Failed ->
                    if (fetched.reason == HttpError(401)) AddStatus.NeedsSignIn(rejected = signIn != null)
                    else AddStatus.Failed(feedFailureCopy(fetched.reason, isShipped(url), typedOnline = connected() == true))
            }
        }
    }

    /**
     * "Add back Project Gutenberg": one tap, no confirmation. Typing a removed shipped Catalogue's
     * address does the same, and either returns to the list.
     */
    fun addBack(catalogue: Catalogue) {
        owner.addCatalogue(catalogue)
        status.value = AddStatus.Added
    }
}

/**
 * The address field, "Add" (or "Sign in" after a 401), "Scan a code", and, only when a shipped
 * Catalogue has been removed, one "Add back …" row for each. A Catalogue that is added returns to the
 * list.
 */
class AddCatalogueScreen(sealedActivity: SealedLightActivity) : LightScreen<Unit, AddCatalogueViewModel>(sealedActivity) {

    override val viewModelClass: Class<AddCatalogueViewModel>
        get() = AddCatalogueViewModel::class.java

    override fun createViewModel() = AddCatalogueViewModel(ShelfOwner.of(lightContext.filesDir), lightContext.connectivity.reporter())

    @Composable
    override fun Content() {
        val address by viewModel.address.collectAsState()
        val status by viewModel.status.collectAsState()
        val removed by viewModel.removedShipped.collectAsState()
        LaunchedEffect(status) {
            if (status == AddStatus.Added) goBack()
        }
        BackScreen(title = ADD_CATALOGUE_TITLE, onBack = { goBack() }) {
            AddressField(address) {
                navigateTo({ TextEntryScreen(it, ADD_CATALOGUE_LABEL, address, ADD_CATALOGUE_BUTTON) }, viewModel::typed)
            }
            when (val shown = status) {
                AddStatus.Checking -> SecondaryLine(PAGE_LOADING, rowPadding())
                is AddStatus.Failed -> FailureText(shown.copy.text, rowPadding())
                is AddStatus.NeedsSignIn -> FailureText(if (shown.rejected) COPY_SIGN_IN_REJECTED else COPY_NEEDS_SIGN_IN, rowPadding())
                AddStatus.Idle, AddStatus.Added -> Unit
            }
            val failedForGood = (status as? AddStatus.Failed)?.copy?.retry == false
            when {
                status is AddStatus.NeedsSignIn -> ListRow(SIGN_IN, null, onClick = { askSignIn(viewModel::signIn) })
                address.isNotEmpty() && status != AddStatus.Checking && !failedForGood -> {
                    val retry = (status as? AddStatus.Failed)?.copy?.retry == true
                    ListRow(if (retry) RETRY else ADD_CATALOGUE_BUTTON, null, onClick = viewModel::add)
                }
            }
            if (status != AddStatus.Checking) {
                ListRow(ADD_CATALOGUE_SCAN, null, onClick = { navigateTo({ ScanCodeScreen(it) }, viewModel::scanned) })
            }
            removed.forEach { catalogue -> ListRow(addBackLabel(catalogue), null, onClick = { viewModel.addBack(catalogue) }) }
        }
    }
}

/**
 * "Catalogue address" over the typed address, or the placeholder "https://…" in secondary text, so an
 * empty field doesn't look filled in, then the SDK field's underline. The SDK's LightTextField draws a
 * placeholder at full strength, so this is its layout with the placeholder lightened.
 */
@Composable
private fun AddressField(address: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = SIDE_MARGIN)) {
        LightText(text = ADD_CATALOGUE_LABEL, variant = LightTextVariant.Detail, modifier = Modifier.padding(top = 1f.gridUnitsAsDp()))
        Column(Modifier.fillMaxWidth().lightClickable(onClick = onClick).padding(top = 0.25f.gridUnitsAsDp())) {
            LightText(
                text = address.ifBlank { ADD_CATALOGUE_PLACEHOLDER },
                variant = LightTextVariant.Copy,
                lighten = address.isBlank(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(0.5f.gridUnitsAsDp()))
            Spacer(Modifier.fillMaxWidth(0.8f).height(3f.designVerticalPxToDp()).background(LightThemeTokens.colors.content))
        }
    }
}
