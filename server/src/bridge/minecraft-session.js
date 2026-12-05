'use strict';

var mineflayer = require('mineflayer');
var Vec3 = require('vec3').Vec3;
var messages = require('../protocol/messages');
var codec = require('../protocol/packet-codec');
var TYPES = require('../protocol/registry').TYPES;

var RADIUS_CHUNKS = 2;
var SLICE_HEIGHT = 2;
var MAX_ENTITIES = 128;
var FACE_NORMALS = [
    [0, -1, 0],
    [0, 1, 0],
    [0, 0, -1],
    [0, 0, 1],
    [-1, 0, 0],
    [1, 0, 0]
];

function MinecraftSession(peer, registry) {
    this.peer = peer;
    this.registry = registry;
    this.bot = null;
    this.closed = false;
    this.packetChain = Promise.resolve();
    this.chunkTimer = null;
    this.chunkGeneration = 0;
    this.positionTimer = null;
    this.entityTimer = null;
    this.inventoryTimer = null;
    this.pendingDig = null;
    this.knownEntities = new Map();
    this.previousInventory = null;
    this.samplePosition = new Vec3(0, 0, 0);

    var self = this;
    peer.on('binary', function (message) {
        self.packetChain = self.packetChain
            .then(function () { return self._handleMessage(message); })
            .catch(function (error) {
                self._sendStatus(2, error.message);
                self.peer.close(1002, 'invalid packet');
                self.close();
            });
    });
    peer.on('error', function (error) {
        console.error('WISP peer error:', error.message);
        self.close();
    });
    peer.on('close', function () {
        self.close();
    });
}

MinecraftSession.prototype._handleMessage = async function (message) {
    var packet = codec.decodePacket(message);
    switch (packet.packetId) {
    case 0x01:
        this._connect(messages.decodeConnect(packet.payload));
        return;
    case 0x02:
        this._move(messages.decodeMove(packet.payload));
        return;
    case 0x03:
        await this._blockAction(messages.decodeBlockAction(packet.payload));
        return;
    case 0x04:
        await this._swapInventory(messages.decodeInventorySwap(packet.payload));
        return;
    case 0x05:
        this._selectHotbar(messages.decodeSelectHotbar(packet.payload));
        return;
    case 0x06:
        this._chat(messages.decodeChat(packet.payload));
        return;
    default:
        throw new Error('unknown client packet ID: ' + packet.packetId);
    }
};

MinecraftSession.prototype._connect = function (details) {
    if (this.bot) {
        throw new Error('a Java server session is already active');
    }
    this._sendStatus(0, 'Connecting to ' + details.host + ':' + details.port);
    var auth = details.authMode === 1 ? 'microsoft' : 'offline';
    var bot;
    try {
        bot = mineflayer.createBot({
            host: details.host,
            port: details.port,
            username: details.username,
            auth: auth,
            version: false,
            hideErrors: true
        });
    } catch (error) {
        throw new Error('unable to start Minecraft protocol client: ' + error.message);
    }
    this.bot = bot;
    this._attachBot(bot);
};

MinecraftSession.prototype._attachBot = function (bot) {
    var self = this;
    bot.once('spawn', function () {
        if (self.closed || self.bot !== bot) {
            return;
        }
        self._sendStatus(1, 'Connected to Java server (' + bot.version + ')');
        self._sendPlayerPosition();
        self._scheduleChunkSync();
        self._sendEntities();
        self._sendInventory();
        self.positionTimer = setInterval(function () {
            self._sendPlayerPosition();
        }, 100);
        self.entityTimer = setInterval(function () {
            self._sendEntities();
        }, 500);
        self.inventoryTimer = setInterval(function () {
            self._sendInventory();
        }, 500);
    });
    bot.on('move', function () {
        self._sendPlayerPosition();
        self._scheduleChunkSyncIfCenterChanged();
    });
    bot.on('chunkColumnLoad', function () {
        self._scheduleChunkSync();
    });
    bot.on('blockUpdate', function (oldBlock, newBlock) {
        if (newBlock && newBlock.position) {
            self._sendBlockUpdate(newBlock);
        }
    });
    bot.on('health', function () {
        self._sendPlayerPosition();
    });
    bot.on('message', function (message) {
        self._sendChat(message && message.toString ? message.toString() : String(message));
    });
    bot.on('kicked', function (reason) {
        self._sendStatus(2, stringifyReason(reason));
    });
    bot.on('error', function (error) {
        self._sendStatus(2, error.message);
    });
    bot.on('end', function (reason) {
        if (self.bot === bot) {
            self.bot = null;
            self._clearBotTimers();
            self._sendStatus(2, reason ? String(reason) : 'Java server disconnected');
        }
    });
};

MinecraftSession.prototype._move = function (move) {
    var bot = this._requireBot();
    var entity = bot.entity;
    if (!entity || !entity.position) {
        return;
    }
    entity.position.set(move.x, move.y, move.z);
    entity.onGround = (move.flags & 1) !== 0;
    bot.setControlState('sneak', (move.flags & 2) !== 0);
    bot.setControlState('sprint', (move.flags & 4) !== 0);
    bot.look(move.yaw * Math.PI / 180, move.pitch * Math.PI / 180, true);
    bot._client.write('position', {
        x: move.x,
        y: move.y,
        z: move.z,
        onGround: entity.onGround
    });
    this._scheduleChunkSyncIfCenterChanged();
};

MinecraftSession.prototype._blockAction = async function (action) {
    var bot = this._requireBot();
    if (action.action === 0) {
        this.pendingDig = {
            x: action.x,
            y: action.y,
            z: action.z,
            hotbarSlot: action.hotbarSlot
        };
        bot.setQuickBarSlot(action.hotbarSlot);
        return;
    }
    if (action.action === 1) {
        var pending = this.pendingDig;
        this.pendingDig = null;
        if (!pending || pending.x !== action.x || pending.y !== action.y
                || pending.z !== action.z) {
            return;
        }
        var block = bot.blockAt(new Vec3(action.x, action.y, action.z), false);
        if (block) {
            await bot.dig(block);
        }
        return;
    }

    bot.setQuickBarSlot(action.hotbarSlot);
    var normal = FACE_NORMALS[action.face];
    var target = new Vec3(action.x - normal[0],
        action.y - normal[1], action.z - normal[2]);
    var referenceBlock = bot.blockAt(target, false);
    if (referenceBlock) {
        await bot.placeBlock(referenceBlock, new Vec3(normal[0], normal[1], normal[2]));
    }
};

MinecraftSession.prototype._swapInventory = async function (swap) {
    var bot = this._requireBot();
    if (bot.currentWindow) {
        throw new Error('close the open Java inventory window before swapping');
    }
    var fromSlot = toWindowSlot(swap.fromSlot);
    var toSlot = toWindowSlot(swap.toSlot);
    await bot.clickWindow(fromSlot, 0, 0);
    await bot.clickWindow(toSlot, 0, 0);
    await bot.clickWindow(fromSlot, 0, 0);
    this._sendInventory();
};

MinecraftSession.prototype._selectHotbar = function (slot) {
    this._requireBot().setQuickBarSlot(slot);
};

MinecraftSession.prototype._chat = function (message) {
    if (message.length > 256) {
        throw new Error('chat message exceeds Java client limit');
    }
    this._requireBot().chat(message);
};

MinecraftSession.prototype._sendPlayerPosition = function () {
    var bot = this.bot;
    if (!bot || !bot.entity || !bot.entity.position) {
        return;
    }
    var position = bot.entity.position;
    this._sendPacket(0x13, messages.encodePlayerPosition({
        x: position.x,
        y: position.y,
        z: position.z,
        yaw: bot.entity.yaw * 180 / Math.PI,
        pitch: bot.entity.pitch * 180 / Math.PI,
        health: bot.health || 0,
        food: bot.food || 0
    }));
};

MinecraftSession.prototype._scheduleChunkSyncIfCenterChanged = function () {
    var bot = this.bot;
    if (!bot || !bot.entity || !bot.entity.position) {
        return;
    }
    var chunkX = Math.floor(bot.entity.position.x / 16);
    var chunkZ = Math.floor(bot.entity.position.z / 16);
    if (chunkX !== this.lastChunkX || chunkZ !== this.lastChunkZ) {
        this._scheduleChunkSync();
    }
};

MinecraftSession.prototype._scheduleChunkSync = function () {
    if (this.closed || !this.bot || !this.bot.entity
            || !this.bot.entity.position || this.chunkTimer) {
        return;
    }
    var self = this;
    this.chunkTimer = setTimeout(function () {
        self.chunkTimer = null;
        self._beginChunkSync();
    }, 100);
};

MinecraftSession.prototype._beginChunkSync = function () {
    var bot = this.bot;
    if (this.closed || !bot || !bot.entity || !bot.entity.position || !bot.game) {
        return;
    }
    var centerX = Math.floor(bot.entity.position.x / 16);
    var centerZ = Math.floor(bot.entity.position.z / 16);
    var minY = bot.game.minY;
    var height = Math.min(bot.game.height, 384);
    if (!Number.isInteger(minY) || !Number.isInteger(height) || height < 1) {
        this._sendStatus(2, 'Java server returned invalid world height');
        return;
    }
    var maxY = minY + height - 1;
    this.lastChunkX = centerX;
    this.lastChunkZ = centerZ;
    var generation = ++this.chunkGeneration;
    this._sendChunkSlice(centerX, centerZ, minY, maxY, generation);
};

MinecraftSession.prototype._sendChunkSlice = function (
        centerX, centerZ, minimumY, maximumY, generation) {
    if (this.closed || generation !== this.chunkGeneration || !this.bot) {
        return;
    }
    var sliceMaxY = Math.min(minimumY + SLICE_HEIGHT - 1, maximumY);
    var width = (RADIUS_CHUNKS * 2 + 1) * 16;
    var blockCount = width * width * (sliceMaxY - minimumY + 1);
    var blocks = new Uint16Array(blockCount);
    var writeIndex = 0;
    var y;
    var z;
    var x;
    for (y = minimumY; y <= sliceMaxY; y++) {
        for (z = (centerZ - RADIUS_CHUNKS) * 16;
                z < (centerZ + RADIUS_CHUNKS + 1) * 16; z++) {
            for (x = (centerX - RADIUS_CHUNKS) * 16;
                    x < (centerX + RADIUS_CHUNKS + 1) * 16; x++) {
                this.samplePosition.set(x, y, z);
                var block = this.bot.blockAt(this.samplePosition, false);
                blocks[writeIndex++] = block
                    ? this.registry.getId(TYPES.BLOCK, block.name) : 0;
            }
        }
    }
    var writable = this._writeChunkSlice(
        centerX, centerZ, minimumY, sliceMaxY, blocks);

    if (sliceMaxY < maximumY) {
        var self = this;
        var continueSync = function () {
            self._sendChunkSlice(centerX, centerZ, sliceMaxY + 1,
                maximumY, generation);
        };
        if (writable) {
            setImmediate(continueSync);
        } else {
            this.peer.once('drain', continueSync);
        }
    }
};

MinecraftSession.prototype._writeChunkSlice = function (
        centerX, centerZ, minimumY, maximumY, blocks) {
    var runCount = 0;
    var runValue = blocks[0];
    var runLength = 1;
    var index;
    for (index = 1; index < blocks.length; index++) {
        if (blocks[index] === runValue && runLength < 65535) {
            runLength++;
        } else {
            runCount++;
            runValue = blocks[index];
            runLength = 1;
        }
    }
    runCount++;
    if (runCount > 16378) {
        throw new Error('chunk slice RLE exceeds one compact protocol frame');
    }

    var payload = Buffer.allocUnsafe(19 + runCount * 4);
    payload.writeInt32BE(centerX, 0);
    payload.writeInt32BE(centerZ, 4);
    payload.writeUInt8(RADIUS_CHUNKS, 8);
    payload.writeInt32BE(minimumY, 9);
    payload.writeInt32BE(maximumY, 13);
    payload.writeUInt16BE(runCount, 17);
    var offset = 19;
    runValue = blocks[0];
    runLength = 1;
    for (index = 1; index <= blocks.length; index++) {
        if (index < blocks.length && blocks[index] === runValue
                && runLength < 65535) {
            runLength++;
            continue;
        }
        payload.writeUInt16BE(runLength, offset);
        payload.writeUInt16BE(runValue, offset + 2);
        offset += 4;
        if (index < blocks.length) {
            runValue = blocks[index];
            runLength = 1;
        }
    }
    return this._sendPacket(0x11, payload);
};

MinecraftSession.prototype._sendBlockUpdate = function (block) {
    var position = block.position;
    var id = this.registry.getId(TYPES.BLOCK, block.name);
    this._sendPacket(0x12, messages.encodeBlockUpdate(
        position.x, position.y, position.z, id));
};

MinecraftSession.prototype._sendEntities = function () {
    var bot = this.bot;
    if (!bot || !bot.entity || !bot.entities) {
        return;
    }
    var current = new Map();
    var records = [];
    var entities = Object.keys(bot.entities);
    var index;
    for (index = 0; index < entities.length && records.length < MAX_ENTITIES; index++) {
        var entity = bot.entities[entities[index]];
        if (!entity || entity.id === bot.entity.id || !entity.position
                || !Number.isInteger(entity.id)) {
            continue;
        }
        var entityType;
        var mobId = 0;
        if (entity.type === 'player') {
            entityType = 0;
        } else if (entity.type === 'mob') {
            entityType = 1;
            mobId = this.registry.getId(TYPES.MOB, entity.name);
            if (mobId === 0) {
                continue;
            }
        } else {
            continue;
        }
        var record = {
            entityId: entity.id,
            entityType: entityType,
            mobRegistryId: mobId,
            x: entity.position.x,
            y: entity.position.y,
            z: entity.position.z,
            yaw: entity.yaw * 180 / Math.PI,
            pitch: entity.pitch * 180 / Math.PI,
            removed: false
        };
        if (!Number.isFinite(record.x) || !Number.isFinite(record.y)
                || !Number.isFinite(record.z) || !Number.isFinite(record.yaw)
                || !Number.isFinite(record.pitch)) {
            continue;
        }
        current.set(entity.id, record);
        records.push(record);
    }
    var previous = this.knownEntities;
    previous.forEach(function (entity, entityId) {
        if (!current.has(entityId) && records.length < MAX_ENTITIES) {
            records.push({
                entityId: entityId,
                entityType: entity.entityType,
                mobRegistryId: entity.mobRegistryId,
                x: entity.x,
                y: entity.y,
                z: entity.z,
                yaw: entity.yaw,
                pitch: entity.pitch,
                removed: true
            });
        }
    });
    this.knownEntities = current;
    if (records.length > 0) {
        this._sendPacket(0x14, messages.encodeEntityBatch(records));
    }
};

MinecraftSession.prototype._sendInventory = function () {
    var bot = this.bot;
    if (!bot || !bot.inventory || !bot.inventory.slots) {
        return;
    }
    var slots = new Array(messages.INVENTORY_SLOTS);
    var index;
    for (index = 0; index < messages.INVENTORY_SLOTS; index++) {
        var windowSlot = index < 9 ? index + 36 : index;
        var item = bot.inventory.slots[windowSlot];
        slots[index] = item ? {
            itemId: this.registry.getId(TYPES.ITEM, item.name),
            count: item.count || 0,
            state: Number.isInteger(item.metadata)
                && item.metadata >= 0 && item.metadata <= 255
                ? item.metadata : 0
        } : { itemId: 0, count: 0, state: 0 };
    }
    var payload = messages.encodeInventory(slots);
    if (!this.previousInventory || !payload.equals(this.previousInventory)) {
        this.previousInventory = payload;
        this._sendPacket(0x15, payload);
    }
};

MinecraftSession.prototype._sendChat = function (message) {
    try {
        var writer = new messages.Writer(Buffer.byteLength(message, 'utf8') + 2);
        this._sendPacket(0x16, writer.string(message).toBuffer());
    } catch (error) {
        console.error('Unable to encode Java chat message:', error.message);
    }
};

MinecraftSession.prototype._sendStatus = function (status, reason) {
    try {
        this._sendPacket(0x10,
            messages.encodeConnectionStatus(status, String(reason || '')));
    } catch (error) {
        console.error('Unable to send WISP connection status:', error.message);
    }
};

MinecraftSession.prototype._sendPacket = function (packetId, payload) {
    if (!this.closed) {
        return this.peer.sendBinary(codec.encodePacket(packetId, payload));
    }
    return false;
};

MinecraftSession.prototype._requireBot = function () {
    if (!this.bot || this.closed) {
        throw new Error('connect to a Java server first');
    }
    return this.bot;
};

MinecraftSession.prototype._clearBotTimers = function () {
    clearInterval(this.positionTimer);
    clearInterval(this.entityTimer);
    clearInterval(this.inventoryTimer);
    clearTimeout(this.chunkTimer);
    this.positionTimer = null;
    this.entityTimer = null;
    this.inventoryTimer = null;
    this.chunkTimer = null;
    this.chunkGeneration++;
};

MinecraftSession.prototype.close = function () {
    if (this.closed) {
        return;
    }
    this.closed = true;
    this._clearBotTimers();
    var bot = this.bot;
    this.bot = null;
    if (bot) {
        bot.quit('WISP client disconnected');
    }
};

function toWindowSlot(slot) {
    return slot < 9 ? slot + 36 : slot;
}

function stringifyReason(reason) {
    if (typeof reason === 'string') {
        return reason;
    }
    if (reason && typeof reason.toString === 'function') {
        return reason.toString();
    }
    return 'Java server disconnected';
}

module.exports = MinecraftSession;
