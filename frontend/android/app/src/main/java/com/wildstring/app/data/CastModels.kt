package com.wildstring.app.data

import com.google.gson.annotations.SerializedName

data class CastCapabilities(
    @SerializedName("can_seek") val canSeek: Boolean = false,
    @SerializedName("can_pause") val canPause: Boolean = false,
    @SerializedName("can_set_volume") val canSetVolume: Boolean = false,
    @SerializedName("can_mute") val canMute: Boolean = false,
    @SerializedName("can_next_uri") val canNextUri: Boolean = false,
    val codecs: List<String> = emptyList(),
)

data class CastNode(
    val id: String = "",
    val name: String = "",
    @SerializedName("token_prefix") val tokenPrefix: String = "",
    val online: Boolean = false,
    @SerializedName("lan_ip") val lanIp: String = "",
    val version: String = "",
    val protocols: List<String> = emptyList(),
    val capabilities: List<String> = emptyList(),
    @SerializedName("created_at") val createdAt: String = "",
    @SerializedName("last_seen_at") val lastSeenAt: String? = null,
)

data class CastNodesResponse(val items: List<CastNode> = emptyList())

data class CreateCastNodeRequest(val name: String)

data class CreateCastNodeResponse(val node: CastNode, val token: String)

data class CastDevice(
    @SerializedName("target_id") val targetId: String = "",
    @SerializedName("node_id") val nodeId: String = "",
    @SerializedName("node_name") val nodeName: String = "",
    val id: String = "",
    val protocol: String = "",
    val name: String = "",
    val manufacturer: String = "",
    val model: String = "",
    val host: String = "",
    val port: Int = 0,
    val capabilities: CastCapabilities = CastCapabilities(),
)

data class CastPlaybackState(
    @SerializedName("node_id") val nodeId: String = "",
    @SerializedName("device_id") val deviceId: String = "",
    @SerializedName("target_id") val targetId: String = "",
    val state: String = "stopped",
    @SerializedName("track_id") val trackId: String? = null,
    @SerializedName("position_ms") val positionMs: Long = 0L,
    @SerializedName("duration_ms") val durationMs: Long? = null,
    val volume: Int? = null,
    val muted: Boolean? = null,
    val error: String? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
    @SerializedName("queue_index") val queueIndex: Int? = null,
    @SerializedName("stop_reason") val stopReason: String? = null,
)

data class CastSnapshot(
    val nodes: List<CastNode> = emptyList(),
    val devices: List<CastDevice> = emptyList(),
    val states: Map<String, CastPlaybackState> = emptyMap(),
)

data class CastCommandRequest(
    @SerializedName("node_id") val nodeId: String,
    @SerializedName("device_id") val deviceId: String,
    val action: String,
    @SerializedName("track_ids") val trackIds: List<String>? = null,
    @SerializedName("start_index") val startIndex: Int? = null,
    @SerializedName("position_ms") val positionMs: Long? = null,
    val volume: Int? = null,
    val muted: Boolean? = null,
)

data class CastCommandResponse(
    val ok: Boolean = false,
    @SerializedName("command_id") val commandId: Long = 0L,
)
