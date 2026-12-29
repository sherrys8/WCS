package dev.sherry.wcs.features.items.chat

import android.view.View
import android.widget.ImageButton
import com.tencent.mm.pluginsdk.ui.chat.ChatFooter
import dev.sherry.wcs.R
import dev.sherry.wcs.dexkit.abc.IResolveDex
import dev.sherry.wcs.dexkit.dsl.dexMethod
import dev.sherry.wcs.features.api.ui.WeChatInputBarMenuApi
import dev.sherry.wcs.features.core.ApiFeature
import dev.sherry.wcs.features.core.FeatureCategoryIds
import dev.sherry.wcs.ui.utils.findViewsWhich

object ChatFooterHooks : ApiFeature(), IResolveDex {

    override val technicalId = "聊天输入栏钩子"
    override val nameRes = R.string.feature_chat_footer_hooks_name
    override val categoryIds = listOf(FeatureCategoryIds.API)
    override val descriptionRes = R.string.feature_chat_footer_hooks_description

    private val methodInitSmileyBtn by dexMethod {
        searchPackages("com.tencent.mm.pluginsdk.ui.chat")
        matcher {
            usingEqStrings("initSmileyBtn")
        }
    }

    override fun onEnable() {
        methodInitSmileyBtn.hookAfter {
            val chatFooter = thisObject as ChatFooter
            // 分体式悬浮底栏会在 ChatFooter 的 index 0 注入胶囊装饰层 / 玻璃宿主,
            // 不能再按 findViewByChildIndexes(0) 定位原生输入栏, 否则 WeImageButton 列表为空,
            // 长按「+」号菜单与语音 / 表情面板都会失效。改为在整棵子树中定位原生按钮。
            val imgButtons = chatFooter.findViewsWhich { view ->
                view.javaClass.simpleName == "WeImageButton"
            }.map { it as ImageButton }.toList()
            if (imgButtons.isEmpty()) return@hookAfter

            if (VoicePanel.isEnabled) {
                imgButtons.firstOrNull()?.setOnLongClickListener { view ->
                    VoicePanel.openPanel(view)
                    true
                }
            }

            if (StickerPanel.isEnabled) {
                imgButtons.getOrNull(1)?.setOnLongClickListener { v ->
                    StickerPanel.openPanel(v)
                    true
                }
            }

            val menuBtn = imgButtons.last()
            val sendBtn = runCatching { WeChatInputBarMenuApi.findSendButton(chatFooter) }.getOrNull()

            listOfNotNull(menuBtn, sendBtn).forEach {
                it.setOnLongClickListener { view ->
                    WeChatInputBarMenuApi.showMenu(view.context, chatFooter)
                    true
                }
            }
        }
    }
}
