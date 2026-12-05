'use strict';

var assert = require('assert');
var codec = require('../src/protocol/packet-codec');

var payload = Buffer.from([0x00, 0xff, 0x42]);
var frame = codec.encodePacket(0x10, payload);
assert.deepStrictEqual(frame, Buffer.from([0x00, 0x04, 0x10, 0x00, 0xff, 0x42]));
assert.deepStrictEqual(codec.decodePacket(frame), {
    packetId: 0x10,
    payload: payload
});

var decoder = new codec.FrameDecoder();
assert.deepStrictEqual(decoder.push(frame.slice(0, 1)), []);
assert.deepStrictEqual(decoder.push(frame.slice(1, 4)), []);
assert.deepStrictEqual(decoder.push(frame.slice(4)), [{
    packetId: 0x10,
    payload: payload
}]);
assert.deepStrictEqual(decoder.push(Buffer.concat([frame, frame])).length, 2);

assert.throws(function () {
    codec.decodePacket(Buffer.from([0x00, 0x02, 0x10]));
}, /frame length prefix/);
assert.throws(function () {
    codec.encodePacket(0x100, Buffer.alloc(0));
}, /packetId/);
assert.throws(function () {
    codec.encodePacket(0x01, Buffer.alloc(0xffff));
}, /maximum frame length/);
assert.throws(function () {
    new codec.FrameDecoder().push(Buffer.from([0x00, 0x00]));
}, /must include a packet ID/);

console.log('packet codec tests passed');
