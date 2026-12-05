'use strict';

var assert = require('assert');
var EventEmitter = require('events').EventEmitter;
var WebSocketPeer = require('../src/wisp/websocket-server').WebSocketPeer;

function FakeSocket() {
    EventEmitter.call(this);
    this.writableLength = 0;
    this.writes = [];
    this.ended = false;
}

FakeSocket.prototype = Object.create(EventEmitter.prototype);
FakeSocket.prototype.constructor = FakeSocket;
FakeSocket.prototype.write = function (buffer) {
    this.writes.push(Buffer.from(buffer));
    return true;
};
FakeSocket.prototype.end = function () {
    this.ended = true;
};

function clientFrame(opcode, payload, fin) {
    var mask = Buffer.from([0x12, 0x34, 0x56, 0x78]);
    var frame = Buffer.alloc(payload.length + 6);
    frame[0] = (fin ? 0x80 : 0) | opcode;
    frame[1] = 0x80 | payload.length;
    mask.copy(frame, 2);
    var index;
    for (index = 0; index < payload.length; index++) {
        frame[index + 6] = payload[index] ^ mask[index & 3];
    }
    return frame;
}

var socket = new FakeSocket();
var peer = new WebSocketPeer(socket);
var received = null;
peer.on('error', function (error) {
    throw error;
});
peer.on('binary', function (message) {
    received = message;
});

var payload = Buffer.from([0x00, 0x03, 0x10]);
var first = clientFrame(2, payload.slice(0, 1), false);
var second = clientFrame(0, payload.slice(1), true);
socket.emit('data', first.slice(0, 3));
socket.emit('data', Buffer.concat([first.slice(3), second]));
assert.deepStrictEqual(received, payload);

assert.strictEqual(peer.sendBinary(Buffer.from([0x82, 0x01])), true);
assert.strictEqual(socket.writes[0][0], 0x82);
assert.strictEqual(socket.writes[0][1], 2);
assert.deepStrictEqual(socket.writes[0].slice(2), Buffer.from([0x82, 0x01]));

socket.emit('data', clientFrame(9, Buffer.from([7]), true));
assert.strictEqual(socket.writes[1][0], 0x8a);
assert.deepStrictEqual(socket.writes[1].slice(2), Buffer.from([7]));

console.log('WebSocket WISP framing tests passed');
