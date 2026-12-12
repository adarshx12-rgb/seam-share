# SeamShare wire protocol, version 1

This is what two SeamShare phones say to each other on a local Wi-Fi network. It is written so that another implementation (the planned iPhone app) can talk to the Android app without reading its code. Everything here is version 1, the only version so far.

## What version 1 does not protect

Read this first:

- **The body of a send is not signed.** The signature covers the sender's id, a timestamp, a nonce and the item's description (the `X-Seam-Meta` header), but not the bytes of the text or file. Someone who can change traffic on the Wi-Fi could swap the content of a send in flight.
- **The receiver is not authenticated.** A sender learns nothing that proves it is talking to the phone it paired with. Anyone on the Wi-Fi who advertises the same id can receive what is sent to that id.
- **Pairing has no comparison code.** The key exchange is not checked out of band, so a machine in the middle of the very first pairing could pair with both phones.

Signing the body, authenticating the receiver and a pairing comparison code are planned for version 2.

## Conventions

- All text is UTF-8. JSON bodies are UTF-8 JSON objects; a receiver ignores keys it does not know.
- Two Base64 forms are used, and they are not interchangeable:
  - **standard Base64** (RFC 4648 section 4, `+` and `/`, with `=` padding) for public keys (`pub`) and signatures (`X-Seam-Sig`);
  - **URL-safe Base64 without padding** (RFC 4648 section 5, `-` and `_`, no `=`) for the item description (`X-Seam-Meta`) and nonces (`X-Seam-Nonce`).
- Times are milliseconds since 1970-01-01T00:00:00Z, written as a decimal integer.
- An **id** or **name** (a device's) is 1 to 64 characters (UTF-16 code units), not blank, with no line feed (U+000A) or carriage return (U+000D). Anything else is refused.
- HTTP/1.1 over plain TCP. There is no TLS.

## Version header

Every request carries `X-Seam-V: 1`, the protocol major version it speaks. A request without the header is treated as version 1.

- A version **higher** than the receiver's is answered `426 Upgrade Required` with a plain-text body such as `SeamShare protocol version 2 is not supported; this phone speaks version 1`, and the connection is closed.
- A value that is not a whole number, or is below 1, is answered `400 Bad Request`.

## Discovery

Each phone runs an HTTP server on a random TCP port and advertises it with DNS-SD (mDNS) on the Wi-Fi network:

| Field | Value |
|---|---|
| Service type | `_seamshare._tcp` |
| Instance name | the device id (cut to 63 bytes if longer; the TXT `id` is the real one) |
| Port | the server's port |
| TXT `id` | the device id |
| TXT `name` | the device name, cut at a character boundary so the whole `name=…` entry fits in 255 bytes |
| TXT `v` | `1` (the protocol version) |
| TXT `vis` | `1` if the phone accepts pairing requests from new devices ("Visible to new devices"), else `0` |

A browsing phone ignores a service whose `v` is not `1`, whose `id` or `name` is missing or not a valid id or name, whose id is its own, or whose port is not 1 to 65535. It connects only to an IPv4 address that lies inside the Wi-Fi network's own subnet (from the Wi-Fi interface's address and prefix length); a service with no such address is ignored. The server listens on the Wi-Fi IPv4 address only.

mDNS records can outlive a phone that left, so a browser may also check that a found phone still answers (Android connects to its port every 10 seconds while the screen is on, every 60 seconds while it is off, and hides it after two failures in a row).

## Pairing: `POST /pair`

Pairing gives both phones a shared 32-byte secret. Request:

```
POST /pair HTTP/1.1
X-Seam-V: 1
Content-Type: application/json

{"id":"<sender id>","name":"<sender name>","pub":"<sender public key>"}
```

- `pub` is the sender's fresh EC public key on the P-256 curve (secp256r1), as the DER `SubjectPublicKeyInfo` (X.509) encoding, in standard Base64. A key on any other curve is refused.
- The body is at most 8192 bytes. It must arrive in full within 10 seconds.

The receiver then asks its user: *Just this once*, *Always trust* or *Block*. The answer, after up to about 60 seconds, is:

```
HTTP/1.1 200 OK
Content-Type: application/json

{"decision":"ONCE","id":"<receiver id>","name":"<receiver name>","pub":"<receiver public key>"}
```

`decision` is one of `ONCE`, `ALWAYS` or `BLOCK`. With `BLOCK`, `pub` is the empty string and no secret exists. The sender must give up waiting after 70 seconds at most.

### The shared secret

Each side computes the ECDH shared value of its own private key and the other's public key (the raw X coordinate, 32 bytes), and then:

```
secret = SHA-256( shared || "seamshare-v1" )
```

where `"seamshare-v1"` is those 12 ASCII bytes. The sender uses the `pub` from the response; the receiver uses the `pub` from the request.

### What the answers mean

- `ALWAYS`: both phones store each other (id, name, secret) as trusted. Sends then use this secret.
- `ONCE`: the receiver keeps the secret as a **once-grant** for the sender's id (see below). The sender may use it for one send, or one card of items, and then forgets it.
- `BLOCK`: the receiver stores the sender's id as blocked. Its later requests are refused.

### Pairing status codes

| Status | Meaning |
|---|---|
| 200 | The user answered; see `decision`. |
| 400 | The body is malformed (not JSON, a field missing, an invalid id or name, a public key that is not a P-256 key in the form above), it did not arrive within 10 seconds, or `X-Seam-V` is not a whole number of at least 1. |
| 403 | The sender's id is blocked, or the receiver is not visible to new devices. |
| 408 | Nobody answered within about 60 seconds (or the question was dismissed). |
| 413 | The body is over 8192 bytes. The connection is closed. |
| 426 | `X-Seam-V` is higher than 1. The connection is closed. |
| 429 | Busy: this id already asked within the last 60 seconds, or another question is on screen. Try again later. |

The receiver checks, in this order: the version, the size, the body's form, blocked, visible, the public key, then the 60-second limit. No key pair is made for a request refused by any of these.

## Sending: `POST /send`

One request carries one item. A card of several items is several requests, one after another.

```
POST /send HTTP/1.1
X-Seam-V: 1
X-Seam-Id: <sender id>
X-Seam-Ts: <milliseconds since the epoch, as the sender's clock says>
X-Seam-Nonce: <16 random bytes, URL-safe Base64 without padding>
X-Seam-Meta: <the item description's JSON, UTF-8, URL-safe Base64 without padding>
X-Seam-Sig: <signature, standard Base64>
Content-Type: application/json            (text and links)
Content-Type: application/octet-stream    (files)
Content-Length: <body length>

<body>
```

### The item description (`X-Seam-Meta`)

```json
{"kind":"IMAGE","name":"photo.jpg","size":1048576,"mime":"image/jpeg","more":true}
```

- `kind` is one of `TEXT`, `LINK`, `IMAGE`, `VIDEO`, `FILE`.
- `name` is a display name; the receiver makes its own safe file name from it.
- `size` is the body's exact length in bytes for files (at least 0). For `TEXT` and `LINK` it is informational.
- `mime` is the content type, for example `text/plain`.
- `more` is `true` when another item of the same card follows. It is left out when false. It matters only under a once-grant.

The encoded header is at most 4096 characters. `X-Seam-Id` and `X-Seam-Nonce` are each 1 to 64 characters with no line breaks.

### The body

- `TEXT` and `LINK`: the JSON object `{"text":"<the text>"}`. The text is at most 1,048,576 bytes of UTF-8 (1 MiB), measured on the text itself, not on the JSON. The JSON body may be up to 6 × 1,048,576 + 64 bytes, because escapes make it longer. A sender sends longer text as a `FILE` named `clipboard.txt` instead.
- Every other kind: the file's raw bytes, exactly `size` of them. A `Content-Length`, if present, must equal `size`.

### The signature

```
X-Seam-Sig = Base64( HMAC-SHA256( secret, id + "\n" + ts + "\n" + nonce + "\n" + meta ) )
```

where `id`, `ts`, `nonce` and `meta` are exactly the strings sent in `X-Seam-Id`, `X-Seam-Ts`, `X-Seam-Nonce` and `X-Seam-Meta` (the nonce and meta still in their Base64 form), `"\n"` is one line feed, the whole string is UTF-8, and `secret` is the 32-byte shared secret. The output is in standard Base64. **The body is not part of it.**

### How the receiver checks a send

1. `X-Seam-V` (426 or 400, see above), then every header present and well formed (400).
2. The sender's id is blocked: 403.
3. The receiver has no trusted secret and no once-grant for the id: 401.
4. `X-Seam-Ts` is more than 5 minutes (300,000 ms) before or after the receiver's clock: 401. **So both phones need correct clocks; use automatic time.**
5. The signature matches neither the trusted secret nor the once-grant's secret: 401. The trusted secret is tried first.
6. The nonce was already used by this id within the last 10 minutes: 401. (Nonces are remembered per id for 10 minutes; with the 5-minute clock window no replay can get through.)
7. Under a once-grant: the grant is taken (see below), or 401 if another send took it first.
8. The body is read. For a file the receiver first refuses one that would leave too little free storage (on Android, less than 200 MB free after it): 507, before any of the body is read.

A request refused before its body is read is answered with `Connection: close`; the receiver reads and discards at most a little more of the body before closing the connection.

### Once-grants

A once-grant is the secret from a `ONCE` answer, kept by the receiver for the sender's id:

- It expires 120 seconds after it was granted, unused.
- A send signed with it uses it up when the item arrives. If the item's `more` is `true`, the grant is instead renewed for another 120 seconds, for the next item of the same card. The last item of a card has `more` absent or false.
- A send that fails (any status but 200) does not use it up.
- Only one send at a time can use a grant. A later `ONCE` answer to the same id replaces an older grant, and `BLOCK` removes it.
- One grant covers at most 100 items of a card: the 100th item uses it up even if `more` is true, and a later item is refused (401).
- Items sent under a grant are shown as from the name given in that `/pair` request.

### Send status codes

| Status | Meaning |
|---|---|
| 200 | Received and stored. |
| 400 | A header is missing or malformed, `X-Seam-V` is not a whole number of at least 1, the body does not match `size` or is not valid text JSON, or the sender stopped sending for 30 seconds. |
| 401 | Not paired (no trusted secret or grant), stale or future timestamp, bad signature, a reused nonce, or a grant already taken. A sender that was trusted should tell its user to pair again. |
| 403 | The sender is blocked. |
| 413 | A text over 1 MiB, or a text body over its bound. |
| 426 | `X-Seam-V` is higher than 1. |
| 500 | The receiver failed to store a text. |
| 507 | Not enough storage for the file (checked before the body is read), or writing it failed. |

`408` and `429` are not used by `/send`.

## Timeouts a sender should use

- Connect: 5 seconds.
- `/pair`: wait up to 70 seconds for the answer.
- `/send`: no limit on the whole request (big files take long), but give up if nothing moves for 30 seconds.
