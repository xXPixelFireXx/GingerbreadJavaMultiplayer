'use strict';

var fs = require('fs');

var TYPES = {
    BLOCK: 'BLOCK',
    ITEM: 'ITEM',
    MOB: 'MOB'
};

function Registry() {
    this.byId = [];
    this.byTypeAndName = Object.create(null);
    this.hasTransparentBlocks = false;
}

Registry.prototype.load = function (filePath) {
    var lines = fs.readFileSync(filePath, 'utf8').split(/\r?\n/);
    var lineNumber;
    for (lineNumber = 0; lineNumber < lines.length; lineNumber++) {
        var line = lines[lineNumber];
        if (line.trim().length === 0 || line.trim().charAt(0) === '#') {
            continue;
        }
        var fields = line.split('\t');
        if (fields.length !== 8) {
            throw new Error('registry line ' + (lineNumber + 1)
                + ' must contain 8 tab-separated fields');
        }
        var id = parseInteger(fields[0], 0, 65535, lineNumber, 'registry ID');
        var type = fields[1].trim();
        var name = fields[2].trim();
        var top = parseInteger(fields[3], 0, 255, lineNumber, 'top UV');
        var side = parseInteger(fields[4], 0, 255, lineNumber, 'side UV');
        var bottom = parseInteger(fields[5], 0, 255, lineNumber, 'bottom UV');
        var transparent = parseBoolean(fields[6], lineNumber);
        var solid = parseBoolean(fields[7], lineNumber);
        if (!Object.prototype.hasOwnProperty.call(TYPES, type) || !name) {
            throw new Error('invalid registry type or name on line ' + (lineNumber + 1));
        }
        if (this.byId[id]) {
            throw new Error('duplicate registry ID ' + id);
        }
        var entry = {
            id: id,
            type: type,
            name: name,
            uvTop: top,
            uvSide: side,
            uvBottom: bottom,
            transparent: transparent,
            solid: solid
        };
        this.byId[id] = entry;
        this.byTypeAndName[type + ':' + name] = entry;
        if (type === TYPES.BLOCK && transparent) {
            this.hasTransparentBlocks = true;
        }
    }

    if (!this.byId[0] || this.byId[0].type !== TYPES.BLOCK
            || this.byId[0].name !== 'air') {
        throw new Error('registry ID 0 must be the BLOCK entry named air');
    }
    return this;
};

Registry.prototype.get = function (type, name) {
    return this.byTypeAndName[type + ':' + name] || null;
};

Registry.prototype.getId = function (type, name) {
    var entry = this.get(type, name);
    return entry ? entry.id : 0;
};

function parseInteger(value, minimum, maximum, lineNumber, label) {
    var number = Number(value.trim());
    if (!Number.isInteger(number) || number < minimum || number > maximum) {
        throw new Error('invalid ' + label + ' on registry line ' + (lineNumber + 1));
    }
    return number;
}

function parseBoolean(value, lineNumber) {
    var booleanText = value.trim();
    if (booleanText === 'true') {
        return true;
    }
    if (booleanText === 'false') {
        return false;
    }
    throw new Error('invalid boolean on registry line ' + (lineNumber + 1));
}

module.exports = {
    TYPES: TYPES,
    Registry: Registry
};
