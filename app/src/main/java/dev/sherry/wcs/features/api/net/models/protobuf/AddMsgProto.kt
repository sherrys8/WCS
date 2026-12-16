@file:OptIn(ExperimentalSerializationApi::class)

package dev.sherry.wcs.features.api.net.models.protobuf

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

/** `AddMsg` of the newsync stream；仅包含屏蔽消息需要读取的字段。 */
@Serializable
data class AddMsgProto(
    @ProtoNumber(1) val msgId: Int = 0,
    @ProtoNumber(2) val fromUserName: UserNameProto = UserNameProto(),
    @ProtoNumber(3) val toUserName: UserNameProto = UserNameProto(),
    @ProtoNumber(4) val msgType: Int = 0,
    @ProtoNumber(5) val content: UserNameProto = UserNameProto(),
    @ProtoNumber(9) val createTime: Int = 0,
    @ProtoNumber(10) val msgSource: String = "",
    @ProtoNumber(12) val newMsgId: Long = 0L,
) {
    companion object {
        fun decode(bytes: ByteArray): AddMsgProto = WeProto.decode(bytes)
    }
}
