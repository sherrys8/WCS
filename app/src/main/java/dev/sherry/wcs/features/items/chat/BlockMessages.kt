package dev.sherry.wcs.features.items.chat

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.sherry.wcs.R
import dev.sherry.wcs.dexkit.abc.IResolveDex
import dev.sherry.wcs.dexkit.dsl.dexMethod
import dev.sherry.wcs.features.api.core.WeApi
import dev.sherry.wcs.features.api.core.WeDatabaseApi
import dev.sherry.wcs.features.api.core.models.IWeContact
import dev.sherry.wcs.features.api.net.models.protobuf.AddMsgProto
import dev.sherry.wcs.features.api.net.models.protobuf.WeProto
import dev.sherry.wcs.features.core.ClickableFeature
import dev.sherry.wcs.features.core.FeatureCategoryIds
import dev.sherry.wcs.features.items.AtomicJsonConfigStore
import dev.sherry.wcs.features.items.AutomationContactSettingsSelector
import dev.sherry.wcs.features.items.AutomationKeywordMode
import dev.sherry.wcs.features.items.AutomationKeywordRule
import dev.sherry.wcs.features.items.MessageKind
import dev.sherry.wcs.ui.content.AlertDialogContent
import dev.sherry.wcs.ui.content.ContactsSelector
import dev.sherry.wcs.ui.content.Button
import dev.sherry.wcs.ui.content.TextButton
import dev.sherry.wcs.ui.content.m3.SegmentedColumn
import dev.sherry.wcs.ui.content.m3.SegmentedColumnScope
import dev.sherry.wcs.ui.content.m3.SwitchWidget
import dev.sherry.wcs.ui.utils.showComposeDialog
import dev.sherry.wcs.utils.WeLogger
import dev.sherry.wcs.utils.android.showToast
import dev.sherry.wcs.utils.fs.KnownPaths
import dev.sherry.wcs.utils.strings.isGroupChatWxId
import dev.ujhhgtg.reflekt.reflekt
import kotlinx.serialization.Serializable
import kotlin.io.path.div

/**
 * 屏蔽消息 — 在宿主把消息写入数据库并通知前丢弃匹配的消息（移植自 Hchat / WeKit）。
 *
 * 规则按会话作用域解析：群成员 > 会话（群或联系人）> 全局。`blockAll` 优先于一切；
 * 关闭作用域开关则完全放行；显式关闭 `block` 作为排除规则；否则按消息类型/关键词匹配。
 */
object BlockMessages : ClickableFeature(), IResolveDex {
    override val technicalId = "屏蔽消息"
    override val nameRes = R.string.feature_block_messages_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_block_messages_description

    private const val TAG = "BlockMessages"
    private const val CONFIG_VERSION = 1

    @Serializable
    data class MessageTypesRule(
        val all: Boolean = true,
        val kinds: Set<MessageKind> = emptySet(),
    ) {
        fun matches(kind: MessageKind): Boolean =
            all || kind in kinds || (kind == MessageKind.QUOTE && MessageKind.TEXT in kinds)
    }

    @Serializable
    data class BlockRule(
        val active: Boolean = true,
        val blockAll: Boolean = false,
        val block: Boolean = false,
        val types: MessageTypesRule = MessageTypesRule(),
        val keyword: AutomationKeywordRule = AutomationKeywordRule(ignoreCase = true),
    ) {
        fun matches(kind: MessageKind, text: String): Boolean {
            if (kind.isTextLike && !keyword.matches(text)) return false
            return types.matches(kind)
        }
    }

    @Serializable
    private data class StoredConfig(
        val version: Int = CONFIG_VERSION,
        val global: BlockRule = BlockRule(),
        val contacts: Map<String, BlockRule> = emptyMap(),
        val groupMembers: Map<String, Map<String, BlockRule>> = emptyMap(),
    )

    private val store by lazy {
        AtomicJsonConfigStore(
            file = KnownPaths.moduleData / "block_messages_settings.json",
            serializer = StoredConfig.serializer(),
            tag = TAG,
            initialValue = { StoredConfig() },
        )
    }

    /** `MessageSyncExtension.processAddMsg(AddMsg, …)`：解析、入库并通知一条同步消息。 */
    private val methodProcessAddMsg by dexMethod {
        matcher {
            usingEqStrings("processAddMsg insert db error")
        }
    }

    override fun onEnable() {
        store.get()
        methodProcessAddMsg.hookBefore(priority = 10_000) {
            val addMsg =
                AddMsgProto.decode(
                    args[0]!!.reflekt().invokeMethod("toByteArray", superclass = true) as ByteArray,
                )
            if (shouldBlock(addMsg)) result = null
        }
    }

    private fun shouldBlock(addMsg: AddMsgProto): Boolean {
        val self = WeApi.selfWxId
        val from = addMsg.fromUserName.userName
        val to = addMsg.toUserName.userName
        val talker =
            when {
                to.isGroupChatWxId -> to
                from.isGroupChatWxId -> from
                from == self -> to
                else -> from
            }
        if (talker.isEmpty() || from == self) return false
        var content = addMsg.content.userName
        var sender = from
        if (talker.isGroupChatWxId) {
            // 群成员消息带 "wxid:\n" 前缀；系统消息没有前缀，按群本身处理。
            val prefixEnd = content.indexOf(":\n")
            if (prefixEnd > 0 && content.indexOf('<') !in 0..<prefixEnd) {
                sender = content.substring(0, prefixEnd)
                content = content.substring(prefixEnd + 2)
            } else {
                sender = talker
            }
        }
        if (sender == self) return false
        val kind = MessageKind.classify(addMsg.msgType, content)
        val text = MessageKind.textOf(kind, content)
        if (!shouldBlock(talker, sender, kind, text)) return false
        WeLogger.i(TAG, "blocked $kind message ${addMsg.newMsgId} from $sender in $talker")
        return true
    }

    fun shouldBlock(talker: String, sender: String, kind: MessageKind, text: String): Boolean {
        val config = store.get()
        val member =
            if (talker.isGroupChatWxId && sender != talker) {
                config.groupMembers[talker]?.get(sender)
            } else {
                null
            }
        if (member != null) return evaluate(member, kind, text)
        val contact = config.contacts[talker]
        if (contact != null) return evaluate(contact, kind, text)
        return evaluate(config.global, kind, text)
    }

    private fun evaluate(rule: BlockRule, kind: MessageKind, text: String): Boolean =
        when {
            rule.blockAll -> true
            !rule.active -> false
            !rule.block -> false
            else -> rule.matches(kind, text)
        }

    /** 对话分组快捷屏蔽：为 [talkers] 设置或清除 `blockAll`（保留其它规则）。 */
    fun setBlockAll(talkers: Collection<String>, blocked: Boolean) {
        if (talkers.isEmpty()) return
        store.update { config ->
            val contacts = config.contacts.toMutableMap()
            talkers.forEach { talker ->
                val current = contacts[talker] ?: BlockRule()
                if (blocked) {
                    contacts[talker] = current.copy(blockAll = true)
                } else {
                    val next = current.copy(blockAll = false)
                    if (next == BlockRule()) contacts.remove(talker) else contacts[talker] = next
                }
            }
            config.copy(contacts = contacts)
        }
    }

    fun isBlockAll(talker: String): Boolean = store.get().contacts[talker]?.blockAll == true

    // ---- 设置界面 -------------------------------------------------------------------------------

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_block_messages_name)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            NavigationRow(
                                title = stringResource(R.string.automation_global_settings),
                                description = stringResource(R.string.block_messages_global_summary),
                                onClick = { showGlobalDialog(context) },
                            )
                        }
                        item {
                            NavigationRow(
                                title = stringResource(R.string.automation_contact_settings),
                                description =
                                    stringResource(R.string.automation_contact_settings_summary),
                                onClick = { showContactSelector(context) },
                            )
                        }
                    }
                },
                dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.dialog_close)) } },
            )
        }
    }

    private fun showGlobalDialog(context: Context) {
        showComposeDialog(context) {
            var draft by remember { mutableStateOf(store.get().global) }
            AlertDialogContent(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                title = { Text(stringResource(R.string.automation_global_settings)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                            RuleItems(context = context, rule = draft, onChange = { draft = it })
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            store.update { it.copy(version = CONFIG_VERSION, global = draft) }
                            showToast(context, context.getString(R.string.automation_global_settings_saved))
                            onDismiss()
                        }
                    ) { Text(stringResource(R.string.dialog_confirm)) }
                },
                dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) } },
            )
        }
    }

    private fun showContactSelector(context: Context) {
        showComposeDialog(context) {
            var revision by remember { mutableIntStateOf(0) }
            val contacts = remember { loadContacts() }
            AutomationContactSettingsSelector(
                title = stringResource(R.string.automation_contact_settings),
                contacts = contacts,
                selectionKey = revision,
                subtitle = { contact ->
                    val own = store.get().contacts[contact.wxId]
                    val members = store.get().groupMembers[contact.wxId]?.size ?: 0
                    when {
                        contact.wxId.isGroupChatWxId && (own != null || members > 0) ->
                            context.getString(R.string.automation_group_configured)
                        contact.wxId.isGroupChatWxId ->
                            context.getString(R.string.automation_group_settings)
                        own != null ->
                            context.resources.getQuantityString(
                                R.plurals.automation_overrides,
                                1,
                                1,
                            )
                        else -> context.getString(R.string.automation_follow_global)
                    }
                },
                isConfigured = { contact ->
                    store.get().contacts.containsKey(contact.wxId) ||
                        store.get().groupMembers.containsKey(contact.wxId)
                },
                onDismiss = onDismiss,
                onOpen = { contact ->
                    if (contact.wxId.isGroupChatWxId) {
                        showGroupDialog(context, contact.wxId, contact.displayName) { revision++ }
                    } else {
                        showRuleDialog(
                            context = context,
                            title = contact.displayName.ifBlank { contact.wxId },
                            initial = store.get().contacts[contact.wxId] ?: store.get().global,
                            hasOverride = store.get().contacts.containsKey(contact.wxId),
                            onSave = { rule ->
                                store.update {
                                    it.copy(contacts = it.contacts + (contact.wxId to rule))
                                }
                            },
                            onReset = {
                                store.update { it.copy(contacts = it.contacts - contact.wxId) }
                            },
                            onUpdated = { revision++ },
                        )
                    }
                },
            )
        }
    }

    private fun showGroupDialog(
        context: Context,
        groupId: String,
        groupName: String,
        onUpdated: () -> Unit,
    ) {
        showComposeDialog(context) {
            var revision by remember { mutableIntStateOf(0) }
            val own = remember(revision) { store.get().contacts[groupId] }
            val memberCount = remember(revision) { store.get().groupMembers[groupId]?.size ?: 0 }
            AlertDialogContent(
                title = { Text(groupName.ifBlank { groupId }) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            NavigationRow(
                                title = stringResource(R.string.automation_group_global_settings),
                                description =
                                    if (own != null) {
                                        stringResource(R.string.automation_group_configured)
                                    } else {
                                        stringResource(R.string.automation_follow_global)
                                    },
                                onClick = {
                                    showRuleDialog(
                                        context = context,
                                        title = context.getString(
                                            R.string.automation_group_global_settings,
                                        ),
                                        initial = own ?: store.get().global,
                                        hasOverride = own != null,
                                        onSave = { rule ->
                                            store.update {
                                                it.copy(contacts = it.contacts + (groupId to rule))
                                            }
                                        },
                                        onReset = {
                                            store.update { it.copy(contacts = it.contacts - groupId) }
                                        },
                                        onUpdated = {
                                            revision++
                                            onUpdated()
                                        },
                                    )
                                },
                            )
                        }
                        item {
                            NavigationRow(
                                title = stringResource(R.string.automation_group_member_settings),
                                description =
                                    if (memberCount == 0) {
                                        stringResource(R.string.automation_all_members_follow_group)
                                    } else {
                                        pluralStringResource(
                                            R.plurals.automation_configured_members,
                                            memberCount,
                                            memberCount,
                                        )
                                    },
                                onClick = {
                                    showGroupMemberSelector(context, groupId) {
                                        revision++
                                        onUpdated()
                                    }
                                },
                            )
                        }
                    }
                },
                dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.dialog_close)) } },
            )
        }
    }

    private fun showGroupMemberSelector(
        context: Context,
        groupId: String,
        onUpdated: () -> Unit,
    ) {
        showComposeDialog(context) {
            var revision by remember { mutableIntStateOf(0) }
            val members = remember(groupId) {
                runCatching { WeDatabaseApi.getGroupMembers(groupId) }
                    .onFailure { WeLogger.e(TAG, "failed to load members of $groupId", it) }
                    .getOrDefault(emptyList())
            }
            val groupName = remember(groupId) { WeDatabaseApi.getDisplayName(groupId) }
            AutomationContactSettingsSelector(
                title = stringResource(R.string.automation_group_member_settings_title, groupName),
                contacts = members,
                selectionKey = revision,
                subtitle = { member ->
                    val configured =
                        store.get().groupMembers[groupId]?.containsKey(member.wxId) == true
                    if (configured) {
                        context.getString(R.string.automation_group_configured)
                    } else {
                        context.getString(R.string.automation_follow_group_global)
                    }
                },
                isConfigured = { member ->
                    store.get().groupMembers[groupId]?.containsKey(member.wxId) == true
                },
                onDismiss = onDismiss,
                onOpen = { member ->
                    val parent =
                        store.get().contacts[groupId] ?: store.get().global
                    val own = store.get().groupMembers[groupId]?.get(member.wxId)
                    showRuleDialog(
                        context = context,
                        title = member.displayName.ifBlank { member.wxId },
                        initial = own ?: parent,
                        hasOverride = own != null,
                        onSave = { rule ->
                            store.update { config ->
                                val members = config.groupMembers[groupId].orEmpty()
                                config.copy(
                                    groupMembers =
                                        config.groupMembers +
                                            (groupId to (members + (member.wxId to rule))),
                                )
                            }
                        },
                        onReset = {
                            store.update { config ->
                                val members = config.groupMembers[groupId].orEmpty() - member.wxId
                                config.copy(
                                    groupMembers =
                                        if (members.isEmpty()) {
                                            config.groupMembers - groupId
                                        } else {
                                            config.groupMembers + (groupId to members)
                                        },
                                )
                            }
                        },
                        onUpdated = {
                            revision++
                            onUpdated()
                        },
                    )
                },
            )
        }
    }

    private fun showRuleDialog(
        context: Context,
        title: String,
        initial: BlockRule,
        hasOverride: Boolean,
        onSave: (BlockRule) -> Unit,
        onReset: () -> Unit,
        onUpdated: () -> Unit,
    ) {
        showComposeDialog(context) {
            var draft by remember { mutableStateOf(initial) }
            AlertDialogContent(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                title = { Text(title) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                            RuleItems(context = context, rule = draft, onChange = { draft = it })
                            if (hasOverride) {
                                item {
                                    TextButton(
                                        onClick = {
                                            onReset()
                                            onUpdated()
                                            onDismiss()
                                        }
                                    ) { Text(stringResource(R.string.block_messages_reset)) }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            onSave(draft)
                            onUpdated()
                            showToast(context, context.getString(R.string.automation_global_settings_saved))
                            onDismiss()
                        }
                    ) { Text(stringResource(R.string.dialog_confirm)) }
                },
                dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) } },
            )
        }
    }

    private fun SegmentedColumnScope.RuleItems(
        context: Context,
        rule: BlockRule,
        onChange: (BlockRule) -> Unit,
    ) {
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.block_messages_block_all),
                description =
                    stringResource(
                        if (rule.blockAll) R.string.block_messages_block_all_on
                        else R.string.block_messages_block_all_off,
                    ),
                checked = rule.blockAll,
                onCheckedChange = { onChange(rule.copy(blockAll = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.block_messages_active),
                description =
                    stringResource(
                        if (rule.active) R.string.block_messages_active_on
                        else R.string.block_messages_active_off,
                    ),
                checked = rule.active,
                onCheckedChange = { onChange(rule.copy(active = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.block_messages_block),
                description =
                    stringResource(
                        if (rule.block) R.string.block_messages_block_on
                        else R.string.block_messages_block_off,
                    ),
                checked = rule.block,
                onCheckedChange = { onChange(rule.copy(block = it)) },
            )
        }
        item {
            val summary =
                if (rule.types.all) {
                    stringResource(R.string.block_messages_types_all)
                } else {
                    stringResource(R.string.block_messages_types_selected, rule.types.kinds.size)
                }
            NavigationRow(
                title = stringResource(R.string.block_messages_types),
                description = summary,
                onClick = {
                    showTypesDialog(context, rule.types) { types ->
                        onChange(rule.copy(types = types))
                    }
                },
            )
        }
        item {
            KeywordField(
                rule = rule,
                onChange = onChange,
            )
        }
    }

    private fun showTypesDialog(
        context: Context,
        initial: MessageTypesRule,
        onChange: (MessageTypesRule) -> Unit,
    ) {
        showComposeDialog(context) {
            var draft by remember { mutableStateOf(initial) }
            AlertDialogContent(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                title = { Text(stringResource(R.string.block_messages_types)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                            item {
                                SwitchWidget(
                                    iconPlaceholder = false,
                                    title = stringResource(R.string.block_messages_types_all),
                                    description =
                                        stringResource(
                                            if (draft.all) R.string.block_messages_types_all_on
                                            else R.string.block_messages_types_all_off,
                                        ),
                                    checked = draft.all,
                                    onCheckedChange = { draft = draft.copy(all = it) },
                                )
                            }
                            if (!draft.all) {
                                MessageKind.entries.forEach { kind ->
                                    item {
                                        SwitchWidget(
                                            iconPlaceholder = false,
                                            title = stringResource(kind.labelRes),
                                            description = "",
                                            checked = kind in draft.kinds,
                                            onCheckedChange = { checked ->
                                                draft =
                                                    draft.copy(
                                                        kinds =
                                                            if (checked) draft.kinds + kind
                                                            else draft.kinds - kind
                                                    )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            onChange(draft)
                            onDismiss()
                        }
                    ) { Text(stringResource(R.string.dialog_confirm)) }
                },
                dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) } },
            )
        }
    }

    @Composable
    private fun KeywordField(
        rule: BlockRule,
        onChange: (BlockRule) -> Unit,
    ) {
        var keywordText by remember { mutableStateOf(rule.keyword.strings.joinToString("\n")) }
        OutlinedTextField(
            value = keywordText,
            onValueChange = { text ->
                keywordText = text
                val strings = text.lines().map(String::trim).filter(String::isNotEmpty)
                onChange(
                    rule.copy(
                        keyword =
                            AutomationKeywordRule(
                                enabled = strings.isNotEmpty(),
                                mode = AutomationKeywordMode.STRING_LIST,
                                strings = strings,
                                ignoreCase = true,
                            )
                    )
                )
            },
            label = {
                Text(
                    stringResource(
                        if (keywordText.isBlank()) R.string.block_messages_text_keyword
                        else R.string.block_messages_text_keyword_hint
                    )
                )
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = false,
        )
    }

    @Composable
    private fun NavigationRow(
        title: String,
        description: String,
        onClick: () -> Unit,
    ) {
        dev.sherry.wcs.ui.content.m3.BaseWidget(
            iconPlaceholder = false,
            title = title,
            description = description,
            onClick = onClick,
        )
    }

    private fun loadContacts(): List<IWeContact> =
        runCatching { WeDatabaseApi.getFriends() + WeDatabaseApi.getGroups() }
            .onFailure { WeLogger.e(TAG, "failed to load contacts", it) }
            .getOrDefault(emptyList())
}

/**
 * 对话分组长按菜单的快捷屏蔽：把分组内所有会话设为全部屏蔽（或解除该屏蔽）。
 */
fun showConversationGroupBlockDialog(
    context: Context,
    groupName: String,
    conversationIds: List<String>,
) {
    if (conversationIds.isEmpty()) {
        showToast(context, context.getString(R.string.block_messages_group_empty))
        return
    }
    val blocked = conversationIds.filter(BlockMessages::isBlockAll)
    showComposeDialog(context) {
        AlertDialogContent(
            title = { Text(stringResource(R.string.block_messages_group_title, groupName)) },
            text = {
                Text(
                    stringResource(
                        R.string.block_messages_group_summary,
                        conversationIds.size,
                        blocked.size,
                    )
                )
            },
            dismissButton = {
                TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
            },
            confirmButton = {
                Row {
                    TextButton(
                        enabled = blocked.isNotEmpty(),
                        onClick = {
                            onDismiss()
                            pickAndApplyBlock(context, blocked, block = false)
                        },
                    ) {
                        Text(stringResource(R.string.block_messages_group_unblock))
                    }
                    TextButton(
                        onClick = {
                            onDismiss()
                            pickAndApplyBlock(context, conversationIds, block = true)
                        },
                    ) {
                        Text(stringResource(R.string.block_messages_group_block))
                    }
                }
            },
        )
    }
}

private fun pickAndApplyBlock(context: Context, ids: List<String>, block: Boolean) {
    val known =
        runCatching { WeDatabaseApi.getFriends() + WeDatabaseApi.getGroups() }
            .onFailure { WeLogger.e("BlockMessages", "failed to load contacts for group block", it) }
            .getOrDefault(emptyList())
            .associateBy { it.wxId }
    val contacts =
        ids.map { id ->
            known[id]
                ?: object : IWeContact {
                    override val wxId = id
                    override val nickname = WeDatabaseApi.getDisplayName(id)
                    override val displayName = nickname
                    override val avatarUrl = ""
                }
        }
    val title =
        context.getString(
            if (block) R.string.block_messages_group_pick_block
            else R.string.block_messages_group_pick_unblock
        )
    showComposeDialog(context) {
        ContactsSelector(
            title = title,
            contacts = contacts,
            initialSelectedWxIds = ids.toSet(),
            onDismiss = onDismiss,
        ) { selected ->
            val updated =
                runCatching {
                        BlockMessages.setBlockAll(selected, block)
                        if (block && !BlockMessages.isEnabled) BlockMessages.applyToggle(true)
                    }
                    .onFailure {
                        WeLogger.e("BlockMessages", "failed to update group block", it)
                    }
                    .isSuccess
            if (updated) showToast(context, context.getString(R.string.settings_saved))
            onDismiss()
        }
    }
}
