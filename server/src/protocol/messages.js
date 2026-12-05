'use strict';

var INVENTORY_SLOTS = 36;

function Reader(buffer) {
    if (!Buffer.isBuffer(buffer)) {
        throw new TypeError('packet payload must be a Buffer');
    }
    this.buffer = buffer;
    this.offset = 0;
}

Reader.prototype.uint8 = function () {
    this._require(1);
    var value = this.buffer.readUInt8(this.offset);
    this.offset += 1;
    return value;
};

Reader.prototype.uint16 = function () {
    this._require(2);
    var value = this.buffer.readUInt16BE(this.offset);
    this.offset += 2;
    return value;
};

Reader.prototype.int32 = function () {
    this._require(4);
    var value = this.buffer.readInt32BE(this.offset);
    this.offset += 4;
    return value;
};

Reader.prototype.float32 = function () {
    this._require(4);
    var value = this.buffer.readFloatBE(this.offset);
    this.offset += 4;
    if (!Number.isFinite(value)) {
        throw new RangeError('float values must be finite');
    }
    return value;
};

Reader.prototype.string = function () {
    var length = this.uint16();
    this._require(length);
    var value = this.buffer.toString('utf8', this.offset, this.offset + length);
    this.offset += length;
    return value;
};

Reader.prototype.finish = function () {
    if (this.offset !== this.buffer.length) {
        throw new RangeError('packet payload contains trailing bytes');
    }
};

Reader.prototype._require = function (length) {
    if (this.offset + length > this.buffer.length) {
        throw new RangeError('packet payload is truncated');
    }
};

function Writer(initialCapacity) {
    this.buffer = Buffer.allocUnsafe(initialCapacity || 64);
    this.offset = 0;
}

Writer.prototype.uint8 = function (value) {
    this._require(1);
    this.buffer.writeUInt8(value, this.offset);
    this.offset += 1;
    return this;
};

Writer.prototype.uint16 = function (value) {
    this._require(2);
    this.buffer.writeUInt16BE(value, this.offset);
    this.offset += 2;
    return this;
};

Writer.prototype.int32 = function (value) {
    this._require(4);
    this.buffer.writeInt32BE(value, this.offset);
    this.offset += 4;
    return this;
};

Writer.prototype.float32 = function (value) {
    this._require(4);
    this.buffer.writeFloatBE(value, this.offset);
    this.offset += 4;
    return this;
};

Writer.prototype.string = function (value) {
    var bytes = Buffer.from(value, 'utf8');
    if (bytes.length > 65535) {
        throw new RangeError('UTF-8 string exceeds protocol limit');
    }
    this.uint16(bytes.length);
    this.bytes(bytes);
    return this;
};

Writer.prototype.bytes = function (bytes) {
    this._require(bytes.length);
    bytes.copy(this.buffer, this.offset);
    this.offset += bytes.length;
    return this;
};

Writer.prototype.toBuffer = function () {
    return this.buffer.slice(0, this.offset);
};

Writer.prototype._require = function (length) {
    if (this.offset + length > this.buffer.length) {
        throw new RangeError('internal packet writer capacity exceeded');
    }
};

function encodeConnectionStatus(status, reason) {
    return new Writer(3 + Buffer.byteLength(reason, 'utf8'))
        .uint8(status).string(reason).toBuffer();
}

function encodeBlockUpdate(x, y, z, blockId) {
    return new Writer(14).int32(x).int32(y).int32(z).uint16(blockId).toBuffer();
}

function encodePlayerPosition(position) {
    return new Writer(25)
        .float32(position.x).float32(position.y).float32(position.z)
        .float32(position.yaw).float32(position.pitch)
        .float32(position.health).uint8(position.food).toBuffer();
}

function encodeEntityBatch(entities) {
    if (entities.length > 65535) {
        throw new RangeError('entity batch count exceeds uint16');
    }
    var writer = new Writer(2 + entities.length * 28).uint16(entities.length);
    var index;
    for (index = 0; index < entities.length; index++) {
        var entity = entities[index];
        writer.int32(entity.entityId).uint8(entity.entityType)
            .uint16(entity.mobRegistryId)
            .float32(entity.x).float32(entity.y).float32(entity.z)
            .float32(entity.yaw).float32(entity.pitch)
            .uint8(entity.removed ? 1 : 0);
    }
    return writer.toBuffer();
}

function encodeInventory(slots) {
    if (!slots || slots.length !== INVENTORY_SLOTS) {
        throw new RangeError('inventory sync must contain 36 slots');
    }
    var writer = new Writer(2 * INVENTORY_SLOTS + 2 * INVENTORY_SLOTS);
    var index;
    for (index = 0; index < INVENTORY_SLOTS; index++) {
        var slot = slots[index] || { itemId: 0, count: 0, state: 0 };
        writer.uint16(slot.itemId).uint8(slot.count).uint8(slot.state);
    }
    return writer.toBuffer();
}

function decodeConnect(buffer) {
    var reader = new Reader(buffer);
    var message = {
        host: reader.string(),
        port: reader.uint16(),
        username: reader.string(),
        authMode: reader.uint8()
    };
    reader.finish();
    if (!message.host || !message.username || message.port < 1
            || (message.authMode !== 0 && message.authMode !== 1)) {
        throw new RangeError('invalid Java server connection parameters');
    }
    return message;
}

function decodeMove(buffer) {
    var reader = new Reader(buffer);
    var message = {
        x: reader.float32(),
        y: reader.float32(),
        z: reader.float32(),
        yaw: reader.float32(),
        pitch: reader.float32(),
        flags: reader.uint8()
    };
    reader.finish();
    if ((message.flags & ~7) !== 0) {
        throw new RangeError('unknown player movement flags');
    }
    return message;
}

function decodeBlockAction(buffer) {
    var reader = new Reader(buffer);
    var message = {
        action: reader.uint8(),
        x: reader.int32(),
        y: reader.int32(),
        z: reader.int32(),
        face: reader.uint8(),
        hotbarSlot: reader.uint8()
    };
    reader.finish();
    if (message.action > 2 || message.face > 5 || message.hotbarSlot > 8) {
        throw new RangeError('invalid block action values');
    }
    return message;
}

function decodeInventorySwap(buffer) {
    var reader = new Reader(buffer);
    var fromSlot = reader.uint8();
    var toSlot = reader.uint8();
    reader.finish();
    if (fromSlot >= INVENTORY_SLOTS || toSlot >= INVENTORY_SLOTS) {
        throw new RangeError('inventory slot is out of range');
    }
    return { fromSlot: fromSlot, toSlot: toSlot };
}

function decodeSelectHotbar(buffer) {
    var reader = new Reader(buffer);
    var slot = reader.uint8();
    reader.finish();
    if (slot > 8) {
        throw new RangeError('hotbar slot is out of range');
    }
    return slot;
}

function decodeChat(buffer) {
    var reader = new Reader(buffer);
    var message = reader.string();
    reader.finish();
    return message;
}

module.exports = {
    Reader: Reader,
    Writer: Writer,
    encodeConnectionStatus: encodeConnectionStatus,
    encodeBlockUpdate: encodeBlockUpdate,
    encodePlayerPosition: encodePlayerPosition,
    encodeEntityBatch: encodeEntityBatch,
    encodeInventory: encodeInventory,
    decodeConnect: decodeConnect,
    decodeMove: decodeMove,
    decodeBlockAction: decodeBlockAction,
    decodeInventorySwap: decodeInventorySwap,
    decodeSelectHotbar: decodeSelectHotbar,
    decodeChat: decodeChat,
    INVENTORY_SLOTS: INVENTORY_SLOTS
};
