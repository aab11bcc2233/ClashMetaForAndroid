package com.github.kr328.clash.design.view

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import androidx.annotation.AttrRes
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.databinding.ComponentLargeActionLabelBinding
import com.github.kr328.clash.design.util.*
import com.google.android.material.card.MaterialCardView

class LargeActionCard @JvmOverloads constructor(
    context: Context,
    attributeSet: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = 0
) : MaterialCardView(context, attributeSet, defStyleAttr) {
    private val binding = ComponentLargeActionLabelBinding
        .inflate(context.layoutInflater, this, true)

    var text: CharSequence?
        get() = binding.textView.text
        set(value) {
            binding.textView.text = value
        }

    var subtext: CharSequence?
        get() = binding.subtextView.text
        set(value) {
            binding.subtextView.text = value
        }

    // Optional third line under subtext; hidden while empty. Clicks on it
    // are consumed here and do not reach the card's own click listener.
    var detail: CharSequence?
        get() = binding.detailView.text
        set(value) {
            binding.detailView.text = value
            binding.detailView.visibility =
                if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

    // Optional fourth line under detail; hidden while empty. Not
    // clickable — taps fall through to the card.
    var extra: CharSequence?
        get() = binding.extraView.text
        set(value) {
            binding.extraView.text = value
            binding.extraView.visibility =
                if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

    fun setOnDetailClickListener(listener: (() -> Unit)?) {
        binding.detailView.setOnClickListener(
            if (listener == null) null else View.OnClickListener { listener() }
        )
        binding.detailView.isClickable = listener != null
    }

    var icon: Drawable?
        get() = binding.iconView.background
        set(value) {
            binding.iconView.background = value
        }

    init {
        context.resolveClickableAttrs(attributeSet, defStyleAttr) {
            isFocusable = focusable(true)
            isClickable = clickable(true)
            foreground = foreground() ?: context.selectableItemBackground
        }

        context.theme.obtainStyledAttributes(
            attributeSet,
            R.styleable.LargeActionCard,
            defStyleAttr,
            0
        ).apply {
            try {
                icon = getDrawable(R.styleable.LargeActionCard_icon)
                text = getString(R.styleable.LargeActionCard_text)
                subtext = getString(R.styleable.LargeActionCard_subtext)
                detail = getString(R.styleable.LargeActionCard_detail)
                extra = getString(R.styleable.LargeActionCard_extra)
            } finally {
                recycle()
            }
        }

        minimumHeight = context.getPixels(R.dimen.large_action_card_min_height)
        radius = context.getPixels(R.dimen.large_action_card_radius).toFloat()
        elevation = context.getPixels(R.dimen.large_action_card_elevation).toFloat()
        setCardBackgroundColor(context.resolveThemedColor(com.google.android.material.R.attr.colorSurface))
    }
}