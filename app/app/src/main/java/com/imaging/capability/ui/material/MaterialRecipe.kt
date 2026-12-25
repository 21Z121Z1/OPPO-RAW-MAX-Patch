package com.imaging.capability.ui.material

import android.graphics.Bitmap
import android.graphics.BlendMode
import com.imaging.capability.ui.components.BackdropBlurView
import com.imaging.capability.ui.coui.CouiBridge

/**
 * Unified modal backdrop recipe (settings space panel / full-screen About / full-screen Gallery).
 * Every surface pulls the official COUI dual color layers + blur radius from the single
 * [ColorOSMaterial.frostSpec] source and shares the first-party G2 corner weight.
 */
data class ModalBackdropRecipe(
    val baseColor: Int,
    val blurRadiusPx: Float,
    val c1: Int,
    val b1: BlendMode,
    val c2: Int,
    val b2: BlendMode,
    val dimColor: Int,
    val scrimColor: Int,
    val g2CornerWeight: Float,
)

/** Unified floating circle button / capsule recipe (ColorOS Gallery frosted accessory controls). */
data class FloatingControlRecipe(
    val overlayColor: Int,
    val strokeColor: Int,
    val iconTint: Int,
    val edgeAlpha: Float,
    val edgeWidthPx: Float,
    val g2CornerWeight: Float,
)

/** Alias so callers can use either `ModalSurface` or `MaterialRecipes.ModalSurface`. */
typealias ModalSurface = MaterialRecipes.ModalSurface

/**
 * Single source of truth for 集团影像能力's ColorOS 17 material recipes.
 * Colors are ARGB ints; blur radius is in px from the installed COUI runtime.
 */
object MaterialRecipes {
    enum class ModalSurface {
        /** Floating settings space panel. */
        PANEL,
        /** Full-screen About / license page. */
        FULLSCREEN_ABOUT,
        /** Full-screen Gallery picker / predictive-back gallery view. */
        FULLSCREEN_GALLERY,
    }

    /** Shared G2 corner weight (first-party COUI bottom bar / gallery material recipe). */
    const val G2_CORNER_WEIGHT = 2.0f

    /** Unified modal backdrop for all three modal surfaces. */
    fun modalBackdrop(
        bridge: CouiBridge.Bridge?,
        dark: Boolean,
        surface: ModalSurface = ModalSurface.PANEL,
    ): ModalBackdropRecipe {
        val frost = ColorOSMaterial.frostSpec(bridge, dark)
        val baseColor: Int
        val dimColor: Int
        val scrimColor: Int
        when (surface) {
            ModalSurface.PANEL -> {
                baseColor = if (dark) 0xFF202125.toInt() else 0xFFF3F4F6.toInt()
                dimColor = if (dark) 0x6B1C1D20 else 0x55F6F7FA
                scrimColor = if (dark) 0x57000000 else 0x28000000
            }
            ModalSurface.FULLSCREEN_ABOUT -> {
                baseColor = if (dark) 0xFF000000.toInt() else 0xFFF3F4F6.toInt()
                dimColor = if (dark) 0x591C1D20 else 0x45F6F7FA
                scrimColor = if (dark) 0x47000000 else 0x1F000000
            }
            ModalSurface.FULLSCREEN_GALLERY -> {
                baseColor = if (dark) 0xFF000000.toInt() else 0xFFF0F1F2.toInt()
                dimColor = if (dark) 0x731C1D20 else 0x40F6F7FA
                scrimColor = if (dark) 0x66000000 else 0x33000000
            }
        }
        return ModalBackdropRecipe(
            baseColor = baseColor,
            blurRadiusPx = frost.radiusPx,
            c1 = frost.c1,
            b1 = frost.b1,
            c2 = frost.c2,
            b2 = frost.b2,
            dimColor = dimColor,
            scrimColor = scrimColor,
            g2CornerWeight = G2_CORNER_WEIGHT,
        )
    }

    /**
     * Unified floating frosted circle button / capsule recipe calibrated to COUI 17
     * (`CouiTopAppBarButtonDefaults` / `CouiNavigationBarDefaults`):
     * - When [nativeBackdrop] is true (ColorOS native `OplusViewBackgroundRenderEffect` +
     *   `OplusMaterialUtil.setEdgeParams` active), keeps [overlayColor] ultra-light (14%–18%) so
     *   the real frosted backdrop blur & refraction shine through, and sets [strokeColor] to
     *   transparent so native edge glow is never double-stroked.
     * - When [nativeBackdrop] is false (non-ColorOS / AOSP fallback), supplies a high-contrast
     *   translucent fill + subtle rim stroke.
     */
    fun floatingControl(darkBg: Boolean, nativeBackdrop: Boolean = false): FloatingControlRecipe = FloatingControlRecipe(
        overlayColor = if (nativeBackdrop) {
            if (darkBg) 0x2416181C else 0x2EFFFFFF
        } else {
            if (darkBg) 0xB824272D.toInt() else 0xD4FFFFFF.toInt()
        },
        strokeColor = if (nativeBackdrop) {
            0x00000000
        } else {
            if (darkBg) 0x44FFFFFF else 0xEBFFFFFF.toInt()
        },
        iconTint = if (darkBg) 0xF5FFFFFF.toInt() else 0xEB1B1C1E.toInt(),
        edgeAlpha = if (darkBg) 0.72f else 0.24f,
        edgeWidthPx = 2.2f,
        g2CornerWeight = G2_CORNER_WEIGHT,
    )
}

/** Applies a [ModalBackdropRecipe] to a predictive-back snapshot backdrop view. */
fun BackdropBlurView.applyModalRecipe(recipe: ModalBackdropRecipe, backdrop: Bitmap?) {
    setBackgroundColor(recipe.baseColor)
    setFrostLayers(recipe.c1, recipe.b1, recipe.c2, recipe.b2)
    dimColor = recipe.dimColor
    backdropBitmap = backdrop
}
