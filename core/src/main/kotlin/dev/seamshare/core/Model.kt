package dev.seamshare.core

import kotlinx.serialization.Serializable

enum class Kind { TEXT, LINK, IMAGE, VIDEO, FILE }

/**
 * [more] says another item of the same card follows, so a "just this once" grant stays usable for
 * it. Left out of the JSON when false; travels in the signed `X-Seam-Meta` header.
 */
@Serializable
data class ItemMeta(val kind: Kind, val name: String, val size: Long, val mime: String, val more: Boolean = false)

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
