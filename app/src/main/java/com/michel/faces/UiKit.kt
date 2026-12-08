package com.michel.faces

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Always-square cell for the photo grids. */
open class Square(c: Context) : FrameLayout(c) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

class UiKit(private val a: Activity) {
    val night = (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    val bg = if (night) 0xFF0B1020.toInt() else 0xFFF4F5FB.toInt()
    val card = if (night) 0xFF161C2E.toInt() else 0xFFFFFFFF.toInt()
    val fg = if (night) 0xFFF1F5F9.toInt() else 0xFF0F172A.toInt()
    val sub = if (night) 0xFF94A3B8.toInt() else 0xFF64748B.toInt()
    val line = if (night) 0xFF2A3350.toInt() else 0xFFE2E8F0.toInt()
    val accent = 0xFF6366F1.toInt()
    val accentSoft = if (night) 0xFF262B55.toInt() else 0xFFE0E7FF.toInt()
    val danger = 0xFFEF4444.toInt()
    val dangerSoft = if (night) 0xFF3B1820.toInt() else 0xFFFEE2E2.toInt()
    val ok = 0xFF22C55E.toInt()

    fun dp(v: Int): Int = (v * a.resources.displayMetrics.density).toInt()

    fun round(color: Int, r: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
        if (stroke > 0) setStroke(dp(stroke), strokeColor)
    }

    fun oval(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    fun vbox() = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    fun hbox() = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    fun text(s: CharSequence, size: Float = 15f, color: Int = fg, bold: Boolean = false) = TextView(a).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        textDirection = View.TEXT_DIRECTION_ANY_RTL
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setLineSpacing(0f, 1.15f)
    }

    /** kind: 0 = main, 1 = soft, 2 = danger */
    fun button(label: String, kind: Int = 0, onClick: () -> Unit) = Button(a).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        stateListAnimator = null
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(14), dp(13), dp(14), dp(13))
        when (kind) {
            0 -> { background = round(accent, 14); setTextColor(0xFFFFFFFF.toInt()) }
            1 -> { background = round(accentSoft, 14); setTextColor(if (night) 0xFFC7D2FE.toInt() else 0xFF3730A3.toInt()) }
            else -> { background = round(dangerSoft, 14); setTextColor(danger) }
        }
        setOnClickListener { onClick() }
    }

    fun chip(label: String, selected: Boolean = false, onClick: () -> Unit) = TextView(a).apply {
        text = label
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = if (selected) round(accent, 20) else round(card, 20, 1, line)
        setTextColor(if (selected) 0xFFFFFFFF.toInt() else fg)
        setOnClickListener { onClick() }
    }

    fun card() = vbox().apply {
        background = round(card, 18)
        setPadding(dp(16), dp(14), dp(16), dp(16))
    }

    fun avatar(pid: Long, name: String, sizeDp: Int): View {
        val f = Engine.avatarFile(pid)
        val s = dp(sizeDp)
        val bmp = if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
        val v: View = if (bmp != null) {
            ImageView(a).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
        } else {
            TextView(a).apply {
                text = name.trim().take(1)
                gravity = Gravity.CENTER
                textSize = sizeDp / 2.4f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFFFFFFFF.toInt())
                background = oval(accent)
            }
        }
        v.layoutParams = LinearLayout.LayoutParams(s, s)
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        v.clipToOutline = true
        return v
    }

    fun toast(s: String) = Toast.makeText(a, s, Toast.LENGTH_SHORT).show()
}

/** Adds [v] to this LinearLayout with simple params. */
fun LinearLayout.add(
    v: View,
    top: Int = 0,
    w: Int = ViewGroup.LayoutParams.MATCH_PARENT,
    h: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
    weight: Float = 0f
): View {
    val d = resources.displayMetrics.density
    val lp = LinearLayout.LayoutParams(w, h, weight)
    lp.topMargin = (top * d).toInt()
    addView(v, lp)
    return v
}
