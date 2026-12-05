'use strict';

var path = require('path');
var MinecraftSession = require('./bridge/minecraft-session');
var Registry = require('./protocol/registry').Registry;
var WebSocketServer = require('./wisp/websocket-server').WebSocketServer;

var registryPath = process.env.MC_THIN_REGISTRY
    ? path.resolve(process.env.MC_THIN_REGISTRY)
    : path.resolve(__dirname, '../../client/assets/default_pack/registry.txt');
var registry = new Registry().load(registryPath);
var server = new WebSocketServer({ path: '/wisp' });
var port = parsePort(process.env.PORT || '3000');
var host = process.env.HOST || '0.0.0.0';

server.on('connection', function (peer) {
    new MinecraftSession(peer, registry);
});
server.on('error', function (error) {
    console.error('WISP HTTP server error:', error.message);
    process.exit(1);
});
server.listen(port, host, function () {
    console.log('WISP/1 bridge listening on ' + host + ':' + port + '/wisp');
    console.log('Registry loaded from ' + registryPath);
    console.log('Use a TLS-terminating reverse proxy for wss:// URLs.');
});

process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);

function parsePort(value) {
    var port = Number(value);
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
        throw new Error('PORT must be an integer from 1 to 65535');
    }
    return port;
}

function shutdown() {
    server.close(function () {
        process.exit(0);
    });
}
