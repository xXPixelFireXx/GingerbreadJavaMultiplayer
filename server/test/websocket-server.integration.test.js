'use strict';

var assert = require('assert');
var crypto = require('crypto');
var net = require('net');
var WebSocketServer = require('../src/wisp/websocket-server').WebSocketServer;

var server = new WebSocketServer({ path: '/wisp' });
var client;
var completed = false;
var timeout = setTimeout(function () {
    fail(new Error('WebSocket integration test timed out'));
}, 3000);

server.on('connection', function (peer) {
    peer.on('binary', function (message) {
        peer.sendBinary(message);
    });
});

server.listen(0, '127.0.0.1', function () {
    client = net.connect(server.server.address().port, '127.0.0.1');
    var response = Buffer.alloc(0);
    var upgraded = false;
    var key = crypto.randomBytes(16).toString('base64');

    client.on('connect', function () {
        client.write('GET /wisp HTTP/1.1\r\n'
            + 'Host: 127.0.0.1\r\n'
            + 'Upgrade: websocket\r\n'
            + 'Connection: Upgrade\r\n'
            + 'Sec-WebSocket-Key: ' + key + '\r\n'
            + 'Sec-WebSocket-Version: 13\r\n'
            + 'Sec-WebSocket-Protocol: wisp-v1\r\n\r\n');
    });

    client.on('data', function (chunk) {
        response = Buffer.concat([response, chunk]);
        if (!upgraded) {
            var headerEnd = response.indexOf('\r\n\r\n');
            if (headerEnd < 0) {
                return;
            }
            var headers = response.slice(0, headerEnd).toString('ascii');
            assert(headers.indexOf('101 Switching Protocols') >= 0);
            assert(headers.toLowerCase().indexOf(
                'sec-websocket-protocol: wisp-v1') >= 0);
            assert(headers.indexOf(crypto.createHash('sha1')
                .update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11')
                .digest('base64')) >= 0);
            response = response.slice(headerEnd + 4);
            upgraded = true;
            client.write(maskedBinary(Buffer.from([0, 2, 6])));
        }
        if (upgraded && response.length >= 5) {
            assert.strictEqual(response[0], 0x82);
            assert.strictEqual(response[1], 3);
            assert.deepStrictEqual(response.slice(2, 5), Buffer.from([0, 2, 6]));
            finish();
        }
    });
    client.on('error', fail);
});

function maskedBinary(payload) {
    var mask = Buffer.from([0x12, 0x34, 0x56, 0x78]);
    var frame = Buffer.alloc(payload.length + 6);
    frame[0] = 0x82;
    frame[1] = 0x80 | payload.length;
    mask.copy(frame, 2);
    var index;
    for (index = 0; index < payload.length; index++) {
        frame[index + 6] = payload[index] ^ mask[index & 3];
    }
    return frame;
}

function finish(error) {
    if (completed) {
        return;
    }
    completed = true;
    clearTimeout(timeout);
    if (client) {
        client.destroy();
    }
    server.close(function () {
        if (error) {
            console.error(error.stack || error);
            process.exitCode = 1;
            return;
        }
        console.log('WebSocket server integration test passed');
    });
}

function fail(error) {
    finish(error);
}
