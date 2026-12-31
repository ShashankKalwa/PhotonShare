package app.photonshare.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import app.photonshare.R
import com.google.android.material.button.MaterialButton

/**
 * Cohesive PhotonShare Material 3 view builders using exact brand colors and 24dp card geometry.
 */
object UiKit {
    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun roundedBg(fill: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * 2.5f
            setColor(fill)
            if (strokeDp > 0) setStroke(strokeDp * 2, strokeColor)
        }
    }

    fun col(ctx: Context, res: Int): Int = ContextCompat.getColor(ctx, res)

    fun title(ctx: Context, text: String, center: Boolean = false): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 27f
        setTypeface(null, Typeface.BOLD)
        setTextColor(col(ctx, R.color.ps_text_primary))
        gravity = if (center) Gravity.CENTER else Gravity.START
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(ctx, 10)
            bottomMargin = dp(ctx, 6)
        }
    }

    fun subtitle(ctx: Context, text: String, center: Boolean = false, colorRes: Int = R.color.ps_text_muted): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 14f
        setTextColor(col(ctx, colorRes))
        gravity = if (center) Gravity.CENTER else Gravity.START
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 12) }
    }

    fun spacer(ctx: Context, heightDp: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, heightDp))
    }

    fun heroCard(
        ctx: Context,
        heading: String,
        body: String,
        isPrimary: Boolean,
        center: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = if (center) Gravity.CENTER else Gravity.START
        val bg = if (isPrimary) col(ctx, R.color.ps_primary_soft) else col(ctx, R.color.ps_surface_raised)
        val fg = if (isPrimary) col(ctx, R.color.ps_primary_soft_ink) else col(ctx, R.color.ps_text_primary)
        val subFg = if (isPrimary) fg else col(ctx, R.color.ps_text_muted)
        background = roundedBg(bg, 24, if (isPrimary) Color.TRANSPARENT else col(ctx, R.color.ps_border), if (isPrimary) 0 else 1)
        setPadding(dp(ctx, 22), dp(ctx, if (center) 32 else 26), dp(ctx, 22), dp(ctx, if (center) 32 else 26))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 14) }

        addView(TextView(ctx).apply {
            text = heading
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(fg)
        })
        if (body.isNotEmpty()) {
            addView(TextView(ctx).apply {
                text = body
                textSize = 13.5f
                setTextColor(subFg)
                alpha = if (isPrimary) 0.85f else 1f
                setPadding(0, dp(ctx, 6), 0, 0)
            })
        }
    }

    fun infoRow(
        ctx: Context,
        heading: String,
        sub: String,
        monoSub: Boolean = false,
        onClick: (() -> Unit)? = null
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(col(ctx, R.color.ps_surface_raised), 16, col(ctx, R.color.ps_border), 1)
        setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 8) }

        addView(TextView(ctx).apply {
            text = heading
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(ctx, R.color.ps_text_primary))
        })
        if (sub.isNotEmpty()) {
            addView(TextView(ctx).apply {
                text = sub
                textSize = 12.5f
                setTextColor(col(ctx, R.color.ps_text_muted))
                if (monoSub) typeface = Typeface.MONOSPACE
                setPadding(0, dp(ctx, 2), 0, 0)
            })
        }
    }

    fun primaryButton(ctx: Context, label: String, enabled: Boolean = true, onClick: () -> Unit): MaterialButton =
        MaterialButton(ctx).apply {
            text = label
            isAllCaps = false
            isEnabled = enabled
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            cornerRadius = dp(ctx, 26)
            minimumHeight = dp(ctx, 52)
            backgroundTintList = ContextCompat.getColorStateList(ctx, R.color.ps_primary_soft)
            setTextColor(col(ctx, R.color.ps_primary_soft_ink))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8) }
            setOnClickListener { onClick() }
        }

    fun secondaryButton(ctx: Context, label: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(ctx).apply {
            text = label
            isAllCaps = false
            textSize = 14.5f
            cornerRadius = dp(ctx, 26)
            minimumHeight = dp(ctx, 48)
            backgroundTintList = ContextCompat.getColorStateList(ctx, R.color.ps_surface_raised)
            setTextColor(col(ctx, R.color.ps_text_primary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8) }
            setOnClickListener { onClick() }
        }

    fun textButton(ctx: Context, label: String, danger: Boolean = false, onClick: () -> Unit): Button =
        MaterialButton(ctx).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            strokeWidth = 0
            elevation = 0f
            stateListAnimator = null
            rippleColor = ColorStateList.valueOf(Color.argb(32, 79, 53, 210))
            setTextColor(col(ctx, if (danger) R.color.ps_danger else R.color.ps_primary_soft))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 4) }
            setOnClickListener { onClick() }
        }

    fun passwordField(ctx: Context, hint: String, initial: String = ""): EditText = EditText(ctx).apply {
        this.hint = hint
        setText(initial)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setTextColor(col(ctx, R.color.ps_text_primary))
        setHintTextColor(col(ctx, R.color.ps_text_muted))
        background = roundedBg(col(ctx, R.color.ps_surface), 12, col(ctx, R.color.ps_border), 1)
        setPadding(dp(ctx, 14), dp(ctx, 14), dp(ctx, 14), dp(ctx, 14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 10) }
    }

    fun qrStage(ctx: Context, bitmap: Bitmap?, contentDesc: String = "PhotonShare QR code"): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedBg(Color.WHITE, 16)
            setPadding(dp(ctx, 16), dp(ctx, 16), dp(ctx, 16), dp(ctx, 16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8); bottomMargin = dp(ctx, 12) }

            addView(ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 290), dp(ctx, 290))
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = contentDesc
                if (bitmap != null) setImageBitmap(bitmap)
            })
        }

    /**
     * Pure-white multi-QR stage supporting 1, 2, or 4 simultaneous codes with quiet zones
     * and zero animations/fades so camera scanning stays tear-free.
     */
    fun qrGridStage(ctx: Context, gridCount: Int, bitmaps: List<Bitmap?>): Pair<LinearLayout, List<ImageView>> {
        val views = mutableListOf<ImageView>()
        val outer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedBg(Color.WHITE, 16)
            val pad = when (gridCount) {
                4 -> 2
                1 -> 16
                else -> 8
            }
            setPadding(dp(ctx, pad), dp(ctx, pad), dp(ctx, pad), dp(ctx, pad))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(ctx, 8); bottomMargin = dp(ctx, 12) }
        }

        if (gridCount == 1) {
            val iv = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 310), dp(ctx, 310))
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "PhotonShare encrypted QR code"
                bitmaps.getOrNull(0)?.let { setImageBitmap(it) }
            }
            views.add(iv)
            outer.addView(iv)
        } else if (gridCount == 2) {
            // Stack 2 QRs vertically on tall portrait phone screens so each QR stays large and clear
            for (idx in 0 until 2) {
                val iv = ImageView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(ctx, 320)
                    ).apply {
                        if (idx > 0) topMargin = dp(ctx, 12)
                    }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = "PhotonShare encrypted QR code ${idx + 1} of 2"
                    bitmaps.getOrNull(idx)?.let { setImageBitmap(it) }
                }
                views.add(iv)
                outer.addView(iv)
            }
        } else {
            // SuperFast 2×2: edge-to-edge with minimal 2dp gap and adjustViewBounds so squares stay flush
            val rows = 2
            val cols = 2
            for (r in 0 until rows) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { if (r > 0) topMargin = dp(ctx, 2) }
                }
                for (col in 0 until cols) {
                    val idx = r * cols + col
                    val iv = ImageView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (col > 0) marginStart = dp(ctx, 2)
                        }
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = "PhotonShare encrypted QR code ${idx + 1} of $gridCount"
                        bitmaps.getOrNull(idx)?.let { setImageBitmap(it) }
                    }
                    views.add(iv)
                    row.addView(iv)
                }
                outer.addView(row)
            }
        }
        return outer to views
    }

    fun progressBar(ctx: Context, progress: Int, cyan: Boolean = false): ProgressBar =
        ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            this.progress = progress.coerceIn(0, 100)
            progressTintList = ContextCompat.getColorStateList(ctx, if (cyan) R.color.ps_cyan else R.color.ps_primary_soft)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(ctx, 12)
            ).apply { topMargin = dp(ctx, 8); bottomMargin = dp(ctx, 8) }
        }
}
