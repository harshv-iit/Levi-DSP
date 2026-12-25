package com.mardous.booming.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.mardous.booming.R
import com.mardous.booming.util.AppFont

// Default font family: Android system Roboto (sans-serif).
val RobotoFontFamily: FontFamily = FontFamily.SansSerif

val GoogleSansFlexFontFamily: FontFamily = FontFamily(
    Font(R.font.googlesansflex_extralight, FontWeight.ExtraLight),
    Font(R.font.googlesansflex_light, FontWeight.Light),
    Font(R.font.googlesansflex_regular, FontWeight.Normal),
    Font(R.font.googlesansflex_medium, FontWeight.Medium),
    Font(R.font.googlesansflex_semibold, FontWeight.SemiBold),
    Font(R.font.googlesansflex_bold, FontWeight.Bold),
    Font(R.font.googlesansflex_extrabold, FontWeight.ExtraBold),
)

val defaultTypography = Typography()
val customTypography = appTypography(AppFont.ROBOTO, boldUi = false)

fun resolveAppFontFamily(fontKey: String): FontFamily = when (fontKey) {
    AppFont.GOOGLE_SANS_FLEX -> GoogleSansFlexFontFamily
    AppFont.SERIF -> FontFamily.Serif
    AppFont.MONOSPACE -> FontFamily.Monospace
    else -> FontFamily.SansSerif
}

fun resolveAppFontWeight(base: FontWeight?, fontKey: String, boldUi: Boolean): FontWeight {
    val current = base ?: FontWeight.Normal
    return when {
        boldUi -> when {
            current.weight >= FontWeight.Bold.weight -> FontWeight.ExtraBold
            current.weight >= FontWeight.Medium.weight -> FontWeight.Bold
            else -> FontWeight.SemiBold
        }
        fontKey == AppFont.ROBOTO_BOLD -> when {
            current.weight >= FontWeight.Bold.weight -> FontWeight.ExtraBold
            current.weight >= FontWeight.Medium.weight -> FontWeight.Bold
            else -> FontWeight.SemiBold
        }
        fontKey == AppFont.ROBOTO_MEDIUM -> when {
            current.weight >= FontWeight.Bold.weight -> FontWeight.Bold
            current.weight >= FontWeight.Medium.weight -> FontWeight.SemiBold
            else -> FontWeight.Medium
        }
        else -> current
    }
}

private fun TextStyle.applyFont(family: FontFamily, fontKey: String, boldUi: Boolean): TextStyle =
    copy(
        fontFamily = family,
        fontWeight = resolveAppFontWeight(fontWeight, fontKey, boldUi)
    )

fun appTypography(fontKey: String = AppFont.ROBOTO, boldUi: Boolean = false): Typography {
    val family = resolveAppFontFamily(fontKey)
    return Typography(
        displayLarge = defaultTypography.displayLarge.applyFont(family, fontKey, boldUi),
        displayMedium = defaultTypography.displayMedium.applyFont(family, fontKey, boldUi),
        displaySmall = defaultTypography.displaySmall.applyFont(family, fontKey, boldUi),

        headlineLarge = defaultTypography.headlineLarge.applyFont(family, fontKey, boldUi),
        headlineMedium = defaultTypography.headlineMedium.applyFont(family, fontKey, boldUi),
        headlineSmall = defaultTypography.headlineSmall.applyFont(family, fontKey, boldUi),

        titleLarge = defaultTypography.titleLarge.applyFont(family, fontKey, boldUi),
        titleMedium = defaultTypography.titleMedium.applyFont(family, fontKey, boldUi),
        titleSmall = defaultTypography.titleSmall.applyFont(family, fontKey, boldUi),

        bodyLarge = defaultTypography.bodyLarge.applyFont(family, fontKey, boldUi),
        bodyMedium = defaultTypography.bodyMedium.applyFont(family, fontKey, boldUi),
        bodySmall = defaultTypography.bodySmall.applyFont(family, fontKey, boldUi),

        labelLarge = defaultTypography.labelLarge.applyFont(family, fontKey, boldUi),
        labelMedium = defaultTypography.labelMedium.applyFont(family, fontKey, boldUi),
        labelSmall = defaultTypography.labelSmall.applyFont(family, fontKey, boldUi),
    )
}
