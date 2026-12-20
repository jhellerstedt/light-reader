package com.yarosz.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter

/** The most a picture is zoomed in the full-screen view, over its fitted size. */
const val IMAGE_MAX_ZOOM = 4f

/** The zoom a double tap toggles to from the fitted size. */
const val IMAGE_DOUBLE_TAP_ZOOM = 2f

/**
 * A picture from the Page, full screen (DESIGN.md "Image view"): the top bar's back, which returns to the Page, as
 * system back does, and the picture fitted to the rest of the screen, toned as on the Page. A pinch zooms it, up
 * to [IMAGE_MAX_ZOOM], and a drag then pans it; a double tap toggles between fitted and [IMAGE_DOUBLE_TAP_ZOOM].
 * It is decoded at up to twice the fitted width, never past its own, so a zoom stays sharp. The volume keys stay
 * LightOS's here.
 */
class ImageScreen(
    sealedActivity: SealedLightActivity,
    private val images: BookImages,
    private val image: BookImage,
) : SimpleLightScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            val dark = LightThemeTokens.colors.background.luminance() < 0.5f
            Column(Modifier.fillMaxSize().background(LightThemeTokens.colors.background)) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                    center = LightTopBarCenter.Text(image.alt.orEmpty()),
                )
                BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
                    val viewWidth = constraints.maxWidth.toFloat()
                    val viewHeight = constraints.maxHeight.toFloat()
                    val fit = minOf(viewWidth / image.width, viewHeight / image.height)
                    val fitWidth = image.width * fit
                    val fitHeight = image.height * fit
                    val decodeWidth = minOf(image.width, (fitWidth * 2).toInt()).coerceAtLeast(1)
                    var zoom by remember { mutableFloatStateOf(1f) }
                    var pan by remember { mutableStateOf(Offset.Zero) }
                    fun clamped(offset: Offset, at: Float) = Offset(
                        offset.x.coerceIn(-maxOf(0f, (fitWidth * at - viewWidth) / 2), maxOf(0f, (fitWidth * at - viewWidth) / 2)),
                        offset.y.coerceIn(-maxOf(0f, (fitHeight * at - viewHeight) / 2), maxOf(0f, (fitHeight * at - viewHeight) / 2)),
                    )
                    Canvas(
                        Modifier
                            .fillMaxSize()
                            .semantics { contentDescription = imageLabel(image) }
                            .pointerInput(image) {
                                detectTapGestures(onDoubleTap = {
                                    zoom = if (zoom > 1f) 1f else IMAGE_DOUBLE_TAP_ZOOM
                                    pan = clamped(pan, zoom)
                                })
                            }
                            .pointerInput(image) {
                                detectTransformGestures { _, drag, gesture, _ ->
                                    zoom = (zoom * gesture).coerceIn(1f, IMAGE_MAX_ZOOM)
                                    pan = clamped(pan + drag, zoom)
                                }
                            }
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = pan.x
                                translationY = pan.y
                            },
                    ) {
                        images.get(image, decodeWidth)?.let {
                            drawBookImage(it, (size.width - fitWidth) / 2, (size.height - fitHeight) / 2, fitWidth, fitHeight, dark)
                        }
                    }
                }
            }
        }
    }
}

/** What a screen reader calls a picture: "Image", then its alt text when it has one. */
fun imageLabel(image: BookImage): String = image.alt?.let { "$READING_IMAGE: $it" } ?: READING_IMAGE
