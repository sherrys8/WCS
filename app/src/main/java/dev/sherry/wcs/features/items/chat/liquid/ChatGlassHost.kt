package dev.sherry.wcs.features.items.chat.liquid

import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.blur.Backdrop

/** 单个胶囊在宿主坐标系中的位置（已含阴影留白偏移）。 */
@Immutable
internal data class ChatGlassCapsule(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val cornerRadiusPx: Float,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

@Immutable
internal data class ChatGlassConfig(
    val enabled: Boolean = true,
    val blurRadius: Int = 6,
    val refraction: Int = 14,
    val glassAlpha: Int = 24,
    val dispersion: Boolean = false,
)

@Immutable
internal data class ChatGlassShadow(
    val radiusDp: Float = 8f,
    val alphaLight: Float = 0.09f,
    val alphaDark: Float = 0.30f,
)

@Immutable
internal data class ChatGlassRenderState(
    val capsules: List<ChatGlassCapsule> = emptyList(),
    val config: ChatGlassConfig = ChatGlassConfig(),
    val shadow: ChatGlassShadow = ChatGlassShadow(),
    val band: ChatBackdropBand = ChatBackdropBand.TOP,
    val sourceView: View? = null,
    val scrollTrackView: View? = null,
    val fillColorArgb: Int = AndroidColor.rgb(237, 237, 237),
    val isDark: Boolean = false,
    val refreshToken: Int = 0,
)

/**
 * 嵌入微信原生标题栏/输入栏的 Compose 玻璃叠层宿主。
 *
 * 与 WCS 现有的纯 View 装饰层互斥使用：API 33+ 始终由此宿主绘制胶囊，
 * 关闭液态玻璃时仅关闭 backdrop + 折射并改用 fallbackSurfaceBrush (84%/80% 渐变)
 * 透出背景聊天文字，与 Hchat 行为一致；旧 View 装饰层仅作 API < 33 兜底。
 */
internal class ChatGlassHost(
    context: Context,
    private val zeroMeasure: Boolean = false,
) : FrameLayout(context) {
    private val owner = ChatEmbeddedComposeOwner()
    private val composeView = ComposeView(context).apply {
        clipChildren = false
        clipToPadding = false
    }
    private var renderState by mutableStateOf(ChatGlassRenderState())

    init {
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        owner.install(this)
        addView(
            composeView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        owner.installComposition(composeView)
        composeView.setContent {
            ChatGlassLayer(renderState)
        }
    }

    fun render(next: ChatGlassRenderState) {
        renderState = next
    }

    fun destroy() {
        owner.destroy()
        composeView.disposeComposition()
        removeAllViews()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        owner.attach()
    }

    /**
     * 底栏使用时必须对外报 0 尺寸: 否则装饰层会进入 ChatFooter 高度计算,
     * 重现 995e44d 的白屏 / 输入框上移。ComposeView 由 layout() 显式精确测量。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (zeroMeasure) {
            setMeasuredDimension(0, 0)
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    /** ViewGroup.layout 是 final: 父容器按 0×0 排版时忽略, 实际几何由 [layoutFor] 公开 API 展开。 */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (zeroMeasure) {
            if (r - l > 0 && b - t > 0) layoutComposeView(r - l, b - t)
            return
        }
        super.onLayout(changed, l, t, r, b)
    }

    private fun layoutComposeView(w: Int, h: Int) {
        composeView.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
        composeView.layout(0, 0, w, h)
    }

    /** 与 [FooterCapsuleDecorationView.layoutFor] 同步展开, 不参与父容器测量与排版。 */
    fun layoutFor(footer: View, shadowPadding: Int) {
        val left = -shadowPadding
        val top = -shadowPadding
        val right = footer.width + shadowPadding
        val bottom = footer.height + shadowPadding
        if (this.left != left || this.top != top || this.right != right || this.bottom != bottom) {
            setLeftTopRightBottom(left, top, right, bottom)
            if (zeroMeasure) layoutComposeView(right - left, bottom - top)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false
    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false
    override fun onTouchEvent(event: MotionEvent?): Boolean = false
}

/** 从 ChattingUILayout 中解析玻璃背景捕获源与滚动监听视图。 */
internal fun findChatGlassSources(layout: View): Pair<View?, View?> {
    var content: View? = null
    var scroll: View? = null
    fun visit(view: View) {
        if (content == null && view is ViewGroup &&
            view.javaClass.name.endsWith("ChattingContent")
        ) {
            content = view
        }
        val isScroll = (view is AbsListView) || view.javaClass.name.endsWith("RecyclerView")
        if (isScroll && (scroll == null || view.width * view.height >
                (scroll?.width ?: 0) * (scroll?.height ?: 0))
        ) {
            scroll = view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
    }
    visit(layout)
    return (content ?: layout) to scroll
}

@Composable
private fun ChatGlassLayer(state: ChatGlassRenderState) {
    if (state.capsules.isEmpty()) return
    val effectiveGlass = state.config.enabled && Build.VERSION.SDK_INT >= 33 && state.sourceView != null
    val tintAlpha = (state.config.glassAlpha / 100f).coerceIn(0f, 1f)
    val topSurfaceColor = if (state.isDark) {
        Color(0xFF2C2C2E).copy(alpha = (tintAlpha * 0.92f).coerceIn(0.05f, 0.90f))
    } else {
        Color.White.copy(alpha = (tintAlpha * 0.88f).coerceIn(0.05f, 0.90f))
    }
    val bottomSurfaceColor = if (state.isDark) {
        Color(0xFF1C1C1E).copy(alpha = (tintAlpha * 0.62f).coerceIn(0.04f, 0.86f))
    } else {
        Color(0xFFF0F2F7).copy(alpha = (tintAlpha * 0.50f).coerceIn(0.04f, 0.86f))
    }
    val rimBrush = rememberChatLiquidGlassRimBrush(state.isDark)
    val surfaceBrush = rememberChatLiquidGlassSurfaceBrush(topSurfaceColor, bottomSurfaceColor)
    val fallbackSurfaceBrush = rememberChatFallbackSurfaceBrush(topSurfaceColor, bottomSurfaceColor)
    val glassParams = ChatLiquidGlassParams(
        blurRadiusDp = state.config.blurRadius,
        refractionDp = state.config.refraction,
        dispersion = state.config.dispersion,
    )
    val source = state.sourceView
    val backdrop: Backdrop? = if (effectiveGlass && source != null) {
        rememberOpaqueViewBackdrop(
            sourceView = source,
            scrollTrackView = state.scrollTrackView,
            fillColorArgb = state.fillColorArgb,
            blurRadiusDp = state.config.blurRadius,
            band = state.band,
            refreshToken = state.refreshToken,
        )
    } else {
        null
    }
    val highlight = if (effectiveGlass) {
        rememberChatLiquidGlassHighlight(alpha = if (state.isDark) 0.62f else 0.95f)
    } else {
        null
    }

    val density = LocalDensity.current
    Box(modifier = Modifier.fillMaxSize()) {
        state.capsules.forEach { capsule ->
            if (capsule.width <= 0 || capsule.height <= 0) return@forEach
            val shape = RoundedCornerShape(with(density) { capsule.cornerRadiusPx.toDp() })
            Box(
                modifier = Modifier
                    .offset { IntOffset(capsule.left, capsule.top) }
                    .width(with(density) { capsule.width.toDp() })
                    .height(with(density) { capsule.height.toDp() })
                    .graphicsLayer()
                    .chatLiquidGlassDropShadow(
                        shape = shape,
                        isDark = state.isDark,
                        shadowRadius = state.shadow.radiusDp.dp,
                        shadowAlphaLight = state.shadow.alphaLight,
                        shadowAlphaDark = state.shadow.alphaDark,
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .chatLiquidGlassBackground(
                            shape = shape,
                            backdrop = backdrop,
                            highlight = highlight,
                            params = glassParams,
                            surfaceBrush = surfaceBrush,
                            fallbackSurfaceBrush = fallbackSurfaceBrush,
                            rimBrush = rimBrush,
                            borderWidth = 0.7.dp,
                        ),
                )
            }
        }
    }
}
