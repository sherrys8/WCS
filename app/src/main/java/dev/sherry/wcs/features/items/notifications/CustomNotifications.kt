package dev.sherry.wcs.features.items.notifications

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
import androidx.core.content.ContextCompat
import dev.sherry.wcs.R
import dev.sherry.wcs.activity.TransparentActivity
import dev.sherry.wcs.constants.PackageNames
import dev.sherry.wcs.dexkit.abc.IResolveDex
import dev.sherry.wcs.dexkit.dsl.dexMethod
import dev.sherry.wcs.features.api.core.WeApi
import dev.sherry.wcs.features.api.core.WeConversationApi
import dev.sherry.wcs.features.api.core.WeDatabaseApi
import dev.sherry.wcs.features.api.core.WeMessageApi
import dev.sherry.wcs.features.api.core.models.IWeContact
import dev.sherry.wcs.features.api.core.models.MessageInfo
import dev.sherry.wcs.features.api.ui.WeCurrentConversationApi
import dev.sherry.wcs.features.core.ClickableFeature
import dev.sherry.wcs.features.core.FeatureCategoryIds
import dev.sherry.wcs.features.items.AtomicJsonConfigStore
import dev.sherry.wcs.features.items.AutomationContactSettingsSelector
import dev.sherry.wcs.features.items.AutomationTimeRangeRule
import dev.sherry.wcs.features.items.MessageKind
import dev.sherry.wcs.features.items.chat.BlockAtAllNotifications
import dev.sherry.wcs.i18n.HostLocalizedStrings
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
import dev.sherry.wcs.utils.TargetProcesses
import dev.sherry.wcs.utils.WeLogger
import dev.sherry.wcs.utils.android.getSystemService
import dev.sherry.wcs.utils.android.showToast
import dev.sherry.wcs.utils.fs.KnownPaths
import dev.sherry.wcs.utils.strings.isGroupChatWxId
import dev.ujhhgtg.reflekt.reflekt
import kotlinx.serialization.Serializable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.div

/**
 * 自定义通知 — 按会话的通知规则：免打扰、静音时段、忽略微信免打扰、静音/自定义铃声、振动、
 * 标记已读、快捷回复、按会话合并、隐藏详情，以及 @所有人/@我 和群成员过滤。
 *
 * 启用「接管通知」时（默认），会拦截微信原生通知并按规则重新发布（含自建通知渠道、操作按钮与
 * 合并样式）；关闭时仅应用过滤规则，保留微信通知样式。与 [NotificationsEvolved] 都会挂通知管线，
 * 同时启用会有冲突提示。
 */
object CustomNotifications : ClickableFeature(), IResolveDex {
    override val technicalId = "自定义通知"
    override val nameRes = R.string.feature_custom_notifications_name
    override val categoryIds = listOf(FeatureCategoryIds.NOTIFICATIONS)
    override val descriptionRes = R.string.feature_custom_notifications_description

    override val targetProcesses = setOf(TargetProcess.MAIN, TargetProcess.PUSH)

    private const val TAG = "CustomNotifications"
    private const val CONFIG_VERSION = 2

    private const val MARK = "wcs_custom_notification"
    private const val EXTRA_TALKER = "wcs_custom_notification_talker"
    private const val EXTRA_UNREAD = "wcs_custom_notification_unread"
    private const val EXTRA_LINES = "wcs_custom_notification_lines"
    private const val EXTRA_TOKEN = "wcs_custom_notification_token"
    private const val EXTRA_NOTIFY_ID = "wcs_custom_notification_id"
    private const val EXTRA_MSG_ID = "wcs_custom_notification_msg_id"
    private const val EXTRA_SVR_ID = "wcs_custom_notification_svr_id"
    private const val EXTRA_QUOTE = "wcs_custom_notification_quote"
    private const val EXTRA_DONE_TOKEN = "wcs_custom_notification_done_token"
    private const val ACTION_REPLY = "${PackageNames.WECHAT}.ACTION_WCS_CUSTOM_NOTIFY_REPLY"
    private const val ACTION_MARK_READ = "${PackageNames.WECHAT}.ACTION_WCS_CUSTOM_NOTIFY_MARK_READ"
    private const val REMOTE_INPUT_KEY = "wcs_custom_notification_reply"
    private const val CHANNEL_PREFIX = "wcs_custom_notification_"
    private const val MAX_CHANNELS = 100
    private const val MAX_MERGED_LINES = 7

    /** How long the observed-message fallback waits for WeChat's own notification. */
    private const val NATIVE_WAIT_MS = 900L
    private const val NATIVE_FALLBACK_BEFORE_MS = 2_000L
    private const val NATIVE_FALLBACK_AFTER_MS = 5_000L
    private const val OWNERSHIP_TTL_MS = 60_000L
    private const val FACTS_TTL_MS = 30_000L
    private const val DEDUP_TTL_MS = 60_000L
    private const val QUICK_REPLY_CANCEL_DELAY_MS = 1_200L

    @Serializable
    data class NotifyRule(
        val enabled: Boolean = false,
        val dnd: Boolean = false,
        val muteWindow: AutomationTimeRangeRule = AutomationTimeRangeRule(),
        val ignoreWechatDnd: Boolean = false,
        val silent: Boolean = false,
        val ringtone: String = "",
        val takeOver: Boolean = true,
        val vibrate: Boolean = true,
        val markRead: Boolean = true,
        val quickReply: Boolean = false,
        val quickReplyAsQuote: Boolean = false,
        val merge: Boolean = false,
        val showDetail: Boolean = true,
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
        val kind: MessageKind,
        val msgId: Long,
        val svrId: Long,
        val atMe: Boolean,
        val atAll: Boolean,
        val createTime: Long,
        val recordedAt: Long = SystemClock.elapsedRealtime(),
    )

    private data class Payload(
        val talker: String,
        val title: String,
        val text: String,
        val unreadCount: Int,
        val whenMillis: Long,
        val msgId: Long = 0L,
        val svrId: Long = 0L,
        val contentIntent: PendingIntent? = null,
        val kind: MessageKind = MessageKind.UNKNOWN,
    )

    private val factsBySvrId = ConcurrentHashMap<Long, MessageFacts>()
    private val nativeHandled = ConcurrentHashMap<String, Long>()
    private val nativeNotifiedAt = ConcurrentHashMap<String, Long>()
    private val dedup = ConcurrentHashMap<String, Long>()
    private val soundBlocked = ThreadLocal<Boolean>()
    private val swallowNativePost = ThreadLocal<Boolean>()
    private val notifySeq = AtomicInteger()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, TAG) }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var lastManualSoundAt = 0L
    private var receiverRegistered = false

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

    private val methodLoadNotificationAvatar by dexMethod {
        matcher {
            paramTypes(
                "android.content.Context",
                "java.lang.String",
                "java.lang.String",
            )
            returnType("android.graphics.Bitmap")
            usingEqStrings("MicroMsg.NotificationAvatar", "wcf://avatar/")
        }
    }

    private val avatarLoader by lazy {
        methodLoadNotificationAvatar.method.declaringClass.reflekt()
            .firstConstructor { parameters(Context::class) }
            .newInstance(HostInfo.application)
    }

    override fun onEnable() {
        store.get()
        if (NotificationsEvolved.isActive) {
            WeLogger.w(TAG, "NotificationsEvolved is enabled; both features hook the notification pipeline")
        }

        WeMessageApi.methodMsgInfoStorageInsertMessage.hookAfter {
            val message = MessageInfo(args[0]!!)
            recordFacts(message)
            if (TargetProcesses.isInMain) onObservedMessage(message)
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
                    kind = MessageKind.UNKNOWN,
                    msgId = 0L,
                    svrId = 0L,
                    atMe = WeApi.selfWxId in mentioned,
                    atAll = "notify@all" in mentioned || "announcement@all" in mentioned,
                    createTime = 0L,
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

        ContextCompat.registerReceiver(
            HostInfo.application,
            actionReceiver,
            IntentFilter().apply {
                addAction(ACTION_REPLY)
                addAction(ACTION_MARK_READ)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    override fun onDisable() {
        factsBySvrId.clear()
        nativeHandled.clear()
        nativeNotifiedAt.clear()
        dedup.clear()
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { HostInfo.application.unregisterReceiver(actionReceiver) }
            .onFailure { WeLogger.w(TAG, "failed to unregister action receiver", it) }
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
                kind = kind,
                msgId = message.id,
                svrId = message.serverId,
                atMe = message.isInGroupChat && message.isAtMe,
                atAll = message.isInGroupChat && message.isNotifyAll,
                createTime = message.createTime,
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
        val unread = match.groupValues[3].toInt()
        if (talker.isEmpty() || talker == "null") return
        markNativeHandled(talker, svrId)
        if (svrId <= 0L) return
        val rule = ruleFor(talker) ?: return
        val facts = factsBySvrId[svrId]
        if (suppressed(rule, facts)) {
            WeLogger.i(TAG, "dropping native notification $svrId from $talker")
            swallowNativePost.set(true)
            return
        }
        // Muted chats WeChat still notifies (e.g. @me) stay silent unless the rule ignores WeChat's mute.
        if (!rule.ignoreWechatDnd && WeConversationApi.isDnd(talker)) {
            swallowNativePost.set(true)
            return
        }
        if (!rule.takeOver) return

        val notification =
            runCatching {
                    item!!.reflekt().firstField { type = Notification::class }.get() as Notification
                }
                .getOrNull()
        swallowNativePost.set(true)
        val extras = notification?.extras
        val nativeText =
            listOf(Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TEXT).firstNotNullOfOrNull {
                extras?.getCharSequence(it)?.toString()?.takeIf(String::isNotBlank)
            }
                ?: extras
                    ?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                    ?.lastOrNull()
                    ?.toString()
                ?: notification?.tickerText?.toString().orEmpty()
        val whenMillis =
            notification?.`when`?.takeIf { it > 0L }
                ?: (facts?.createTime ?: 0L).let { time ->
                    if (time in 1L until 100_000_000_000L) time * 1000L else time
                }
        val payload =
            Payload(
                talker = talker,
                title =
                    extras
                        ?.getCharSequence(Notification.EXTRA_TITLE)
                        ?.toString()
                        ?.takeIf(String::isNotBlank)
                        ?: WeDatabaseApi.getDisplayName(talker),
                text =
                    if (rule.showDetail) {
                        sanitize(nativeText.replace(UNREAD_PREFIX, "")).ifEmpty { newMessageText() }
                    } else {
                        newMessageText()
                    },
                unreadCount = unread.takeIf { it > 0 } ?: activeCount(talker) + 1,
                whenMillis = whenMillis,
                msgId = facts?.msgId ?: 0L,
                svrId = svrId,
                contentIntent = notification?.contentIntent,
                kind = facts?.kind ?: MessageKind.UNKNOWN,
            )
        executor.execute { publishOnce(rule, payload) }
    }

    private fun markNativeHandled(talker: String, svrId: Long) {
        val now = SystemClock.elapsedRealtime()
        if (svrId > 0L) nativeHandled["$talker|$svrId"] = now else nativeNotifiedAt[talker] = now
        if (nativeHandled.size + nativeNotifiedAt.size > 128) {
            nativeHandled.values.removeIf { now - it > OWNERSHIP_TTL_MS }
            nativeNotifiedAt.values.removeIf { now - it > OWNERSHIP_TTL_MS }
        }
    }

    private fun isHandledByNative(talker: String, svrId: Long, observedAt: Long): Boolean {
        if (svrId > 0L && nativeHandled.containsKey("$talker|$svrId")) return true
        val at = nativeNotifiedAt[talker] ?: return false
        return at - observedAt in -NATIVE_FALLBACK_BEFORE_MS..NATIVE_FALLBACK_AFTER_MS
    }

    /**
     * Notifies messages WeChat itself stays silent about (muted chats with "ignore WeChat DND", or
     * anything WeChat skipped), once it's clear no native notification followed.
     */
    private fun onObservedMessage(message: MessageInfo) {
        if (message.isSelfSender) return
        val talker = message.talker
        val code = message.typeCode
        val content = message.actualContent
        val kind = MessageKind.classify(code, content)
        if (kind == MessageKind.SYSTEM || kind == MessageKind.PAT) return
        if (code == 37 || code == 268445456) return
        val rule = ruleFor(talker) ?: return
        if (!rule.takeOver) return
        val observedAt = SystemClock.elapsedRealtime()
        val svrId = message.serverId
        val sender = message.sender
        val msgId = message.id
        val createTime = message.createTime
        mainHandler.postDelayed(
            {
                if (isHandledByNative(talker, svrId, observedAt) || isChatVisible(talker)) {
                    return@postDelayed
                }
                executor.execute {
                    if (isHandledByNative(talker, svrId, observedAt)) return@execute
                    if (suppressed(rule, factsBySvrId[svrId])) return@execute
                    if (!rule.ignoreWechatDnd && WeConversationApi.isDnd(talker)) return@execute
                    val detail =
                        if (!rule.showDetail) {
                            newMessageText()
                        } else {
                            val text = detailText(kind, content)
                            val senderName =
                                if (talker.isGroupChatWxId) {
                                    WeDatabaseApi.getGroupMemberDisplayName(talker, sender)
                                } else {
                                    ""
                                }
                            if (senderName.isNotBlank()) "$senderName: $text" else text
                        }
                    val whenMillis =
                        if (createTime in 1L until 100_000_000_000L) createTime * 1000L else createTime
                    publishOnce(
                        rule,
                        Payload(
                            talker = talker,
                            title = WeDatabaseApi.getDisplayName(talker),
                            text = detail,
                            unreadCount = activeCount(talker) + 1,
                            whenMillis = whenMillis,
                            msgId = msgId,
                            svrId = svrId,
                            kind = kind,
                        ),
                    )
                }
            },
            NATIVE_WAIT_MS,
        )
    }

    /** The open chat in a visible WeChat doesn't need a notification. Main thread. */
    private fun isChatVisible(talker: String): Boolean {
        if (
            WeCurrentConversationApi.value != talker ||
                WeCurrentConversationApi.chatFooter?.isShown != true
        ) {
            return false
        }
        val manager = HostInfo.application.getSystemService<ActivityManager>() ?: return false
        val pid = android.os.Process.myPid()
        val importance =
            manager.runningAppProcesses?.firstOrNull { it.pid == pid }?.importance ?: return true
        return importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun detailText(kind: MessageKind, content: String): String {
        fun label() = "[" + HostLocalizedStrings.get(kind.labelRes) + "]"
        return when (kind) {
            MessageKind.TEXT -> sanitize(content)
            MessageKind.QUOTE ->
                label() + " " + sanitize(MessageKind.textOf(kind, content))
            MessageKind.LINK,
            MessageKind.MUSIC,
            MessageKind.MINI_PROGRAM,
            MessageKind.CHANNELS_VIDEO,
            MessageKind.TRANSFER ->
                TITLE_REGEX.find(content)?.groupValues?.get(1)?.let { label() + " " + sanitize(it) }
                    ?: label()
            else -> label()
        }.ifBlank { newMessageText() }
    }

    private val UNREAD_PREFIX = Regex("^\\[\\d+\\S*?]\\s*")
    private val TITLE_REGEX =
        Regex("<title>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</title>", RegexOption.DOT_MATCHES_ALL)

    private fun newMessageText() = HostLocalizedStrings.get(R.string.custom_notify_new_message)

    private fun sanitize(value: String) =
        value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Publishes [payload] unless the same message was already published within [DEDUP_TTL_MS]. */
    private fun publishOnce(rule: NotifyRule, payload: Payload) {
        val key =
            when {
                payload.svrId > 0L -> "${payload.talker}|s${payload.svrId}"
                payload.msgId > 0L -> "${payload.talker}|m${payload.msgId}"
                else -> null
            }
        val now = SystemClock.elapsedRealtime()
        if (key != null) {
            val previous = dedup.put(key, now)
            if (previous != null && now - previous < DEDUP_TTL_MS) return
            if (dedup.size > 256) dedup.values.removeIf { now - it >= DEDUP_TTL_MS }
        }
        runCatching { publish(rule, payload) }
            .onFailure {
                if (key != null) dedup.remove(key, now)
                WeLogger.e(TAG, "failed to publish notification for ${payload.talker}", it)
            }
    }

    private fun publish(rule: NotifyRule, payload: Payload) {
        val context = HostInfo.application
        val manager = context.getSystemService<NotificationManager>() ?: return
        val vibrate = rule.vibrate
        val merge = rule.merge

        val channelId = CHANNEL_PREFIX + "s${if (rule.silent) 0 else 1}_v${if (vibrate) 1 else 0}"
        trimOldChannels(manager)
        manager.createNotificationChannel(
            NotificationChannel(
                    channelId,
                    HostLocalizedStrings.get(R.string.feature_custom_notifications_name),
                    NotificationManager.IMPORTANCE_HIGH,
                )
                .apply {
                    enableVibration(vibrate)
                    vibrationPattern =
                        if (vibrate) longArrayOf(0, 250, 250, 250) else longArrayOf(0)
                    // Played manually so each chat can use its own ringtone.
                    setSound(null, null)
                },
        )

        val notificationId =
            if (merge) {
                0x4B000000 or (payload.talker.hashCode() and 0x00FFFFFF)
            } else {
                nextNotificationId()
            }
        val token = System.nanoTime()
        val ours = ourNotifications(manager, payload.talker)
        val unread =
            if (merge) {
                maxOf(
                    payload.unreadCount,
                    maxOf(
                        ours.size,
                        ours.maxOfOrNull { it.notification.extras.getInt(EXTRA_UNREAD, 1) } ?: 0,
                    ) + 1,
                )
            } else {
                payload.unreadCount
            }
        val lines =
            if (merge) {
                (ours.sortedBy { it.postTime }.flatMap { historyLines(it.notification) } +
                        payload.text)
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .takeLast(MAX_MERGED_LINES)
            } else {
                emptyList()
            }
        val displayText =
            if (unread > 1) {
                HostLocalizedStrings.get(R.string.custom_notify_unread_prefix, unread) + payload.text
            } else {
                payload.text
            }
        val whenMillis =
            when {
                payload.whenMillis <= 0L -> System.currentTimeMillis()
                payload.whenMillis < 100_000_000_000L -> payload.whenMillis * 1000L
                else -> payload.whenMillis
            }

        val builder =
            Notification.Builder(context, channelId)
                .setSmallIcon(
                    context.applicationInfo.icon.takeIf { it != 0 }
                        ?: android.R.drawable.stat_notify_chat,
                )
                .setContentTitle(payload.title)
                .setContentText(displayText)
                .setTicker(displayText)
                .setNumber(unread)
                .setWhen(whenMillis)
                .setShowWhen(true)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentIntent(
                    payload.contentIntent ?: chatIntent(context, payload.talker, notificationId),
                )
                .setExtras(
                    Bundle().apply {
                        putBoolean(MARK, true)
                        putString(EXTRA_TALKER, payload.talker)
                        putInt(EXTRA_UNREAD, unread)
                        putLong(EXTRA_TOKEN, token)
                        if (merge) putCharSequenceArray(EXTRA_LINES, lines.toTypedArray())
                    },
                )
        if (merge && lines.size > 1) {
            builder.setStyle(
                Notification.InboxStyle()
                    .setBigContentTitle(payload.title)
                    .setSummaryText(
                        HostLocalizedStrings.get(R.string.custom_notify_merged_summary, unread),
                    )
                    .also { style -> lines.forEach(style::addLine) },
            )
        }
        loadAvatar(payload.talker)?.let { builder.setLargeIcon(it) }
        if (rule.markRead) {
            builder.addAction(markReadAction(context, payload.talker, notificationId))
        }
        if (rule.quickReply) {
            builder.addAction(
                replyAction(context, payload, notificationId, rule.quickReplyAsQuote, token),
            )
        }
        manager.notify(notificationId, builder.build())
        if (merge) {
            ours
                .filter { it.id != notificationId || it.tag != null }
                .forEach { manager.cancel(it.tag, it.id) }
        }
        if (!rule.silent) playSound(context, rule.ringtone)
    }

    private fun loadAvatar(talker: String): Bitmap? =
        runCatching {
                methodLoadNotificationAvatar.method.invoke(
                    avatarLoader,
                    HostInfo.application,
                    talker,
                    "",
                ) as? Bitmap?
            }
            .onFailure { WeLogger.w(TAG, "failed to load avatar for $talker", it) }
            .getOrNull()

    private fun ourNotifications(manager: NotificationManager, talker: String) =
        manager.activeNotifications.filter { status ->
            status.notification.extras.getBoolean(MARK, false) &&
                status.notification.extras.getString(EXTRA_TALKER) == talker
        }

    private fun activeCount(talker: String): Int {
        val manager = HostInfo.application.getSystemService<NotificationManager>() ?: return 0
        return ourNotifications(manager, talker).size
    }

    private fun historyLines(notification: Notification): List<String> {
        val extras = notification.extras
        extras
            .getCharSequenceArray(EXTRA_LINES)
            ?.map { it.toString() }
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                return it
            }
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        return listOf(text.replace(UNREAD_PREFIX, ""))
    }

    private fun nextNotificationId(): Int {
        val seq = notifySeq.updateAndGet { if (it >= 999_999) 1 else it + 1 }
        val raw = 0x4A000000L or (seq.toLong() and 0xFFFFFL)
        return (raw and 0x7FFFFFFFL).toInt()
    }

    private fun trimOldChannels(manager: NotificationManager) {
        val ours =
            manager.notificationChannels.map { it.id }.filter { it.startsWith(CHANNEL_PREFIX) }
        if (ours.size > MAX_CHANNELS) {
            ours.take(ours.size - MAX_CHANNELS).forEach(manager::deleteNotificationChannel)
        }
    }

    private fun playSound(context: Context, ringtone: String) {
        val now = System.currentTimeMillis()
        if (now - lastManualSoundAt < 1200L) return
        lastManualSoundAt = now
        val uri =
            if (ringtone.isNotEmpty() && File(ringtone).isFile) {
                Uri.fromFile(File(ringtone))
            } else {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            }
        mainHandler.post {
            val player: Ringtone = RingtoneManager.getRingtone(context, uri) ?: return@post
            player.audioAttributes =
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            player.play()
            mainHandler.postDelayed({ if (player.isPlaying) player.stop() }, 3500L)
        }
    }

    /** LauncherUI, then the chat, so back returns to the conversation list. */
    private fun chatIntent(context: Context, talker: String, requestCode: Int): PendingIntent {
        val home =
            Intent().apply {
                component = ComponentName(context.packageName, "com.tencent.mm.ui.LauncherUI")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
        val chat =
            Intent().apply {
                component =
                    ComponentName(context.packageName, "com.tencent.mm.ui.chatting.ChattingUI")
                putExtra("Chat_User", talker)
                putExtra("Chat_Mode", 1)
                putExtra("finish_direct", true)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        return PendingIntent.getActivities(
            context,
            requestCode,
            arrayOf(home, chat),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    // ---- actions --------------------------------------------------------------------------------

    private fun markReadAction(
        context: Context,
        talker: String,
        notificationId: Int,
    ): Notification.Action {
        val intent =
            Intent(ACTION_MARK_READ)
                .setPackage(context.packageName)
                .putExtra(EXTRA_TALKER, talker)
                .putExtra(EXTRA_NOTIFY_ID, notificationId)
        val pending =
            PendingIntent.getBroadcast(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_menu_view),
                HostLocalizedStrings.get(R.string.custom_notify_action_mark_read),
                pending,
            )
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .build()
    }

    private fun replyAction(
        context: Context,
        payload: Payload,
        notificationId: Int,
        asQuote: Boolean,
        token: Long,
    ): Notification.Action {
        val intent =
            Intent(ACTION_REPLY)
                .setPackage(context.packageName)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(EXTRA_TALKER, payload.talker)
                .putExtra(EXTRA_NOTIFY_ID, notificationId)
                .putExtra(EXTRA_MSG_ID, payload.msgId)
                .putExtra(EXTRA_SVR_ID, payload.svrId)
                .putExtra(EXTRA_QUOTE, asQuote)
                .putExtra(EXTRA_TOKEN, token)
        val pending =
            PendingIntent.getBroadcast(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
        val input =
            RemoteInput.Builder(REMOTE_INPUT_KEY)
                .setLabel(HostLocalizedStrings.get(R.string.custom_notify_reply_hint))
                .build()
        return Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_menu_send),
                HostLocalizedStrings.get(R.string.custom_notify_action_reply),
                pending,
            )
            .addRemoteInput(input)
            .setAllowGeneratedReplies(true)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .build()
    }

    private val actionReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val talker = intent.getStringExtra(EXTRA_TALKER) ?: return
                val notificationId = intent.getIntExtra(EXTRA_NOTIFY_ID, 0)
                when (intent.action) {
                    ACTION_MARK_READ -> {
                        executor.execute {
                            markRead(talker)
                            cancelAll(talker, notificationId)
                        }
                    }

                    ACTION_REPLY -> {
                        val reply =
                            RemoteInput.getResultsFromIntent(intent)
                                ?.getCharSequence(REMOTE_INPUT_KEY)
                                ?.toString()
                                ?.trim()
                        if (reply.isNullOrEmpty()) return
                        val pending = goAsync()
                        executor.execute {
                            try {
                                val sent =
                                    runCatching {
                                            sendReply(
                                                talker,
                                                reply,
                                                intent.getLongExtra(EXTRA_MSG_ID, 0L),
                                                intent.getLongExtra(EXTRA_SVR_ID, 0L),
                                                intent.getBooleanExtra(EXTRA_QUOTE, false),
                                            )
                                        }
                                        .onFailure {
                                            WeLogger.e(TAG, "quick reply to $talker failed", it)
                                        }
                                        .getOrDefault(false)
                                finishReply(
                                    notificationId,
                                    intent.getLongExtra(EXTRA_TOKEN, 0L),
                                    reply,
                                    sent,
                                )
                            } finally {
                                pending.finish()
                            }
                        }
                    }
                }
            }
        }

    /** Clears unread state, red packet/group collection alerts, and marks latest unread voice played. */
    private fun markRead(talker: String) {
        WeConversationApi.markAsRead(talker)
        WeDatabaseApi.execStatement(
            "UPDATE rconversation SET hbMarkRed = 0, attrflag = attrflag & ~$GROUP_COLLECTION_ALERT_FLAG WHERE username = ?",
            arrayOf(talker),
        )
        WeDatabaseApi.rawQuery(
                "SELECT msgId, content FROM message WHERE talker = ? AND type = 34 AND isSend = 0 ORDER BY createTime DESC LIMIT 1",
                arrayOf(talker),
            )
            .use { cursor ->
                if (!cursor.moveToFirst()) return
                val played = playedVoiceContent(cursor.getString(1).orEmpty()) ?: return
                WeDatabaseApi.execStatement(
                    "UPDATE message SET content = ? WHERE msgId = ?",
                    arrayOf(played, cursor.getLong(0)),
                )
            }
    }

    private const val GROUP_COLLECTION_ALERT_FLAG = 0x01000000

    private fun sendReply(
        talker: String,
        reply: String,
        msgId: Long,
        svrId: Long,
        asQuote: Boolean,
    ): Boolean {
        if (asQuote) {
            if (msgId > 0L && WeMessageApi.sendQuoteTextByMsgId(talker, msgId, reply)) return true
            if (svrId > 0L && WeMessageApi.sendQuoteText(talker, svrId, reply)) return true
        }
        return WeMessageApi.sendText(talker, reply)
    }

    /** Shows "replied: …" (or a failure) on the notification, then removes it after a successful send. */
    private fun finishReply(notificationId: Int, token: Long, reply: String, sent: Boolean) {
        val context = HostInfo.application
        val manager = context.getSystemService<NotificationManager>() ?: return
        val current =
            manager.activeNotifications
                .firstOrNull { it.tag == null && it.id == notificationId }
                ?.notification
        if (current == null || current.extras.getLong(EXTRA_TOKEN, 0L) != token) {
            if (sent) manager.cancel(notificationId)
            return
        }
        val doneToken = System.nanoTime()
        val builder =
            Notification.Builder.recoverBuilder(context, current)
                .setOnlyAlertOnce(true)
                .setContentText(
                    if (sent) {
                        HostLocalizedStrings.get(R.string.custom_notify_replied, reply)
                    } else {
                        HostLocalizedStrings.get(R.string.custom_notify_reply_failed)
                    },
                )
                .setExtras(Bundle(current.extras).apply { putLong(EXTRA_DONE_TOKEN, doneToken) })
        if (sent) builder.setRemoteInputHistory(arrayOf<CharSequence>(reply))
        manager.notify(notificationId, builder.build())
        if (!sent) return
        mainHandler.postDelayed(
            {
                val unchanged =
                    manager.activeNotifications
                        .firstOrNull { it.tag == null && it.id == notificationId }
                        ?.notification
                        ?.extras
                        ?.getLong(EXTRA_DONE_TOKEN) == doneToken
                if (unchanged) manager.cancel(notificationId)
            },
            QUICK_REPLY_CANCEL_DELAY_MS,
        )
    }

    private fun cancelAll(talker: String, fallbackId: Int) {
        val manager = HostInfo.application.getSystemService<NotificationManager>() ?: return
        manager.cancel(fallbackId)
        ourNotifications(manager, talker).forEach { manager.cancel(it.tag, it.id) }
    }

    // ---- 设置界面 -------------------------------------------------------------------------------

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_custom_notifications_name)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        if (NotificationsEvolved.isActive) {
                            item {
                                Text(
                                    text = stringResource(R.string.custom_notify_conflict),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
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
                            RuleItems(context = context, rule = draft, onChange = { draft = it })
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
        context: Context,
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
                title = stringResource(R.string.custom_notify_mode),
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
                title = stringResource(R.string.custom_notify_take_over),
                description =
                    stringResource(
                        if (rule.takeOver) R.string.custom_notify_take_over_on
                        else R.string.custom_notify_take_over_off,
                    ),
                checked = rule.takeOver,
                onCheckedChange = { onChange(rule.copy(takeOver = it)) },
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
        if (!rule.silent) {
            item {
                NavigationRow(
                    title = stringResource(R.string.custom_notify_ringtone_custom),
                    description =
                        if (rule.ringtone.isBlank()) {
                            stringResource(R.string.custom_notify_ringtone_default)
                        } else {
                            File(rule.ringtone).name.substringAfter('_')
                        },
                    onClick = {
                        pickRingtone(context) { path -> onChange(rule.copy(ringtone = path)) }
                    },
                )
            }
            if (rule.ringtone.isNotBlank()) {
                item {
                    TextButton(onClick = { onChange(rule.copy(ringtone = "")) }) {
                        Text(stringResource(R.string.custom_notify_ringtone_default))
                    }
                }
            }
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_vibrate),
                description =
                    stringResource(
                        if (rule.vibrate) R.string.custom_notify_vibrate_on
                        else R.string.custom_notify_vibrate_off,
                    ),
                checked = rule.vibrate,
                onCheckedChange = { onChange(rule.copy(vibrate = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_merge),
                description =
                    stringResource(
                        if (rule.merge) R.string.custom_notify_merge_on
                        else R.string.custom_notify_merge_off,
                    ),
                checked = rule.merge,
                onCheckedChange = { onChange(rule.copy(merge = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_show_detail),
                description =
                    stringResource(
                        if (rule.showDetail) R.string.custom_notify_show_detail_on
                        else R.string.custom_notify_show_detail_off,
                    ),
                checked = rule.showDetail,
                onCheckedChange = { onChange(rule.copy(showDetail = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_mark_read),
                description =
                    stringResource(
                        if (rule.markRead) R.string.custom_notify_mark_read_on
                        else R.string.custom_notify_action_off,
                    ),
                checked = rule.markRead,
                onCheckedChange = { onChange(rule.copy(markRead = it)) },
            )
        }
        item {
            SwitchWidget(
                iconPlaceholder = false,
                title = stringResource(R.string.custom_notify_quick_reply),
                description =
                    stringResource(
                        when {
                            !rule.quickReply -> R.string.custom_notify_action_off
                            rule.quickReplyAsQuote -> R.string.custom_notify_quick_reply_quote
                            else -> R.string.custom_notify_quick_reply_on
                        },
                    ),
                checked = rule.quickReply,
                onCheckedChange = { onChange(rule.copy(quickReply = it)) },
            )
        }
        if (rule.quickReply) {
            item {
                SwitchWidget(
                    iconPlaceholder = false,
                    title = stringResource(R.string.custom_notify_quick_reply_quote),
                    description = stringResource(R.string.custom_notify_quick_reply_quote),
                    checked = rule.quickReplyAsQuote,
                    onCheckedChange = { onChange(rule.copy(quickReplyAsQuote = it)) },
                )
            }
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

    private fun pickRingtone(context: Context, onPicked: (String) -> Unit) {
        TransparentActivity.launch(context) {
            val launcher =
                registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    finish()
                    if (uri == null) return@registerForActivityResult
                    val path =
                        runCatching {
                                val name =
                                    contentResolver
                                        .query(
                                            uri,
                                            arrayOf(OpenableColumns.DISPLAY_NAME),
                                            null,
                                            null,
                                            null,
                                        )
                                        ?.use { cursor ->
                                            if (cursor.moveToFirst()) cursor.getString(0) else null
                                        } ?: "ringtone"
                                val dir =
                                    File(KnownPaths.moduleData.toFile(), "custom_notify_media")
                                        .apply { mkdirs() }
                                val safe =
                                    name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                                        .ifBlank { "ringtone" }
                                val target = File(dir, "${System.currentTimeMillis().toString(16)}_$safe")
                                contentResolver.openInputStream(uri)?.use { input ->
                                    target.outputStream().use { input.copyTo(it) }
                                } ?: error("cannot open picked ringtone")
                                target.absolutePath
                            }
                            .onFailure { WeLogger.e(TAG, "failed to copy picked ringtone", it) }
                            .getOrNull()
                    if (path != null) onPicked(path)
                }
            launcher.launch(arrayOf("audio/*"))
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

/**
 * A voice message's content ends in `…:duration:0` while unplayed; returns it with `:1`, or null.
 */
fun playedVoiceContent(content: String): String? {
    val lineEnding =
        when {
            content.endsWith("\r\n") -> "\r\n"
            content.endsWith("\n") -> "\n"
            else -> ""
        }
    val body = content.dropLast(lineEnding.length)
    val markerEnd = if (body.endsWith(":")) body.length - 1 else body.length
    val markerStart = body.lastIndexOf(':', markerEnd - 1) + 1
    if (markerStart <= 0 || body.substring(markerStart, markerEnd) != "0") return null
    val durationEnd = markerStart - 1
    val durationStart = body.lastIndexOf(':', durationEnd - 1) + 1
    if (
        durationStart >= durationEnd ||
            body.substring(durationStart, durationEnd).toLongOrNull() == null
    ) {
        return null
    }
    return body.substring(0, markerStart) + "1" + body.substring(markerEnd) + lineEnding
}
