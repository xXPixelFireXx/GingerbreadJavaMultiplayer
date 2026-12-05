'use strict';

var crypto = require('crypto');
var EventEmitter = require('events').EventEmitter;
var http = require('http');
var MAX_MESSAGE_LENGTH = 65537;
var MAX_BUFFER_LENGTH = MAX_MESSAGE_LENGTH * 2 + 32;
var SUBPROTOCOL = 'wisp-v1';
var WEBSOCKET_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

function WebSocketServer(options) {
    EventEmitter.call(this);
    this.path = options.path || '/wisp';
    this.peers = new Set();
    this.server = http.createServer(this._handleHttp.bind(this));
    this.server.on('upgrade', this._handleUpgrade.bind(this));
    this.server.on('error', this.emit.bind(this, 'error'));
}

WebSocketServer.prototype = Object.create(EventEmitter.prototype);
WebSocketServer.prototype.constructor = WebSocketServer;

WebSocketServer.prototype.listen = function (port, host, callback) {
    this.server.listen(port, host, callback);
};

WebSocketServer.prototype.close = function (callback) {
    this.peers.forEach(function (peer) {
        peer.close(1001, 'server shutting down');
    });
    this.server.close(callback);
};

WebSocketServer.prototype._handleHttp = function (request, response) {
    response.writeHead(404, { 'Content-Type': 'text/plain' });
    response.end('WISP WebSocket endpoint required\n');
};

WebSocketServer.prototype._handleUpgrade = function (request, socket) {
    var key = request.headers['sec-websocket-key'];
    var protocols = (request.headers['sec-websocket-protocol'] || '')
        .split(',').map(function (value) { return value.trim(); });
    var keyBytes = key ? Buffer.from(key, 'base64') : Buffer.alloc(0);
    var valid = request.method === 'GET'
        && request.url && request.url.split('?')[0] === this.path
        && request.headers.upgrade
        && request.headers.upgrade.toLowerCase() === 'websocket'
        && hasToken(request.headers.connection, 'upgrade')
        && request.headers['sec-websocket-version'] === '13'
        && keyBytes.length === 16
        && keyBytes.toString('base64') === key
        && protocols.indexOf(SUBPROTOCOL) !== -1
        && !request.headers['sec-websocket-extensions'];
    if (!valid) {
        socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
        return;
    }

    var accept = crypto.createHash('sha1')
        .update(key + WEBSOCKET_GUID)
        .digest('base64');
    socket.write('HTTP/1.1 101 Switching Protocols\r\n'
        + 'Upgrade: websocket\r\n'
        + 'Connection: Upgrade\r\n'
        + 'Sec-WebSocket-Accept: ' + accept + '\r\n'
        + 'Sec-WebSocket-Protocol: ' + SUBPROTOCOL + '\r\n'
        + '\r\n');

    var peer = new WebSocketPeer(socket);
    this.peers.add(peer);
    var peers = this.peers;
    peer.once('close', function () {
        peers.delete(peer);
    });
    this.emit('connection', peer, request);
};

function WebSocketPeer(socket) {
    EventEmitter.call(this);
    this.socket = socket;
    this.buffer = Buffer.alloc(0);
    this.fragmentOpcode = 0;
    this.fragmentParts = [];
    this.fragmentLength = 0;
    this.closed = false;

    var self = this;
    socket.on('data', function (chunk) {
        self._onData(chunk);
    });
    socket.on('error', function (error) {
        self.emit('error', error);
        self._finish();
    });
    socket.on('close', function () {
        self._finish();
    });
    socket.on('drain', function () {
        self.emit('drain');
    });
}

WebSocketPeer.prototype = Object.create(EventEmitter.prototype);
WebSocketPeer.prototype.constructor = WebSocketPeer;

WebSocketPeer.prototype.sendBinary = function (payload) {
    if (this.closed) {
        return false;
    }
    if (!Buffer.isBuffer(payload) || payload.length > MAX_MESSAGE_LENGTH) {
        throw new RangeError('invalid WISP binary payload size');
    }
    if (this.socket.writableLength > 1024 * 1024) {
        this.close(1013, 'client is too slow');
        return false;
    }
    return this._writeFrame(2, payload);
};

WebSocketPeer.prototype.close = function (code, reason) {
    if (this.closed) {
        return;
    }
    var reasonBytes = Buffer.from(reason || '', 'utf8');
    var payload = Buffer.alloc(Math.min(reasonBytes.length, 123) + 2);
    payload.writeUInt16BE(code || 1000, 0);
    reasonBytes.copy(payload, 2, 0, payload.length - 2);
    this._writeFrame(8, payload);
    this._finish();
    this.socket.end();
};

WebSocketPeer.prototype._onData = function (chunk) {
    if (this.closed) {
        return;
    }
    if (this.buffer.length + chunk.length > MAX_BUFFER_LENGTH) {
        this._protocolError('incoming WebSocket buffer exceeds limit');
        return;
    }
    this.buffer = this.buffer.length === 0
        ? chunk
        : Buffer.concat([this.buffer, chunk]);
    try {
        this._parseFrames();
    } catch (error) {
        this._protocolError(error.message);
    }
};

WebSocketPeer.prototype._parseFrames = function () {
    while (this.buffer.length >= 2 && !this.closed) {
        var first = this.buffer[0];
        var second = this.buffer[1];
        var fin = (first & 0x80) !== 0;
        var opcode = first & 0x0f;
        if ((first & 0x70) !== 0 || (second & 0x80) === 0) {
            throw new Error('client frame has unsupported flags or is not masked');
        }

        var payloadLength = second & 0x7f;
        var headerLength = 2;
        if (payloadLength === 126) {
            if (this.buffer.length < 4) {
                return;
            }
            payloadLength = this.buffer.readUInt16BE(2);
            if (payloadLength < 126) {
                throw new Error('non-canonical WebSocket frame length');
            }
            headerLength = 4;
        } else if (payloadLength === 127) {
            if (this.buffer.length < 10) {
                return;
            }
            var largeLength = this.buffer.readBigUInt64BE(2);
            if (largeLength > BigInt(MAX_MESSAGE_LENGTH)) {
                throw new Error('WebSocket frame exceeds WISP size limit');
            }
            if (largeLength < 65536) {
                throw new Error('non-canonical WebSocket frame length');
            }
            payloadLength = Number(largeLength);
            headerLength = 10;
        }
        var control = opcode >= 8;
        if (payloadLength > MAX_MESSAGE_LENGTH
                || (control && (!fin || payloadLength > 125))) {
            throw new Error('invalid WebSocket frame length');
        }
        var frameLength = headerLength + 4 + payloadLength;
        if (this.buffer.length < frameLength) {
            return;
        }

        var maskOffset = headerLength;
        var payloadOffset = headerLength + 4;
        var mask0 = this.buffer[maskOffset];
        var mask1 = this.buffer[maskOffset + 1];
        var mask2 = this.buffer[maskOffset + 2];
        var mask3 = this.buffer[maskOffset + 3];
        var mask = [mask0, mask1, mask2, mask3];
        var payload = Buffer.allocUnsafe(payloadLength);
        var index;
        for (index = 0; index < payloadLength; index++) {
            payload[index] = this.buffer[payloadOffset + index]
                ^ mask[index & 3];
        }
        this.buffer = this.buffer.subarray(frameLength);
        this._handleFrame(opcode, fin, payload);
    }
};

WebSocketPeer.prototype._handleFrame = function (opcode, fin, payload) {
    if (opcode === 8) {
        this._writeFrame(8, payload);
        this._finish();
        this.socket.end();
        return;
    }
    if (opcode === 9) {
        this._writeFrame(10, payload);
        return;
    }
    if (opcode === 10) {
        return;
    }
    if (opcode === 2) {
        if (this.fragmentOpcode !== 0) {
            throw new Error('nested WebSocket data message');
        }
        this.fragmentOpcode = 2;
    } else if (opcode !== 0 || this.fragmentOpcode === 0) {
        throw new Error('WISP accepts binary WebSocket messages only');
    }

    this.fragmentParts.push(payload);
    this.fragmentLength += payload.length;
    if (this.fragmentLength > MAX_MESSAGE_LENGTH) {
        throw new Error('WISP message exceeds maximum size');
    }
    if (fin) {
        var message = this.fragmentParts.length === 1
            ? this.fragmentParts[0]
            : Buffer.concat(this.fragmentParts, this.fragmentLength);
        this.fragmentParts = [];
        this.fragmentLength = 0;
        this.fragmentOpcode = 0;
        this.emit('binary', message);
    }
};

WebSocketPeer.prototype._writeFrame = function (opcode, payload) {
    var headerLength;
    if (payload.length <= 125) {
        headerLength = 2;
    } else if (payload.length <= 65535) {
        headerLength = 4;
    } else {
        headerLength = 10;
    }
    var frame = Buffer.allocUnsafe(headerLength + payload.length);
    frame[0] = 0x80 | opcode;
    if (headerLength === 2) {
        frame[1] = payload.length;
    } else if (headerLength === 4) {
        frame[1] = 126;
        frame.writeUInt16BE(payload.length, 2);
    } else {
        frame[1] = 127;
        frame.writeUInt32BE(0, 2);
        frame.writeUInt32BE(payload.length, 6);
    }
    payload.copy(frame, headerLength);
    return this.socket.write(frame);
};

WebSocketPeer.prototype._protocolError = function (message) {
    this.emit('error', new Error(message));
    this.close(1002, 'protocol error');
};

WebSocketPeer.prototype._finish = function () {
    if (this.closed) {
        return;
    }
    this.closed = true;
    this.emit('close');
};

function hasToken(headerValue, token) {
    if (typeof headerValue !== 'string') {
        return false;
    }
    return headerValue.split(',').some(function (value) {
        return value.trim().toLowerCase() === token;
    });
}

module.exports = {
    WebSocketServer: WebSocketServer,
    WebSocketPeer: WebSocketPeer,
    MAX_MESSAGE_LENGTH: MAX_MESSAGE_LENGTH,
    SUBPROTOCOL: SUBPROTOCOL
};
