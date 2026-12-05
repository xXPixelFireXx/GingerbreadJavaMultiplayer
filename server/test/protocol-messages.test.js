'use strict';

var assert = require('assert');
var path = require('path');
var Registry = require('../src/protocol/registry').Registry;
var messages = require('../src/protocol/messages');

var registry = new Registry().load(path.resolve(
    __dirname, '../../client/assets/default_pack/registry.txt'));
assert.strictEqual(registry.getId('BLOCK', 'grass_block'), 2);
assert.strictEqual(registry.getId('ITEM', 'apple'), 7);
assert.strictEqual(registry.getId('MOB', 'pig'), 9);
assert.strictEqual(registry.getId('BLOCK', 'not_registered'), 0);

var connect = new messages.Writer(64)
    .string('example.org')
    .uint16(25565)
    .string('Steve')
    .uint8(0)
    .toBuffer();
assert.deepStrictEqual(messages.decodeConnect(connect), {
    host: 'example.org',
    port: 25565,
    username: 'Steve',
    authMode: 0
});

var move = new messages.Writer(21)
    .float32(1.5).float32(64).float32(-3)
    .float32(90).float32(0).uint8(5)
    .toBuffer();
assert.deepStrictEqual(messages.decodeMove(move), {
    x: 1.5,
    y: 64,
    z: -3,
    yaw: 90,
    pitch: 0,
    flags: 5
});

assert.throws(function () {
    messages.decodeInventorySwap(Buffer.from([36, 0]));
}, /out of range/);
assert.throws(function () {
    messages.decodeChat(Buffer.from([0, 3, 0x61]));
}, /truncated/);

var inventory = new Array(36);
var index;
for (index = 0; index < inventory.length; index++) {
    inventory[index] = { itemId: index, count: index + 1, state: 0 };
}
assert.strictEqual(messages.encodeInventory(inventory).length, 144);

console.log('protocol message tests passed');
