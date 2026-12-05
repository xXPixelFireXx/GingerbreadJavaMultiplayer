# Compact Multiplayer Wire Protocol (version 1)

All multibyte values are big-endian. A frame is:

```
[uint16 frameLength][uint8 packetId][payload]
```

`frameLength` counts the packet ID and payload, but not the two-byte length
prefix. It must be between 1 and 65535 inclusive. Strings are UTF-8 preceded
by an unsigned 16-bit byte length (not a character count). Receivers must
consume exactly the payload defined for a packet; trailing or missing bytes
are malformed. Packet codecs validate framing; transport implementations
validate packet-specific payloads.

## Client to server

| ID | Name | Payload |
|---|---|---|
| `0x01` | Reserved | Target-server selection is carried by WISP `CONNECT`, not a JPE data packet. |
| `0x02` | `PLAYER_MOVE_LOOK` | `x,y,z: float32`, `yaw,pitch: float32`, `flags: uint8` (bit 0 on ground, bit 1 sneaking, bit 2 sprinting; other bits zero) |
| `0x03` | `BLOCK_ACTION` | `action: uint8` (`0` start dig, `1` finish dig, `2` place), `x,y,z: int32`, `face: uint8`, `hotbarSlot: uint8` (`0`–`8`) |
| `0x04` | `INVENTORY_SWAP` | `fromSlot: uint8`, `toSlot: uint8` (each `0`–`35`) |
| `0x05` | `SELECT_HOTBAR` | `slot: uint8` (`0`–`8`) |
| `0x06` | `CHAT_SEND` | `message: string` |

## Server to client

| ID | Name | Payload |
|---|---|---|
| `0x10` | `CONNECTION_STATUS` | `status: uint8` (`0` connecting, `1` connected, `2` disconnected/error), `reason: string` |
| `0x11` | `CHUNK_SLICE_SYNC` | `centerChunkX,centerChunkZ: int32`, `radiusChunks: uint8`, `minY,maxY: int32` (inclusive), `runCount: uint16`, then `runCount` pairs of `runLength: uint16`, `blockRegistryId: uint16` |
| `0x12` | `BLOCK_UPDATE` | `x,y,z: int32`, `blockRegistryId: uint16` |
| `0x13` | `PLAYER_POS_SYNC` | `x,y,z: float32`, `yaw,pitch: float32`, `health: float32`, `food: uint8` |
| `0x14` | `ENTITY_BATCH_SYNC` | `count: uint16`, then `count` records: `entityId: int32`, `entityType: uint8` (`0` other player, `1` mob), `mobRegistryId: uint16`, `x,y,z: float32`, `yaw,pitch: float32`, `removedFlag: uint8` (`0` active, `1` removed) |
| `0x15` | `INVENTORY_FULL_SYNC` | Exactly 36 records of `itemRegistryId: uint16`, `count: uint8`, `damageOrState: uint8` |
| `0x16` | `CHAT_RECEIVE` | `formattedText: string` |

Chunk slices cover the square of chunks from
`centerChunkX/Z - radiusChunks` through `centerChunkX/Z + radiusChunks`,
inclusive. Within that area blocks are ordered by increasing `y`, then `z`,
then `x`; each chunk column is 16 by 16 blocks. RLE runs concatenate to exactly
`(2 * radiusChunks + 1)^2 * 256 * (maxY - minY + 1)` block IDs. Run lengths
must be nonzero. A slice must fit in one frame; send multiple bounded slices
if necessary. The registry ID `0` represents air.

Player and entity angles are degrees. Floats use IEEE-754 binary32 encoding.
All packet payloads are opaque to the framing layer; unknown packet IDs may be
passed through by generic framing implementations.

## Standalone WISP/1 WebSocket transport

The optional standalone framework APK listens on
`ws://127.0.0.1:8765/wisp`. The combined client APK uses Android's local Binder
to call its embedded framework service directly and does not open a loopback
socket. The standalone WebSocket upgrade must negotiate the `wisp-v1`
subprotocol. TLS and `wss://` are not used. Each
WebSocket binary message contains exactly one WISP frame:

```
[uint16 frameLength][uint8 frameType][payload]
```

`frameLength` includes the type and payload, not the two-byte prefix. WISP
frame types are:

| Type | Name | Payload |
|---|---|---|
| `0x01` | `CONNECT` | `host: string`, `port: uint16`, `username: string` |
| `0x02` | `DATA` | Exactly one complete JPE packet frame |
| `0x03` | `CLOSE` | Optional UTF-8 disconnect reason |
| `0x04` | `CONTINUE` | Empty |

`CONNECT` selects an offline-mode Java 1.8.8 server without closing the local
WebSocket. A new `CONNECT` replaces the upstream Minecraft session while
retaining that local transport. Gameplay JPE packets are carried in `DATA`.
Because a `DATA` frame also has its own uint16 length prefix and frame type, a
JPE frame carried inside it is limited to 65,532 bytes.
Client WebSocket frames are masked as required by WebSocket; server frames are
unmasked. Text messages and extensions are not used. Ping frames receive pong
replies, and a close frame terminates the local session. WISP frame lengths
are bounded by uint16; oversized or malformed frames must be rejected.

## Direct Eaglercraft WebSocket connection

The combined Android client also accepts direct Eaglercraft 1.8.8 server URLs
using `ws://` or `wss://`. It negotiates Eagler protocol 3 (offering protocol
2 as a fallback) and Minecraft protocol 47, then exchanges the Eagler username,
UUID, skin, and ready handshake messages. After the handshake, each WebSocket
binary message contains one raw Minecraft protocol-47 packet: packet ID and
payload, without the TCP packet-length prefix. WebSocket client frames are
masked; binary messages, fragmentation, and control-frame ping/pong are
validated. Text messages and WebSocket extensions are not supported.

`wss://` uses bundled Bouncy Castle TLS 1.2 because the Android API-10 platform
TLS stack is too old for many current servers. Certificate-chain and hostname
verification remain enabled. This connection path supports unauthenticated
offline usernames; online-mode authentication and Minecraft TCP compression
framing are not implemented for Eaglercraft WebSockets. The optional standalone
WISP listener remains a separate, local transport and does not provide direct
Eaglercraft proxying.
