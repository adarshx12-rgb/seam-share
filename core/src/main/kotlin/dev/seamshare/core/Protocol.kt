package dev.seamshare.core

/*
 * The SeamShare wire protocol, version 1, in one place: every name, route, limit and time window
 * another implementation must match. docs/protocol.md describes it in full.
 */

/** The protocol's major version: the `v` TXT entry of the discovery record and the `X-Seam-V` header. */
const val PROTOCOL_VERSION = 1

/** The DNS-SD service type every phone advertises and browses. */
const val SERVICE_TYPE = "_seamshare._tcp"

/** Keys of the discovery record's TXT entries. */
object TxtKeys {
    /** The device id (also the service instance name, cut to 63 bytes). */
    const val ID = "id"

    /** The device name. */
    const val NAME = "name"

    /** The protocol major version, as decimal digits. */
    const val VERSION = "v"

    /** `1` while the phone takes pairing requests from new devices, `0` otherwise. */
    const val VISIBLE = "vis"
}

/** HTTP routes of a phone's server; both are `POST`. */
object Routes {
    const val PAIR = "/pair"
    const val SEND = "/send"
}

/** Header names of `POST /pair` and `POST /send`. */
internal object SeamHeaders {
    /** The protocol major version the request speaks; absent means 1. */
    const val VERSION = "X-Seam-V"
    const val ID = "X-Seam-Id"
    const val TS = "X-Seam-Ts"
    const val NONCE = "X-Seam-Nonce"
    const val META = "X-Seam-Meta"
    const val SIG = "X-Seam-Sig"
}

/** Longest device id or name accepted on the wire, in chars. */
const val MAX_PEER_FIELD = 64

/** Largest `/pair` request (and response) body accepted, in bytes. */
internal const val MAX_PAIR_BODY = 8 * 1024

/** How long the server waits for a whole `/pair` request body. */
internal const val PAIR_BODY_TIMEOUT_MS = 10_000L

/** Largest text, in UTF-8 bytes, sent as text (`TEXT`/`LINK`); anything larger is sent as a file. */
const val MAX_TEXT_BYTES = 1_048_576

/**
 * Largest `/send` JSON body for a text: room for [MAX_TEXT_BYTES] of text in which every byte is
 * escaped (`\u0000`, six bytes), plus the object around it. The text itself is limited after decoding.
 */
internal const val MAX_TEXT_BODY_BYTES = 6 * MAX_TEXT_BYTES + 64

/** Longest `X-Seam-Meta` value accepted, in chars. */
internal const val MAX_META_HEADER = 4 * 1024

/** Longest `X-Seam-Id` or `X-Seam-Nonce` value accepted, in chars. */
internal const val MAX_HEADER_TOKEN = 64

/** Largest accepted difference between the sender's `X-Seam-Ts` and the receiver's clock. */
internal const val MAX_CLOCK_SKEW_MS = 300_000L

/** How long the receiver remembers a sender's nonce: a repeat within it is refused. */
internal const val NONCE_WINDOW_MS = 600_000L

/** How long a "just this once" grant (or its renewal for the next item of a card) stays usable. */
internal const val ONCE_GRANT_TTL_MS = 120_000L

/** Items one "just this once" grant covers. */
internal const val ONCE_GRANT_MAX_ITEMS = 100

/** At most one pairing prompt per device id within this window. */
internal const val PAIR_PROMPT_WINDOW_MS = 60_000L

/** How long the receiver waits for more `/send` body bytes before giving up on a silent sender. */
internal const val RECEIVE_IDLE_TIMEOUT_MS = 30_000L

/** Appended to the ECDH shared secret before hashing it into the pairing secret. */
internal const val SECRET_LABEL = "seamshare-v1"
