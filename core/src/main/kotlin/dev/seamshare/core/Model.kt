package dev.seamshare.core

import kotlinx.serialization.Serializable

enum class Kind { TEXT, LINK, IMAGE, VIDEO, FILE }

@Serializable
data class ItemMeta(val kind: Kind, val name: String, val size: Long, val mime: String)

data class PeerInfo(val id: String, val name: String)

data class Endpoint(val host: String, val port: Int)

enum class PairDecision { ONCE, ALWAYS, BLOCK }

/** [pub] is a base64 X.509-encoded EC P-256 public key. */
@Serializable
data class PairRequest(val id: String, val name: String, val pub: String)

@Serializable
data class PairResponse(val decision: PairDecision, val id: String, val name: String, val pub: String)

@Serializable
data class TextBody(val text: String)
