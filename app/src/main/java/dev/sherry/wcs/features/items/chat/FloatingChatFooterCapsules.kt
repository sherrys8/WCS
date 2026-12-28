package dev.sherry.wcs.features.items.chat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.core.view.isVisible
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Structural view references inside WeChat's ChatFooter. Located by layout role rather than
 * resource IDs so the separated capsule layout survives WeChat version changes.
 */
internal data class FooterCapsuleRefs(
    val footer: ViewGroup,
    val rootContainer: ViewGroup?,
    val topAreaView: View?,
    val mainFooterContainer: ViewGroup?,
    val inputRowContainer: ViewGroup?,
    val inputRowBar: LinearLayout?,
    val centerSlot: View?,
    val inputEditPill: ViewGroup?,
    val inputEditText: View?,
    val voiceRecordButton: Button?,
    val voiceButton: View?,
    val emojiButton: View?,
    val plusButton: View?,
    val sendButton: Button?,
    val bottomSpacer: View?,
    val chatFooterBottom: ViewGroup?,
)

internal object FooterCapsuleResolver {

    fun resolve(footer: ViewGroup): FooterCapsuleRefs {
        val descendants = descendantsOf(footer)
        val chatFooterBottom = descendants.firstOrNull {
            it.javaClass.name.endsWith("ChatFooterBottom")
        } as? ViewGroup
        val maxHeightScroll = descendants.firstOrNull {
            it.javaClass.name.endsWith("MaxHeightScrollView")
        } as? ViewGroup
        // 面板被搬到 footer 根目录后, chatFooterBottom 本身也是 footer 的直接子 View;
        // 必须按输入行所在的容器定位 rootContainer, 否则会误选面板而漏清输入行的原生背景。
        val rootContainer = (0 until footer.childCount)
            .map(footer::getChildAt)
            .filterIsInstance<ViewGroup>()
            .firstOrNull { child ->
                child !== chatFooterBottom &&
                    (maxHeightScroll == null || isDescendantOrSelf(child, maxHeightScroll))
            }
        val inputEditText = maxHeightScroll?.let { scroll ->
            descendantsOf(scroll).firstOrNull { it.javaClass.name.contains("MMFlexEditText") }
                ?: descendantsOf(scroll).firstOrNull { it is EditText }
        }
        val inputEditPill = inputEditText?.parent as? ViewGroup
        val inputRowBar = maxHeightScroll?.let(::findInputRowBar)
        val inputRowContainer = inputRowBar?.parent as? ViewGroup
        val rawPanelParent = chatFooterBottom?.parent as? ViewGroup
        val mainFooterContainer = if (rawPanelParent != null && rawPanelParent !== rootContainer) {
            rawPanelParent
        } else {
            (inputRowContainer?.parent as? ViewGroup) ?: rawPanelParent
        }
        val topAreaView = if (rootContainer != null && mainFooterContainer != null) {
            (0 until rootContainer.childCount)
                .map(rootContainer::getChildAt)
                .firstOrNull { it !== mainFooterContainer && it.top <= mainFooterContainer.top }
        } else {
            null
        }

        var centerSlot: View? = null
        var voiceRecordButton: Button? = null
        var voiceButton: View? = null
        var emojiButton: View? = null
        var plusButton: View? = null
        var sendButton: Button? = null
        if (inputRowBar != null && inputRowBar.childCount >= 3) {
            val childCount = inputRowBar.childCount
            val leftChild = inputRowBar.getChildAt(0)
            val emojiChild = inputRowBar.getChildAt(childCount - 2)
            val lastChild = inputRowBar.getChildAt(childCount - 1)

            voiceButton = firstDescendant(leftChild) { it is ImageButton && it.isShown }
                ?: firstDescendant(leftChild) { it is ImageButton }
            emojiButton = firstDescendant(emojiChild) { it is ImageButton && it.isShown }
                ?: firstDescendant(emojiChild) { it is ImageButton }
            plusButton = firstDescendant(lastChild) { it is ImageButton && it.isShown }
                ?: firstDescendant(lastChild) { it is ImageButton }
            sendButton = firstDescendant(lastChild) { it is Button } as? Button

            centerSlot = (0 until childCount)
                .map(inputRowBar::getChildAt)
                .firstOrNull { isDescendantOrSelf(it, maxHeightScroll) }
            voiceRecordButton = (0 until childCount - 1)
                .map(inputRowBar::getChildAt)
                .asSequence()
                .mapNotNull { child ->
                    when {
                        child is Button -> child
                        child === centerSlot -> firstDescendant(child) { it is Button } as? Button
                        else -> null
                    }
                }
                .firstOrNull()
        }

        val bottomSpacer = mainFooterContainer?.let { container ->
            val panelIndex = container.indexOfChild(chatFooterBottom)
            val panelBefore = if (panelIndex > 0) {
                (panelIndex - 1 downTo 0).asSequence()
                    .map(container::getChildAt)
                    .firstOrNull(::isBottomSpacerCandidate)
            } else {
                null
            }
            panelBefore ?: (container.childCount - 1 downTo 0).asSequence()
                .map(container::getChildAt)
                .firstOrNull { it !== inputRowContainer && it !== footer && isBottomSpacerCandidate(it) }
        }

        return FooterCapsuleRefs(
            footer = footer,
            rootContainer = rootContainer,
            topAreaView = topAreaView,
            mainFooterContainer = mainFooterContainer,
            inputRowContainer = inputRowContainer,
            inputRowBar = inputRowBar,
            centerSlot = centerSlot,
            inputEditPill = inputEditPill,
            inputEditText = inputEditText,
            voiceRecordButton = voiceRecordButton,
            voiceButton = voiceButton,
            emojiButton = emojiButton,
            plusButton = plusButton,
            sendButton = sendButton,
            bottomSpacer = bottomSpacer,
            chatFooterBottom = chatFooterBottom,
        )
    }

    private fun findInputRowBar(maxHeightScroll: View): LinearLayout? {
        var current: View? = maxHeightScroll.parent as? View
        var depth = 0
        while (current is ViewGroup && depth < 6) {
            if (current is LinearLayout &&
                current.orientation == LinearLayout.HORIZONTAL &&
                current.childCount >= 3
            ) {
                val hasLeftIcon = firstDescendant(current.getChildAt(0)) { it is ImageButton } != null
                val hasRightControl = firstDescendant(current.getChildAt(current.childCount - 1)) {
                    it is ImageButton || it is Button
                } != null
                if (hasLeftIcon && hasRightControl) return current
            }
            current = current.parent as? View
            depth++
        }
        return null
    }

    private fun isBottomSpacerCandidate(view: View): Boolean =
        view !is ViewGroup && view.height <= 24 && view.width >= 24

    private fun descendantsOf(view: View): List<View> {
        val result = ArrayList<View>()
        fun visit(current: View) {
            if (current is ViewGroup) {
                for (i in 0 until current.childCount) {
                    val child = current.getChildAt(i)
                    result.add(child)
                    visit(child)
                }
            }
        }
        visit(view)
        return result
    }

    private fun firstDescendant(view: View?, predicate: (View) -> Boolean): View? {
        if (view == null) return null
        if (predicate(view)) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                firstDescendant(view.getChildAt(i), predicate)?.let { return it }
            }
        }
        return null
    }

    private fun isDescendantOrSelf(ancestor: View?, target: View?): Boolean {
        if (ancestor == null || target == null) return false
        var current: View? = target
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }
}

/** One rounded capsule drawn behind the native ChatFooter controls. */
internal data class FooterCapsule(val rect: RectF, val cornerRadiusPx: Float)

/** Computes separated capsule bounds from the real positions of WeChat's input row controls. */
internal object FooterCapsuleLayout {

    fun compute(
        refs: FooterCapsuleRefs,
        cornerRadiusDp: Int,
        panelAbove: Boolean,
        density: Float,
    ): List<FooterCapsule> {
        val footer = refs.footer
        val rowBar = refs.inputRowBar
        if (rowBar == null || footer.width <= 0 || footer.height <= 0 || !rowBar.isShown) {
            return emptyList()
        }
        val footerLoc = IntArray(2)
        footer.getLocationInWindow(footerLoc)
        fun boundsOf(view: View): RectF {
            val loc = IntArray(2)
            view.getLocationInWindow(loc)
            val left = (loc[0] - footerLoc[0]).toFloat()
            val top = (loc[1] - footerLoc[1]).toFloat()
            return RectF(left, top, left + view.width, top + view.height)
        }
        fun visible(view: View?): View? =
            view?.takeIf { it.isShown && it.visibility == View.VISIBLE && it.width > 0 && it.height > 0 }

        val voiceBtn = visible(refs.voiceButton)
        val emojiBtn = visible(refs.emojiButton)
        val plusBtn = visible(refs.plusButton)
        val sendBtn = visible(refs.sendButton)
        val centerTarget = visible(refs.voiceRecordButton) ?: visible(refs.inputEditPill)
        val centerRect = centerTarget?.let(::boundsOf)
        val rowBottom = centerRect?.bottom
            ?: voiceBtn?.let { boundsOf(it).bottom + (4f * density).roundToInt() }
            ?: boundsOf(rowBar).bottom
        val pillHeight = when {
            centerRect != null && centerRect.height() in (32f * density)..(48f * density) ->
                centerRect.height()
            else -> 40f * density
        }
        val pillTop = rowBottom - pillHeight
        val pillCorner = (pillHeight / 2f).coerceAtMost(cornerRadiusDp * density)
        val gapPx = 6f * density
        val width = footer.width.toFloat()
        val height = footer.height.toFloat()
        val result = ArrayList<FooterCapsule>(4)

        if (voiceBtn != null) {
            val cx = boundsOf(voiceBtn).centerX()
            val left = (cx - pillHeight / 2f).coerceAtLeast(0f)
            result.add(
                FooterCapsule(
                    RectF(left, pillTop, left + pillHeight, rowBottom),
                    pillCorner,
                )
            )
        }

        var rightEnd = 0f
        if (emojiBtn != null && plusBtn != null && sendBtn == null) {
            val eb = boundsOf(emojiBtn)
            val pb = boundsOf(plusBtn)
            val padSide = pillHeight * 0.50f
            var left = eb.centerX() - padSide
            var right = pb.centerX() + padSide
            if (right > width) {
                val shift = right - width
                right -= shift
                left -= shift
            }
            result.add(FooterCapsule(RectF(left, pillTop, right, rowBottom), pillCorner))
            rightEnd = left
        } else if (emojiBtn != null) {
            val cx = boundsOf(emojiBtn).centerX()
            val left = (cx - pillHeight / 2f).coerceAtLeast(0f)
            result.add(
                FooterCapsule(
                    RectF(left, pillTop, left + pillHeight, rowBottom),
                    pillCorner,
                )
            )
            rightEnd = left
        } else if (plusBtn != null && sendBtn == null) {
            val cx = boundsOf(plusBtn).centerX()
            val right = (cx + pillHeight / 2f).coerceAtMost(width)
            result.add(
                FooterCapsule(
                    RectF(right - pillHeight, pillTop, right, rowBottom),
                    pillCorner,
                )
            )
            rightEnd = right - pillHeight
        }

        var sendLeft = width
        if (sendBtn != null) {
            val sb = boundsOf(sendBtn)
            val hPad = 2f * density
            var left = maxOf(sb.left - hPad, 0f)
            var right = minOf(sb.right + hPad, width)
            if (right - left < pillHeight) {
                val cx = sb.centerX()
                left = (cx - pillHeight / 2f).coerceAtLeast(0f)
                right = minOf(left + pillHeight, width)
                left = maxOf(right - pillHeight, 0f)
            }
            if (rightEnd > 0f && left < rightEnd + gapPx) {
                val overlap = rightEnd + gapPx - left
                val shiftRight = minOf(overlap, (width - right).coerceAtLeast(0f))
                left += shiftRight
                right += shiftRight
                if (left < rightEnd + gapPx) {
                    left = rightEnd + gapPx
                }
            }
            if (right > left + 20f * density) {
                result.add(FooterCapsule(RectF(left, pillTop, right, rowBottom), pillCorner))
                sendLeft = left
            }
        }

        if (centerRect != null) {
            val minLeft = if (voiceBtn != null) {
                boundsOf(voiceBtn).centerX() + pillHeight / 2f + gapPx
            } else {
                0f
            }
            val maxRight = when {
                rightEnd > 0f -> rightEnd - gapPx
                sendLeft < width -> sendLeft - gapPx
                else -> width
            }
            val left = maxOf(centerRect.left, minLeft)
            val right = minOf(centerRect.right, maxRight)
            if (right > left + 24f * density) {
                val top = minOf(centerRect.top, pillTop)
                val bottom = maxOf(centerRect.bottom, rowBottom)
                result.add(
                    FooterCapsule(
                        RectF(left, top, right, bottom),
                        ((bottom - top) / 2f).coerceAtMost(cornerRadiusDp * density),
                    )
                )
            }
        }

        if (panelAbove) {
            refs.chatFooterBottom?.takeIf { it.isShown && it.visibility == View.VISIBLE && it.height > 0 }?.let { panel ->
                val pr = boundsOf(panel)
                val pTop = maxOf(pr.top, 0f)
                val pBottom = minOf(pr.bottom - gapPx, height)
                if (pBottom > pTop + 2f) {
                    result.add(
                        FooterCapsule(
                            RectF(0f, pTop, width, pBottom),
                            ((pBottom - pTop) / 2f).coerceAtMost(cornerRadiusDp * density),
                        )
                    )
                }
            }
        }
        return result
    }
}

/** Draws the separated capsules behind WeChat's transparent input row. */
internal class FooterCapsuleDecorationView(context: Context) : View(context) {

    private val capsules = ArrayList<FooterCapsule>()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var surfaceColor = Color.TRANSPARENT
    private var shadowRadius = 0f
    private var shadowOffsetY = 0f
    private var shadowColor = Color.TRANSPARENT
    private var strokeWidth = 0f
    private var strokeColor = Color.TRANSPARENT

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    fun shadowPadding(elevationPx: Float): Int =
        (elevationPx * 1.5f + elevationPx * 0.5f + 2f).roundToInt().coerceAtLeast(1)

    /**
     * 测量阶段必须报 0 尺寸：这张覆盖层只是画在输入控件下方，不能撑大 ChatFooter。
     * 否则微信自己的高度计算会把它计入悬浮高度，形成每帧放大的正反馈（输入框持续上移 /
     * 聊天内容被顶出屏幕）。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(0, 0)
    }

    /** 父容器按 0 测量值回传 (0,0,0,0) 时忽略, 保住 layoutFor 手动展开的尺寸。 */
    override fun layout(l: Int, t: Int, r: Int, b: Int) {
        if (r - l <= 0 && b - t <= 0 && width > 0 && height > 0) return
        super.layout(l, t, r, b)
    }

    /** 布局完成后由宿主手动扩到 footer 全尺寸 + 阴影留白，不参与父容器的测量与排版。 */
    fun layoutFor(footer: View, shadowPadding: Int) {
        val left = -shadowPadding
        val top = -shadowPadding
        val right = footer.width + shadowPadding
        val bottom = footer.height + shadowPadding
        if (this.left != left || this.top != top || this.right != right || this.bottom != bottom) {
            layout(left, top, right, bottom)
        }
    }

    fun update(
        next: List<FooterCapsule>,
        offset: Float,
        elevationPx: Float,
        density: Float,
        darkMode: Boolean,
    ) {
        val nextShadowRadius = elevationPx * 1.5f
        val nextShadowOffsetY = elevationPx * 0.5f
        val nextShadowColor = if (darkMode) 0x66000000.toInt() else 0x3D000000
        val nextSurface = if (darkMode) 0xE0242424.toInt() else 0xE0F7F7F7.toInt()
        val nextStrokeWidth = density.coerceAtLeast(1f)
        val nextStrokeColor = if (darkMode) 0x30FFFFFF.toInt() else 0x38FFFFFF.toInt()

        if (capsules.size == next.size &&
            surfaceColor == nextSurface &&
            shadowRadius == nextShadowRadius &&
            shadowOffsetY == nextShadowOffsetY &&
            shadowColor == nextShadowColor &&
            strokeWidth == nextStrokeWidth &&
            strokeColor == nextStrokeColor &&
            next.indices.all { index ->
                val a = capsules[index]
                val b = next[index]
                a.cornerRadiusPx == b.cornerRadiusPx &&
                    a.rect.left + offset == b.rect.left &&
                    a.rect.top + offset == b.rect.top &&
                    a.rect.right + offset == b.rect.right &&
                    a.rect.bottom + offset == b.rect.bottom
            }
        ) {
            return
        }
        capsules.clear()
        next.forEach { capsule ->
            capsules.add(
                FooterCapsule(
                    RectF(
                        capsule.rect.left + offset,
                        capsule.rect.top + offset,
                        capsule.rect.right + offset,
                        capsule.rect.bottom + offset,
                    ),
                    capsule.cornerRadiusPx,
                )
            )
        }
        surfaceColor = nextSurface
        shadowRadius = nextShadowRadius
        shadowOffsetY = nextShadowOffsetY
        shadowColor = nextShadowColor
        strokeWidth = nextStrokeWidth
        strokeColor = nextStrokeColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (shadowRadius > 0f) {
            shadowPaint.color = surfaceColor
            shadowPaint.setShadowLayer(shadowRadius, 0f, shadowOffsetY, shadowColor)
            drawCapsules(canvas, shadowPaint)
            shadowPaint.clearShadowLayer()
        }
        // 阴影 pass 已用 surfaceColor 填充过胶囊, 不再重复画一遍, 避免表面过于不透明。
        if (shadowRadius <= 0f) {
            fillPaint.color = surfaceColor
            drawCapsules(canvas, fillPaint)
        }
        if (strokeWidth > 0f) {
            strokePaint.strokeWidth = strokeWidth
            strokePaint.color = strokeColor
            drawCapsules(canvas, strokePaint)
        }
    }

    private fun drawCapsules(canvas: Canvas, paint: Paint) {
        capsules.forEach { capsule ->
            val r = capsule.cornerRadiusPx.coerceAtMost(capsule.rect.height() / 2f)
            canvas.drawRoundRect(capsule.rect, r, r, paint)
        }
    }
}
