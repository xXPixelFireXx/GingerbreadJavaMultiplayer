'use strict';

var MAX_FRAME_LENGTH = 0xffff;

function validatePacketId(packetId) {
    if (!Number.isInteger(packetId) || packetId < 0 || packetId > 0xff) {
        throw new RangeError('packetId must be an unsigned 8-bit integer');
    }
}

function encodePacket(packetId, payload) {
    validatePacketId(packetId);
    if (!Buffer.isBuffer(payload)) {
        throw new TypeError('payload must be a Buffer');
    }

    var frameLength = payload.length + 1;
    if (frameLength > MAX_FRAME_LENGTH) {
        throw new RangeError('packet exceeds maximum frame length');
    }

    var frame = Buffer.allocUnsafe(frameLength + 2);
    frame.writeUInt16BE(frameLength, 0);
    frame.writeUInt8(packetId, 2);
    payload.copy(frame, 3);
    return frame;
}

function decodePacket(frame) {
    if (!Buffer.isBuffer(frame)) {
        throw new TypeError('frame must be a Buffer');
    }
    if (frame.length < 3) {
        throw new RangeError('frame is too short');
    }

    var frameLength = frame.readUInt16BE(0);
    if (frameLength === 0 || frameLength !== frame.length - 2) {
        throw new RangeError('frame length prefix does not match frame size');
    }

    return {
        packetId: frame.readUInt8(2),
        payload: frame.slice(3)
    };
}

function FrameDecoder() {
    this._buffer = Buffer.alloc(0);
}

FrameDecoder.prototype.push = function (chunk) {
    if (!Buffer.isBuffer(chunk)) {
        throw new TypeError('chunk must be a Buffer');
    }
    if (chunk.length === 0) {
        return [];
    }

    this._buffer = this._buffer.length === 0
        ? Buffer.from(chunk)
        : Buffer.concat([this._buffer, chunk]);

    var packets = [];
    var offset = 0;
    while (this._buffer.length - offset >= 2) {
        var frameLength = this._buffer.readUInt16BE(offset);
        if (frameLength === 0) {
            this._buffer = Buffer.alloc(0);
            throw new RangeError('frame length must include a packet ID');
        }
        var totalLength = frameLength + 2;
        if (this._buffer.length - offset < totalLength) {
            break;
        }

        var frame = this._buffer.slice(offset, offset + totalLength);
        packets.push(decodePacket(frame));
        offset += totalLength;
    }

    if (offset > 0) {
        this._buffer = Buffer.from(this._buffer.slice(offset));
    }
    return packets;
};

module.exports = {
    MAX_FRAME_LENGTH: MAX_FRAME_LENGTH,
    FrameDecoder: FrameDecoder,
    encodePacket: encodePacket,
    decodePacket: decodePacket
};
