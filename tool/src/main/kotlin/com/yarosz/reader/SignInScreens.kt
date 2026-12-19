package com.yarosz.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.thelightphone.sdk.LightQrCodeScanner
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController

/**
 * Asks for a Sign-in in two editors, the username then the password, and hands it to [onSignIn]. Back
 * from either gives nothing. The password shows as it is typed (the SDK's editor can't hide it) and
 * never again.
 */
fun SimpleLightScreen<*>.askSignIn(onSignIn: (SignIn) -> Unit) {
    navigateTo({ TextEntryScreen(it, SIGN_IN_USERNAME, "", SIGN_IN_NEXT) }) { username ->
        navigateTo({ TextEntryScreen(it, SIGN_IN_PASSWORD, "", SIGN_IN) }) { password ->
            onSignIn(SignIn(username.trim(), password))
        }
    }
}

/** The SDK's camera scanner, returning the first code it reads; back returns nothing. */
class ScanCodeScreen(sealedActivity: SealedLightActivity) : SimpleLightScreen<String>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        // The scanner reports from its camera callback; leaving happens on the next composition.
        var code by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(code) { code?.let { goBack(it) } }
        LightTheme(colors = themeColors) {
            LightQrCodeScanner(onScanned = { code = it }, onBack = { goBack(null) }, title = SCAN_CODE_TITLE)
        }
    }
}
