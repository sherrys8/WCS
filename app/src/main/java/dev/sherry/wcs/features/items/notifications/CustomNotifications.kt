package dev.sherry.wcs.features.items.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.sherry.wcs.R
import dev.sherry.wcs.dexkit.abc.IResolveDex
import dev.sherry.wcs.dexkit.dsl.dexMethod
import dev.sherry.wcs.features.api.core.WeConversationApi
import dev.sherry.wcs.features.api.core.WeDatabaseApi
import dev.sherry.wcs.features.api.core.WeMessageApi
import dev.sherry.wcs.features.api.core.models.IWeContact
import dev.sherry.wcs.features.api.core.models.MessageInfo
import dev.sherry.wcs.features.core.ClickableFeature
import dev.sherry.wcs.features.core.FeatureCategoryIds
import dev.sherry.wcs.features.items.AtomicJsonConfigStore
import dev.sherry.wcs.features.items.AutomationContactSettingsSelector
import dev.sherry.wcs.features.items.AutomationTimeRangeRule
import dev.sherry.wcs.features.items.MessageKind
import dev.sherry.wcs.features.items.chat.BlockAtAllNotifications
import dev.sherry.wcs.ui.content.AlertDialogContent
import dev.sherry.wcs.ui.content.Button
import dev.sherry.wcs.ui.content.TextButton
import dev.sherry.wcs.ui.content.WeTimeOfDayField
import dev.sherry.wcs.ui.content.m3.SegmentedColumn
import dev.sherry.wcs.ui.content.m3.SegmentedColumnScope
import dev.sherry.wcs.ui.content.m3.SwitchWidget
import dev.sherry.wcs.ui.utils.showComposeDialog
import dev.sherry.wcs.utils.HostInfo
import dev.sherry.wcs.utils.TargetProcess
import dev.sherry.wcs.utils.WeLogger
import dev.sherry.wcs.utils.android.showToast
import dev.sherry.wcs.utils.fs.KnownPaths
import dev.sherry.wcs.utils.strings.isGroupChatWxId
import dev.ujhhgtg.reflekt.reflekt
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.div

/**
 * 自定义通知 — 按会话的通知过滤规则：免打扰、静音时段、忽略微信免打扰、静音、@所有人/@我 过滤与群成员过滤。
 *
 * 规则作用于宿主自身的通知流程（`dealNotify`、快捷推送 `notifyForLightPush` 与
 * `NotificationItem.notify`），通过拦截通知/提示音实现过滤，不接管通知样式。
 */
object CustomNotifications : ClickableFeature(), IResolveDex {
    override val technicalId = "自定义通知"
    override val nameRes = R.string.feature_custom_notifications_name
    override val categoryIds = listOf(FeatureCategoryIds.NOTIFICATIONS)
    override val descriptionRes = R.string.feature_custom_notifications_description

    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    private const val TAG = "CustomNotifications"
    private const val CONFIG_VERSION = 1

    @Serializable
    data class NotifyRule(
        val enabled: Boolean = false,
        val dnd: Boolean = false,
        val muteWindow: AutomationTimeRangeRule = AutomationTimeRangeRule(),
        val ignoreWechatDnd: Boolean = false,
        val silent: Boolean = false,
        val blockAtAll: Boolean = false,
        val blockAtMe: Boolean = false,
        val onlySenders: List<String> = emptyList(),
        val blockSenders: List<String> = emptyList(),
    ) {
        fun allows(senderId: String, senderName: String, content: String): Boolean {
            if (onlySenders.isNotEmpty() && onlySenders.none { matches(it, senderId, senderName, content) }) {
                return false
            }
            return blockSenders.none { matches(it, senderId, senderName, content) }
        }

        private fun matches(
            token: String,
            senderId: String,
            senderName: String,
            content: String,
        ): Boolean {
            val key = token.trim().lowercase()
            if (key.isEmpty()) return false
            fun overlaps(value: String) =
                value.isNotEmpty() && (value.contains(key) || key.contains(value))
            val text = content.lowercase()
            return overlaps(senderId.lowercase()) ||
                overlaps(senderName.lowercase()) ||
                text.startsWith("$key:") ||
                text.startsWith("$key：")
        }
    }

    @Serializable
    private data class StoredConfig(
        val version: Int = CONFIG_VERSION,
        val global: NotifyRule = NotifyRule(),
        val contacts: Map<String, NotifyRule> = emptyMap(),
    )

    private val store by lazy {
        AtomicJsonConfigStore(
            file = KnownPaths.moduleData / "custom_notifications_settings.json",
            serializer = StoredConfig.serializer(),
            tag = TAG,
            initialValue = { StoredConfig() },
        )
    }

    private data class MessageFacts(
        val talker: String,
        val sender: String,
        val rawContent: String,
        val text: String,
        val atMe: Boolean,
        val atAll: Boolean,
        val recordedAt: Long = SystemClock.elapsedRealtime(),
    )

    private const val FACTS_TTL_MS = 30_000L

    private val factsBySvrId = ConcurrentHashMap<Long, MessageFacts>()
    private val soundBlocked = ThreadLocal<Boolean>()
    private val swallowNativePost = ThreadLocal<Boolean>()

    private val methodNotificationItemNotify by dexMethod {
        matcher {
            declaredClass("com.tencent.mm.booter.notification.NotificationItem")
            usingEqStrings("error, notify but mNotification == null")
        }
    }

    private val methodNotifyForLightPush by dexMethod {
        searchPackages("com.tencent.mm.booter.notification")
        matcher {
            returnType("void")
            paramCount = 7
            usingEqStrings(
                "LightPush [NO NOTIFICATION] Util.isNullOrNil(userName) || Util.isNullOrNil(nickName)",
            )
        }
    }

    private val methodPlaySound by dexMethod {
        matcher {
            usingEqStrings("MicroMsg.Notification.Tool.Sound", "playSound playHandler == null")
        }
    }

    private val methodPlaySoundFixed by dexMethod {
        matcher {
            usingEqStrings("MicroMsg.Notification.Tool.SoundFixed", "playSound playHandler == null")
        }
    }

    override fun onEnable() {
        store.get()
        if (NotificationsEvolved.isActive) {
            WeLogger.w(TAG, "NotificationsEvolved is enabled; both features hook the notification pipeline")
        }

        WeMessageApi.methodMsgInfoStorageInsertMessage.hookAfter {
            recordFacts(MessageInfo(args[0]!!))
        }

        NotificationsEvolved.methodDealNotify.hookBefore(priority = 100) {
            val talker = args[1] as? String ?: return@hookBefore
            val rule = ruleFor(talker) ?: return@hookBefore
            val content = args[2] as? String ?: ""
            val facts = factsByContent(talker, content)
            if (suppressed(rule, facts)) {
                WeLogger.i(TAG, "suppressing notification from $talker")
                result = null
                return@hookBefore
            }
            if (rule.silent) soundBlocked.set(true)
        }
        NotificationsEvolved.methodDealNotify.hookAfter { soundBlocked.remove() }

        listOf(methodPlaySound, methodPlaySoundFixed).forEach { method ->
            method.hookBefore { if (soundBlocked.get() == true) result = null }
        }

        methodNotifyForLightPush.hookBefore(priority = 100) {
            val talker = args[1] as? String ?: return@hookBefore
            val rule = ruleFor(talker) ?: return@hookBefore
            val atUsers = (args[5] as Map<*, *>?)?.get(".msgsource.atuserlist") as? String
            val mentioned =
                atUsers.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
            val facts =
                MessageFacts(
                    talker = talker,
                    sender = "",
                    rawContent = "",
                    text = "",
                    atMe = dev.sherry.wcs.features.api.core.WeApi.selfWxId in mentioned,
                    atAll = "notify@all" in mentioned || "announcement@all" in mentioned,
                )
            if (suppressed(rule, facts)) {
                WeLogger.i(TAG, "suppressing LightPush notification from $talker")
                result = null
            }
        }

        methodNotificationItemNotify.hookBefore { handleNativeNotification(thisObject) }
        methodNotificationItemNotify.hookAfter { swallowNativePost.remove() }
        NotificationManager::class
            .reflekt()
            .firstMethod {
                name = "notify"
                parameters(String::class, Int::class, Notification::class)
            }
            .hookBefore {
                if (swallowNativePost.get() == true) result = null
            }
    }

    override fun onDisable() {
        factsBySvrId.clear()
    }

    private fun ruleFor(talker: String): NotifyRule? {
        if (talker.isEmpty() || talker in SYSTEM_TALKERS) return null
        val rule = store.get().contacts[talker] ?: store.get().global
        return rule.takeIf { it.enabled }
    }

    private fun suppressed(rule: NotifyRule, facts: MessageFacts?): Boolean {
        if (rule.dnd) return true
        if (rule.muteWindow.enabled && rule.muteWindow.matches()) return true
        if (facts == null || !facts.talker.isGroupChatWxId) return false
        if (facts.atAll && rule.blockAtAll && BlockAtAllNotifications.shouldSuppress(facts.talker)) {
            return true
        }
        if (rule.blockAtAll && facts.atAll) return true
        if (rule.blockAtMe && facts.atMe) return true
        if (facts.sender.isEmpty()) return false
        val senderName = WeDatabaseApi.getGroupMemberDisplayName(facts.talker, facts.sender)
        return !rule.allows(facts.sender, senderName, facts.text)
    }

    private fun recordFacts(message: MessageInfo) {
        if (message.isSelfSender || message.serverId <= 0L) return
        val content = message.actualContent
        val kind = MessageKind.classify(message.typeCode, content)
        factsBySvrId[message.serverId] =
            MessageFacts(
                talker = message.talker,
                sender = message.sender,
                rawContent = message.content,
                text = MessageKind.textOf(kind, content),
                atMe = message.isInGroupChat && message.isAtMe,
                atAll = message.isInGroupChat && message.isNotifyAll,
            )
        val now = SystemClock.elapsedRealtime()
        if (factsBySvrId.size > 128) {
            factsBySvrId.values.removeIf { now - it.recordedAt > FACTS_TTL_MS }
        }
    }

    private fun factsByContent(talker: String, rawContent: String): MessageFacts? =
        factsBySvrId.values
            .filter { it.talker == talker && it.rawContent == rawContent }
            .maxByOrNull { it.recordedAt }

    private val ITEM_REGEX = Regex("""msgId: (-?\d+),userName: (.*),unreadCount: (-?\d+)$""")

    private fun handleNativeNotification(item: Any?) {
        // NotificationItem.toString(): "id: %d,msgId: %d,userName: %s,unreadCount: %d"
        val match = ITEM_REGEX.find(item?.toString().orEmpty()) ?: return
        val svrId = match.groupValues[1].toLong()
        val talker = match.groupValues[2]
        if (talker.isEmpty() || talker == "null") return
        if (svrId <= 0L) return
        val rule = ruleFor(talker) ?: return
        val facts = factsBySvrId[svrId]
        if (suppressed(rule, facts)) {
            WeLogger.i(TAG, "dropping native notification $svrId from $talker")
            swallowNativePost.set(true)
            return
        }
        if (!rule.ignoreWechatDnd && WeConversationApi.isDnd(talker)) {
            swallowNativePost.set(true)
        }
    }

    // ---- 设置界面 -------------------------------------------------------------------------------

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_custom_notifications_name)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            NavigationRow(
                                title = stringResource(R.string.automation_global_settings),
                                description = stringResource(R.string.custom_notify_global_summary),
                                onClick = { showRuleDialogForGlobal(context) },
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

    private fun showRuleDialogForGlobal(context: Context) {
        showRuleDialog(
            context = context,
            title = context.getString(R.string.automation_global_settings),
            initial = store.get().global,
            hasOverride = false,
            onSave = { rule -> store.update { it.copy(version = CONFIG_VERSION, global = rule) } },
            onReset = {},
        )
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
                    if (store.get().contacts.containsKey(contact.wxId)) {
                        context.getString(R.string.automation_group_configured)
                    } else {
                        context.getString(R.string.automation_follow_global)
                    }
                },
                isConfigured = { contact -> store.get().contacts.containsKey(contact.wxId) },
                onDismiss = onDismiss,
                onOpen = { contact ->
                    showRuleDialog(
                        context = context,
                        title = contact.displayName.ifBlank { contact.wxId },
                        initial = store.get().contacts[contact.wxId] ?: store.get().global,
                        hasOverride = store.get().contacts.containsKey(contact.wxId),
                        onSave = { rule ->
                            store.update {
                                it.copy(contacts = it.contacts + (contact.wxId to rule))
                            }
                            revision++
                        },
                        onReset = {
                            store.update { it.copy(contacts = it.contacts - contact.wxId) }
                            revision++
                        },
                    )
                },
            )
        }
    }

    private fun showRuleDialog(
        context: Context,
        title: String,
        initial: NotifyRule,
        hasOverride: Boolean,
        onSave: (NotifyRule) -> Unit,
        onReset: () -> Unit,
    ) {
        showComposeDialog(context) {
            var draft by remember { mutableStateOf(initial) }
            AlertDialogContent(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(),
                title = { Text(title) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                            RuleItems(rule = draft, onChange = { draft = it })
                            if (hasOverride) {
                                item {
                                    TextButton(
                                        onClick = {
                                            onReset()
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
                            showToast(
                                context,
                                context.getString(R.string.automation_global_settings_saved),
                            )
                            onDismiss()
                        }
                    ) { Text(stringResource(R.string.dialog_confirm)) }
                },
                dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) } },
            )
        }
    }

    private fun SegmentedColumnScope.RuleItems(
        rule: NotifyRule,
        onChange: (NotifyRule) -> Unit,
    ) {
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_enabled),
                description =
                    stringResource(
                        if (rule.enabled) R.string.custom_notify_enabled_on
                        else R.string.custom_notify_enabled_off,
                    ),
                checked = rule.enabled,
                onCheckedChange = { onChange(rule.copy(enabled = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_mode_dnd),
                description =
                    stringResource(
                        if (rule.dnd) R.string.custom_notify_mode_dnd
                        else R.string.custom_notify_mode_notify,
                    ),
                checked = rule.dnd,
                onCheckedChange = { onChange(rule.copy(dnd = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_mute_window),
                description =
                    stringResource(
                        if (rule.muteWindow.enabled) R.string.custom_notify_mute_window
                        else R.string.custom_notify_mute_window_off,
                    ),
                checked = rule.muteWindow.enabled,
                onCheckedChange = {
                    onChange(rule.copy(muteWindow = rule.muteWindow.copy(enabled = it)))
                },
            )
        }
        if (rule.muteWindow.enabled) {
            item {
                WeTimeOfDayField(
                    minuteOfDay = rule.muteWindow.startMinute,
                    onMinuteChange = {
                        onChange(rule.copy(muteWindow = rule.muteWindow.copy(startMinute = it)))
                    },
                    label = stringResource(R.string.custom_notify_mute_start),
                )
            }
            item {
                WeTimeOfDayField(
                    minuteOfDay = rule.muteWindow.endMinute,
                    onMinuteChange = {
                        onChange(rule.copy(muteWindow = rule.muteWindow.copy(endMinute = it)))
                    },
                    label = stringResource(R.string.custom_notify_mute_end),
                )
            }
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_ignore_dnd),
                description =
                    stringResource(
                        if (rule.ignoreWechatDnd) R.string.custom_notify_ignore_dnd_on
                        else R.string.custom_notify_ignore_dnd_off,
                    ),
                checked = rule.ignoreWechatDnd,
                onCheckedChange = { onChange(rule.copy(ignoreWechatDnd = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_sound),
                description =
                    stringResource(
                        if (rule.silent) R.string.custom_notify_sound_off
                        else R.string.custom_notify_ringtone_default,
                    ),
                checked = !rule.silent,
                onCheckedChange = { onChange(rule.copy(silent = !it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_block_at_all),
                description = stringResource(R.string.custom_notify_mentions),
                checked = rule.blockAtAll,
                onCheckedChange = { onChange(rule.copy(blockAtAll = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_block_at_me),
                description = stringResource(R.string.custom_notify_mentions),
                checked = rule.blockAtMe,
                onCheckedChange = { onChange(rule.copy(blockAtMe = it)) },
            )
        }
        item {
            SenderTokensField(
                label = stringResource(R.string.custom_notify_senders_only_label),
                tokens = rule.onlySenders,
                onChange = { onChange(rule.copy(onlySenders = it)) },
            )
        }
        item {
            SenderTokensField(
                label = stringResource(R.string.custom_notify_senders_block_label),
                tokens = rule.blockSenders,
                onChange = { onChange(rule.copy(blockSenders = it)) },
            )
        }
    }

    @Composable
    private fun SenderTokensField(
        label: String,
        tokens: List<String>,
        onChange: (List<String>) -> Unit,
    ) {
        var text by remember { mutableStateOf(tokens.joinToString("\n")) }
        OutlinedTextField(
            value = text,
            onValueChange = { next ->
                text = next
                onChange(next.lines().map(String::trim).filter(String::isNotEmpty))
            },
            label = { Text(label) },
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

    private val SYSTEM_TALKERS =
        setOf(
            "weixin",
            "notifymessage",
            "officialaccounts",
            "floatbottle",
            "fmessage",
            "medianote",
            "newsapp",
            "tmessage",
            "qqmail",
            "qmessage",
            "qsync",
        )
}
