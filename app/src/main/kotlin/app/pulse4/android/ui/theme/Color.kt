package app.pulse4.android.ui.theme

import androidx.compose.ui.graphics.Color

// Nordic Mineral & Alpine Sports Palette (inspirováno AegisFit, Oura a Garmin Connect)

// Dark Theme — Minerální břidlice, šalvějová zelená, ledovcová modrá a teplý jantar
val SagePrimaryDark = Color(0xFF2DD4BF)
val SageOnPrimaryDark = Color(0xFF042F2E)
val SageContainerDark = Color(0xFF0F3D39)
val SageOnContainerDark = Color(0xFFCCFBF1)

val GlacierSecondaryDark = Color(0xFF38BDF8)
val GlacierOnSecondaryDark = Color(0xFF082F49)
val GlacierContainerDark = Color(0xFF0C3B5E)
val GlacierOnContainerDark = Color(0xFFE0F2FE)

val SandTertiaryDark = Color(0xFFFBBF24)
val SandOnTertiaryDark = Color(0xFF3B2500)
val SandContainerDark = Color(0xFF4A3208)
val SandOnContainerDark = Color(0xFFFEF3C7)

val MineralBackgroundDark = Color(0xFF060A10)
val MineralSurfaceDark = Color(0xFF0D1520)
val MineralSurfaceVariantDark = Color(0xFF162231)
val MineralOutlineDark = Color(0xFF1F3044)
val MineralOnSurfaceDark = Color(0xFFF8FAFC)
val MineralOnSurfaceVariantDark = Color(0xFF94A3B8)

/** Nejtlumenější barva textu a ikon: na všech tmavých plochách aplikace má kontrast aspoň 4,5 : 1 (WCAG AA). */
val MutedText = Color(0xFF8494A9)

// Light Theme — Kámen a alpský kontrast
val SagePrimaryLight = Color(0xFF0F766E)
val SageOnPrimaryLight = Color(0xFFFFFFFF)
val SageContainerLight = Color(0xFFCCFBF1)
val SageOnContainerLight = Color(0xFF134E4A)

val GlacierSecondaryLight = Color(0xFF0284C7)
val GlacierOnSecondaryLight = Color(0xFFFFFFFF)
val GlacierContainerLight = Color(0xFFE0F2FE)
val GlacierOnContainerLight = Color(0xFF075985)

val SandTertiaryLight = Color(0xFFD97706)
val SandOnTertiaryLight = Color(0xFFFFFFFF)
val SandContainerLight = Color(0xFFFEF3C7)
val SandOnContainerLight = Color(0xFF78350F)

val StoneBackgroundLight = Color(0xFFF4F7F6)
val StoneSurfaceLight = Color(0xFFFFFFFF)
val StoneSurfaceVariantLight = Color(0xFFE9F0ED)
val StoneOutlineLight = Color(0xFFCBD5E1)
val StoneOnSurfaceLight = Color(0xFF0F172A)
val StoneOnSurfaceVariantLight = Color(0xFF475569)

// Původní barvy z Pulse4 pro kompatibilitu
val Pulse4SkyBlue = GlacierSecondaryDark
val Pulse4Emerald = SagePrimaryDark
val Pulse4Amber = SandTertiaryDark
val Pulse4Slate = MutedText
val Pulse4Border = MineralOutlineDark
