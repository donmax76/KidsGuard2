/**
 * KidsGuard Parent Plugin for Lampa TV (Universal: Android TV, Samsung Tizen, LG WebOS, Web)
 * Version: 1.2.3 (Fix parent-packet false online status on TV, strict child-only presence,
 *                 One-time temporary app allowance TEMP_ALLOW_APP, Firebase + MQTT WSS Hybrid)
 *
 * Permanent Auto-Updating URLs (add ONCE in Lampa):
 *   jsDelivr CDN:  https://cdn.jsdelivr.net/gh/donmax76/KidsGuard2@main/lampa.js
 *   GitHub Pages:  https://donmax76.github.io/KidsGuard2/lampa.js
 *
 * Self-contained strict ES5 script with zero external dependencies, built-in MQTT 3.1.1 over WSS,
 * and native Firestore REST v1 client for resilient cloud control.
 */
(function (root) {
    'use strict';

    var PLUGIN_VERSION = '1.2.3';
    var PLUGIN_ID = 'kidsguard_lampa_parent';

    var TOPIC_V34 = 'kidsguard/eb6ecfcf/v34_p2p';
    var TOPIC_V33 = 'kidsguard/eb6ecfcf/v33_p2p';

    var FIREBASE_CFG = {
        projectId: 'gen-lang-client-0664045019',
        databaseId: 'ai-studio-android-kidsguar-eb6ecfcf-afa9-4665-bff2-f057402e5c1f',
        apiKey: 'AIzaSyB0gCjqyVEyzGR3l_RkbV2S_imOoo8oVYs'
    };
    FIREBASE_CFG.docPathPrefix = 'projects/' + FIREBASE_CFG.projectId + '/databases/' + FIREBASE_CFG.databaseId + '/documents';
    FIREBASE_CFG.baseUrl = 'https://firestore.googleapis.com/v1/' + FIREBASE_CFG.docPathPrefix;

    var BROKER_LIST = [
        { id: 'emqx', label: 'EMQX', url: 'wss://broker.emqx.io:8084/mqtt' },
        { id: 'hivemq', label: 'HiveMQ', url: 'wss://broker.hivemq.com:8884/mqtt' }
    ];

    var QUICK_PHRASES = [
        'Пора кушать, иди на кухню!',
        'Уроки сделаны? Напиши мне.',
        'Позвони мне, пожалуйста.',
        'Выключай через 5 минут.',
        'Пора спать, отложи экран.',
        'Молодец! Всё хорошо.'
    ];

    var STORAGE_KEYS = {
        CHILD_CODE: 'kidsguard_child_code',
        PC_ROOM: 'kidsguard_pc_room',
        PC_PASSWORD: 'kidsguard_pc_password',
        TV_PIN: 'kidsguard_tv_pin',
        NOTY_ENABLED: 'kidsguard_noty_enabled',
        CHILD_ID_CACHE: 'kidsguard_child_id_cache',
        CHILD_NAME_CACHE: 'kidsguard_child_name_cache'
    };

    var SHIELD_SVG = '<svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"></path>' +
        '<path d="M9 12l2 2 4-4"></path>' +
        '</svg>';

    // =========================================================================
    // 1. ES5 UTILITIES (Tizen 4 / WebOS 4 / Android TV / Modern Web safe)
    // =========================================================================

    function nowMs() {
        return new Date().getTime();
    }

    function trimStr(s) {
        if (s === null || s === undefined) return '';
        return String(s).replace(/^\s+|\s+$/g, '');
    }

    function normalizeCode(code) {
        return trimStr(code).replace(/[^0-9A-Za-z]/g, '').toUpperCase();
    }

    function formatPairingCode(code) {
        var c = normalizeCode(code);
        if (c.length === 6) {
            return c.slice(0, 3) + '-' + c.slice(3);
        }
        return trimStr(code);
    }

    function maskSecret(str, emptyText) {
        var s = trimStr(str);
        if (!s) return emptyText || 'Не задан';
        var len = Math.min(Math.max(s.length, 4), 10);
        var out = '';
        var i;
        for (i = 0; i < len; i++) out += '•';
        return out;
    }

    function escapeHtml(str) {
        return String(str === null || str === undefined ? '' : str)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    function pad2(n) {
        return n < 10 ? '0' + n : '' + n;
    }

    function formatClock(ts) {
        if (!ts || ts <= 0) return '—';
        var d = new Date(ts);
        return pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
    }

    function formatShortTime(ts) {
        if (!ts || ts <= 0) return '—';
        var d = new Date(ts);
        return pad2(d.getHours()) + ':' + pad2(d.getMinutes());
    }

    function formatAgo(ts) {
        if (!ts || ts <= 0) return 'нет данных';
        var sec = Math.floor((nowMs() - ts) / 1000);
        if (sec < 0) sec = 0;
        if (sec < 10) return 'только что';
        if (sec < 60) return sec + ' с назад';
        var min = Math.floor(sec / 60);
        if (min < 60) return min + ' мин назад';
        var hr = Math.floor(min / 60);
        return hr + ' ч назад';
    }

    function formatMinutesRu(mins) {
        var m = parseInt(mins || 0, 10) || 0;
        if (m <= 0) return '0 мин';
        if (m < 60) return m + ' мин';
        var h = Math.floor(m / 60);
        var rem = m % 60;
        return rem > 0 ? (h + ' ч ' + rem + ' мин') : (h + ' ч');
    }

    function normalizeHmTime(raw) {
        var clean = trimStr(raw);
        if (!clean) return '';
        var norm = clean.replace(/[.\-\s]+/g, ':');
        var parts = norm.split(':');
        if (parts.length !== 2) return null;
        var h = parseInt(parts[0], 10);
        var m = parseInt(parts[1], 10);
        if (isNaN(h) || isNaN(m) || h < 0 || h > 23 || m < 0 || m > 59) return null;
        return pad2(h) + ':' + pad2(m);
    }

    function computeQuickAllowWindow(hours, baseDate) {
        var safeH = parseInt(hours || 1, 10) || 1;
        if (safeH < 1) safeH = 1;
        if (safeH > 23) safeH = 23;
        var start = baseDate ? new Date(baseDate.getTime()) : new Date();
        var end = new Date(start.getTime() + safeH * 3600000);
        return {
            from: pad2(start.getHours()) + ':' + pad2(start.getMinutes()),
            to: pad2(end.getHours()) + ':' + pad2(end.getMinutes())
        };
    }

    function safeJsonParse(str) {
        if (!str || typeof str !== 'string') return null;
        try {
            return JSON.parse(str);
        } catch (e) {
            return null;
        }
    }

    function extractTimestampMs(obj) {
        if (!obj) return 0;
        var raw = Number(obj.timestamp || obj.ts || 0);
        if (!raw || isNaN(raw) || raw <= 0) return 0;
        if (raw < 10000000000) return Math.floor(raw * 1000);
        return Math.floor(raw);
    }

    function isValidGpsCoord(lat, lng) {
        var la = Number(lat);
        var ln = Number(lng);
        if (isNaN(la) || isNaN(ln)) return false;
        if (la === 0 && ln === 0) return false;
        if (Math.abs(la) > 85.05 || Math.abs(ln) > 180) return false;
        // Filter standard Android emulator Mountain View coordinates
        if (Math.abs(la - 37.421998) < 0.02 && Math.abs(ln - (-122.084)) < 0.02) return false;
        return true;
    }

    // Pure ES5 UTF-8 encoder/decoder (no TextEncoder/TextDecoder dependency for old Tizen/WebOS)
    function utf8Encode(str) {
        var s = String(str === null || str === undefined ? '' : str);
        var bytes = [];
        var i, codePoint, next;
        for (i = 0; i < s.length; i++) {
            codePoint = s.charCodeAt(i);
            if (codePoint >= 0xD800 && codePoint <= 0xDBFF && i + 1 < s.length) {
                next = s.charCodeAt(i + 1);
                if (next >= 0xDC00 && next <= 0xDFFF) {
                    codePoint = ((codePoint - 0xD800) << 10) + (next - 0xDC00) + 0x10000;
                    i++;
                }
            }
            if (codePoint < 0x80) {
                bytes.push(codePoint);
            } else if (codePoint < 0x800) {
                bytes.push(0xC0 | (codePoint >> 6));
                bytes.push(0x80 | (codePoint & 0x3F));
            } else if (codePoint < 0x10000) {
                bytes.push(0xE0 | (codePoint >> 12));
                bytes.push(0x80 | ((codePoint >> 6) & 0x3F));
                bytes.push(0x80 | (codePoint & 0x3F));
            } else {
                bytes.push(0xF0 | (codePoint >> 18));
                bytes.push(0x80 | ((codePoint >> 12) & 0x3F));
                bytes.push(0x80 | ((codePoint >> 6) & 0x3F));
                bytes.push(0x80 | (codePoint & 0x3F));
            }
        }
        return new Uint8Array(bytes);
    }

    function utf8Decode(bytes, start, end) {
        var s = start || 0;
        var e = (end === undefined || end === null) ? bytes.length : end;
        var out = [];
        var i = s;
        var b1, b2, b3, b4, cp;
        while (i < e) {
            b1 = bytes[i++];
            if (b1 < 0x80) {
                out.push(String.fromCharCode(b1));
            } else if ((b1 & 0xE0) === 0xC0 && i < e) {
                b2 = bytes[i++] & 0x3F;
                out.push(String.fromCharCode(((b1 & 0x1F) << 6) | b2));
            } else if ((b1 & 0xF0) === 0xE0 && i + 1 < e) {
                b2 = bytes[i++] & 0x3F;
                b3 = bytes[i++] & 0x3F;
                out.push(String.fromCharCode(((b1 & 0x0F) << 12) | (b2 << 6) | b3));
            } else if ((b1 & 0xF8) === 0xF0 && i + 2 < e) {
                b2 = bytes[i++] & 0x3F;
                b3 = bytes[i++] & 0x3F;
                b4 = bytes[i++] & 0x3F;
                cp = (((b1 & 0x07) << 18) | (b2 << 12) | (b3 << 6) | b4) - 0x10000;
                out.push(String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF)));
            } else {
                out.push('\uFFFD');
            }
        }
        return out.join('');
    }

    function concatUint8(chunks) {
        var total = 0;
        var i;
        for (i = 0; i < chunks.length; i++) {
            total += chunks[i].length;
        }
        var out = new Uint8Array(total);
        var offset = 0;
        for (i = 0; i < chunks.length; i++) {
            out.set(chunks[i], offset);
            offset += chunks[i].length;
        }
        return out;
    }

    // Pure ES5 Web Mercator projection for zero-dependency Smart TV Map (Scheme + Satellite)
    var MapMath = {
        latLngToWorldPx: function (lat, lng, zoom) {
            var clampedLat = Math.max(-85.0511, Math.min(85.0511, Number(lat) || 0));
            var sinLat = Math.sin(clampedLat * Math.PI / 180);
            var scale = 256 * Math.pow(2, zoom);
            var x = ((Number(lng) + 180) / 360) * scale;
            var y = (0.5 - Math.log((1 + sinLat) / (1 - sinLat)) / (4 * Math.PI)) * scale;
            return { x: x, y: y };
        },
        getTileUrl: function (layer, z, x, y, fallbackStep) {
            var maxTile = Math.pow(2, z);
            var wrappedX = ((x % maxTile) + maxTile) % maxTile;
            if (y < 0 || y >= maxTile) return '';
            var step = fallbackStep || 0;
            var sIdx = Math.abs(wrappedX + y) % 4;
            var cartoSub = ['a', 'b', 'c', 'd'][sIdx];
            if (layer === 'satellite') {
                if (step === 0) {
                    return 'https://mt' + sIdx + '.google.com/vt/lyrs=y&hl=ru&x=' + wrappedX + '&y=' + y + '&z=' + z;
                }
                if (step === 1) {
                    return 'https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/' + z + '/' + y + '/' + wrappedX;
                }
                return '';
            }
            if (step === 0) {
                return 'https://mt' + sIdx + '.google.com/vt/lyrs=m&hl=ru&x=' + wrappedX + '&y=' + y + '&z=' + z;
            }
            if (step === 1) {
                return 'https://' + cartoSub + '.basemaps.cartocdn.com/rastertiles/voyager/' + z + '/' + wrappedX + '/' + y + '.png';
            }
            if (step === 2) {
                return 'https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/' + z + '/' + y + '/' + wrappedX;
            }
            return '';
        }
    };

    // =========================================================================
    // 2. BUILT-IN MQTT 3.1.1 BINARY CODEC (Zero External Dependencies)
    // =========================================================================

    var MqttCodec = {
        encodeRemainingLength: function (len) {
            var out = [];
            var x = len;
            var digit;
            do {
                digit = x % 128;
                x = Math.floor(x / 128);
                if (x > 0) digit = digit | 0x80;
                out.push(digit);
            } while (x > 0);
            return new Uint8Array(out);
        },

        encodeString: function (str) {
            var body = utf8Encode(str);
            var out = new Uint8Array(2 + body.length);
            out[0] = (body.length >> 8) & 0xFF;
            out[1] = body.length & 0xFF;
            out.set(body, 2);
            return out;
        },

        buildConnect: function (clientId, keepAliveSec) {
            var ka = keepAliveSec || 45;
            var proto = MqttCodec.encodeString('MQTT');
            var flags = new Uint8Array([0x04, 0x02, (ka >> 8) & 0xFF, ka & 0xFF]);
            var cid = MqttCodec.encodeString(clientId);
            var body = concatUint8([proto, flags, cid]);
            var rem = MqttCodec.encodeRemainingLength(body.length);
            return concatUint8([new Uint8Array([0x10]), rem, body]);
        },

        buildSubscribe: function (packetId, topics) {
            var parts = [new Uint8Array([(packetId >> 8) & 0xFF, packetId & 0xFF])];
            var i;
            for (i = 0; i < topics.length; i++) {
                parts.push(MqttCodec.encodeString(topics[i]));
                parts.push(new Uint8Array([0x00]));
            }
            var body = concatUint8(parts);
            var rem = MqttCodec.encodeRemainingLength(body.length);
            return concatUint8([new Uint8Array([0x82]), rem, body]);
        },

        buildPublish: function (topic, payloadStr, retain) {
            var topicBytes = MqttCodec.encodeString(topic);
            var payloadBytes = utf8Encode(payloadStr);
            var body = concatUint8([topicBytes, payloadBytes]);
            var rem = MqttCodec.encodeRemainingLength(body.length);
            var hdr = retain ? 0x31 : 0x30;
            return concatUint8([new Uint8Array([hdr]), rem, body]);
        },

        buildPingReq: function () {
            return new Uint8Array([0xC0, 0x00]);
        },

        buildPubAck: function (packetId) {
            return new Uint8Array([0x40, 0x02, (packetId >> 8) & 0xFF, packetId & 0xFF]);
        },

        parseStream: function (buffer) {
            var packets = [];
            var pos = 0;
            var len = buffer.length;

            while (pos + 2 <= len) {
                var header = buffer[pos];
                var pktType = (header >> 4) & 0x0F;
                var flags = header & 0x0F;

                var multiplier = 1;
                var remLen = 0;
                var idx = pos + 1;
                var encodedByte;
                var incomplete = false;
                var guard = 0;

                while (true) {
                    if (idx >= len) {
                        incomplete = true;
                        break;
                    }
                    encodedByte = buffer[idx++];
                    remLen += (encodedByte & 127) * multiplier;
                    if ((encodedByte & 128) === 0) break;
                    multiplier *= 128;
                    guard++;
                    if (guard > 4) {
                        return { packets: packets, remaining: new Uint8Array(0) };
                    }
                }

                if (incomplete || idx + remLen > len) {
                    break;
                }

                var payloadStart = idx;
                var payloadEnd = idx + remLen;

                if (pktType === 2) {
                    packets.push({
                        type: 'CONNACK',
                        returnCode: remLen >= 2 ? buffer[payloadStart + 1] : 0
                    });
                } else if (pktType === 3) {
                    var qos = (flags >> 1) & 0x03;
                    var retainFlag = (flags & 0x01) === 1;
                    if (remLen >= 2) {
                        var tLen = (buffer[payloadStart] << 8) | buffer[payloadStart + 1];
                        var tStart = payloadStart + 2;
                        var tEnd = tStart + tLen;
                        if (tEnd <= payloadEnd) {
                            var topic = utf8Decode(buffer, tStart, tEnd);
                            var pStart = tEnd;
                            var packetId = 0;
                            if (qos > 0 && pStart + 2 <= payloadEnd) {
                                packetId = (buffer[pStart] << 8) | buffer[pStart + 1];
                                pStart += 2;
                            }
                            var payloadText = utf8Decode(buffer, pStart, payloadEnd);
                            packets.push({
                                type: 'PUBLISH',
                                topic: topic,
                                payload: payloadText,
                                qos: qos,
                                packetId: packetId,
                                retain: retainFlag
                            });
                        }
                    }
                } else if (pktType === 9) {
                    packets.push({ type: 'SUBACK' });
                } else if (pktType === 13) {
                    packets.push({ type: 'PINGRESP' });
                }

                pos = payloadEnd;
            }

            return {
                packets: packets,
                remaining: pos < len ? buffer.subarray(pos) : new Uint8Array(0)
            };
        }
    };

    // =========================================================================
    // 3. DUAL-BROKER MQTT OVER WEBSOCKET CLIENT
    // =========================================================================

    function MqttBrokerSocket(config, handlers) {
        this.id = config.id;
        this.label = config.label;
        this.url = config.url;
        this.handlers = handlers || {};
        this.ws = null;
        this.connected = false;
        this.stopped = false;
        this.rxBuf = new Uint8Array(0);
        this.packetId = 1;
        this.pingTimer = null;
        this.reconnectTimer = null;
        this.reconnectDelay = 3000;
        this.topics = [];
        this.useSubprotocol = true;
    }

    MqttBrokerSocket.prototype.setTopics = function (topics) {
        this.topics = topics ? topics.slice() : [];
        if (this.connected && this.topics.length > 0) {
            this.subscribeAll();
        }
    };

    MqttBrokerSocket.prototype.start = function () {
        this.stopped = false;
        this.connect();
    };

    MqttBrokerSocket.prototype.stop = function () {
        this.stopped = true;
        this.clearTimers();
        if (this.ws) {
            try { this.ws.close(); } catch (e) {}
            this.ws = null;
        }
        this.connected = false;
    };

    MqttBrokerSocket.prototype.clearTimers = function () {
        if (this.pingTimer) {
            clearInterval(this.pingTimer);
            this.pingTimer = null;
        }
        if (this.reconnectTimer) {
            clearTimeout(this.reconnectTimer);
            this.reconnectTimer = null;
        }
    };

    MqttBrokerSocket.prototype.connect = function () {
        if (this.stopped) return;
        if (typeof WebSocket === 'undefined') return;

        var self = this;
        this.clearTimers();
        this.connected = false;
        this.rxBuf = new Uint8Array(0);

        if (this.ws) {
            try { this.ws.close(); } catch (e) {}
            this.ws = null;
        }

        var ws;
        var useSub = this.useSubprotocol !== false;
        try {
            ws = useSub ? new WebSocket(this.url, 'mqtt') : new WebSocket(this.url);
        } catch (e1) {
            try {
                ws = new WebSocket(this.url);
            } catch (e2) {
                this.scheduleReconnect();
                return;
            }
        }
        ws.binaryType = 'arraybuffer';
        this.ws = ws;

        ws.onopen = function () {
            if (self.ws !== ws) return;
            var rand = Math.floor(Math.random() * 900000 + 100000);
            var cid = 'kg_lampa_' + self.id + '_' + rand;
            self.sendRaw(MqttCodec.buildConnect(cid, 45));
        };

        ws.onmessage = function (ev) {
            if (self.ws !== ws) return;
            var data = ev.data;
            if (data instanceof ArrayBuffer) {
                self.onBinaryChunk(new Uint8Array(data));
            } else if (typeof Blob !== 'undefined' && data instanceof Blob && typeof FileReader !== 'undefined') {
                var reader = new FileReader();
                reader.onload = function () {
                    if (reader.result instanceof ArrayBuffer) {
                        self.onBinaryChunk(new Uint8Array(reader.result));
                    }
                };
                reader.readAsArrayBuffer(data);
            }
        };

        ws.onerror = function () {};

        ws.onclose = function () {
            if (self.ws !== ws) return;
            var wasConnected = self.connected;
            self.connected = false;
            self.clearTimers();
            if (!wasConnected) {
                self.useSubprotocol = !useSub;
            }
            if (wasConnected && self.handlers.onStatus) {
                self.handlers.onStatus(self.id, false);
            }
            self.scheduleReconnect();
        };
    };

    MqttBrokerSocket.prototype.scheduleReconnect = function () {
        if (this.stopped) return;
        var self = this;
        if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
        var wait = this.reconnectDelay;
        this.reconnectDelay = Math.min(this.reconnectDelay * 2, 25000);
        this.reconnectTimer = setTimeout(function () {
            self.reconnectTimer = null;
            self.connect();
        }, wait);
    };

    MqttBrokerSocket.prototype.onBinaryChunk = function (chunk) {
        if (!chunk || chunk.length === 0) return;
        var merged = this.rxBuf.length > 0 ? concatUint8([this.rxBuf, chunk]) : chunk;
        var parsed = MqttCodec.parseStream(merged);
        this.rxBuf = parsed.remaining.length > 0 ? new Uint8Array(parsed.remaining) : new Uint8Array(0);

        var i, pkt;
        for (i = 0; i < parsed.packets.length; i++) {
            pkt = parsed.packets[i];
            if (pkt.type === 'CONNACK') {
                if (pkt.returnCode === 0) {
                    this.connected = true;
                    this.reconnectDelay = 3000;
                    this.subscribeAll();
                    this.startPing();
                    if (this.handlers.onStatus) {
                        this.handlers.onStatus(this.id, true);
                    }
                }
            } else if (pkt.type === 'PUBLISH') {
                if (pkt.qos === 1 && pkt.packetId) {
                    this.sendRaw(MqttCodec.buildPubAck(pkt.packetId));
                }
                if (this.handlers.onMessage) {
                    this.handlers.onMessage(this.id, pkt.topic, pkt.payload, pkt.retain);
                }
            }
        }
    };

    MqttBrokerSocket.prototype.startPing = function () {
        var self = this;
        if (this.pingTimer) clearInterval(this.pingTimer);
        this.pingTimer = setInterval(function () {
            if (self.connected) {
                self.sendRaw(MqttCodec.buildPingReq());
            }
        }, 28000);
    };

    MqttBrokerSocket.prototype.subscribeAll = function () {
        if (!this.connected || !this.topics || this.topics.length === 0) return;
        this.packetId = (this.packetId % 65000) + 1;
        this.sendRaw(MqttCodec.buildSubscribe(this.packetId, this.topics));
    };

    MqttBrokerSocket.prototype.publish = function (topic, payloadObj, retain) {
        if (!this.connected) return false;
        var payloadStr = typeof payloadObj === 'string' ? payloadObj : JSON.stringify(payloadObj);
        return this.sendRaw(MqttCodec.buildPublish(topic, payloadStr, !!retain));
    };

    MqttBrokerSocket.prototype.sendRaw = function (u8) {
        if (!this.ws || this.ws.readyState !== 1) return false;
        try {
            this.ws.send(u8.buffer.slice(u8.byteOffset, u8.byteOffset + u8.byteLength));
            return true;
        } catch (e) {
            return false;
        }
    };

    // =========================================================================
    // 4. APPLICATION STORE & KIDSGUARD PROTOCOL ENGINE
    // =========================================================================

    function getStorage(key, fallback) {
        try {
            if (root.Lampa && root.Lampa.Storage && typeof root.Lampa.Storage.get === 'function') {
                var val = root.Lampa.Storage.get(key, fallback);
                if (val === undefined || val === null) return fallback;
                return val;
            }
        } catch (e) {}
        try {
            if (root.localStorage) {
                var raw = root.localStorage.getItem(key);
                if (raw !== null && raw !== undefined) return raw;
            }
        } catch (e2) {}
        return fallback;
    }

    function setStorage(key, val) {
        try {
            if (root.Lampa && root.Lampa.Storage && typeof root.Lampa.Storage.set === 'function') {
                root.Lampa.Storage.set(key, val);
                return;
            }
        } catch (e) {}
        try {
            if (root.localStorage) {
                root.localStorage.setItem(key, String(val));
            }
        } catch (e2) {}
    }

    function createInitialState() {
        var cachedId = parseInt(getStorage(STORAGE_KEYS.CHILD_ID_CACHE, '0'), 10);
        if (isNaN(cachedId) || cachedId < 0) cachedId = 0;

        return {
            brokers: { emqx: false, hivemq: false },
            firebase: {
                connected: false,
                syncing: false,
                lastSyncMs: 0,
                lastHeavySyncMs: 0,
                lastError: ''
            },
            child: {
                id: cachedId,
                name: trimStr(getStorage(STORAGE_KEYS.CHILD_NAME_CACHE, '')) || 'Ребёнок',
                pairingCode: formatPairingCode(getConfiguredChildCode ? getConfiguredChildCode() : getStorage(STORAGE_KEYS.CHILD_CODE, '')),
                online: false,
                cloudOnline: false,
                cloudState: '', // 'ACTIVE' | 'SLEEPING' | 'DOZE' | 'OFFLINE'
                cloudLastSeenMs: 0,
                screenOn: false,
                battery: -1,
                isCharging: false,
                networkType: '', // 'WIFI' | 'CELLULAR' | 'NONE'
                deviceModel: '',
                appVersion: '',
                activeApp: '—',
                standbyText: '',
                isLocked: false,
                lockUpdatedAtMs: 0,
                dailyScreenLimitMinutes: 0,
                usedMinutesToday: 0,
                gpsTrackingEnabled: false,
                networkLocationEnabled: true,
                geoConfigUpdatedAtMs: 0,
                allowMobileData: true,
                studyMode: false,
                gpsDiagCode: '',
                gpsDiagLabel: '',
                lastLocationSource: '',
                a11yEnabled: null,
                batteryOptIgnored: null,
                powerSaveMode: null,
                backgroundRestricted: null,
                isXiaomi: false,
                lastExitReasonCode: 0,
                lastExitReasonText: '',
                lastExitAtMs: 0,
                activeBroker: '',
                activeLanIp: '',
                recentCommands: [],
                diagnosticsHistory: [],
                lastContactMs: 0,
                lat: 0,
                lng: 0,
                address: '',
                locationUpdatedAtMs: 0,
                locationHistory: [], // { lat, lng, address, ts, speedKmh, source }
                apps: [], // { packageName, appName, isBlocked, dailyLimitMinutes, usedMinutesToday }
                appsFilter: 'all', // 'all' | 'blocked' | 'open' | 'limited'
                appsSearch: '',
                screenBase64: '',
                screenAppName: '',
                screenReceivedAtMs: 0,
                liveStreamActive: false,
                pendingCmd: ''
            },
            pc: {
                room: trimStr(getStorage(STORAGE_KEYS.PC_ROOM, '101-701')) || '101-701',
                online: false,
                pcName: 'Windows ПК',
                scriptVersion: '',
                observedTopicRoot: '',
                activeUser: '',
                activeWindow: '—',
                fullLocked: false,
                fullLockText: 'без ограничений',
                fullLock: {
                    now: false,
                    blocked: false,
                    text: 'без ограничений',
                    childAccount: '',
                    daily: 0,
                    total: 0,
                    from: '',
                    to: ''
                },
                childAccount: '',
                entries: [], // { name, enabled, blocked, text, todaySec, totalSec, limit: { daily, total, from, to, closeTab } }
                entriesFilter: 'all', // 'all' | 'blocked' | 'open'
                screenBase64: '',
                screenMime: 'image/jpeg',
                screenReceivedAtMs: 0,
                screenHighResAtMs: 0,
                screenByteKb: 0,
                screenPreset: 'fhd', // 'fhd' (1920x1080) | 'hd' (1280x720) | 'sd' (800x450)
                liveStreamActive: false,
                lastContactMs: 0,
                authError: '',
                pendingAction: ''
            },
            map: {
                layer: 'scheme', // 'scheme' | 'satellite'
                zoom: 15,
                centerLat: 0,
                centerLng: 0,
                selectedIdx: -1
            },
            events: [],
            unreadAlerts: 0,
            updater: {
                checking: false,
                checkedAtMs: 0,
                hasUpdate: false,
                latestVersion: '',
                latestSha: '',
                statusText: 'Нажмите OK для проверки новой версии'
            }
        };
    }

    var state = createInitialState();
    var sockets = [];
    var seenPacketKeys = {};
    var seenOrder = [];
    var uiListeners = [];
    var liveStreamKeepAliveTimer = null;
    var pcLiveStreamKeepAliveTimer = null;
    var statusWatchdogTimer = null;
    var firebasePollTimer = null;
    var lastNotyTs = 0;

    var PC_SCREEN_PRESETS = {
        fhd: { id: 'fhd', label: 'Full HD 1080p', shortLabel: '1080p', w: 1920, h: 1080, quality: 88, fps: 1.5 },
        hd: { id: 'hd', label: 'HD 720p', shortLabel: '720p', w: 1280, h: 720, quality: 84, fps: 2.5 },
        sd: { id: 'sd', label: 'Эконом 450p', shortLabel: '450p', w: 800, h: 450, quality: 68, fps: 3.0 }
    };

    function getPcScreenPreset() {
        return PC_SCREEN_PRESETS[state.pc.screenPreset] || PC_SCREEN_PRESETS.fhd;
    }

    // Session-only PIN unlock flag stored strictly in RAM (resets when Lampa exits!)
    var pinUnlockedThisSession = false;

    function getLoadedCommitSha() {
        try {
            if (root.KidsGuardLampaLoader && typeof root.KidsGuardLampaLoader.getLoadedMeta === 'function') {
                var meta = root.KidsGuardLampaLoader.getLoadedMeta();
                if (meta && meta.sha) return trimStr(meta.sha);
            }
        } catch (e) {}
        return trimStr(getStorage('kidsguard_loader_last_sha', ''));
    }

    function compareSemver(a, b) {
        var pa = trimStr(a).split('.');
        var pb = trimStr(b).split('.');
        var len = Math.max(pa.length, pb.length);
        var i, na, nb;
        for (i = 0; i < len; i++) {
            na = parseInt(pa[i] || '0', 10) || 0;
            nb = parseInt(pb[i] || '0', 10) || 0;
            if (na > nb) return 1;
            if (na < nb) return -1;
        }
        return 0;
    }

    function xhrGetJsonSimple(url, timeoutMs, cb) {
        var done = false;
        function finish(err, data) {
            if (done) return;
            done = true;
            cb(err, data);
        }
        try {
            var xhr = new XMLHttpRequest();
            xhr.open('GET', url, true);
            xhr.timeout = timeoutMs || 4500;
            xhr.onreadystatechange = function () {
                if (xhr.readyState !== 4) return;
                if (xhr.status >= 200 && xhr.status < 300 && xhr.responseText) {
                    var parsed = safeJsonParse(xhr.responseText);
                    if (parsed) { finish(null, parsed); return; }
                }
                finish(new Error('HTTP ' + xhr.status), null);
            };
            xhr.ontimeout = function () { finish(new Error('timeout'), null); };
            xhr.onerror = function () { finish(new Error('network'), null); };
            xhr.send();
        } catch (e) {
            finish(e, null);
        }
    }

    function checkPluginUpdate(cb) {
        if (state.updater.checking) return;
        state.updater.checking = true;
        state.updater.statusText = 'Проверка обновлений на GitHub…';
        notifyUI('updater_check');

        function handleResult(res) {
            state.updater.checking = false;
            state.updater.checkedAtMs = nowMs();
            if (!res || !res.ok) {
                state.updater.hasUpdate = false;
                state.updater.statusText = 'Не удалось связаться с GitHub (проверьте интернет)';
                showLampaToast('KidsGuard: не удалось проверить обновление');
                notifyUI('updater_done');
                if (typeof cb === 'function') cb(res || { ok: false, hasUpdate: false });
                return;
            }
            state.updater.hasUpdate = !!res.hasUpdate;
            state.updater.latestVersion = trimStr(res.latestVersion || '');
            state.updater.latestSha = trimStr(res.latestSha || '');
            var shortNew = state.updater.latestSha ? state.updater.latestSha.slice(0, 7) : '';
            if (state.updater.hasUpdate) {
                var label = (state.updater.latestVersion ? ('v' + state.updater.latestVersion + ' ') : '') + (shortNew ? ('#' + shortNew) : '');
                state.updater.statusText = 'Доступно обновление ' + trimStr(label) + ' — нажмите OK для установки';
                showLampaToast('Доступно обновление KidsGuard ' + trimStr(label));
            } else {
                state.updater.statusText = 'Установлена актуальная версия v' + PLUGIN_VERSION + (shortNew ? (' (#' + shortNew + ')') : '');
                showLampaToast('У вас последняя версия KidsGuard v' + PLUGIN_VERSION);
            }
            notifyUI('updater_done');
            if (typeof cb === 'function') cb(res);
        }

        if (root.KidsGuardLampaLoader && typeof root.KidsGuardLampaLoader.checkForUpdate === 'function') {
            root.KidsGuardLampaLoader.checkForUpdate(handleResult);
            return;
        }

        var ts = nowMs();
        var curSha = getLoadedCommitSha();
        xhrGetJsonSimple('https://donmax76.github.io/KidsGuard2/lampa_version.json?t=' + ts, 3500, function (errP, man) {
            if (!errP && man && typeof man === 'object' && (man.sha || man.version)) {
                var pSha = trimStr(man.sha || '');
                var pVer = trimStr(man.version || '');
                var newer = (pVer && compareSemver(pVer, PLUGIN_VERSION) > 0) || (pSha && curSha && pSha.toLowerCase() !== curSha.toLowerCase());
                handleResult({ ok: true, hasUpdate: !!newer, currentVersion: PLUGIN_VERSION, currentSha: curSha, latestVersion: pVer, latestSha: pSha, source: 'github_pages' });
                return;
            }
            xhrGetJsonSimple('https://api.github.com/repos/donmax76/KidsGuard2/commits/main?t=' + ts, 4500, function (errA, cObj) {
                if (!errA && cObj && cObj.sha) {
                    var aSha = trimStr(cObj.sha);
                    var newerA = !!(curSha && aSha.toLowerCase() !== curSha.toLowerCase());
                    handleResult({ ok: true, hasUpdate: newerA, currentVersion: PLUGIN_VERSION, currentSha: curSha, latestVersion: '', latestSha: aSha, source: 'github_api' });
                    return;
                }
                handleResult({ ok: false, hasUpdate: false });
            });
        });
    }

    function applyPluginUpdate() {
        var sha = trimStr(state.updater.latestSha || '');
        if (root.KidsGuardLampaLoader && typeof root.KidsGuardLampaLoader.applyUpdateAndReload === 'function') {
            root.KidsGuardLampaLoader.applyUpdateAndReload(sha);
            return true;
        }
        if (sha) {
            setStorage('kidsguard_loader_last_sha', sha);
        }
        showLampaToast('Перезапуск Lampa для загрузки обновления…');
        setTimeout(function () {
            try {
                if (root.location && typeof root.location.reload === 'function') {
                    root.location.reload(true);
                }
            } catch (e) {
                try { if (root.location) root.location.reload(); } catch (e2) {}
            }
        }, 400);
        return true;
    }

    function notifyUI(reason) {
        var i;
        for (i = 0; i < uiListeners.length; i++) {
            try { uiListeners[i](reason || 'update'); } catch (e) {}
        }
    }

    function markPacketSeen(key) {
        if (!key) return false;
        if (seenPacketKeys[key]) return true;
        seenPacketKeys[key] = 1;
        seenOrder.push(key);
        if (seenOrder.length > 400) {
            var old = seenOrder.shift();
            delete seenPacketKeys[old];
        }
        return false;
    }

    function getConfiguredChildCode() {
        return trimStr(getStorage(STORAGE_KEYS.CHILD_CODE, ''));
    }

    function getConfiguredPcRoom() {
        return trimStr(getStorage(STORAGE_KEYS.PC_ROOM, '101-701')) || '101-701';
    }

    function getConfiguredPcPassword() {
        return trimStr(getStorage(STORAGE_KEYS.PC_PASSWORD, ''));
    }

    function getConfiguredTvPin() {
        var raw = getStorage(STORAGE_KEYS.TV_PIN, '0000');
        return trimStr(raw);
    }

    function isNotyEnabled() {
        var val = getStorage(STORAGE_KEYS.NOTY_ENABLED, true);
        if (val === false || val === 'false' || val === '0' || val === 'no') return false;
        return true;
    }

    function showLampaToast(message) {
        if (!message) return;
        try {
            if (root.Lampa && root.Lampa.Noty && typeof root.Lampa.Noty.show === 'function') {
                root.Lampa.Noty.show(String(message));
            }
        } catch (e) {}
    }

    function getConnectedBrokerCount() {
        return (state.brokers.emqx ? 1 : 0) + (state.brokers.hivemq ? 1 : 0);
    }

    function buildTopicList() {
        var pcRoom = getConfiguredPcRoom();
        return [
            TOPIC_V34 + '/state/+',
            TOPIC_V34 + '/lock/+',
            TOPIC_V34 + '/screen/+',
            TOPIC_V34 + '/data/+',
            TOPIC_V34 + '/pc_state/' + pcRoom,
            TOPIC_V34 + '/pc_screen/' + pcRoom,
            TOPIC_V34 + '/pc_stream/' + pcRoom,
            TOPIC_V34 + '/pc_chat/' + pcRoom,
            TOPIC_V33 + '/pc_state/' + pcRoom,
            TOPIC_V33 + '/pc_screen/' + pcRoom,
            TOPIC_V33 + '/pc_stream/' + pcRoom,
            TOPIC_V33 + '/pc_chat/' + pcRoom
        ];
    }

    function publishAllBrokers(topic, payloadObj, retain) {
        var sent = 0;
        var i;
        for (i = 0; i < sockets.length; i++) {
            if (sockets[i].publish(topic, payloadObj, retain)) {
                sent++;
            }
        }
        return sent > 0;
    }

    function publishPrimaryBroker(topic, payloadObj, retain) {
        var i;
        for (i = 0; i < sockets.length; i++) {
            if (sockets[i].connected && sockets[i].publish(topic, payloadObj, retain)) {
                return true;
            }
        }
        return false;
    }

    function matchesConfiguredChild(msg, topic) {
        var cfgClean = normalizeCode(getConfiguredChildCode());
        if (!cfgClean) return false;

        var pktCode = normalizeCode(msg.pairingCode || msg.pairing_code || '');
        if (pktCode) {
            return pktCode === cfgClean;
        }
        if (topic && topic.indexOf('code_' + cfgClean) !== -1) {
            return true;
        }
        var pktCid = parseInt(msg.childId || msg.id || 0, 10);
        if (pktCid > 0 && state.child.id > 0 && pktCid === state.child.id) {
            return true;
        }
        if (topic && state.child.id > 0) {
            var tail = topic.split('/').pop();
            if (String(tail) === String(state.child.id) ||
                String(tail) === ('apps_' + state.child.id) ||
                String(tail) === ('policy_' + state.child.id) ||
                String(tail) === ('chat_' + state.child.id)) {
                return true;
            }
        }
        return false;
    }

    function pushEvent(ev) {
        var i;
        for (i = 0; i < state.events.length; i++) {
            if (state.events[i].id === ev.id) return false;
        }
        state.events.unshift(ev);
        if (state.events.length > 40) {
            state.events = state.events.slice(0, 40);
        }
        return true;
    }

    function haversineDistanceMeters(lat1, lon1, lat2, lon2) {
        var r = 6371000.0;
        var toRad = Math.PI / 180.0;
        var dLat = (lat2 - lat1) * toRad;
        var dLon = (lon2 - lon1) * toRad;
        var a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(lat1 * toRad) * Math.cos(lat2 * toRad) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2);
        var c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0, 1 - a)));
        return r * c;
    }

    function formatStayDurationRu(durationMs) {
        var mins = Math.floor(Math.max(0, durationMs) / 60000);
        if (mins < 1) return '< 1 мин';
        if (mins < 60) return mins + ' мин';
        var h = Math.floor(mins / 60);
        var m = mins % 60;
        return m === 0 ? (h + ' ч') : (h + ' ч ' + m + ' мин');
    }

    function formatHmClock(ts) {
        if (!ts) return '--:--';
        var d = new Date(ts);
        var hh = d.getHours();
        var mm = d.getMinutes();
        return (hh < 10 ? '0' : '') + hh + ':' + (mm < 10 ? '0' : '') + mm;
    }

    // Pro 27: Groups consecutive stationary points within 50m into a single stay row (no duplicates!)
    function clusterLocationHistoryToStays(points, stayRadiusMeters) {
        var radius = (typeof stayRadiusMeters === 'number' && stayRadiusMeters > 0) ? stayRadiusMeters : 50;
        var valid = [];
        var i;
        for (i = 0; i < (points ? points.length : 0); i++) {
            var p = points[i];
            if (p && isValidGpsCoord(p.lat, p.lng) && p.ts > 0) {
                valid.push(p);
            }
        }
        if (valid.length === 0) return [];
        valid.sort(function (a, b) { return a.ts - b.ts; });

        var clusters = [];
        for (i = 0; i < valid.length; i++) {
            var pt = valid[i];
            var cur = clusters.length > 0 ? clusters[clusters.length - 1] : null;
            if (!cur) {
                clusters.push([pt]);
            } else {
                var anchor = cur[0];
                var dist = haversineDistanceMeters(anchor.lat, anchor.lng, pt.lat, pt.lng);
                if (dist <= radius) {
                    cur.push(pt);
                } else {
                    clusters.push([pt]);
                }
            }
        }

        var result = [];
        var ci, cl, first, last, bestAddr, maxSpd, j, spanMs, isLast, kind;
        for (ci = 0; ci < clusters.length; ci++) {
            cl = clusters[ci];
            first = cl[0];
            last = cl[cl.length - 1];
            bestAddr = '';
            maxSpd = 0;
            for (j = 0; j < cl.length; j++) {
                if (cl[j].speedKmh > maxSpd) maxSpd = cl[j].speedKmh;
                if (cl[j].address && cl[j].address.indexOf('GPS:') !== 0 && cl[j].address.indexOf('Точка маршрута') !== 0) {
                    bestAddr = cl[j].address;
                }
            }
            if (!bestAddr) bestAddr = last.address || first.address || ('GPS: ' + last.lat.toFixed(5) + ', ' + last.lng.toFixed(5));
            spanMs = Math.max(0, last.ts - first.ts);
            isLast = (ci === clusters.length - 1);
            kind = (cl.length > 1 || spanMs >= 120000 || (isLast && maxSpd <= 2.5) || clusters.length === 1) ? 'STAY' : 'MOVE';
            result.push({
                kind: kind,
                lat: last.lat,
                lng: last.lng,
                address: bestAddr,
                startTs: first.ts,
                endTs: last.ts,
                durationMs: spanMs,
                maxSpeedKmh: maxSpd,
                pointCount: cl.length,
                source: last.source || first.source || ''
            });
        }
        result.reverse(); // newest first for UI
        return result;
    }

    function recordLocationPoint(lat, lng, address, ts, speedKmh, source) {
        if (!isValidGpsCoord(lat, lng)) return;
        var la = Number(lat);
        var ln = Number(lng);
        var cleanAddr = trimStr(address || '');
        var t = ts || nowMs();
        var src = trimStr(source || '').toUpperCase();
        var hist = state.child.locationHistory;
        var i;
        for (i = 0; i < hist.length; i++) {
            if (Math.abs(hist[i].ts - t) < 2500) {
                if (cleanAddr && (!hist[i].address || hist[i].address.indexOf('GPS:') === 0)) hist[i].address = cleanAddr;
                if (src && !hist[i].source) hist[i].source = src;
                return;
            }
        }
        hist.unshift({
            lat: la,
            lng: ln,
            address: cleanAddr || ('GPS: ' + la.toFixed(5) + ', ' + ln.toFixed(5)),
            ts: t,
            speedKmh: Number(speedKmh || 0) || 0,
            source: src
        });
        hist.sort(function (a, b) { return b.ts - a.ts; });
        var cutoff24 = nowMs() - 24 * 3600 * 1000;
        var trimmed = [];
        for (i = 0; i < hist.length && trimmed.length < 180; i++) {
            if (hist[i].ts >= cutoff24) trimmed.push(hist[i]);
        }
        state.child.locationHistory = trimmed;
        if (t >= state.child.locationUpdatedAtMs || !isValidGpsCoord(state.child.lat, state.child.lng)) {
            state.child.lat = la;
            state.child.lng = ln;
            if (cleanAddr) state.child.address = cleanAddr;
            if (src) state.child.lastLocationSource = src;
            state.child.locationUpdatedAtMs = t;
            if (!isValidGpsCoord(state.map.centerLat, state.map.centerLng) || state.map.selectedIdx === -1) {
                state.map.centerLat = la;
                state.map.centerLng = ln;
            }
        }
    }

    // =========================================================================
    // 4B. FIREBASE FIRESTORE REST BRIDGE (Strict ES5 XHR — Tizen/WebOS/TV Safe)
    // =========================================================================

    function fsNormalizeCode(raw) {
        var clean = trimStr(raw || '').toUpperCase().replace(/[^A-Z0-9]/g, '');
        if (clean.length < 6 || clean.length > 32) return '';
        return clean;
    }

    function fsDecodeValue(val) {
        if (!val || typeof val !== 'object') return null;
        if (val.stringValue !== undefined) return String(val.stringValue);
        if (val.booleanValue !== undefined) return !!val.booleanValue;
        if (val.integerValue !== undefined) return Number(val.integerValue);
        if (val.doubleValue !== undefined) return Number(val.doubleValue);
        if (val.timestampValue !== undefined) {
            var parsed = Date.parse(val.timestampValue);
            return isNaN(parsed) ? 0 : parsed;
        }
        if (val.nullValue !== undefined) return null;
        if (val.arrayValue && val.arrayValue.values) {
            var out = [];
            var ai;
            for (ai = 0; ai < val.arrayValue.values.length; ai++) {
                out.push(fsDecodeValue(val.arrayValue.values[ai]));
            }
            return out;
        }
        if (val.mapValue && val.mapValue.fields) {
            var obj = {};
            var k;
            for (k in val.mapValue.fields) {
                if (val.mapValue.fields.hasOwnProperty(k)) {
                    obj[k] = fsDecodeValue(val.mapValue.fields[k]);
                }
            }
            return obj;
        }
        return null;
    }

    function fsDecodeDoc(doc) {
        if (!doc || !doc.fields) return null;
        var out = {};
        var k;
        for (k in doc.fields) {
            if (doc.fields.hasOwnProperty(k)) {
                out[k] = fsDecodeValue(doc.fields[k]);
            }
        }
        if (doc.name) {
            var parts = String(doc.name).split('/');
            out._id = parts[parts.length - 1] || '';
        }
        return out;
    }

    function fsXhr(method, url, bodyObj, timeoutMs, cb) {
        if (typeof XMLHttpRequest === 'undefined') {
            if (cb) cb('NO_XHR', 0, null);
            return;
        }
        var done = false;
        function finish(err, status, data) {
            if (done) return;
            done = true;
            if (cb) cb(err, status, data);
        }
        try {
            var xhr = new XMLHttpRequest();
            xhr.open(method, url, true);
            xhr.timeout = timeoutMs || 9000;
            if (bodyObj !== null && bodyObj !== undefined) {
                xhr.setRequestHeader('Content-Type', 'application/json');
            }
            xhr.onreadystatechange = function () {
                if (xhr.readyState !== 4) return;
                var parsed = xhr.responseText ? safeJsonParse(xhr.responseText) : null;
                if (xhr.status >= 200 && xhr.status < 300) {
                    finish(null, xhr.status, parsed);
                } else {
                    finish('HTTP_' + xhr.status, xhr.status, parsed);
                }
            };
            xhr.onerror = function () { finish('NET_ERR', 0, null); };
            xhr.ontimeout = function () { finish('TIMEOUT', 0, null); };
            xhr.send(bodyObj !== null && bodyObj !== undefined ? JSON.stringify(bodyObj) : null);
        } catch (e) {
            finish(String(e && e.message ? e.message : e), 0, null);
        }
    }

    function fsBuildCommandCommitBody(code, childId, command, payload, cmdId, clientMs) {
        var normCode = fsNormalizeCode(code);
        var cleanCmd = trimStr(command || '').toUpperCase().replace(/[^A-Z0-9_]/g, '').slice(0, 64);
        var cleanPayload = String(payload === undefined || payload === null ? '' : payload).slice(0, 2048);
        var safeCid = Math.max(0, parseInt(childId, 10) || 1);
        var ts = clientMs || nowMs();
        var docId = trimStr(cmdId || ('lampa_' + ts + '_' + Math.floor(1000 + Math.random() * 8999)))
            .replace(/[^a-zA-Z0-9_\-]/g, '').slice(0, 64);
        return {
            cmdId: docId,
            body: {
                writes: [
                    {
                        update: {
                            name: FIREBASE_CFG.docPathPrefix + '/kg_devices/' + normCode + '/commands/' + docId,
                            fields: {
                                pairingCode: { stringValue: normCode },
                                childId: { integerValue: String(safeCid) },
                                command: { stringValue: cleanCmd },
                                payload: { stringValue: cleanPayload },
                                status: { stringValue: 'PENDING' },
                                createdClientMs: { integerValue: String(ts) }
                            }
                        },
                        updateTransforms: [
                            {
                                fieldPath: 'createdAt',
                                setToServerValue: 'REQUEST_TIME'
                            }
                        ],
                        currentDocument: {
                            exists: false
                        }
                    }
                ]
            }
        };
    }

    function fsTestConnection(cb) {
        var url = FIREBASE_CFG.baseUrl + '/test/connection?key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        fsXhr('GET', url, null, 7000, function (err, status) {
            // 200 or 404 both confirm Firestore endpoint is reachable and rules allow probe
            var ok = !err || status === 404;
            state.firebase.connected = ok;
            state.firebase.lastError = ok ? '' : String(err || ('HTTP_' + status));
            if (cb) cb(ok, state.firebase.lastError);
            notifyUI('firebase_probe');
        });
    }

    function fsEnqueueCommand(command, payload, cb) {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) {
            if (cb) cb(false, 'NO_CODE');
            return false;
        }
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        var built = fsBuildCommandCommitBody(normCode, primaryId, command, payload, null, nowMs());
        var url = FIREBASE_CFG.baseUrl + ':commit?key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        fsXhr('POST', url, built.body, 9000, function (err, status) {
            var ok = !err;
            if (ok) {
                state.firebase.connected = true;
                state.firebase.lastError = '';
                state.child.recentCommands.unshift({
                    id: built.cmdId,
                    command: trimStr(command).toUpperCase(),
                    status: 'PENDING',
                    ts: nowMs(),
                    resultNote: ''
                });
                if (state.child.recentCommands.length > 10) {
                    state.child.recentCommands = state.child.recentCommands.slice(0, 10);
                }
                setTimeout(function () { fsFetchCommands(); }, 3500);
            } else {
                state.firebase.lastError = String(err || ('HTTP_' + status));
            }
            if (cb) cb(ok, state.firebase.lastError);
            notifyUI('firebase_cmd');
        });
        return true;
    }

    function fsPatchLockState(isLocked, lockTs) {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) return;
        var ts = lockTs || nowMs();
        var url = FIREBASE_CFG.baseUrl + '/kg_devices/' + encodeURIComponent(normCode) +
            '?updateMask.fieldPaths=isDeviceLocked&updateMask.fieldPaths=lockUpdatedAtMs&updateMask.fieldPaths=lockUpdatedByRole' +
            '&currentDocument.exists=true&key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        var body = {
            fields: {
                isDeviceLocked: { booleanValue: !!isLocked },
                lockUpdatedAtMs: { integerValue: String(ts) },
                lockUpdatedByRole: { stringValue: 'PARENT' }
            }
        };
        fsXhr('PATCH', url, body, 8000, function (err) {
            if (!err) {
                state.firebase.connected = true;
                state.firebase.lastError = '';
            }
        });
    }

    function fsPatchGeoToggles(gpsOn, netOn, updatedAtMs) {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) return;
        var ts = updatedAtMs || nowMs();
        var url = FIREBASE_CFG.baseUrl + '/kg_devices/' + encodeURIComponent(normCode) +
            '?updateMask.fieldPaths=gpsTrackingEnabled&updateMask.fieldPaths=networkLocationEnabled&updateMask.fieldPaths=geoConfigUpdatedAtMs' +
            '&currentDocument.exists=true&key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        var body = {
            fields: {
                gpsTrackingEnabled: { booleanValue: !!gpsOn },
                networkLocationEnabled: { booleanValue: !!netOn },
                geoConfigUpdatedAtMs: { integerValue: String(ts) }
            }
        };
        fsXhr('PATCH', url, body, 8000, function (err) {
            if (!err) {
                state.firebase.connected = true;
                state.firebase.lastError = '';
            }
        });
    }

    function applyCloudPresenceDoc(d) {
        if (!d) return;
        var now = nowMs();
        if (typeof d.childId === 'number' && d.childId > 0) {
            state.child.id = Math.round(d.childId);
            setStorage(STORAGE_KEYS.CHILD_ID_CACHE, String(state.child.id));
        }
        if (typeof d.batteryPct === 'number' && d.batteryPct >= 0 && d.batteryPct <= 100) {
            state.child.battery = Math.round(d.batteryPct);
        }
        if (typeof d.isCharging === 'boolean') state.child.isCharging = d.isCharging;
        if (typeof d.screenOn === 'boolean') state.child.screenOn = d.screenOn;
        if (typeof d.networkType === 'string') state.child.networkType = d.networkType;
        if (typeof d.deviceModel === 'string' && d.deviceModel) state.child.deviceModel = d.deviceModel;
        if (typeof d.appVersion === 'string' && d.appVersion) state.child.appVersion = d.appVersion;
        if (typeof d.activeAppName === 'string' && d.activeAppName) state.child.activeApp = d.activeAppName;
        if (typeof d.standbyText === 'string') state.child.standbyText = d.standbyText;
        if (typeof d.activeBroker === 'string') state.child.activeBroker = d.activeBroker;
        if (typeof d.activeLanIp === 'string') state.child.activeLanIp = d.activeLanIp;
        if (typeof d.a11yEnabled === 'boolean') state.child.a11yEnabled = d.a11yEnabled;
        if (typeof d.batteryOptIgnored === 'boolean') state.child.batteryOptIgnored = d.batteryOptIgnored;
        if (typeof d.powerSaveMode === 'boolean') state.child.powerSaveMode = d.powerSaveMode;
        if (typeof d.backgroundRestricted === 'boolean') state.child.backgroundRestricted = d.backgroundRestricted;
        if (typeof d.isXiaomi === 'boolean') state.child.isXiaomi = d.isXiaomi;
        if (typeof d.lastExitReasonCode === 'number') state.child.lastExitReasonCode = d.lastExitReasonCode;
        if (typeof d.lastExitReasonText === 'string') state.child.lastExitReasonText = d.lastExitReasonText;
        if (typeof d.lastExitAtMs === 'number' && d.lastExitAtMs > 0) state.child.lastExitAtMs = d.lastExitAtMs;
        if (typeof d.gpsDiagCode === 'string') state.child.gpsDiagCode = d.gpsDiagCode;
        if (typeof d.gpsDiagLabel === 'string') state.child.gpsDiagLabel = d.gpsDiagLabel;

        if (typeof d.isDeviceLocked === 'boolean') {
            var cLockTs = Number(d.lockUpdatedAtMs || 0);
            if (cLockTs >= state.child.lockUpdatedAtMs) {
                state.child.isLocked = d.isDeviceLocked;
                state.child.lockUpdatedAtMs = cLockTs || now;
            }
        }
        var geoTs = Number(d.geoConfigUpdatedAtMs || 0);
        if (geoTs >= state.child.geoConfigUpdatedAtMs) {
            if (typeof d.gpsTrackingEnabled === 'boolean') state.child.gpsTrackingEnabled = d.gpsTrackingEnabled;
            if (typeof d.networkLocationEnabled === 'boolean') state.child.networkLocationEnabled = d.networkLocationEnabled;
            if (geoTs > 0) state.child.geoConfigUpdatedAtMs = geoTs;
        }
        if (isValidGpsCoord(d.lastLat, d.lastLng)) {
            var locTs = Number(d.lastLocationAtMs || d.lastSeenServerAt || now);
            recordLocationPoint(d.lastLat, d.lastLng, d.lastAddress || '', locTs, 0, d.lastLocationSource || '');
        }
        var seenMs = Number(d.lastSeenServerAt || d.lastSeenClientMs || 0);
        if (seenMs > 0) {
            state.child.cloudLastSeenMs = seenMs;
            if (seenMs > state.child.lastContactMs) state.child.lastContactMs = seenMs;
            var ageMs = Math.max(0, now - seenMs);
            if (ageMs <= 180000) {
                state.child.cloudOnline = true;
                state.child.online = true;
                state.child.cloudState = d.deviceState || (d.screenOn ? 'ACTIVE' : 'SLEEPING');
            } else if (ageMs <= 20 * 60000) {
                state.child.cloudOnline = true;
                state.child.online = true;
                state.child.cloudState = 'DOZE';
            } else {
                state.child.cloudOnline = false;
                state.child.cloudState = 'OFFLINE';
                if (!state.child.lastContactMs || state.child.lastContactMs <= seenMs || (now - state.child.lastContactMs) > 95000) {
                    state.child.online = false;
                }
            }
        }
    }

    function fsPollDevicePresence(cb) {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) {
            if (cb) cb(false);
            return;
        }
        var url = FIREBASE_CFG.baseUrl + '/kg_devices/' + encodeURIComponent(normCode) + '?key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        fsXhr('GET', url, null, 8500, function (err, status, data) {
            if (!err && data) {
                state.firebase.connected = true;
                state.firebase.lastSyncMs = nowMs();
                state.firebase.lastError = '';
                applyCloudPresenceDoc(fsDecodeDoc(data));
                notifyUI('firebase_presence');
                if (cb) cb(true);
            } else if (status === 404) {
                state.firebase.connected = true;
                state.firebase.lastError = 'Устройство ещё не публиковало статус в Firebase';
                notifyUI('firebase_presence');
                if (cb) cb(false);
            } else {
                state.firebase.lastError = String(err || ('HTTP_' + status));
                notifyUI('firebase_error');
                if (cb) cb(false);
            }
        });
    }

    function fsFetchLocations24h() {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) return;
        var url = FIREBASE_CFG.baseUrl + '/kg_devices/' + encodeURIComponent(normCode) + '/locations?pageSize=120&orderBy=recordedAtMs%20desc&key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        fsXhr('GET', url, null, 9500, function (err, status, data) {
            if (err || !data || !data.documents) return;
            var i, doc, ts;
            var cutoff24 = nowMs() - 24 * 3600 * 1000;
            for (i = 0; i < data.documents.length; i++) {
                doc = fsDecodeDoc(data.documents[i]);
                if (!doc) continue;
                ts = Number(doc.recordedAtMs || doc.createdAt || 0);
                if (ts < cutoff24) continue;
                if (isValidGpsCoord(doc.lat, doc.lng)) {
                    recordLocationPoint(doc.lat, doc.lng, doc.address || '', ts, doc.speedKmh || 0, doc.source || '');
                }
            }
            notifyUI('firebase_locations');
        });
    }

    function fsFetchDiagnostics() {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) return;
        var url = FIREBASE_CFG.baseUrl + '/kg_devices/' + encodeURIComponent(normCode) + '/diagnostics?pageSize=10&orderBy=exitTimestampMs%20desc&key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        fsXhr('GET', url, null, 8500, function (err, status, data) {
            if (err || !data || !data.documents) return;
            var list = [];
            var i, doc;
            for (i = 0; i < data.documents.length; i++) {
                doc = fsDecodeDoc(data.documents[i]);
                if (!doc) continue;
                list.push({
                    reasonCode: Number(doc.reasonCode || 0),
                    reasonHumanRu: trimStr(doc.reasonHumanRu || ''),
                    appVersion: trimStr(doc.appVersion || ''),
                    a11yEnabled: !!doc.a11yEnabled,
                    batteryOptIgnored: !!doc.batteryOptIgnored,
                    exitTimestampMs: Number(doc.exitTimestampMs || doc.createdAt || 0)
                });
            }
            list.sort(function (a, b) { return b.exitTimestampMs - a.exitTimestampMs; });
            state.child.diagnosticsHistory = list.slice(0, 8);
            notifyUI('firebase_diagnostics');
        });
    }

    function fsFetchCommands() {
        var normCode = fsNormalizeCode(getConfiguredChildCode());
        if (!normCode) return;
        var url = FIREBASE_CFG.baseUrl + '/kg_devices/' + encodeURIComponent(normCode) + '/commands?pageSize=15&orderBy=createdClientMs%20desc&key=' + encodeURIComponent(FIREBASE_CFG.apiKey);
        fsXhr('GET', url, null, 8500, function (err, status, data) {
            if (err || !data || !data.documents) return;
            var list = [];
            var i, doc;
            for (i = 0; i < data.documents.length; i++) {
                doc = fsDecodeDoc(data.documents[i]);
                if (!doc) continue;
                list.push({
                    id: doc._id || '',
                    command: trimStr(doc.command || ''),
                    status: trimStr(doc.status || ''),
                    ts: Number(doc.createdClientMs || doc.createdAt || 0),
                    resultNote: trimStr(doc.resultNote || '')
                });
            }
            list.sort(function (a, b) { return b.ts - a.ts; });
            state.child.recentCommands = list.slice(0, 8);
            notifyUI('firebase_commands');
        });
    }

    function fsSyncNow(includeHeavy) {
        if (!fsNormalizeCode(getConfiguredChildCode())) return;
        state.firebase.syncing = true;
        fsPollDevicePresence(function () {
            state.firebase.syncing = false;
        });
        var now = nowMs();
        if (includeHeavy || (now - state.firebase.lastHeavySyncMs) >= 45000) {
            state.firebase.lastHeavySyncMs = now;
            fsFetchLocations24h();
            fsFetchDiagnostics();
            fsFetchCommands();
        }
    }

    function startFirebaseSyncLoop() {
        if (firebasePollTimer) return;
        fsTestConnection(function (ok) {
            if (ok && fsNormalizeCode(getConfiguredChildCode())) {
                fsSyncNow(true);
            }
        });
        // Quota-efficient: polls ONLY while the user has the KidsGuard TV panel open!
        firebasePollTimer = setInterval(function () {
            if (activeModalMode !== 'panel') return;
            if (!fsNormalizeCode(getConfiguredChildCode())) return;
            fsSyncNow(currentTab === 'map');
        }, 15000);
    }

    function ingestAppsArray(arr) {
        if (!arr || !arr.length) return;
        var normalized = [];
        var seenPkg = {};
        var ai, a, pkgKey;
        for (ai = 0; ai < arr.length; ai++) {
            a = arr[ai];
            if (!a || !a.packageName) continue;
            pkgKey = trimStr(a.packageName).toLowerCase();
            if (!pkgKey || seenPkg[pkgKey]) continue;
            seenPkg[pkgKey] = true;
            normalized.push({
                packageName: trimStr(a.packageName),
                appName: trimStr(a.appName || a.name || a.packageName),
                isBlocked: !!a.isBlocked,
                dailyLimitMinutes: parseInt(a.dailyLimitMinutes || 0, 10) || 0,
                usedMinutesToday: parseInt(a.usedMinutesToday || 0, 10) || 0
            });
        }
        normalized.sort(function (x, y) {
            if (x.isBlocked !== y.isBlocked) return x.isBlocked ? -1 : 1;
            var xLim = x.dailyLimitMinutes > 0 ? 1 : 0;
            var yLim = y.dailyLimitMinutes > 0 ? 1 : 0;
            if (xLim !== yLim) return yLim - xLim;
            return x.appName.toLowerCase() < y.appName.toLowerCase() ? -1 : 1;
        });
        state.child.apps = normalized;
        notifyUI('apps_list');
    }

    function downloadBlobApps(blobKey) {
        if (!blobKey || typeof XMLHttpRequest === 'undefined') return;
        try {
            var xhr = new XMLHttpRequest();
            xhr.open('GET', 'https://bytebin.lucko.me/' + encodeURIComponent(blobKey), true);
            xhr.timeout = 8000;
            xhr.onreadystatechange = function () {
                if (xhr.readyState === 4 && xhr.status === 200 && xhr.responseText) {
                    var parsed = safeJsonParse(xhr.responseText);
                    if (parsed && parsed.length) {
                        ingestAppsArray(parsed);
                    } else if (parsed && parsed.apps && parsed.apps.length) {
                        ingestAppsArray(parsed.apps);
                    }
                }
            };
            xhr.send();
        } catch (e) {}
    }

    function handleIncomingMqtt(brokerId, topic, rawPayload, isRetain) {
        if (!rawPayload || rawPayload.charAt(0) !== '{') return;
        var msg = safeJsonParse(rawPayload);
        if (!msg || typeof msg !== 'object') return;

        var type = trimStr(msg.type || '');
        var now = nowMs();

        // --- WINDOWS PC PACKETS ---
        if (type === 'PC_STATE' || topic.indexOf('/pc_state/') !== -1) {
            handlePcState(msg, topic);
            return;
        }
        if (type === 'PC_SCREEN' || type === 'PC_STREAM_FRAME' || topic.indexOf('/pc_screen/') !== -1 || topic.indexOf('/pc_stream/') !== -1) {
            handlePcScreen(msg, type === 'PC_STREAM_FRAME' || topic.indexOf('/pc_stream/') !== -1, isRetain);
            return;
        }
        if (topic.indexOf('/pc_chat/') !== -1 || type === 'PC_CHAT') {
            handlePcChatPacket(msg);
            return;
        }

        // --- CHILD ANDROID PACKETS ---
        if (!matchesConfiguredChild(msg, topic)) return;

        var pktCid = parseInt(msg.childId || msg.id || 0, 10);
        if (pktCid > 0 && pktCid !== state.child.id) {
            state.child.id = pktCid;
            setStorage(STORAGE_KEYS.CHILD_ID_CACHE, String(pktCid));
        }

        var pktTs = extractTimestampMs(msg) || now;

        if (type === 'CHILD_DELETE' || type === 'PAIR_LOOKUP_REQ') return;

        if (type === 'CHILD_OFFLINE') {
            if (!isRetain && Math.abs(now - pktTs) < 120000) {
                state.child.online = false;
                state.child.cloudOnline = false;
                state.child.cloudState = 'OFFLINE';
                notifyUI('child_offline');
            }
            return;
        }

        if (type === 'CHILD_PONG' || type === 'CHILD_STATE' || type === 'CHILD_PATCH') {
            // Строго отличаем живые пакеты РЕБЁНКА от синхронизации профиля другого РОДИТЕЛЯ (isChildDevice=false),
            // чтобы открытие/пробуждение с телефона родителя никогда не показывало ребёнка «Онлайн (ожидание)» на ТВ!
            var isFromChild = (type === 'CHILD_PONG')
                ? (msg.isChildDevice !== false)
                : (msg.isChildDevice === true);
            var isLivePong = (type === 'CHILD_PONG') && isFromChild && !isRetain && (msg.live === true || Math.abs(now - pktTs) < 60000);
            if (msg.name && trimStr(msg.name).toLowerCase() !== 'test') {
                state.child.name = trimStr(msg.name);
                setStorage(STORAGE_KEYS.CHILD_NAME_CACHE, state.child.name);
            }
            if (isFromChild) {
                if (typeof msg.batteryLevel === 'number' && msg.batteryLevel >= 0) {
                    state.child.battery = Math.round(msg.batteryLevel);
                } else if (typeof msg.battery === 'number' && msg.battery >= 0) {
                    state.child.battery = Math.round(msg.battery);
                }
                if (msg.activeAppName || msg.activeForegroundApp) {
                    state.child.activeApp = trimStr(msg.activeAppName || msg.activeForegroundApp);
                }
                if (typeof msg.screenOn === 'boolean') {
                    state.child.screenOn = msg.screenOn;
                } else if (typeof msg.screenInteractive === 'boolean') {
                    state.child.screenOn = msg.screenInteractive;
                }
                if (typeof msg.isCharging === 'boolean') {
                    state.child.isCharging = msg.isCharging;
                }
            }
            if (typeof msg.dailyScreenLimitMinutes === 'number' && msg.dailyScreenLimitMinutes >= 0) {
                state.child.dailyScreenLimitMinutes = Math.round(msg.dailyScreenLimitMinutes);
            }
            if (typeof msg.usedMinutesToday === 'number' && msg.usedMinutesToday >= 0 && isFromChild) {
                state.child.usedMinutesToday = Math.round(msg.usedMinutesToday);
            }
            if (typeof msg.gpsTrackingEnabled === 'boolean') state.child.gpsTrackingEnabled = msg.gpsTrackingEnabled;
            if (typeof msg.networkLocationEnabled === 'boolean') state.child.networkLocationEnabled = msg.networkLocationEnabled;
            if (typeof msg.allowMobileData === 'boolean') state.child.allowMobileData = msg.allowMobileData;
            if (typeof msg.studyModeActive === 'boolean') state.child.studyMode = msg.studyModeActive;
            if (typeof msg.studyMode === 'boolean') state.child.studyMode = msg.studyMode;
            // Ingest GPS location ONLY from actual child packets
            if (isFromChild) {
                var sLat = msg.lastLocationLat !== undefined ? msg.lastLocationLat : (msg.lat !== undefined ? msg.lat : msg.latitude);
                var sLng = msg.lastLocationLng !== undefined ? msg.lastLocationLng : (msg.lng !== undefined ? msg.lng : msg.longitude);
                var sAddr = trimStr(msg.lastLocationAddress || msg.address || '');
                if (isValidGpsCoord(sLat, sLng)) {
                    recordLocationPoint(sLat, sLng, sAddr, pktTs, 0, msg.source || '');
                } else if (sAddr && !state.child.address) {
                    state.child.address = sAddr;
                }
                if (!isRetain && (isLivePong || Math.abs(now - pktTs) < 90000)) {
                    state.child.online = true;
                    state.child.lastContactMs = now;
                    state.child.cloudState = state.child.screenOn ? 'ACTIVE' : 'SLEEPING';
                }
            }
            // Live CHILD_PONG lock reconciliation
            if (type === 'CHILD_PONG' && isFromChild && typeof msg.isDeviceLocked === 'boolean') {
                var lockTs = Number(msg.lockUpdatedAtMs || pktTs || 0);
                if (lockTs >= state.child.lockUpdatedAtMs || (now - state.child.lockUpdatedAtMs > 4000 && isLivePong)) {
                    state.child.isLocked = msg.isDeviceLocked;
                    state.child.lockUpdatedAtMs = lockTs || now;
                    state.child.pendingCmd = '';
                }
            }
            notifyUI('child_state');
            return;
        }

        if (type === 'LOC_HISTORY') {
            var hLat = msg.lat !== undefined ? msg.lat : msg.latitude;
            var hLng = msg.lng !== undefined ? msg.lng : msg.longitude;
            var hAddr = trimStr(msg.address || msg.title || '');
            if (isValidGpsCoord(hLat, hLng)) {
                recordLocationPoint(hLat, hLng, hAddr, pktTs, msg.speedKmh || 0);
                notifyUI('loc_history');
            }
            return;
        }

        if (type === 'LOCK_STATE' || topic.indexOf(TOPIC_V34 + '/lock/') === 0) {
            var locked = !!msg.isDeviceLocked;
            if (locked && isRetain && (now - pktTs) > 600000) return;
            if (pktTs >= state.child.lockUpdatedAtMs) {
                state.child.isLocked = locked;
                state.child.lockUpdatedAtMs = pktTs;
                state.child.pendingCmd = '';
                notifyUI('child_lock');
            }
            return;
        }

        if (type === 'APP_PATCH') {
            var pPkg = trimStr(msg.packageName || '').toLowerCase();
            if (pPkg && state.child.apps.length > 0) {
                var pi;
                for (pi = 0; pi < state.child.apps.length; pi++) {
                    if (state.child.apps[pi].packageName.toLowerCase() === pPkg) {
                        if (typeof msg.isBlocked === 'boolean') {
                            state.child.apps[pi].isBlocked = msg.isBlocked;
                            if (msg.isBlocked) state.child.apps[pi].tempAllowUntilMs = 0;
                        }
                        if (typeof msg.dailyLimitMinutes === 'number') {
                            state.child.apps[pi].dailyLimitMinutes = Math.max(0, Math.round(msg.dailyLimitMinutes));
                        }
                        if (typeof msg.tempAllowUntilMs === 'number') {
                            state.child.apps[pi].tempAllowUntilMs = Math.max(0, Math.round(msg.tempAllowUntilMs));
                        }
                        break;
                    }
                }
                notifyUI('app_patch');
            }
            return;
        }

        if (type === 'PARENT_POLICY_SYNC') {
            if (typeof msg.isDeviceLocked === 'boolean') {
                var pLockTs = Number(msg.lockUpdatedAtMs || pktTs || 0);
                if (pLockTs >= state.child.lockUpdatedAtMs) {
                    state.child.isLocked = msg.isDeviceLocked;
                    state.child.lockUpdatedAtMs = pLockTs;
                    state.child.pendingCmd = '';
                }
            }
            if (state.child.apps.length > 0) {
                var blockedMap = {};
                var hasBlockedArr = msg.blockedPackages && msg.blockedPackages.length !== undefined;
                var bi, pkgLow;
                if (hasBlockedArr) {
                    for (bi = 0; bi < msg.blockedPackages.length; bi++) {
                        blockedMap[String(msg.blockedPackages[bi]).toLowerCase()] = true;
                    }
                }
                var limitsObj = msg.appLimits || {};
                for (bi = 0; bi < state.child.apps.length; bi++) {
                    pkgLow = state.child.apps[bi].packageName.toLowerCase();
                    if (hasBlockedArr) {
                        state.child.apps[bi].isBlocked = !!blockedMap[pkgLow];
                    }
                    if (limitsObj[pkgLow] !== undefined) {
                        state.child.apps[bi].dailyLimitMinutes = parseInt(limitsObj[pkgLow], 10) || 0;
                    } else if (limitsObj[state.child.apps[bi].packageName] !== undefined) {
                        state.child.apps[bi].dailyLimitMinutes = parseInt(limitsObj[state.child.apps[bi].packageName], 10) || 0;
                    }
                }
            }
            notifyUI('policy_sync');
            return;
        }

        if (type === 'APPS_LIST') {
            var arr = msg.apps || msg.list || [];
            if (arr && arr.length > 0) {
                ingestAppsArray(arr);
            } else if (msg.blobKey) {
                downloadBlobApps(trimStr(msg.blobKey));
            }
            return;
        }

        if (type === 'DIRECT_SCREEN_FRAME' || type === 'SCREEN_FRAME' || topic.indexOf(TOPIC_V34 + '/screen/') === 0) {
            if (isRetain) return;
            var b64 = trimStr(msg.base64Bitmap || '');
            if (b64) {
                state.child.screenBase64 = b64;
                state.child.screenAppName = trimStr(msg.activeAppName || state.child.activeApp || 'Экран телефона');
                state.child.screenReceivedAtMs = now;
                state.child.online = true;
                state.child.lastContactMs = now;
                if (msg.activeAppName) {
                    state.child.activeApp = trimStr(msg.activeAppName);
                }
                notifyUI('child_screen');
            }
            return;
        }

        if (type === 'ALERT') {
            if (Math.abs(now - pktTs) > 900000) return;
            var aKey = 'alert_' + pktTs + '_' + trimStr(msg.alertType || '');
            if (markPacketSeen(aKey)) return;
            var alertType = trimStr(msg.alertType || 'GENERAL');
            var aTitle = trimStr(msg.title || 'Оповещение KidsGuard');
            var aMsg = trimStr(msg.message || '');
            var isSos = alertType === 'SOS';
            var added = pushEvent({
                id: aKey,
                kind: isSos ? 'sos' : 'alert',
                title: aTitle,
                text: aMsg,
                ts: pktTs
            });
            if (added) {
                state.unreadAlerts++;
                if (isNotyEnabled() && (now - lastNotyTs > 2500 || isSos)) {
                    lastNotyTs = now;
                    showLampaToast('KidsGuard: ' + aTitle + (aMsg ? ' — ' + aMsg : ''));
                }
                notifyUI('alert');
            }
            return;
        }

        if (type === 'CHAT') {
            if (Math.abs(now - pktTs) > 900000) return;
            var txt = trimStr(msg.text || msg.messageText || '');
            if (!txt) return;
            var senderRole = trimStr(msg.senderRole || msg.sender || 'CHILD');
            var cKey = 'chat_' + pktTs + '_' + senderRole + '_' + txt.slice(0, 20);
            if (markPacketSeen(cKey)) return;
            var senderName = trimStr(msg.senderName || (senderRole === 'CHILD' ? state.child.name : 'Родитель'));
            var addedChat = pushEvent({
                id: cKey,
                kind: senderRole === 'CHILD' ? 'chat_child' : 'chat_parent',
                title: senderName,
                text: txt,
                ts: pktTs
            });
            if (addedChat && senderRole === 'CHILD') {
                state.unreadAlerts++;
                if (isNotyEnabled() && (now - lastNotyTs > 2500)) {
                    lastNotyTs = now;
                    showLampaToast('Сообщение от ' + senderName + ': ' + txt);
                }
            }
            notifyUI('chat');
        }
    }

    function handlePcState(msg, topic) {
        var cfgRoom = normalizeCode(getConfiguredPcRoom());
        var msgCode = normalizeCode(msg.pairing_code || '');
        if (msgCode && msgCode !== cfgRoom) return;

        if (topic.indexOf(TOPIC_V34) === 0) {
            state.pc.observedTopicRoot = TOPIC_V34;
        } else if (topic.indexOf(TOPIC_V33) === 0) {
            state.pc.observedTopicRoot = TOPIC_V33;
        }

        var now = nowMs();
        var pktTs = extractTimestampMs(msg);
        var isFresh = !pktTs || Math.abs(now - pktTs) <= 60000;

        if (isFresh) {
            state.pc.online = true;
            state.pc.lastContactMs = now;
        }
        if (msg.pc_name) state.pc.pcName = trimStr(msg.pc_name);
        if (msg.version) state.pc.scriptVersion = trimStr(msg.version);
        if (msg.auth_error) {
            state.pc.authError = trimStr(msg.auth_error);
        } else if (isFresh) {
            state.pc.authError = '';
        }

        var full = msg.full || {};
        state.pc.fullLocked = !!(full.now || full.blocked);
        state.pc.fullLockText = trimStr(full.text || (state.pc.fullLocked ? 'заблокирован' : 'без ограничений'));
        if (full.child_account) state.pc.childAccount = trimStr(full.child_account);
        state.pc.fullLock = {
            now: !!full.now,
            blocked: !!full.blocked,
            text: state.pc.fullLockText,
            childAccount: trimStr(full.child_account || state.pc.childAccount || ''),
            daily: parseInt(full.daily || 0, 10) || 0,
            total: parseInt(full.total || 0, 10) || 0,
            from: trimStr(full.from || ''),
            to: trimStr(full.to || '')
        };

        if (msg.active_console_user) {
            state.pc.activeUser = trimStr(msg.active_console_user);
        }

        var wins = msg.active_windows || [];
        if (wins && wins.length > 0) {
            var wi, w, bestWin = null;
            for (wi = 0; wi < wins.length; wi++) {
                w = wins[wi];
                if (!w) continue;
                var wu = trimStr(w.user || '');
                if (wu.toUpperCase() === 'SYSTEM') continue;
                if (w.console !== false) {
                    bestWin = w;
                    break;
                }
                if (!bestWin) bestWin = w;
            }
            if (bestWin) {
                state.pc.activeWindow = trimStr(bestWin.title || bestWin.proc || '—');
                if (!state.pc.activeUser && bestWin.user) {
                    state.pc.activeUser = trimStr(bestWin.user);
                }
            }
        }

        if (msg.entries && msg.entries.length > 0) {
            var list = [];
            var ei, ent, lim;
            for (ei = 0; ei < msg.entries.length; ei++) {
                ent = msg.entries[ei];
                if (!ent || !ent.name) continue;
                lim = ent.limit || {};
                list.push({
                    name: trimStr(ent.name),
                    enabled: !!ent.enabled,
                    blocked: !!ent.blocked,
                    text: trimStr(ent.text || ''),
                    todaySec: parseInt(ent.today_sec || 0, 10) || 0,
                    totalSec: parseInt(ent.total_sec || 0, 10) || 0,
                    limit: {
                        daily: parseInt(lim.daily || 0, 10) || 0,
                        total: parseInt(lim.total || 0, 10) || 0,
                        from: trimStr(lim.from || ''),
                        to: trimStr(lim.to || ''),
                        closeTab: lim.close_tab !== false
                    }
                });
            }
            state.pc.entries = list;
        }

        if (msg.screen_b64 && isFresh) {
            state.pc.screenBase64 = trimStr(msg.screen_b64);
            state.pc.screenReceivedAtMs = now;
        }

        state.pc.pendingAction = '';
        notifyUI('pc_state');
    }

    function handlePcScreen(msg, isStreamFrame, isRetain) {
        var cfgRoom = normalizeCode(getConfiguredPcRoom());
        var msgCode = normalizeCode(msg.pairing_code || '');
        if (msgCode && msgCode !== cfgRoom) return;
        var b64 = trimStr(msg.screen_b64 || msg.b64 || '');
        if (!b64) return;
        var now = nowMs();
        var pktTs = extractTimestampMs(msg);
        if (pktTs > 0 && Math.abs(now - pktTs) > 180000 && !state.pc.online) return;

        var approxKb = Math.max(1, Math.round((b64.length * 3) / 4096));
        // Protect a sharp Full-HD/HD frame from being downgraded by a low-res 30s background preview
        // (e.g., right after the parent closes the Android app and hosts_blocker falls back to 800x450).
        if (!isStreamFrame && state.pc.liveStreamActive) {
            return;
        }
        if (!isStreamFrame && state.pc.screenBase64 && state.pc.screenByteKb >= 80 && approxKb < 75 && approxKb < state.pc.screenByteKb * 0.55 && (now - state.pc.screenHighResAtMs) < 600000) {
            return;
        }

        state.pc.screenBase64 = b64;
        state.pc.screenMime = trimStr(msg.fmt || '') || (b64.indexOf('iVBOR') === 0 ? 'image/png' : 'image/jpeg');
        state.pc.screenReceivedAtMs = now;
        state.pc.screenByteKb = approxKb;
        if (isStreamFrame || approxKb >= 65) {
            state.pc.screenHighResAtMs = now;
        }
        state.pc.online = true;
        state.pc.lastContactMs = now;
        state.pc.pendingAction = '';
        notifyUI('pc_screen');
    }

    function handlePcChatPacket(msg) {
        var text = trimStr(msg.text || '');
        if (!text) return;
        var ts = extractTimestampMs(msg) || nowMs();
        var sender = trimStr(msg.sender || 'PC');
        var id = 'pcchat_' + (msg.id || ts) + '_' + text.slice(0, 16);
        if (markPacketSeen(id)) return;
        var added = pushEvent({
            id: id,
            kind: sender === 'PARENT' ? 'chat_parent' : 'chat_pc',
            title: sender === 'PARENT' ? 'Родитель → ПК' : ('ПК (' + trimStr(msg.user || state.pc.pcName) + ')'),
            text: text,
            ts: ts
        });
        if (added && sender !== 'PARENT') {
            state.unreadAlerts++;
            if (isNotyEnabled()) {
                showLampaToast('Сообщение с ПК: ' + text);
            }
        }
        notifyUI('pc_chat');
    }

    // =========================================================================
    // 5. COMMAND DISPATCHERS (Child Android & Windows PC + Full Limits)
    // =========================================================================

    function getChildTargetIds() {
        var ids = [];
        if (state.child.id > 0) ids.push(state.child.id);
        if (ids.indexOf(1) === -1) ids.push(1);
        if (ids.indexOf(2) === -1) ids.push(2);
        return ids;
    }

    function sendChildCommand(command, payload, skipFirebase) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) {
            showLampaToast('Сначала укажите код привязки ребёнка во вкладке Настройки');
            return false;
        }
        var now = nowMs();
        var targets = getChildTargetIds();
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        var basePkt = {
            type: 'CMD',
            childId: primaryId,
            pairingCode: cfgCode,
            command: command,
            payload: payload === undefined || payload === null ? '' : String(payload),
            timestamp: now
        };
        var ok = false;
        var i, pkt;
        for (i = 0; i < targets.length; i++) {
            pkt = {
                type: 'CMD',
                childId: targets[i],
                pairingCode: cfgCode,
                command: command,
                payload: basePkt.payload,
                timestamp: now
            };
            if (publishAllBrokers(TOPIC_V34 + '/cmd/' + targets[i], pkt, false)) ok = true;
        }
        if (cleanCode.length >= 6) {
            if (publishAllBrokers(TOPIC_V34 + '/cmd/code_' + cleanCode, basePkt, false)) ok = true;
        }
        // Pro 27 / Lampa v1.2: Dual-channel durable delivery via Firebase Firestore REST queue!
        if (!skipFirebase && command !== 'START_LIVE_STREAM' && command !== 'MAP_VIEWING') {
            if (fsEnqueueCommand(command, basePkt.payload)) ok = true;
        }
        return ok;
    }

    function publishPolicySync(primaryId, cfgCode, cleanCode, isLocked, lockTs) {
        var blocked = [];
        var appLimits = {};
        var i, app;
        for (i = 0; i < state.child.apps.length; i++) {
            app = state.child.apps[i];
            if (app.isBlocked) {
                blocked.push(app.packageName);
            }
            if (app.dailyLimitMinutes > 0) {
                appLimits[app.packageName.toLowerCase()] = app.dailyLimitMinutes;
            }
        }
        var policyPkt = {
            type: 'PARENT_POLICY_SYNC',
            childId: primaryId,
            pairingCode: cfgCode,
            blockedPackages: blocked,
            appLimits: appLimits,
            dailyScreenLimitMinutes: state.child.dailyScreenLimitMinutes || 0,
            isDeviceLocked: !!isLocked,
            lockUpdatedAtMs: lockTs || state.child.lockUpdatedAtMs || nowMs(),
            timestamp: nowMs()
        };
        publishAllBrokers(TOPIC_V34 + '/data/policy_' + primaryId, policyPkt, true);
        if (cleanCode && cleanCode.length >= 6) {
            publishAllBrokers(TOPIC_V34 + '/data/policy_code_' + cleanCode, policyPkt, true);
        }
    }

    function publishAppPatch(primaryId, cfgCode, packageName, isBlocked, limitMinutes, tempAllowUntilMs) {
        var patch = {
            type: 'APP_PATCH',
            childId: primaryId,
            pairingCode: cfgCode,
            packageName: packageName,
            timestamp: nowMs()
        };
        if (isBlocked !== null && isBlocked !== undefined) patch.isBlocked = !!isBlocked;
        if (limitMinutes !== null && limitMinutes !== undefined) patch.dailyLimitMinutes = Math.max(0, parseInt(limitMinutes, 10) || 0);
        if (tempAllowUntilMs !== null && tempAllowUntilMs !== undefined) patch.tempAllowUntilMs = Math.max(0, Number(tempAllowUntilMs) || 0);
        publishAllBrokers(TOPIC_V34 + '/data/' + primaryId, patch, false);
    }

    function setChildScreenLock(lock) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) {
            showLampaToast('Укажите код привязки ребёнка во вкладке Настройки');
            return false;
        }
        var now = nowMs();
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        var targets = getChildTargetIds();

        state.child.isLocked = !!lock;
        state.child.lockUpdatedAtMs = now;
        state.child.pendingCmd = lock ? 'Блокировка…' : 'Разблокировка…';
        notifyUI('child_lock_optimistic');

        sendChildCommand(lock ? 'LOCK' : 'UNLOCK', '');
        fsPatchLockState(!!lock, now);

        var i, lockPkt;
        for (i = 0; i < targets.length; i++) {
            lockPkt = {
                type: 'LOCK_STATE',
                childId: targets[i],
                id: targets[i],
                pairingCode: cfgCode,
                isDeviceLocked: !!lock,
                timestamp: now,
                ts: now
            };
            publishAllBrokers(TOPIC_V34 + '/lock/' + targets[i], lockPkt, true);
        }
        if (cleanCode.length >= 6) {
            publishAllBrokers(TOPIC_V34 + '/lock/code_' + cleanCode, {
                type: 'LOCK_STATE',
                childId: primaryId,
                id: primaryId,
                pairingCode: cfgCode,
                isDeviceLocked: !!lock,
                timestamp: now,
                ts: now
            }, true);
        }

        publishPolicySync(primaryId, cfgCode, cleanCode, !!lock, now);
        showLampaToast(lock ? 'KidsGuard: Экран ребёнка заблокирован (MQTT + Firebase)' : 'KidsGuard: Экран ребёнка разблокирован');
        return true;
    }

    function setChildGpsTracking(enabled) {
        if (!normalizeCode(getConfiguredChildCode())) return false;
        var now = nowMs();
        state.child.gpsTrackingEnabled = !!enabled;
        state.child.geoConfigUpdatedAtMs = now;
        sendChildCommand(enabled ? 'GPS_TRACKING_ON' : 'GPS_TRACKING_OFF', enabled ? '1' : '0');
        fsPatchGeoToggles(state.child.gpsTrackingEnabled, state.child.networkLocationEnabled, now);
        showLampaToast(enabled ? 'GPS (спутники) включён (умный режим по движению 50 м)' : 'GPS (спутники) выключен для экономии заряда');
        notifyUI('child_gps_toggle');
        return true;
    }

    function setChildNetworkLocation(enabled) {
        if (!normalizeCode(getConfiguredChildCode())) return false;
        var now = nowMs();
        state.child.networkLocationEnabled = !!enabled;
        state.child.geoConfigUpdatedAtMs = now;
        sendChildCommand(enabled ? 'NETWORK_LOC_ON' : 'NETWORK_LOC_OFF', enabled ? '1' : '0');
        fsPatchGeoToggles(state.child.gpsTrackingEnabled, state.child.networkLocationEnabled, now);
        showLampaToast(enabled ? 'Геолокация по сети и вышкам включена' : 'Геолокация по сети и вышкам выключена');
        notifyUI('child_netloc_toggle');
        return true;
    }

    function setChildAllowMobileData(allow) {
        if (!normalizeCode(getConfiguredChildCode())) return false;
        state.child.allowMobileData = !!allow;
        sendChildCommand(allow ? 'NET_ALL' : 'NET_WIFI_ONLY', allow ? '1' : '0');
        showLampaToast(allow ? 'Режим сети ребёнка: Wi-Fi + 4G (все сети)' : 'Режим сети ребёнка: Только Wi-Fi');
        notifyUI('child_mobile_toggle');
        return true;
    }

    function setChildStudyMode(enabled) {
        if (!normalizeCode(getConfiguredChildCode())) return false;
        state.child.studyMode = !!enabled;
        sendChildCommand(enabled ? 'STUDY_ON' : 'STUDY_OFF', enabled ? '1' : '0');
        showLampaToast(enabled ? 'Режим «Время учёбы» включён' : 'Режим «Время учёбы» выключен');
        notifyUI('child_study_toggle');
        return true;
    }

    function setChildMasterPin(pin) {
        var clean = trimStr(pin || '').replace(/[^0-9]/g, '');
        if (clean.length < 4 || clean.length > 8) {
            showLampaToast('Мастер-PIN должен содержать от 4 до 8 цифр');
            return false;
        }
        if (!sendChildCommand('SET_MASTER_PIN', clean)) return false;
        showLampaToast('Новый мастер-PIN отправлен на телефон ребёнка (работает и без сети)');
        return true;
    }

    function setChildDailyScreenLimit(minutes) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) return false;
        var safeMin = Math.max(0, parseInt(minutes, 10) || 0);
        state.child.dailyScreenLimitMinutes = safeMin;
        sendChildCommand('SET_LIMIT', String(safeMin));
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        publishAllBrokers(TOPIC_V34 + '/state/' + primaryId, {
            type: 'CHILD_PATCH',
            id: primaryId,
            pairingCode: cfgCode,
            dailyScreenLimitMinutes: safeMin,
            ts: nowMs()
        }, false);
        publishPolicySync(primaryId, cfgCode, cleanCode, state.child.isLocked, state.child.lockUpdatedAtMs);
        showLampaToast(safeMin > 0 ? ('Дневной лимит телефона: ' + formatMinutesRu(safeMin)) : 'Дневной лимит телефона снят');
        notifyUI('child_daily_limit');
        return true;
    }

    function setChildAppBlock(packageName, shouldBlock) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) return false;
        var i, target = null;
        for (i = 0; i < state.child.apps.length; i++) {
            if (state.child.apps[i].packageName === packageName) {
                target = state.child.apps[i];
                break;
            }
        }
        if (!target) return false;
        target.isBlocked = !!shouldBlock;
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        sendChildCommand(target.isBlocked ? 'BLOCK_APP' : 'UNBLOCK_APP', packageName);
        publishAppPatch(primaryId, cfgCode, packageName, target.isBlocked, target.dailyLimitMinutes);
        publishPolicySync(primaryId, cfgCode, cleanCode, state.child.isLocked, state.child.lockUpdatedAtMs);
        showLampaToast((target.isBlocked ? 'Заблокировано: ' : 'Разблокировано: ') + target.appName);
        notifyUI('apps_toggle');
        return true;
    }

    function setChildAppLimit(packageName, limitMinutes) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) return false;
        var safeMin = Math.max(0, parseInt(limitMinutes, 10) || 0);
        var i, target = null;
        for (i = 0; i < state.child.apps.length; i++) {
            if (state.child.apps[i].packageName === packageName) {
                target = state.child.apps[i];
                break;
            }
        }
        if (!target) return false;
        target.dailyLimitMinutes = safeMin;
        if (safeMin > 0 && target.isBlocked) {
            target.isBlocked = false;
            sendChildCommand('UNBLOCK_APP', packageName);
        }
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        sendChildCommand('SET_APP_LIMIT', packageName + '|' + safeMin);
        publishAppPatch(primaryId, cfgCode, packageName, target.isBlocked, safeMin);
        publishPolicySync(primaryId, cfgCode, cleanCode, state.child.isLocked, state.child.lockUpdatedAtMs);
        showLampaToast(target.appName + ': ' + (safeMin > 0 ? ('лимит ' + safeMin + ' мин/день') : 'без лимита'));
        notifyUI('app_limit');
        return true;
    }

    function grantChildAppTempAllow(packageName, minutes) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) return false;
        var safeMin = Math.max(0, Math.min(240, parseInt(minutes, 10) || 0));
        var i, target = null;
        for (i = 0; i < state.child.apps.length; i++) {
            if (state.child.apps[i].packageName === packageName) {
                target = state.child.apps[i];
                break;
            }
        }
        if (!target) return false;
        var untilMs = safeMin > 0 ? (nowMs() + safeMin * 60000) : 0;
        target.tempAllowUntilMs = untilMs;
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        sendChildCommand('TEMP_ALLOW_APP', packageName + '|' + safeMin);
        publishAppPatch(primaryId, cfgCode, packageName, null, null, untilMs);
        showLampaToast(safeMin > 0
            ? (target.appName + ': разовое разрешение на ' + safeMin + ' мин (после обнулится)')
            : (target.appName + ': разовое разрешение отменено'));
        notifyUI('app_temp_allow');
        return true;
    }

    function triggerChildSiren() {
        if (sendChildCommand('LOUD_RING', '1')) {
            showLampaToast('KidsGuard: Сигнал сирены отправлен на телефон ребёнка');
            return true;
        }
        return false;
    }

    function refreshChildApps() {
        sendChildCommand('REFRESH_APPS', '');
        showLampaToast('Запрошен полный список программ ребёнка…');
    }

    function requestChildGpsNow() {
        if (!state.child.gpsTrackingEnabled && !state.child.networkLocationEnabled) {
            showLampaToast('Включите GPS или Сеть/Вышки для получения координат');
            return;
        }
        var cmd = state.child.gpsTrackingEnabled ? 'REQUEST_GPS_NOW' : 'REQUEST_NETWORK_LOC_NOW';
        sendChildCommand(cmd, '1');
        fsSyncNow(true);
        showLampaToast('Запрошено разовое обновление координат…');
    }

    function wakeAndRefreshChild() {
        state.child.pendingCmd = 'Синхронизация (MQTT + Firebase)…';
        notifyUI('child_refresh');
        sendChildCommand('PING', 'WAKE');
        sendChildCommand('WAKE_P2P_BROKER', '1');
        sendChildCommand('REQUEST_POWER_STATS', '1');
        sendChildCommand('QUERY_ACTIVE_APP', '', true);
        sendChildCommand('REFRESH_APPS', '', true);
        fsSyncNow(true);
        setTimeout(function () {
            if (state.child.pendingCmd === 'Синхронизация (MQTT + Firebase)…') {
                state.child.pendingCmd = '';
                notifyUI('child_refresh_done');
            }
        }, 4500);
    }

    function requestChildScreenshot() {
        if (sendChildCommand('TAKE_SCREENSHOT', '1')) {
            showLampaToast('Запрос скриншота отправлен…');
        }
    }

    function setChildLiveStream(active) {
        state.child.liveStreamActive = !!active;
        if (liveStreamKeepAliveTimer) {
            clearInterval(liveStreamKeepAliveTimer);
            liveStreamKeepAliveTimer = null;
        }
        if (active) {
            sendChildCommand('START_LIVE_STREAM', '1');
            liveStreamKeepAliveTimer = setInterval(function () {
                if (state.child.liveStreamActive) {
                    sendChildCommand('START_LIVE_STREAM', '1');
                }
            }, 9000);
        } else {
            sendChildCommand('STOP_LIVE_STREAM', '');
        }
        notifyUI('child_stream');
    }

    function sendChildChat(text) {
        var clean = trimStr(text);
        if (!clean) return false;
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) {
            showLampaToast('Укажите код привязки ребёнка во вкладке Настройки');
            return false;
        }
        var now = nowMs();
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        var chatPkt = {
            type: 'CHAT',
            id: now,
            childId: primaryId,
            pairingCode: cfgCode,
            senderRole: 'PARENT',
            senderName: 'Родитель (ТВ)',
            text: clean,
            messageText: clean,
            timestamp: now,
            isAttentionSignal: false
        };
        publishAllBrokers(TOPIC_V34 + '/data/' + primaryId, chatPkt, false);
        publishAllBrokers(TOPIC_V34 + '/data/chat_' + primaryId, chatPkt, false);
        if (cleanCode.length >= 6) {
            publishAllBrokers(TOPIC_V34 + '/data/chat_code_' + cleanCode, chatPkt, false);
        }
        pushEvent({
            id: 'local_chat_' + now,
            kind: 'chat_parent',
            title: 'Вы → ' + state.child.name,
            text: clean,
            ts: now
        });
        showLampaToast('Сообщение отправлено ребёнку');
        notifyUI('chat_sent');
        return true;
    }

    // --- WINDOWS PC COMMANDS & LIMITS ---

    function sendPcCommand(action, data, singleChannelOnly) {
        var room = getConfiguredPcRoom();
        var pwd = getConfiguredPcPassword();
        var now = nowMs();
        var cmdId = action.replace('/api/', '') + '_' + now;
        var pkt = {
            type: 'PC_CMD',
            pairing_code: room,
            action: action,
            cmd_id: cmdId,
            data: data || {},
            ts: now
        };
        if (pwd) {
            pkt.password = pwd;
        }

        var rootTopic = state.pc.observedTopicRoot || TOPIC_V34;
        if (singleChannelOnly) {
            return publishPrimaryBroker(rootTopic + '/pc_cmd/' + room, pkt, false);
        }
        if (state.pc.observedTopicRoot) {
            return publishAllBrokers(state.pc.observedTopicRoot + '/pc_cmd/' + room, pkt, false);
        }
        var ok1 = publishAllBrokers(TOPIC_V34 + '/pc_cmd/' + room, pkt, false);
        var ok2 = publishAllBrokers(TOPIC_V33 + '/pc_cmd/' + room, pkt, false);
        return ok1 || ok2;
    }

    function requestPcSync() {
        state.pc.pendingAction = 'Синхронизация…';
        notifyUI('pc_sync');
        sendPcCommand('/api/sync', {}, false);
        setTimeout(function () {
            if (state.pc.pendingAction === 'Синхронизация…') {
                state.pc.pendingAction = '';
                notifyUI('pc_sync_done');
            }
        }, 4000);
    }

    function requestPcScreen() {
        var preset = getPcScreenPreset();
        state.pc.pendingAction = 'Запрос кадра ПК (' + preset.shortLabel + ')…';
        notifyUI('pc_screen_req');
        // 1) Request high-res /api/screen snapshot (supported directly by updated hosts_blocker.py)
        sendPcCommand('/api/screen', { w: preset.w, h: preset.h, quality: preset.quality }, false);
        // 2) Short high-res stream burst (6s) so even older hosts_blocker.exe captures at full 1080p/720p!
        if (!state.pc.liveStreamActive) {
            sendPcCommand('/api/stream_start', {
                duration: 6,
                fps: preset.fps,
                w: preset.w,
                h: preset.h,
                quality: preset.quality,
                binary: false
            }, false);
        }
    }

    function setPcLiveStream(active) {
        state.pc.liveStreamActive = !!active;
        if (pcLiveStreamKeepAliveTimer) {
            clearInterval(pcLiveStreamKeepAliveTimer);
            pcLiveStreamKeepAliveTimer = null;
        }
        if (active) {
            var preset = getPcScreenPreset();
            var sendLease = function () {
                var p = getPcScreenPreset();
                sendPcCommand('/api/stream_start', {
                    duration: 26,
                    fps: p.fps,
                    w: p.w,
                    h: p.h,
                    quality: p.quality,
                    binary: false
                }, false);
            };
            sendLease();
            pcLiveStreamKeepAliveTimer = setInterval(function () {
                if (state.pc.liveStreamActive) {
                    sendLease();
                }
            }, 14000);
            showLampaToast('Живой экран ПК запущен (' + preset.label + ')');
        } else {
            sendPcCommand('/api/stream_stop', {}, false);
        }
        notifyUI('pc_stream');
    }

    function cyclePcScreenPreset(focusKey) {
        var order = ['fhd', 'hd', 'sd'];
        var idx = order.indexOf(state.pc.screenPreset);
        state.pc.screenPreset = order[(idx + 1) % order.length];
        var preset = getPcScreenPreset();
        showLampaToast('Качество экрана ПК: ' + preset.label);
        if (state.pc.liveStreamActive) {
            setPcLiveStream(true);
        } else {
            requestPcScreen();
        }
        renderDashboard(focusKey ? ('[data-focus-key="' + focusKey + '"]') : null);
    }

    function togglePcFullLock() {
        var nextLock = !state.pc.fullLocked;
        state.pc.fullLocked = nextLock;
        state.pc.fullLock.now = nextLock;
        state.pc.fullLock.blocked = nextLock;
        state.pc.fullLockText = nextLock ? 'заблокирован вручную' : 'без ограничений';
        state.pc.pendingAction = nextLock ? 'Блокировка ПК…' : 'Разблокировка ПК…';
        notifyUI('pc_fulllock');
        var payload = { now: nextLock };
        if (state.pc.childAccount) {
            payload.child_account = state.pc.childAccount;
        }
        sendPcCommand('/api/fulllock', payload, false);
        showLampaToast(nextLock ? 'Команда блокировки ПК отправлена' : 'Команда разблокировки ПК отправлена');
    }

    function savePcFullLockSchedule(daily, total, fromHm, toHm) {
        var safeDaily = Math.max(0, parseInt(daily, 10) || 0);
        var safeTotal = Math.max(0, parseInt(total, 10) || 0);
        var f = normalizeHmTime(fromHm);
        var t = normalizeHmTime(toHm);
        if (f === null) f = '';
        if (t === null) t = '';
        state.pc.fullLock.daily = safeDaily;
        state.pc.fullLock.total = safeTotal;
        state.pc.fullLock.from = f;
        state.pc.fullLock.to = t;
        var payload = {
            daily: safeDaily,
            total: safeTotal,
            from: f,
            to: t
        };
        if (state.pc.childAccount) {
            payload.child_account = state.pc.childAccount;
        }
        sendPcCommand('/api/fulllock_schedule', payload, false);
        showLampaToast('Лимит и расписание Windows ПК сохранены');
        notifyUI('pc_full_sched');
    }

    function findPcEntry(ruleName) {
        var i;
        var targetLower = trimStr(ruleName).toLowerCase();
        for (i = 0; i < state.pc.entries.length; i++) {
            if (state.pc.entries[i].name.toLowerCase() === targetLower) {
                return state.pc.entries[i];
            }
        }
        return null;
    }

    function setPcEntryOpenCompletely(ruleName) {
        var ent = findPcEntry(ruleName);
        if (!ent) return false;
        ent.enabled = false;
        ent.blocked = false;
        ent.text = 'разрешено полностью';
        sendPcCommand('/api/toggle', { name: ent.name, enabled: false }, true);
        showLampaToast('ПК: «' + ent.name + '» открыто полностью');
        notifyUI('pc_rule_open');
        return true;
    }

    function setPcEntryBlockedPermanently(ruleName) {
        var ent = findPcEntry(ruleName);
        if (!ent) return false;
        var wasEnabled = ent.enabled;
        ent.enabled = true;
        ent.blocked = true;
        ent.limit = { daily: 0, total: 0, from: '', to: '', closeTab: ent.limit ? ent.limit.closeTab !== false : true };
        ent.text = 'заблокировано постоянно';
        sendPcCommand('/api/limit', {
            name: ent.name,
            daily: 0,
            total: 0,
            from: '',
            to: '',
            close_tab: ent.limit.closeTab
        }, false);
        if (!wasEnabled) {
            setTimeout(function () {
                sendPcCommand('/api/toggle', { name: ent.name, enabled: true }, true);
            }, 350);
        }
        showLampaToast('ПК: «' + ent.name + '» заблокировано постоянно');
        notifyUI('pc_rule_block');
        return true;
    }

    function allowPcEntryForHours(ruleName, hours) {
        var ent = findPcEntry(ruleName);
        if (!ent) return false;
        var wasEnabled = ent.enabled;
        var win = computeQuickAllowWindow(hours);
        var closeTab = ent.limit ? ent.limit.closeTab !== false : true;
        ent.enabled = true;
        ent.blocked = false;
        ent.limit = { daily: 0, total: 0, from: win.from, to: win.to, closeTab: closeTab };
        ent.text = 'разрешено ' + win.from + '–' + win.to + ' (+' + hours + ' ч)';
        sendPcCommand('/api/limit', {
            name: ent.name,
            daily: 0,
            total: 0,
            from: win.from,
            to: win.to,
            close_tab: closeTab
        }, false);
        if (!wasEnabled) {
            setTimeout(function () {
                sendPcCommand('/api/toggle', { name: ent.name, enabled: true }, true);
            }, 350);
        }
        showLampaToast('ПК: «' + ent.name + '» разрешено до ' + win.to + ' (+' + hours + ' ч)');
        notifyUI('pc_rule_allow_hours');
        return true;
    }

    function setPcEntryLimit(ruleName, daily, total, fromHm, toHm) {
        var ent = findPcEntry(ruleName);
        if (!ent) return false;
        var safeDaily = Math.max(0, parseInt(daily, 10) || 0);
        var safeTotal = Math.max(0, parseInt(total, 10) || 0);
        var f = normalizeHmTime(fromHm);
        var t = normalizeHmTime(toHm);
        if (f === null) f = '';
        if (t === null) t = '';
        var hasLim = safeDaily > 0 || safeTotal > 0 || (f && t);
        var wasEnabled = ent.enabled;
        var shouldAutoEnable = hasLim && !wasEnabled;
        var closeTab = ent.limit ? ent.limit.closeTab !== false : true;

        ent.enabled = shouldAutoEnable ? true : wasEnabled;
        ent.blocked = !ent.enabled ? false : !hasLim;
        ent.limit = { daily: safeDaily, total: safeTotal, from: f, to: t, closeTab: closeTab };
        var parts = [];
        if (safeDaily > 0) parts.push('в день: ' + safeDaily + ' мин');
        if (safeTotal > 0) parts.push('всего: ' + safeTotal + ' мин');
        if (f && t) parts.push('окно ' + f + '–' + t);
        ent.text = parts.join(' • ');

        sendPcCommand('/api/limit', {
            name: ent.name,
            daily: safeDaily,
            total: safeTotal,
            from: f,
            to: t,
            close_tab: closeTab
        }, false);
        if (shouldAutoEnable) {
            setTimeout(function () {
                sendPcCommand('/api/toggle', { name: ent.name, enabled: true }, true);
            }, 350);
        }
        showLampaToast('ПК: лимит для «' + ent.name + '» сохранён');
        notifyUI('pc_rule_limit');
        return true;
    }

    function sendPcChat(text) {
        var clean = trimStr(text);
        if (!clean) return false;
        var now = nowMs();
        sendPcCommand('/api/chat/send', {
            id: 'tv_' + now,
            text: clean,
            sender_name: 'Родитель (ТВ)',
            ts: now
        }, false);
        pushEvent({
            id: 'local_pc_chat_' + now,
            kind: 'chat_parent',
            title: 'Вы → ПК (' + state.pc.pcName + ')',
            text: clean,
            ts: now
        });
        showLampaToast('Сообщение отправлено на экран ПК');
        notifyUI('pc_chat_sent');
        return true;
    }

    // =========================================================================
    // 6. BROKER LIFECYCLE & WATCHDOG
    // =========================================================================

    function startMqttEngine() {
        if (sockets.length > 0) return;
        var topics = buildTopicList();
        var i;
        for (i = 0; i < BROKER_LIST.length; i++) {
            var sock = new MqttBrokerSocket(BROKER_LIST[i], {
                onStatus: function (brokerId, isConnected) {
                    state.brokers[brokerId] = !!isConnected;
                    if (isConnected) {
                        if (normalizeCode(getConfiguredChildCode())) {
                            sendChildCommand('PING', '1');
                            sendChildCommand('REFRESH_APPS', '');
                        }
                        sendPcCommand('/api/sync', {}, false);
                    }
                    notifyUI('broker_status');
                },
                onMessage: function (brokerId, topic, payload, retain) {
                    handleIncomingMqtt(brokerId, topic, payload, retain);
                }
            });
            sock.setTopics(topics);
            sock.start();
            sockets.push(sock);
        }

        if (!statusWatchdogTimer) {
            statusWatchdogTimer = setInterval(function () {
                var now = nowMs();
                var changed = false;
                var cloudFresh = state.child.cloudLastSeenMs > 0 && (now - state.child.cloudLastSeenMs) <= 20 * 60000;
                if (state.child.online && !cloudFresh && state.child.lastContactMs > 0 && (now - state.child.lastContactMs) > 95000) {
                    state.child.online = false;
                    changed = true;
                }
                if (state.pc.online && state.pc.lastContactMs > 0 && (now - state.pc.lastContactMs) > 35000) {
                    state.pc.online = false;
                    changed = true;
                }
                if (changed) notifyUI('watchdog');
            }, 10000);
        }
        startFirebaseSyncLoop();
    }

    function resubscribeAll() {
        state.child.pairingCode = formatPairingCode(getConfiguredChildCode());
        state.pc.room = getConfiguredPcRoom();
        var topics = buildTopicList();
        var i;
        for (i = 0; i < sockets.length; i++) {
            sockets[i].setTopics(topics);
        }
        if (normalizeCode(getConfiguredChildCode())) {
            fsSyncNow(true);
            wakeAndRefreshChild();
        }
        requestPcSync();
        notifyUI('resubscribe');
    }

    // =========================================================================
    // 7. 100% FULLSCREEN 10-FOOT TV STYLES
    // =========================================================================

    function injectStyles() {
        if (typeof document === 'undefined') return;
        var existing = document.getElementById('kg-lampa-styles');
        if (existing && existing.parentNode) {
            existing.parentNode.removeChild(existing);
        }

        var css = '' +
            '.kg-head-btn { position: relative; display: inline-flex; align-items: center; justify-content: center; }' +
            '.kg-head-btn svg { width: 1.45em; height: 1.45em; }' +
            '.kg-head-dot { position: absolute; top: 0.25em; right: 0.25em; width: 0.55em; height: 0.55em; border-radius: 50%; background: #D97706; border: 2px solid #0F172A; }' +
            '.kg-head-dot.is-online { background: #16A34A; }' +
            '.kg-head-dot.is-alert { background: #DC2626; }' +

            /* Strictly 100% edge-to-edge fullscreen TV canvas */
            '.kg-overlay { position: fixed; top: 0; left: 0; width: 100vw; height: 100vh; z-index: 45; background: #0F172A; display: flex; align-items: stretch; justify-content: stretch; padding: 0; margin: 0; box-sizing: border-box; font-family: inherit; color: #F1F5F9; }' +
            '.kg-overlay.is-pin-mode { align-items: center; justify-content: center; background: rgba(6, 10, 18, 0.96); }' +
            '.kg-panel { width: 100%; height: 100%; max-width: none; max-height: none; background: #0F172A; border: none; border-radius: 0; display: flex; flex-direction: column; overflow: hidden; box-sizing: border-box; position: relative; }' +

            '.kg-topbar { display: flex; align-items: center; justify-content: space-between; padding: 14px 28px; border-bottom: 1px solid rgba(255,255,255,0.10); background: #111C33; flex-shrink: 0; }' +
            '.kg-brand { display: flex; align-items: center; gap: 12px; min-width: 0; }' +
            '.kg-brand-icon { width: 32px; height: 32px; color: #38BDF8; flex-shrink: 0; }' +
            '.kg-brand-title { font-size: 22px; font-weight: 700; letter-spacing: 0.01em; color: #F8FAFC; }' +
            '.kg-brand-sub { font-size: 13px; color: #94A3B8; margin-top: 2px; font-variant-numeric: tabular-nums; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-top-right { display: flex; align-items: center; gap: 10px; flex-shrink: 0; }' +
            '.kg-status-chip { font-size: 13px; font-weight: 600; padding: 7px 12px; border-radius: 8px; border: 1px solid rgba(255,255,255,0.10); background: #1E293B; color: #CBD5E1; font-variant-numeric: tabular-nums; white-space: nowrap; }' +
            '.kg-status-chip.is-green { border-color: rgba(22,163,74,0.45); color: #86EFAC; background: rgba(22,163,74,0.12); }' +
            '.kg-status-chip.is-red { border-color: rgba(220,38,38,0.45); color: #FCA5A5; background: rgba(220,38,38,0.14); }' +
            '.kg-status-chip.is-amber { border-color: rgba(217,119,6,0.45); color: #FCD34D; background: rgba(217,119,6,0.12); }' +

            '.kg-tabs { display: flex; gap: 8px; padding: 10px 28px; border-bottom: 1px solid rgba(255,255,255,0.08); background: #0F172A; flex-shrink: 0; overflow-x: auto; }' +
            '.kg-tab { padding: 10px 16px; border-radius: 8px; font-size: 15px; font-weight: 600; color: #94A3B8; background: transparent; border: 2px solid transparent; cursor: pointer; white-space: nowrap; flex-shrink: 0; }' +
            '.kg-tab.is-active { background: #1E293B; color: #F8FAFC; border-color: rgba(56,189,248,0.40); }' +
            '.kg-tab.focus { outline: none; border-color: #FFFFFF; background: #1E293B; color: #FFFFFF; }' +

            '.kg-body { flex: 1; overflow-y: auto; padding: 20px 28px; box-sizing: border-box; }' +
            '.kg-metrics-row { display: flex; gap: 14px; margin-bottom: 18px; }' +
            '.kg-metric { flex: 1; background: #1E293B; border: 1px solid rgba(255,255,255,0.08); border-radius: 10px; padding: 14px 16px; min-width: 0; }' +
            '.kg-metric-label { font-size: 12px; text-transform: uppercase; letter-spacing: 0.06em; color: #94A3B8; margin-bottom: 6px; }' +
            '.kg-metric-val { font-size: 20px; font-weight: 700; color: #F8FAFC; font-variant-numeric: tabular-nums; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-metric-val.is-green { color: #4ADE80; }' +
            '.kg-metric-val.is-red { color: #F87171; }' +
            '.kg-metric-val.is-amber { color: #FBBF24; }' +

            '.kg-actions-grid { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 16px; }' +
            '.kg-btn { display: inline-flex; align-items: center; justify-content: center; gap: 8px; padding: 13px 18px; border-radius: 10px; font-size: 15px; font-weight: 600; background: #1E293B; color: #F8FAFC; border: 2px solid rgba(255,255,255,0.10); cursor: pointer; box-sizing: border-box; min-width: 150px; white-space: nowrap; }' +
            '.kg-btn.is-danger { background: rgba(220,38,38,0.18); border-color: rgba(220,38,38,0.50); color: #FECACA; }' +
            '.kg-btn.is-success { background: rgba(22,163,74,0.18); border-color: rgba(22,163,74,0.50); color: #BBF7D0; }' +
            '.kg-btn.is-amber { background: rgba(217,119,6,0.18); border-color: rgba(217,119,6,0.50); color: #FDE68A; }' +
            '.kg-btn.is-primary { background: rgba(56,189,248,0.16); border-color: rgba(56,189,248,0.45); color: #E0F2FE; }' +
            '.kg-btn.is-small { padding: 9px 14px; font-size: 14px; min-width: auto; }' +
            '.kg-btn.focus { outline: none; border-color: #FFFFFF; background: #334155; color: #FFFFFF; transform: scale(1.02); }' +
            '.kg-btn.is-danger.focus { background: #DC2626; color: #FFFFFF; border-color: #FFFFFF; }' +
            '.kg-btn.is-success.focus { background: #16A34A; color: #FFFFFF; border-color: #FFFFFF; }' +
            '.kg-btn.is-amber.focus { background: #D97706; color: #FFFFFF; border-color: #FFFFFF; }' +
            '.kg-btn.is-primary.focus { background: #0284C7; color: #FFFFFF; border-color: #FFFFFF; }' +

            '.kg-list { border: 1px solid rgba(255,255,255,0.08); border-radius: 10px; overflow: hidden; background: #131D33; }' +
            '.kg-row { display: flex; align-items: center; justify-content: space-between; padding: 13px 18px; border-bottom: 1px solid rgba(255,255,255,0.07); border-left: 3px solid transparent; cursor: pointer; }' +
            '.kg-row:last-child { border-bottom: none; }' +
            '.kg-row.focus { background: #1E293B; border-left-color: #38BDF8; outline: 2px solid #FFFFFF; outline-offset: -2px; }' +
            '.kg-row-main { flex: 1; min-width: 0; padding-right: 16px; }' +
            '.kg-row-title { font-size: 16px; font-weight: 600; color: #F8FAFC; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-row-sub { font-size: 13px; color: #94A3B8; margin-top: 3px; font-variant-numeric: tabular-nums; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-row-right { display: flex; align-items: center; gap: 10px; flex-shrink: 0; }' +
            '.kg-row-state { font-size: 13px; font-weight: 700; padding: 6px 12px; border-radius: 6px; white-space: nowrap; font-variant-numeric: tabular-nums; }' +
            '.kg-row-state.is-blocked { background: rgba(220,38,38,0.18); color: #FCA5A5; }' +
            '.kg-row-state.is-limited { background: rgba(217,119,6,0.20); color: #FCD34D; }' +
            '.kg-row-state.is-open { background: rgba(22,163,74,0.18); color: #86EFAC; }' +

            '.kg-screen-stage { background: #050811; border: 2px solid rgba(255,255,255,0.10); border-radius: 10px; min-height: 360px; height: 56vh; display: flex; align-items: center; justify-content: center; overflow: hidden; position: relative; cursor: pointer; }' +
            '.kg-screen-stage.focus { border-color: #FFFFFF; }' +
            '.kg-screen-img { max-width: 100%; max-height: 100%; object-fit: contain; display: block; }' +
            '.kg-empty { padding: 34px 24px; text-align: center; color: #94A3B8; font-size: 16px; line-height: 1.5; }' +
            '.kg-empty-title { font-size: 20px; font-weight: 700; color: #F1F5F9; margin-bottom: 8px; }' +

            /* Fullscreen Screen / Map Lightbox */
            '.kg-fs-layer { position: absolute; top: 0; left: 0; width: 100%; height: 100%; background: #050811; z-index: 20; display: flex; flex-direction: column; }' +
            '.kg-fs-stage { flex: 1; position: relative; display: flex; align-items: center; justify-content: center; overflow: hidden; background: #050811; }' +
            '.kg-fs-img-contain { width: 100%; height: 100%; object-fit: contain; display: block; }' +
            '.kg-fs-img-cover { width: 100%; height: 100%; object-fit: cover; display: block; }' +
            '.kg-fs-bar { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 12px 24px; background: rgba(15, 23, 42, 0.94); border-top: 1px solid rgba(255,255,255,0.12); flex-shrink: 0; }' +
            '.kg-fs-meta { font-size: 14px; color: #CBD5E1; font-variant-numeric: tabular-nums; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-fs-btns { display: flex; gap: 10px; flex-wrap: wrap; }' +

            /* Interactive Tile Map Layout */
            '.kg-map-split { display: flex; gap: 18px; height: calc(100vh - 255px); min-height: 360px; }' +
            '.kg-map-col { flex: 7; position: relative; border-radius: 10px; overflow: hidden; border: 1px solid rgba(255,255,255,0.12); background: #0B1220; }' +
            '.kg-map-side { flex: 3; display: flex; flex-direction: column; gap: 12px; min-width: 280px; overflow: hidden; }' +
            '.kg-map-card { background: #1E293B; border: 1px solid rgba(255,255,255,0.08); border-radius: 10px; padding: 14px 16px; flex-shrink: 0; }' +
            '.kg-map-hist { flex: 1; overflow-y: auto; }' +
            '.kg-map-canvas { position: relative; width: 100%; height: 100%; overflow: hidden; background: #0B1220; }' +
            '.kg-map-tile { position: absolute; width: 256px; height: 256px; user-select: none; pointer-events: none; }' +
            '.kg-map-svg { position: absolute; top: 0; left: 0; width: 100%; height: 100%; pointer-events: none; }' +
            '.kg-map-overlay-tag { position: absolute; left: 14px; bottom: 14px; padding: 7px 12px; border-radius: 8px; background: rgba(15,23,42,0.88); border: 1px solid rgba(255,255,255,0.14); font-size: 13px; color: #E2E8F0; font-variant-numeric: tabular-nums; }' +

            /* Sub-modal Limit & Rule Drawer */
            '.kg-drawer-bg { position: absolute; top: 0; left: 0; width: 100%; height: 100%; background: rgba(6, 10, 18, 0.84); z-index: 15; display: flex; align-items: center; justify-content: center; padding: 24px; box-sizing: border-box; }' +
            '.kg-drawer { width: 760px; max-width: 96%; max-height: 92%; overflow-y: auto; background: #0F172A; border: 1px solid rgba(56,189,248,0.40); border-radius: 14px; padding: 24px 28px; box-sizing: border-box; }' +
            '.kg-drawer-title { font-size: 22px; font-weight: 700; color: #F8FAFC; margin-bottom: 4px; }' +
            '.kg-drawer-sub { font-size: 14px; color: #94A3B8; margin-bottom: 18px; font-variant-numeric: tabular-nums; }' +
            '.kg-drawer-sec { font-size: 12px; text-transform: uppercase; letter-spacing: 0.06em; color: #94A3B8; margin: 14px 0 8px 0; }' +

            '.kg-event-item { padding: 11px 16px; border-bottom: 1px solid rgba(255,255,255,0.07); }' +
            '.kg-event-item:last-child { border-bottom: none; }' +
            '.kg-event-head { display: flex; justify-content: space-between; font-size: 13px; color: #94A3B8; margin-bottom: 4px; font-variant-numeric: tabular-nums; }' +
            '.kg-event-head.is-sos { color: #F87171; font-weight: 700; }' +
            '.kg-event-text { font-size: 15px; color: #F8FAFC; line-height: 1.4; }' +

            '.kg-pin-box { width: 420px; max-width: 92%; background: #0F172A; border: 1px solid rgba(255,255,255,0.14); border-radius: 14px; padding: 26px; text-align: center; }' +
            '.kg-pin-title { font-size: 22px; font-weight: 700; color: #F8FAFC; margin-bottom: 6px; }' +
            '.kg-pin-sub { font-size: 14px; color: #94A3B8; margin-bottom: 18px; }' +
            '.kg-pin-dots { font-size: 30px; letter-spacing: 14px; font-weight: 700; padding: 12px 0; margin-bottom: 18px; background: #1E293B; border-radius: 10px; font-variant-numeric: tabular-nums; color: #F8FAFC; min-height: 36px; }' +
            '.kg-pin-dots.is-error { color: #F87171; border: 1px solid #DC2626; }' +
            '.kg-pin-grid { display: flex; flex-wrap: wrap; gap: 10px; justify-content: center; }' +
            '.kg-pin-key { width: 108px; height: 54px; display: flex; align-items: center; justify-content: center; font-size: 22px; font-weight: 700; border-radius: 10px; background: #1E293B; color: #F8FAFC; border: 2px solid rgba(255,255,255,0.08); cursor: pointer; font-variant-numeric: tabular-nums; }' +
            '.kg-pin-key.focus { border-color: #FFFFFF; background: #38BDF8; color: #0F172A; }' +

            '.kg-footer { padding: 10px 28px; border-top: 1px solid rgba(255,255,255,0.08); font-size: 13px; color: #64748B; display: flex; justify-content: space-between; font-variant-numeric: tabular-nums; flex-shrink: 0; }';

        var style = document.createElement('style');
        style.id = 'kg-lampa-styles';
        style.type = 'text/css';
        style.appendChild(document.createTextNode(css));
        document.head.appendChild(style);
    }

    // =========================================================================
    // 8. SESSION PIN GATE, BACK STACK & D-PAD REMOTE CONTROLLER
    // =========================================================================

    var activeOverlay = null;
    var activeModalMode = ''; // '' | 'pin' | 'panel'
    var currentTab = 'phone'; // 'phone' | 'apps' | 'screen' | 'map' | 'pc' | 'chat' | 'settings'
    var fullscreenView = ''; // '' | 'child_screen' | 'pc_screen' | 'map'
    var fullscreenFit = 'contain'; // 'contain' | 'cover'
    var limitDrawer = null; // null | { target: 'phone_app'|'phone_daily'|'pc_entry'|'pc_full', key: string, returnFocusKey: string }
    var prevControllerName = '';
    var focusItems = [];
    var focusIndex = 0;
    var pinBuffer = '';
    var pinError = false;
    var headButtonEl = null;
    var lastOpenTriggerMs = 0;
    var modalOpenedAtMs = 0;
    var lastActionAtMs = 0;
    var isInputOpen = false;
    var inputWatchTimer = null;

    function getCurrentLampaController() {
        try {
            if (root.Lampa && root.Lampa.Controller && root.Lampa.Controller.enabled) {
                var cur = root.Lampa.Controller.enabled();
                if (cur && cur.name && cur.name !== 'kidsguard_pin' && cur.name !== 'kidsguard_panel') {
                    return cur.name;
                }
            }
        } catch (e) {}
        return 'content';
    }

    function restoreLampaController() {
        try {
            if (root.Lampa && root.Lampa.Controller) {
                var target = prevControllerName;
                if (!target || target === 'kidsguard_pin' || target === 'kidsguard_panel' || target === 'input') {
                    target = 'content';
                }
                root.Lampa.Controller.toggle(target);
            }
        } catch (e) {}
    }

    function clearInputWatcher() {
        if (inputWatchTimer) {
            clearInterval(inputWatchTimer);
            inputWatchTimer = null;
        }
        isInputOpen = false;
    }

    function closeActiveOverlay() {
        clearInputWatcher();
        fullscreenView = '';
        limitDrawer = null;
        if (state.child.liveStreamActive) {
            setChildLiveStream(false);
        }
        if (state.pc.liveStreamActive) {
            setPcLiveStream(false);
        }
        if (activeOverlay && activeOverlay.parentNode) {
            activeOverlay.parentNode.removeChild(activeOverlay);
        }
        activeOverlay = null;
        activeModalMode = '';
        focusItems = [];
        focusIndex = 0;
        removeGlobalKeyListener();
        restoreLampaController();
    }

    function handlePanelBack() {
        if (nowMs() - modalOpenedAtMs < 320) return;
        if (limitDrawer) {
            var retKey = limitDrawer.returnFocusKey || '';
            limitDrawer = null;
            renderDashboard(retKey ? ('[data-focus-key="' + retKey + '"]') : null);
            return;
        }
        if (fullscreenView) {
            var leavingMode = fullscreenView;
            fullscreenView = '';
            if (leavingMode === 'pc_screen' && state.pc.liveStreamActive && !state.pc.manualStreamLock) {
                setPcLiveStream(false);
            }
            renderDashboard(null);
            return;
        }
        closeActiveOverlay();
    }

    function applyFocus(newIndex) {
        if (!focusItems || focusItems.length === 0) return;
        if (newIndex < 0) newIndex = 0;
        if (newIndex >= focusItems.length) newIndex = focusItems.length - 1;
        var i;
        for (i = 0; i < focusItems.length; i++) {
            focusItems[i].className = focusItems[i].className.replace(/\bfocus\b/g, '').replace(/\s+/g, ' ');
        }
        focusIndex = newIndex;
        var el = focusItems[focusIndex];
        if (el) {
            el.className = trimStr(el.className) + ' focus';
            if (typeof el.scrollIntoView === 'function') {
                try { el.scrollIntoView({ block: 'nearest' }); } catch (e) { el.scrollIntoView(false); }
            }
        }
    }

    function collectFocusables(container, preferredSelector) {
        focusItems = [];
        if (!container) return;
        // If a sub-layer (fullscreen lightbox or limit drawer) is open, restrict focus strictly to that top layer!
        var scopeEl = container.querySelector('.kg-fs-layer') || container.querySelector('.kg-drawer') || container;
        var nodes = scopeEl.querySelectorAll('.kg-focusable');
        var i;
        for (i = 0; i < nodes.length; i++) {
            focusItems.push(nodes[i]);
        }
        var targetIdx = 0;
        if (preferredSelector) {
            var pref = scopeEl.querySelector(preferredSelector);
            if (pref) {
                for (i = 0; i < focusItems.length; i++) {
                    if (focusItems[i] === pref) {
                        targetIdx = i;
                        break;
                    }
                }
            }
        } else if (focusIndex < focusItems.length) {
            targetIdx = focusIndex;
        }
        applyFocus(targetIdx);
    }

    function moveFocusLinear(delta) {
        if (focusItems.length === 0) return;
        var next = focusIndex + delta;
        if (next < 0) next = focusItems.length - 1;
        if (next >= focusItems.length) next = 0;
        applyFocus(next);
    }

    function moveFocusSpatial(dir) {
        if (focusItems.length <= 1) return;
        var cur = focusItems[focusIndex];
        if (!cur || typeof cur.getBoundingClientRect !== 'function') {
            moveFocusLinear(dir === 'down' || dir === 'right' ? 1 : -1);
            return;
        }
        var cr = cur.getBoundingClientRect();
        var cx = cr.left + cr.width / 2;
        var cy = cr.top + cr.height / 2;
        var bestIdx = -1;
        var bestScore = 1e12;
        var i, r, x, y, dx, dy, score;

        for (i = 0; i < focusItems.length; i++) {
            if (i === focusIndex) continue;
            r = focusItems[i].getBoundingClientRect();
            x = r.left + r.width / 2;
            y = r.top + r.height / 2;
            dx = x - cx;
            dy = y - cy;

            if (dir === 'up' && dy >= -8) continue;
            if (dir === 'down' && dy <= 8) continue;
            if (dir === 'left' && dx >= -8) continue;
            if (dir === 'right' && dx <= 8) continue;

            if (dir === 'up' || dir === 'down') {
                score = Math.abs(dy) * 2.2 + Math.abs(dx);
            } else {
                score = Math.abs(dx) * 2.2 + Math.abs(dy) * 3.0;
            }
            if (score < bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }

        if (bestIdx !== -1) {
            applyFocus(bestIdx);
        } else if (dir === 'left' || dir === 'right') {
            moveFocusLinear(dir === 'right' ? 1 : -1);
        }
    }

    function triggerFocusedElement() {
        var now = nowMs();
        if (now - lastActionAtMs < 180) return;
        lastActionAtMs = now;
        var el = focusItems[focusIndex];
        if (el && typeof el.kgAction === 'function') {
            el.kgAction();
        }
    }

    function onGlobalKeyDown(e) {
        if (!activeOverlay || isInputOpen) return;
        var code = e.keyCode || e.which;
        if (activeModalMode === 'pin') {
            if (code >= 48 && code <= 57) {
                handlePinDigit(String(code - 48));
                return;
            } else if (code >= 96 && code <= 105) {
                handlePinDigit(String(code - 96));
                return;
            } else if (code === 8) {
                handlePinBackspace();
                return;
            }
        }
        if ((code === 27 || code === 10009 || code === 461) && (nowMs() - modalOpenedAtMs > 320)) {
            try {
                var curCtrl = root.Lampa && root.Lampa.Controller && root.Lampa.Controller.enabled ? root.Lampa.Controller.enabled() : null;
                if (!curCtrl || (curCtrl.name !== 'kidsguard_pin' && curCtrl.name !== 'kidsguard_panel')) {
                    if (activeModalMode === 'panel') handlePanelBack();
                    else closeActiveOverlay();
                }
            } catch (err) {
                closeActiveOverlay();
            }
        }
    }

    function addGlobalKeyListener() {
        if (typeof window !== 'undefined' && window.addEventListener) {
            window.removeEventListener('keydown', onGlobalKeyDown, false);
            window.addEventListener('keydown', onGlobalKeyDown, false);
        }
    }

    function removeGlobalKeyListener() {
        if (typeof window !== 'undefined' && window.removeEventListener) {
            window.removeEventListener('keydown', onGlobalKeyDown, false);
        }
    }

    function handlePinDigit(digit) {
        var expected = getConfiguredTvPin();
        var maxLen = Math.max(4, expected.length);
        if (pinBuffer.length >= maxLen) return;
        pinError = false;
        pinBuffer += digit;
        renderPinScreen();
        if (pinBuffer.length >= expected.length) {
            if (pinBuffer === expected) {
                // Unlock strictly in RAM for the current Lampa session!
                pinUnlockedThisSession = true;
                openDashboardPanel();
            } else {
                pinError = true;
                pinBuffer = '';
                renderPinScreen();
            }
        }
    }

    function handlePinBackspace() {
        pinError = false;
        if (pinBuffer.length > 0) {
            pinBuffer = pinBuffer.slice(0, -1);
            renderPinScreen();
        }
    }

    function lockPinSessionNow() {
        pinUnlockedThisSession = false;
        showLampaToast('Сессия заблокирована — при следующем входе потребуется PIN');
        closeActiveOverlay();
    }

    function openEntryFlow() {
        var now = nowMs();
        if (activeOverlay || (now - lastOpenTriggerMs < 500)) {
            return;
        }
        lastOpenTriggerMs = now;
        prevControllerName = getCurrentLampaController();
        hydrateStateFromStorage();
        var pin = getConfiguredTvPin();
        if (pin && pin.length > 0 && !pinUnlockedThisSession) {
            openPinScreen();
        } else {
            openDashboardPanel();
        }
    }

    function activateControllerDeferred(name) {
        if (!root.Lampa || !root.Lampa.Controller) return;
        setTimeout(function () {
            if ((name === 'kidsguard_pin' && activeModalMode === 'pin') ||
                (name === 'kidsguard_panel' && activeModalMode === 'panel' && !isInputOpen)) {
                try {
                    root.Lampa.Controller.toggle(name);
                } catch (e) {}
            }
        }, 50);
    }

    function openPinScreen() {
        activeModalMode = 'pin';
        modalOpenedAtMs = nowMs();
        pinBuffer = '';
        pinError = false;
        if (!activeOverlay) {
            activeOverlay = document.createElement('div');
            document.body.appendChild(activeOverlay);
        }
        activeOverlay.className = 'kg-overlay is-pin-mode';
        activeOverlay.style.display = 'flex';
        renderPinScreen();
        addGlobalKeyListener();

        if (root.Lampa && root.Lampa.Controller) {
            root.Lampa.Controller.add('kidsguard_pin', {
                toggle: function () {},
                up: function () { moveFocusSpatial('up'); },
                down: function () { moveFocusSpatial('down'); },
                left: function () { moveFocusSpatial('left'); },
                right: function () { moveFocusSpatial('right'); },
                enter: function () {
                    if (nowMs() - modalOpenedAtMs < 250) return;
                    triggerFocusedElement();
                },
                back: function () {
                    if (nowMs() - modalOpenedAtMs < 320) return;
                    closeActiveOverlay();
                }
            });
            root.Lampa.Controller.toggle('kidsguard_pin');
            activateControllerDeferred('kidsguard_pin');
        }
    }

    function renderPinScreen() {
        if (!activeOverlay || activeModalMode !== 'pin') return;
        var expectedLen = Math.max(4, getConfiguredTvPin().length);
        var dots = '';
        var i;
        for (i = 0; i < expectedLen; i++) {
            dots += i < pinBuffer.length ? '●' : '○';
        }
        var html = '' +
            '<div class="kg-pin-box">' +
                '<div class="kg-pin-title">KidsGuard — Введите PIN</div>' +
                '<div class="kg-pin-sub">' + (pinError ? 'Неверный PIN-код. Попробуйте снова.' : 'Вводится один раз до закрытия Lampa') + '</div>' +
                '<div class="kg-pin-dots' + (pinError ? ' is-error' : '') + '">' + dots + '</div>' +
                '<div class="kg-pin-grid" id="kg-pin-grid"></div>' +
            '</div>';
        activeOverlay.innerHTML = html;

        var grid = document.getElementById('kg-pin-grid');
        var keys = ['1', '2', '3', '4', '5', '6', '7', '8', '9', '←', '0', 'Отмена'];
        var prevIdx = focusIndex;
        for (i = 0; i < keys.length; i++) {
            (function (label) {
                var btn = document.createElement('div');
                btn.className = 'kg-pin-key kg-focusable';
                btn.innerHTML = escapeHtml(label);
                var act = function () {
                    if (label === '←') handlePinBackspace();
                    else if (label === 'Отмена') closeActiveOverlay();
                    else handlePinDigit(label);
                };
                btn.kgAction = act;
                btn.onclick = function (ev) {
                    if (ev && ev.stopPropagation) ev.stopPropagation();
                    var now = nowMs();
                    if (now - lastActionAtMs < 180) return;
                    lastActionAtMs = now;
                    act();
                };
                if (grid) grid.appendChild(btn);
            })(keys[i]);
        }
        collectFocusables(activeOverlay, null);
        if (prevIdx >= 0 && prevIdx < focusItems.length) {
            applyFocus(prevIdx);
        }
    }

    // =========================================================================
    // 9. FULLSCREEN 7-TAB PARENT DASHBOARD PANEL
    // =========================================================================

    function openDashboardPanel() {
        activeModalMode = 'panel';
        modalOpenedAtMs = nowMs();
        state.unreadAlerts = 0;
        hydrateStateFromStorage();
        updateHeadBadge();
        fsSyncNow(true);

        if (!activeOverlay) {
            activeOverlay = document.createElement('div');
            document.body.appendChild(activeOverlay);
        }
        activeOverlay.className = 'kg-overlay';
        activeOverlay.style.display = 'flex';
        addGlobalKeyListener();

        if (normalizeCode(getConfiguredChildCode())) {
            wakeAndRefreshChild();
        }
        requestPcSync();

        renderDashboard('.kg-tab.is-active');

        if (root.Lampa && root.Lampa.Controller) {
            root.Lampa.Controller.add('kidsguard_panel', {
                toggle: function () {},
                up: function () { moveFocusSpatial('up'); },
                down: function () { moveFocusSpatial('down'); },
                left: function () { moveFocusSpatial('left'); },
                right: function () { moveFocusSpatial('right'); },
                enter: function () {
                    if (nowMs() - modalOpenedAtMs < 250) return;
                    triggerFocusedElement();
                },
                back: function () {
                    handlePanelBack();
                }
            });
            root.Lampa.Controller.toggle('kidsguard_panel');
            activateControllerDeferred('kidsguard_panel');
        }
    }

    function openLampaInput(title, currentValue, onDone, opts) {
        if (!root.Lampa || !root.Lampa.Input || typeof root.Lampa.Input.edit !== 'function') {
            showLampaToast('Не удалось открыть экранную клавиатуру Lampa');
            return;
        }
        if (isInputOpen) return;

        var options = opts || {};
        isInputOpen = true;
        var cancelledByBack = false;
        var finished = false;
        var returnToPanel = activeModalMode === 'panel';

        if (activeOverlay) {
            activeOverlay.style.display = 'none';
        }

        function restoreAfterInput(shouldSubmit, valueStr) {
            if (finished) return;
            finished = true;
            clearInputWatcher();

            if (activeOverlay && returnToPanel && activeModalMode === 'panel') {
                activeOverlay.style.display = 'flex';
            }
            if (returnToPanel) {
                setTimeout(function () {
                    if (activeModalMode === 'panel' && root.Lampa && root.Lampa.Controller) {
                        try {
                            root.Lampa.Controller.toggle('kidsguard_panel');
                        } catch (e) {}
                    }
                }, 80);
            }

            if (shouldSubmit && typeof onDone === 'function') {
                onDone(trimStr(valueStr));
            }
        }

        var kb = null;
        try {
            kb = root.Lampa.Input.edit({
                title: title,
                value: options.password ? '' : (currentValue || ''),
                free: true,
                nosave: true,
                password: !!options.password
            }, function (newVal) {
                setTimeout(function () {
                    restoreAfterInput(!cancelledByBack, newVal);
                }, 10);
            });
        } catch (err) {
            restoreAfterInput(false, '');
            return;
        }

        if (kb && kb.listener && typeof kb.listener.follow === 'function') {
            try {
                kb.listener.follow('back', function () {
                    cancelledByBack = true;
                });
            } catch (e2) {}
        }

        inputWatchTimer = setInterval(function () {
            if (!isInputOpen) {
                clearInputWatcher();
                return;
            }
            if (typeof document !== 'undefined') {
                var bodyCls = document.body ? (document.body.className || '') : '';
                var hasInputDom = !!document.querySelector('.settings-input');
                if (bodyCls.indexOf('keyboard-input--visible') === -1 && !hasInputDom) {
                    restoreAfterInput(false, '');
                }
            }
        }, 300);
    }

    // Never exits KidsGuard or throws to Lampa Home — switches cleanly to built-in Settings tab!
    function openKidsGuardSettings() {
        fullscreenView = '';
        limitDrawer = null;
        switchTab('settings');
    }

    function switchTab(tabId) {
        if (currentTab === 'screen' && tabId !== 'screen' && state.child.liveStreamActive) {
            setChildLiveStream(false);
        }
        currentTab = tabId;
        limitDrawer = null;
        fullscreenView = '';
        if (tabId === 'pc') {
            requestPcSync();
        } else if (tabId === 'map') {
            fsSyncNow(true);
        } else if (tabId === 'apps') {
            if (state.child.apps.length === 0) {
                sendChildCommand('REFRESH_APPS', '');
            }
        } else if (tabId === 'chat') {
            state.unreadAlerts = 0;
            updateHeadBadge();
        }
        renderDashboard('.kg-tab[data-tab="' + tabId + '"]');
    }

    function openFullscreenViewer(mode) {
        fullscreenView = mode;
        if (mode === 'pc_screen') {
            if (!state.pc.liveStreamActive) {
                state.pc.manualStreamLock = false;
                setPcLiveStream(true);
            }
        }
        renderDashboard(null);
    }

    function openLimitDrawer(target, key, returnFocusKey) {
        limitDrawer = {
            target: target,
            key: key || '',
            returnFocusKey: returnFocusKey || ''
        };
        renderDashboard(null);
    }

    function createActionButton(parent, label, extraClass, focusKey, handler) {
        var btn = document.createElement('div');
        btn.className = 'kg-btn kg-focusable ' + (extraClass || '');
        if (focusKey) btn.setAttribute('data-focus-key', focusKey);
        btn.innerHTML = escapeHtml(label);
        btn.kgAction = handler;
        btn.onclick = function (ev) {
            if (ev && ev.stopPropagation) ev.stopPropagation();
            var now = nowMs();
            if (now - lastActionAtMs < 180) return;
            lastActionAtMs = now;
            handler();
        };
        parent.appendChild(btn);
        return btn;
    }

    function renderDashboard(preferredFocusSelector) {
        if (!activeOverlay || activeModalMode !== 'panel') return;

        var activeEl = focusItems[focusIndex];
        var savedKey = activeEl ? activeEl.getAttribute('data-focus-key') : '';

        var connectedCount = getConnectedBrokerCount();
        var transportParts = [];
        if (state.brokers.emqx) transportParts.push('EMQX');
        if (state.brokers.hivemq) transportParts.push('HiveMQ');
        if (state.firebase.connected) transportParts.push('Firebase');
        var brokerLabel = transportParts.length > 0
            ? ('Канал: ' + transportParts.join(' + '))
            : 'Подключение к облаку…';

        var childChipClass = state.child.isLocked ? 'is-red' : (state.child.online ? 'is-green' : 'is-amber');
        var childChipText = state.child.isLocked
            ? 'Экран заблокирован'
            : (state.child.online
                ? (state.child.cloudState === 'DOZE' ? 'Спящий режим (облако)' : (state.child.screenOn ? 'Ребёнок активен' : 'Режим ожидания'))
                : 'Нет связи с телефоном');

        var html = '' +
            '<div class="kg-panel" id="kg-panel-root">' +
                '<div class="kg-topbar">' +
                    '<div class="kg-brand">' +
                        '<div class="kg-brand-icon">' + SHIELD_SVG + '</div>' +
                        '<div>' +
                            '<div class="kg-brand-title">KidsGuard Parent</div>' +
                            '<div class="kg-brand-sub">' + escapeHtml(state.child.name) + ' • Код: ' + escapeHtml(formatPairingCode(getConfiguredChildCode()) || 'не задан') + ' • ПК: ' + escapeHtml(getConfiguredPcRoom()) + '</div>' +
                        '</div>' +
                    '</div>' +
                    '<div class="kg-top-right">' +
                        '<div class="kg-status-chip ' + childChipClass + '">' + escapeHtml(childChipText) + '</div>' +
                        '<div class="kg-btn is-small kg-focusable' + (currentTab === 'settings' ? ' is-primary' : '') + '" data-focus-key="btn-settings" id="kg-btn-settings">Настройки</div>' +
                        '<div class="kg-btn is-small kg-focusable" data-focus-key="btn-close" id="kg-btn-close">Закрыть</div>' +
                    '</div>' +
                '</div>' +
                '<div class="kg-tabs" id="kg-tabs"></div>' +
                '<div class="kg-body" id="kg-body"></div>' +
                '<div class="kg-footer">' +
                    '<span>' + escapeHtml(brokerLabel) + '</span>' +
                    '<span>KidsGuard Lampa v' + PLUGIN_VERSION + ' • Назад — возврат / выход</span>' +
                '</div>' +
            '</div>';

        activeOverlay.innerHTML = html;

        var btnSettings = document.getElementById('kg-btn-settings');
        if (btnSettings) {
            btnSettings.kgAction = openKidsGuardSettings;
            btnSettings.onclick = openKidsGuardSettings;
        }
        var btnClose = document.getElementById('kg-btn-close');
        if (btnClose) {
            btnClose.kgAction = closeActiveOverlay;
            btnClose.onclick = closeActiveOverlay;
        }

        var tabsContainer = document.getElementById('kg-tabs');
        var tabs = [
            { id: 'phone', label: 'Телефон' },
            { id: 'apps', label: 'Программы (' + state.child.apps.length + ')' },
            { id: 'screen', label: 'Экран' },
            { id: 'map', label: 'Карта' },
            { id: 'pc', label: 'ПК Windows (' + state.pc.entries.length + ')' },
            { id: 'chat', label: 'Чат и Тревоги' + (state.events.length > 0 ? ' (' + state.events.length + ')' : '') },
            { id: 'settings', label: 'Настройки' }
        ];
        var ti;
        for (ti = 0; ti < tabs.length; ti++) {
            (function (t) {
                var el = document.createElement('div');
                el.className = 'kg-tab kg-focusable' + (currentTab === t.id ? ' is-active' : '');
                el.setAttribute('data-tab', t.id);
                el.setAttribute('data-focus-key', 'tab-' + t.id);
                el.innerHTML = escapeHtml(t.label);
                var act = function () { switchTab(t.id); };
                el.kgAction = act;
                el.onclick = act;
                tabsContainer.appendChild(el);
            })(tabs[ti]);
        }

        var bodyEl = document.getElementById('kg-body');
        if (currentTab === 'phone') renderPhoneTab(bodyEl);
        else if (currentTab === 'apps') renderAppsTab(bodyEl);
        else if (currentTab === 'screen') renderScreenTab(bodyEl);
        else if (currentTab === 'map') renderMapTab(bodyEl);
        else if (currentTab === 'pc') renderPcTab(bodyEl);
        else if (currentTab === 'chat') renderChatTab(bodyEl);
        else if (currentTab === 'settings') renderSettingsTab(bodyEl);

        var panelRoot = document.getElementById('kg-panel-root');
        if (limitDrawer && panelRoot) {
            renderLimitDrawerLayer(panelRoot);
        }
        if (fullscreenView && panelRoot) {
            renderFullscreenLayer(panelRoot);
        }

        var selector = preferredFocusSelector || (savedKey ? '[data-focus-key="' + savedKey + '"]' : null);
        collectFocusables(activeOverlay, selector);
    }

    function renderUnpairedEmpty(container) {
        container.innerHTML = '' +
            '<div class="kg-empty">' +
                '<div class="kg-empty-title">Телефон ребёнка ещё не привязан</div>' +
                '<div>Укажите 6-значный код привязки из KidsGuard (например, 122-394), чтобы управлять телефоном с телевизора.</div>' +
                '<div class="kg-actions-grid" style="justify-content:center; margin-top:20px;" id="kg-empty-actions"></div>' +
            '</div>';
        var box = document.getElementById('kg-empty-actions');
        createActionButton(box, 'Ввести код привязки', 'is-primary', 'btn-enter-code', function () {
            openLampaInput('Код привязки ребёнка (6 цифр)', getConfiguredChildCode(), function (val) {
                if (val) {
                    setStorage(STORAGE_KEYS.CHILD_CODE, formatPairingCode(val));
                    resubscribeAll();
                    renderDashboard(null);
                }
            });
        });
        createActionButton(box, 'Открыть настройки', '', 'btn-open-cfg', openKidsGuardSettings);
    }

    // --- TAB 1: PHONE ---
    function renderPhoneTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        var ch = state.child;
        var batText = ch.battery >= 0 ? (ch.battery + '%' + (ch.isCharging ? ' ⚡' : '')) : '—';
        var batClass = ch.battery >= 0 && ch.battery <= 20 ? 'is-red' : (ch.battery >= 50 ? 'is-green' : '');
        var lockText = ch.isLocked ? 'ЗАБЛОКИРОВАН' : 'ОТКРЫТ';
        var lockClass = ch.isLocked ? 'is-red' : 'is-green';
        var limitText = ch.dailyScreenLimitMinutes > 0 ? formatMinutesRu(ch.dailyScreenLimitMinutes) : 'Без лимита';
        var statusText = ch.online
            ? (ch.cloudState === 'DOZE' ? 'Онлайн (сон / облако)' : (ch.screenOn ? 'Онлайн (активен)' : 'Онлайн (ожидание)'))
            : 'Оффлайн';

        var a11yText = ch.a11yEnabled === true ? 'Спец. возм: OK' : (ch.a11yEnabled === false ? 'Спец. возм: ВЫКЛ!' : '');
        var batOptText = ch.batteryOptIgnored === true ? 'Питание: без огранич.' : (ch.batteryOptIgnored === false ? 'Питание: ОГРАНИЧЕНО!' : '');
        var netLabel = ch.networkType === 'WIFI' ? 'Wi-Fi' : (ch.networkType === 'CELLULAR' ? '4G/Мобильная' : (ch.networkType === 'NONE' ? 'Нет сети' : ''));
        var diagLineParts = [];
        if (ch.appVersion) diagLineParts.push('Версия: ' + ch.appVersion);
        if (ch.deviceModel) diagLineParts.push(ch.deviceModel);
        if (netLabel) diagLineParts.push('Сеть: ' + netLabel);
        if (a11yText) diagLineParts.push(a11yText);
        if (batOptText) diagLineParts.push(batOptText);
        if (ch.activeLanIp) diagLineParts.push('LAN: ' + ch.activeLanIp);

        var lastCmdText = '';
        if (ch.recentCommands && ch.recentCommands.length > 0) {
            var lc = ch.recentCommands[0];
            lastCmdText = 'Последняя команда: ' + lc.command + ' → ' + (lc.status === 'ACKED' ? 'Выполнено' : lc.status);
        }

        container.innerHTML = '' +
            '<div class="kg-metrics-row">' +
                '<div class="kg-metric"><div class="kg-metric-label">Статус телефона</div><div class="kg-metric-val ' + (ch.online ? 'is-green' : 'is-amber') + '">' + escapeHtml(statusText) + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Батарея</div><div class="kg-metric-val ' + batClass + '">' + escapeHtml(batText) + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Блокировка</div><div class="kg-metric-val ' + lockClass + '">' + lockText + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Дневной лимит</div><div class="kg-metric-val ' + (ch.dailyScreenLimitMinutes > 0 ? 'is-amber' : '') + '">' + escapeHtml(limitText) + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Активное окно</div><div class="kg-metric-val">' + escapeHtml(ch.activeApp || '—') + '</div></div>' +
            '</div>' +
            '<div class="kg-actions-grid" id="kg-phone-actions"></div>' +
            '<div style="font-size:14px; color:#94A3B8; font-variant-numeric:tabular-nums; margin-bottom:12px;">' +
                'Последний контакт: ' + escapeHtml(formatAgo(ch.lastContactMs)) +
                (ch.usedMinutesToday > 0 ? ' • Экран сегодня: ' + escapeHtml(formatMinutesRu(ch.usedMinutesToday)) : '') +
                (ch.address ? ' • Место: ' + escapeHtml(ch.address) : '') +
                (ch.pendingCmd ? ' • ' + escapeHtml(ch.pendingCmd) : '') +
            '</div>' +
            '<div style="padding:12px 16px; border-radius:10px; background:rgba(15,23,42,0.85); border:1px solid rgba(56,189,248,0.28); font-size:13px; color:#CBD5E1; line-height:1.5;">' +
                '<div style="font-weight:700; color:#38BDF8; margin-bottom:4px;">Диагностика защиты и связи (Firebase + MQTT)</div>' +
                '<div>' + escapeHtml(diagLineParts.length > 0 ? diagLineParts.join(' • ') : 'Ожидание телеметрии от телефона ребёнка…') + '</div>' +
                (ch.gpsDiagLabel ? '<div style="color:#94A3B8; margin-top:3px;">Геолокация: ' + escapeHtml(ch.gpsDiagLabel) + '</div>' : '') +
                (ch.lastExitReasonText ? '<div style="color:#FBBF24; margin-top:3px;">Последняя пауза/перезапуск: ' + escapeHtml(ch.lastExitReasonText) + (ch.lastExitAtMs ? (' (' + escapeHtml(formatHmClock(ch.lastExitAtMs)) + ')') : '') + '</div>' : '') +
                (lastCmdText ? '<div style="color:#6EE7B7; margin-top:3px;">' + escapeHtml(lastCmdText) + '</div>' : '') +
            '</div>';

        var actions = document.getElementById('kg-phone-actions');
        createActionButton(
            actions,
            ch.isLocked ? 'Разблокировать экран' : 'Заблокировать экран',
            ch.isLocked ? 'is-success' : 'is-danger',
            'btn-phone-lock',
            function () { setChildScreenLock(!state.child.isLocked); }
        );
        createActionButton(actions, 'Дневной лимит телефона', 'is-amber', 'btn-phone-limit', function () {
            openLimitDrawer('phone_daily', '', 'btn-phone-limit');
        });
        createActionButton(
            actions,
            ch.gpsTrackingEnabled ? 'GPS спутники: ВКЛ' : 'GPS спутники: ВЫКЛ',
            ch.gpsTrackingEnabled ? 'is-success is-small' : 'is-small',
            'btn-phone-gps-toggle',
            function () { setChildGpsTracking(!state.child.gpsTrackingEnabled); }
        );
        createActionButton(
            actions,
            ch.networkLocationEnabled ? 'Сеть / Вышки: ВКЛ' : 'Сеть / Вышки: ВЫКЛ',
            ch.networkLocationEnabled ? 'is-success is-small' : 'is-small',
            'btn-phone-netloc-toggle',
            function () { setChildNetworkLocation(!state.child.networkLocationEnabled); }
        );
        createActionButton(
            actions,
            ch.allowMobileData ? 'Сеть: Wi-Fi + 4G' : 'Сеть: Только Wi-Fi',
            ch.allowMobileData ? 'is-primary is-small' : 'is-amber is-small',
            'btn-phone-mobile-toggle',
            function () { setChildAllowMobileData(!state.child.allowMobileData); }
        );
        createActionButton(
            actions,
            ch.studyMode ? 'Учёба: ВКЛ' : 'Учёба: ВЫКЛ',
            ch.studyMode ? 'is-amber is-small' : 'is-small',
            'btn-phone-study',
            function () { setChildStudyMode(!state.child.studyMode); }
        );
        createActionButton(actions, 'Громкая сирена', 'is-amber is-small', 'btn-phone-siren', triggerChildSiren);
        createActionButton(actions, 'Разбудить / Обновить', 'is-primary is-small', 'btn-phone-wake', wakeAndRefreshChild);
        createActionButton(actions, 'Снимок экрана', 'is-small', 'btn-phone-shot', function () {
            switchTab('screen');
            requestChildScreenshot();
        });
        createActionButton(actions, 'Показать на карте', 'is-small', 'btn-phone-map', function () {
            switchTab('map');
        });
        createActionButton(actions, 'Написать ребёнку', 'is-small', 'btn-phone-msg', function () {
            openLampaInput('Сообщение для ' + state.child.name, '', function (val) {
                if (val) sendChildChat(val);
            });
        });
    }

    // --- TAB 2: ALL PHONE APPS (Blocked + Open + Limited, NO 60-app cap!) ---
    function renderAppsTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        var totalAll = state.child.apps.length;
        var countBlocked = 0, countOpen = 0, countLimited = 0;
        var i, app;
        for (i = 0; i < totalAll; i++) {
            app = state.child.apps[i];
            if (app.isBlocked) countBlocked++;
            else countOpen++;
            if (app.dailyLimitMinutes > 0) countLimited++;
        }

        container.innerHTML = '<div class="kg-actions-grid" id="kg-apps-toolbar"></div><div id="kg-apps-list"></div>';
        var tb = document.getElementById('kg-apps-toolbar');
        createActionButton(tb, 'Все (' + totalAll + ')', state.child.appsFilter === 'all' ? 'is-primary is-small' : 'is-small', 'btn-apps-all', function () {
            state.child.appsFilter = 'all';
            renderDashboard('[data-focus-key="btn-apps-all"]');
        });
        createActionButton(tb, 'Заблокированные (' + countBlocked + ')', state.child.appsFilter === 'blocked' ? 'is-danger is-small' : 'is-small', 'btn-apps-blocked', function () {
            state.child.appsFilter = 'blocked';
            renderDashboard('[data-focus-key="btn-apps-blocked"]');
        });
        createActionButton(tb, 'Открытые (' + countOpen + ')', state.child.appsFilter === 'open' ? 'is-success is-small' : 'is-small', 'btn-apps-open', function () {
            state.child.appsFilter = 'open';
            renderDashboard('[data-focus-key="btn-apps-open"]');
        });
        createActionButton(tb, 'С лимитом (' + countLimited + ')', state.child.appsFilter === 'limited' ? 'is-amber is-small' : 'is-small', 'btn-apps-limited', function () {
            state.child.appsFilter = 'limited';
            renderDashboard('[data-focus-key="btn-apps-limited"]');
        });
        createActionButton(tb, state.child.appsSearch ? ('Поиск: ' + state.child.appsSearch) : 'Поиск программы', 'is-small', 'btn-apps-search', function () {
            openLampaInput('Поиск приложения по названию', state.child.appsSearch, function (val) {
                state.child.appsSearch = val;
                renderDashboard('[data-focus-key="btn-apps-search"]');
            });
        });
        if (state.child.appsSearch) {
            createActionButton(tb, 'Сбросить поиск', 'is-small', 'btn-apps-clear-search', function () {
                state.child.appsSearch = '';
                renderDashboard('[data-focus-key="btn-apps-all"]');
            });
        }
        createActionButton(tb, 'Обновить все программы', 'is-small', 'btn-apps-refresh', refreshChildApps);

        var listWrap = document.getElementById('kg-apps-list');
        var q = trimStr(state.child.appsSearch).toLowerCase();
        var filtered = [];
        for (i = 0; i < totalAll; i++) {
            app = state.child.apps[i];
            if (state.child.appsFilter === 'blocked' && !app.isBlocked) continue;
            if (state.child.appsFilter === 'open' && app.isBlocked) continue;
            if (state.child.appsFilter === 'limited' && app.dailyLimitMinutes <= 0) continue;
            if (q && app.appName.toLowerCase().indexOf(q) === -1 && app.packageName.toLowerCase().indexOf(q) === -1) continue;
            filtered.push(app);
        }

        if (filtered.length === 0) {
            listWrap.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Программы не найдены</div><div>Нажмите «Обновить все программы», чтобы загрузить полный список с телефона ребёнка.</div></div>';
            return;
        }

        var listEl = document.createElement('div');
        listEl.className = 'kg-list';
        for (i = 0; i < filtered.length; i++) {
            (function (item) {
                var row = document.createElement('div');
                row.className = 'kg-row kg-focusable';
                var fKey = 'app-' + item.packageName;
                row.setAttribute('data-focus-key', fKey);

                var tempRemMin = (item.tempAllowUntilMs && item.tempAllowUntilMs > nowMs())
                    ? Math.max(1, Math.ceil((item.tempAllowUntilMs - nowMs()) / 60000))
                    : 0;
                var stateCls = tempRemMin > 0
                    ? 'is-open'
                    : (item.isBlocked ? 'is-blocked' : (item.dailyLimitMinutes > 0 ? 'is-limited' : 'is-open'));
                var stateTxt = tempRemMin > 0
                    ? ('РАЗОВО ' + tempRemMin + ' МИН')
                    : (item.isBlocked
                        ? 'ЗАБЛОКИРОВАНО'
                        : (item.dailyLimitMinutes > 0 ? ('ЛИМИТ ' + item.dailyLimitMinutes + ' МИН') : 'ОТКРЫТО'));
                var subParts = [item.packageName];
                if (item.usedMinutesToday > 0) subParts.push('Сегодня: ' + formatMinutesRu(item.usedMinutesToday));
                if (item.dailyLimitMinutes > 0) subParts.push('Лимит: ' + formatMinutesRu(item.dailyLimitMinutes));
                if (tempRemMin > 0) subParts.push('Разово осталось: ~' + tempRemMin + ' мин');

                row.innerHTML = '' +
                    '<div class="kg-row-main">' +
                        '<div class="kg-row-title">' + escapeHtml(item.appName) + '</div>' +
                        '<div class="kg-row-sub">' + escapeHtml(subParts.join(' • ')) + '</div>' +
                    '</div>' +
                    '<div class="kg-row-right">' +
                        '<div class="kg-row-state ' + stateCls + '">' + escapeHtml(stateTxt) + '</div>' +
                    '</div>';
                var act = function () { openLimitDrawer('phone_app', item.packageName, fKey); };
                row.kgAction = act;
                row.onclick = act;
                listEl.appendChild(row);
            })(filtered[i]);
        }
        listWrap.appendChild(listEl);
    }

    // --- TAB 3: CHILD PHONE SCREEN (+ Fullscreen Viewer) ---
    function renderScreenTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        var ch = state.child;
        container.innerHTML = '' +
            '<div class="kg-actions-grid" id="kg-screen-actions"></div>' +
            '<div class="kg-screen-stage kg-focusable" data-focus-key="btn-scr-stage" id="kg-screen-stage"></div>' +
            '<div style="font-size:13px; color:#94A3B8; margin-top:10px; font-variant-numeric:tabular-nums;">' +
                (ch.screenReceivedAtMs > 0
                    ? ('Кадр получен в ' + formatClock(ch.screenReceivedAtMs) + ' • Окно: ' + escapeHtml(ch.screenAppName) + ' • Нажмите OK на кадре или «На весь экран»')
                    : 'Нажмите «Сделать скриншот» или «Живой просмотр», чтобы увидеть экран телефона ребёнка.') +
            '</div>';

        var actions = document.getElementById('kg-screen-actions');
        createActionButton(actions, 'Сделать скриншот', 'is-primary', 'btn-scr-shot', requestChildScreenshot);
        createActionButton(
            actions,
            ch.liveStreamActive ? 'Остановить живой просмотр' : 'Включить живой просмотр',
            ch.liveStreamActive ? 'is-danger' : 'is-success',
            'btn-scr-live',
            function () { setChildLiveStream(!state.child.liveStreamActive); }
        );
        createActionButton(actions, 'На весь экран', 'is-primary', 'btn-scr-fs', function () {
            openFullscreenViewer('child_screen');
        });
        createActionButton(
            actions,
            ch.isLocked ? 'Разблокировать телефон' : 'Заблокировать телефон',
            ch.isLocked ? 'is-success' : 'is-danger',
            'btn-scr-lock',
            function () { setChildScreenLock(!state.child.isLocked); }
        );

        var stage = document.getElementById('kg-screen-stage');
        if (ch.screenBase64) {
            var src = ch.screenBase64.indexOf('data:image') === 0 ? ch.screenBase64 : ('data:image/jpeg;base64,' + ch.screenBase64);
            stage.innerHTML = '<img class="kg-screen-img" src="' + src + '" alt="Экран телефона ребёнка" />';
            var openFs = function () { openFullscreenViewer('child_screen'); };
            stage.kgAction = openFs;
            stage.onclick = openFs;
        } else {
            stage.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Нет активного кадра</div><div>Нажмите «Сделать скриншот», чтобы получить изображение экрана телефона.</div></div>';
            stage.kgAction = requestChildScreenshot;
            stage.onclick = requestChildScreenshot;
        }
    }

    // --- TAB 4: INTERACTIVE MAP (Scheme/Satellite + Address + History) ---
    function renderTileMapInto(targetEl, widthPx, heightPx) {
        var ch = state.child;
        var hasPos = isValidGpsCoord(state.map.centerLat, state.map.centerLng) || isValidGpsCoord(ch.lat, ch.lng);
        if (!hasPos) {
            targetEl.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Координаты GPS ещё не получены</div><div>Нажмите «Обновить GPS», чтобы запросить текущее местоположение с телефона ребёнка.</div></div>';
            return;
        }
        var cLat = isValidGpsCoord(state.map.centerLat, state.map.centerLng) ? state.map.centerLat : ch.lat;
        var cLng = isValidGpsCoord(state.map.centerLat, state.map.centerLng) ? state.map.centerLng : ch.lng;
        var z = Math.max(3, Math.min(18, state.map.zoom || 15));
        var w = widthPx || 820;
        var h = heightPx || 520;
        var centerPx = MapMath.latLngToWorldPx(cLat, cLng, z);
        var topLeftX = centerPx.x - w / 2;
        var topLeftY = centerPx.y - h / 2;

        var startTileX = Math.floor(topLeftX / 256);
        var endTileX = Math.floor((topLeftX + w) / 256);
        var startTileY = Math.floor(topLeftY / 256);
        var endTileY = Math.floor((topLeftY + h) / 256);

        var html = '<div class="kg-map-canvas">';
        var tx, ty, tileUrl, fb1, fb2, leftPos, topPos;
        for (ty = startTileY; ty <= endTileY; ty++) {
            for (tx = startTileX; tx <= endTileX; tx++) {
                tileUrl = MapMath.getTileUrl(state.map.layer, z, tx, ty, 0);
                if (!tileUrl) continue;
                fb1 = MapMath.getTileUrl(state.map.layer, z, tx, ty, 1);
                fb2 = MapMath.getTileUrl(state.map.layer, z, tx, ty, 2);
                leftPos = Math.round(tx * 256 - topLeftX);
                topPos = Math.round(ty * 256 - topLeftY);
                html += '<img class="kg-map-tile" referrerpolicy="no-referrer" style="left:' + leftPos + 'px;top:' + topPos + 'px;" src="' + tileUrl + '" data-fb1="' + fb1 + '" data-fb2="' + fb2 + '" alt="" />';
            }
        }

        // SVG overlay: route history polyline + historical pins + live Child pin
        var svg = '<svg class="kg-map-svg" viewBox="0 0 ' + w + ' ' + h + '">';
        var hist = ch.locationHistory || [];
        var polyPoints = [];
        var i, pt, pxy, px, py;
        for (i = hist.length - 1; i >= 0; i--) {
            pt = hist[i];
            if (!isValidGpsCoord(pt.lat, pt.lng)) continue;
            pxy = MapMath.latLngToWorldPx(pt.lat, pt.lng, z);
            px = Math.round(pxy.x - topLeftX);
            py = Math.round(pxy.y - topLeftY);
            polyPoints.push(px + ',' + py);
        }
        if (polyPoints.length >= 2) {
            svg += '<polyline points="' + polyPoints.join(' ') + '" fill="none" stroke="#38BDF8" stroke-width="4" stroke-opacity="0.88" stroke-linecap="round" stroke-linejoin="round" />';
        }
        for (i = 0; i < hist.length; i++) {
            pt = hist[i];
            if (!isValidGpsCoord(pt.lat, pt.lng)) continue;
            pxy = MapMath.latLngToWorldPx(pt.lat, pt.lng, z);
            px = Math.round(pxy.x - topLeftX);
            py = Math.round(pxy.y - topLeftY);
            if (px < -20 || px > w + 20 || py < -20 || py > h + 20) continue;
            svg += '<circle cx="' + px + '" cy="' + py + '" r="5" fill="#38BDF8" stroke="#0F172A" stroke-width="2" />';
        }
        if (state.map.selectedIdx >= 0 && isValidGpsCoord(state.map.selectedLat, state.map.selectedLng)) {
            var selPx = MapMath.latLngToWorldPx(state.map.selectedLat, state.map.selectedLng, z);
            var sx = Math.round(selPx.x - topLeftX);
            var sy = Math.round(selPx.y - topLeftY);
            if (sx >= -30 && sx <= w + 30 && sy >= -30 && sy <= h + 30) {
                svg += '<circle cx="' + sx + '" cy="' + sy + '" r="15" fill="rgba(245,158,11,0.28)" />';
                svg += '<circle cx="' + sx + '" cy="' + sy + '" r="9" fill="#F59E0B" stroke="#FFFFFF" stroke-width="2.5" />';
            }
        }
        if (isValidGpsCoord(ch.lat, ch.lng)) {
            var livePx = MapMath.latLngToWorldPx(ch.lat, ch.lng, z);
            var lx = Math.round(livePx.x - topLeftX);
            var ly = Math.round(livePx.y - topLeftY);
            svg += '<circle cx="' + lx + '" cy="' + ly + '" r="18" fill="rgba(220,38,38,0.28)" />';
            svg += '<circle cx="' + lx + '" cy="' + ly + '" r="9" fill="#DC2626" stroke="#FFFFFF" stroke-width="3" />';
        }
        svg += '</svg>';
        html += svg;
        html += '<div class="kg-map-overlay-tag">' + (state.map.layer === 'satellite' ? 'Спутник' : 'Схема') + ' • Масштаб ' + z + ' • ' + cLat.toFixed(5) + ', ' + cLng.toFixed(5) + '</div>';
        html += '</div>';
        targetEl.innerHTML = html;
        var tileImgs = targetEl.querySelectorAll ? targetEl.querySelectorAll('.kg-map-tile') : [];
        var tIdx;
        for (tIdx = 0; tIdx < tileImgs.length; tIdx++) {
            tileImgs[tIdx].onerror = function () {
                var f1 = this.getAttribute('data-fb1') || '';
                var f2 = this.getAttribute('data-fb2') || '';
                if (f1) {
                    this.setAttribute('data-fb1', '');
                    this.src = f1;
                } else if (f2) {
                    this.setAttribute('data-fb2', '');
                    this.src = f2;
                } else {
                    this.onerror = null;
                    this.style.display = 'none';
                }
            };
        }
    }

    function renderMapTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        var ch = state.child;
        var clusteredStays = clusterLocationHistoryToStays(ch.locationHistory, 50);
        var srcBadge = ch.lastLocationSource === 'GPS' ? 'Спутники GPS' : (ch.lastLocationSource ? 'Сеть / Вышки' : '');
        container.innerHTML = '' +
            '<div class="kg-actions-grid" id="kg-map-toolbar"></div>' +
            '<div class="kg-map-split">' +
                '<div class="kg-map-col" id="kg-map-box"></div>' +
                '<div class="kg-map-side">' +
                    '<div class="kg-map-card">' +
                        '<div class="kg-metric-label">Текущее местоположение' + (srcBadge ? (' • ' + escapeHtml(srcBadge)) : '') + '</div>' +
                        '<div style="font-size:16px; font-weight:700; color:#F8FAFC; line-height:1.35; margin-bottom:6px;">' + escapeHtml(ch.address || (isValidGpsCoord(ch.lat, ch.lng) ? (ch.lat.toFixed(5) + ', ' + ch.lng.toFixed(5)) : 'Ожидание координат…')) + '</div>' +
                        '<div style="font-size:13px; color:#94A3B8; font-variant-numeric:tabular-nums;">Обновлено: ' + escapeHtml(formatAgo(ch.locationUpdatedAtMs)) + ' • Стоянок/мест: ' + clusteredStays.length + '</div>' +
                        (ch.gpsDiagLabel ? '<div style="font-size:12px; color:#38BDF8; margin-top:4px;">' + escapeHtml(ch.gpsDiagLabel) + '</div>' : '') +
                    '</div>' +
                    '<div class="kg-map-hist" id="kg-map-hist"></div>' +
                '</div>' +
            '</div>';

        var tb = document.getElementById('kg-map-toolbar');
        createActionButton(tb, state.map.layer === 'satellite' ? 'Слой: Спутник → Схема' : 'Слой: Схема → Спутник', 'is-primary is-small', 'btn-map-layer', function () {
            state.map.layer = state.map.layer === 'satellite' ? 'scheme' : 'satellite';
            renderDashboard('[data-focus-key="btn-map-layer"]');
        });
        createActionButton(tb, 'Приблизить (+)', 'is-small', 'btn-map-zin', function () {
            state.map.zoom = Math.min(18, (state.map.zoom || 15) + 1);
            renderDashboard('[data-focus-key="btn-map-zin"]');
        });
        createActionButton(tb, 'Отдалить (−)', 'is-small', 'btn-map-zout', function () {
            state.map.zoom = Math.max(3, (state.map.zoom || 15) - 1);
            renderDashboard('[data-focus-key="btn-map-zout"]');
        });
        createActionButton(tb, 'Центр на ребёнке', 'is-small', 'btn-map-center', function () {
            if (isValidGpsCoord(state.child.lat, state.child.lng)) {
                state.map.centerLat = state.child.lat;
                state.map.centerLng = state.child.lng;
                state.map.selectedIdx = -1;
                state.map.selectedLat = null;
                state.map.selectedLng = null;
                renderDashboard('[data-focus-key="btn-map-center"]');
            }
        });
        createActionButton(tb, ch.gpsTrackingEnabled ? 'GPS: ВКЛ' : 'GPS: ВЫКЛ', ch.gpsTrackingEnabled ? 'is-success is-small' : 'is-small', 'btn-map-gps-toggle', function () {
            setChildGpsTracking(!state.child.gpsTrackingEnabled);
        });
        createActionButton(tb, ch.networkLocationEnabled ? 'Сеть: ВКЛ' : 'Сеть: ВЫКЛ', ch.networkLocationEnabled ? 'is-success is-small' : 'is-small', 'btn-map-net-toggle', function () {
            setChildNetworkLocation(!state.child.networkLocationEnabled);
        });
        createActionButton(tb, 'Обновить точку', 'is-success is-small', 'btn-map-gps', requestChildGpsNow);
        createActionButton(tb, 'На весь экран', 'is-primary is-small', 'btn-map-fs', function () {
            openFullscreenViewer('map');
        });

        var mapBox = document.getElementById('kg-map-box');
        var boxW = (mapBox && mapBox.clientWidth > 200) ? mapBox.clientWidth : 820;
        var boxH = (mapBox && mapBox.clientHeight > 200) ? mapBox.clientHeight : 500;
        renderTileMapInto(mapBox, boxW, boxH);

        var histWrap = document.getElementById('kg-map-hist');
        if (clusteredStays.length === 0) {
            histWrap.innerHTML = '<div class="kg-list"><div class="kg-empty" style="padding:20px 14px; font-size:14px;">История маршрута появится после получения координат. Стоянки на одном месте автоматически объединяются в одну запись.</div></div>';
            return;
        }
        var list = document.createElement('div');
        list.className = 'kg-list';
        var i, now = nowMs();
        for (i = 0; i < clusteredStays.length; i++) {
            (function (entry, idx) {
                var row = document.createElement('div');
                row.className = 'kg-row kg-focusable';
                var fKey = 'maphist-' + idx;
                row.setAttribute('data-focus-key', fKey);
                var isLatest = idx === 0;
                var isStay = entry.kind === 'STAY';
                var startHm = formatHmClock(entry.startTs);
                var endHm = formatHmClock(entry.endTs);
                var durMs = (isLatest && isStay) ? Math.max(0, now - entry.startTs) : entry.durationMs;
                var timeLabel = (isStay && isLatest)
                    ? ('с ' + startHm + ' • Стоянка ' + formatStayDurationRu(durMs))
                    : (isStay
                        ? ((startHm !== endHm ? (startHm + '–' + endHm) : startHm) + ' • Стоянка ' + formatStayDurationRu(durMs))
                        : (startHm + ' • В пути' + (entry.maxSpeedKmh >= 1 ? (' ' + entry.maxSpeedKmh.toFixed(1) + ' км/ч') : '')));
                row.innerHTML = '' +
                    '<div class="kg-row-main">' +
                        '<div class="kg-row-title">' + escapeHtml(entry.address) + '</div>' +
                        '<div class="kg-row-sub">' + escapeHtml(timeLabel + ' • ' + entry.lat.toFixed(4) + ', ' + entry.lng.toFixed(4)) + '</div>' +
                    '</div>' +
                    (state.map.selectedIdx === idx
                        ? '<div class="kg-row-state is-limited">ВЫБРАНО</div>'
                        : '<div class="kg-row-state ' + (isStay ? 'is-open' : 'is-limited') + '">' + (isStay ? 'СТОЯНКА' : 'ДВИЖЕНИЕ') + '</div>');
                var act = function () {
                    state.map.centerLat = entry.lat;
                    state.map.centerLng = entry.lng;
                    state.map.selectedIdx = idx;
                    state.map.selectedLat = entry.lat;
                    state.map.selectedLng = entry.lng;
                    renderDashboard('[data-focus-key="' + fKey + '"]');
                };
                row.kgAction = act;
                row.onclick = act;
                list.appendChild(row);
            })(clusteredStays[i], i);
        }
        histWrap.appendChild(list);
    }

    // --- TAB 5: WINDOWS PC (ALL Entries + Limits + Fullscreen PC Screen) ---
    function renderPcTab(container) {
        var pc = state.pc;
        var totalPc = pc.entries.length;
        var pcBlocked = 0, pcOpenOrLim = 0;
        var i, ent;
        for (i = 0; i < totalPc; i++) {
            ent = pc.entries[i];
            if (ent.enabled && ent.blocked) pcBlocked++;
            else pcOpenOrLim++;
        }

        container.innerHTML = '' +
            '<div class="kg-metrics-row">' +
                '<div class="kg-metric"><div class="kg-metric-label">Windows ПК (' + escapeHtml(getConfiguredPcRoom()) + ')</div><div class="kg-metric-val ' + (pc.online ? 'is-green' : 'is-amber') + '">' + (pc.online ? escapeHtml(pc.pcName) : 'Оффлайн') + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Полная блокировка ПК</div><div class="kg-metric-val ' + (pc.fullLocked ? 'is-red' : 'is-green') + '">' + (pc.fullLocked ? 'ЗАБЛОКИРОВАН' : 'РАЗРЕШЁН') + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Лимит ПК</div><div class="kg-metric-val ' + (pc.fullLock.daily > 0 || pc.fullLock.from ? 'is-amber' : '') + '">' + escapeHtml(pc.fullLock.daily > 0 ? (pc.fullLock.daily + ' мин/день') : (pc.fullLock.from && pc.fullLock.to ? (pc.fullLock.from + '–' + pc.fullLock.to) : 'Без лимита')) + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Активное окно</div><div class="kg-metric-val">' + escapeHtml((pc.activeUser ? pc.activeUser + ': ' : '') + (pc.activeWindow || '—')) + '</div></div>' +
            '</div>' +
            (pc.authError ? '<div style="margin-bottom:14px; padding:10px 14px; border-radius:8px; background:rgba(220,38,38,0.16); border:1px solid rgba(220,38,38,0.45); color:#FCA5A5; font-size:14px;">Ошибка пароля панели ПК: ' + escapeHtml(pc.authError) + ' — проверьте пароль во вкладке Настройки.</div>' : '') +
            '<div class="kg-actions-grid" id="kg-pc-actions"></div>' +
            '<div id="kg-pc-screen-wrap"></div>' +
            '<div class="kg-actions-grid" id="kg-pc-filters"></div>' +
            '<div id="kg-pc-content"></div>';

        var actions = document.getElementById('kg-pc-actions');
        createActionButton(
            actions,
            pc.fullLocked ? 'Разблокировать ПК' : 'Полная блокировка ПК',
            pc.fullLocked ? 'is-success' : 'is-danger',
            'btn-pc-lock',
            togglePcFullLock
        );
        createActionButton(actions, 'Лимит и расписание ПК', 'is-amber', 'btn-pc-full-limit', function () {
            openLimitDrawer('pc_full', '', 'btn-pc-full-limit');
        });
        var pcPreset = getPcScreenPreset();
        createActionButton(actions, 'Снимок ПК (' + pcPreset.shortLabel + ')', 'is-primary', 'btn-pc-screen', requestPcScreen);
        createActionButton(
            actions,
            pc.liveStreamActive ? 'Остановить поток ПК' : 'Живой экран ПК',
            pc.liveStreamActive ? 'is-danger' : 'is-success',
            'btn-pc-live',
            function () {
                var next = !state.pc.liveStreamActive;
                state.pc.manualStreamLock = next;
                setPcLiveStream(next);
            }
        );
        createActionButton(actions, 'Качество: ' + pcPreset.label, 'is-small', 'btn-pc-quality', function () {
            cyclePcScreenPreset('btn-pc-quality');
        });
        if (pc.screenBase64) {
            createActionButton(actions, 'Экран ПК на весь экран', 'is-primary', 'btn-pc-screen-fs', function () {
                openFullscreenViewer('pc_screen');
            });
        }
        createActionButton(actions, 'Обновить ПК', '', 'btn-pc-sync', requestPcSync);
        createActionButton(actions, 'Сообщение на ПК', '', 'btn-pc-chat', function () {
            openLampaInput('Сообщение на экран Windows ПК', '', function (val) {
                if (val) sendPcChat(val);
            });
        });

        var scrWrap = document.getElementById('kg-pc-screen-wrap');
        if (pc.screenBase64) {
            var mime = pc.screenMime || 'image/jpeg';
            var src = pc.screenBase64.indexOf('data:image') === 0 ? pc.screenBase64 : ('data:' + mime + ';base64,' + pc.screenBase64);
            var scrBox = document.createElement('div');
            scrBox.className = 'kg-screen-stage kg-focusable';
            scrBox.setAttribute('data-focus-key', 'btn-pc-stage');
            scrBox.style.height = '38vh';
            scrBox.style.minHeight = '260px';
            scrBox.style.marginBottom = '16px';
            scrBox.innerHTML = '<img class="kg-screen-img" src="' + src + '" alt="Экран ПК" />' +
                '<div class="kg-map-overlay-tag">' + escapeHtml(pcPreset.label + (pc.screenByteKb ? (' • ' + pc.screenByteKb + ' КБ') : '') + ' • OK — на весь экран') + '</div>';
            var openPcFs = function () { openFullscreenViewer('pc_screen'); };
            scrBox.kgAction = openPcFs;
            scrBox.onclick = openPcFs;
            scrWrap.appendChild(scrBox);
        }

        var filtBox = document.getElementById('kg-pc-filters');
        createActionButton(filtBox, 'Все программы/сайты (' + totalPc + ')', pc.entriesFilter === 'all' ? 'is-primary is-small' : 'is-small', 'btn-pc-f-all', function () {
            state.pc.entriesFilter = 'all';
            renderDashboard('[data-focus-key="btn-pc-f-all"]');
        });
        createActionButton(filtBox, 'Заблокированные (' + pcBlocked + ')', pc.entriesFilter === 'blocked' ? 'is-danger is-small' : 'is-small', 'btn-pc-f-blocked', function () {
            state.pc.entriesFilter = 'blocked';
            renderDashboard('[data-focus-key="btn-pc-f-blocked"]');
        });
        createActionButton(filtBox, 'Открытые / С лимитом (' + pcOpenOrLim + ')', pc.entriesFilter === 'open' ? 'is-success is-small' : 'is-small', 'btn-pc-f-open', function () {
            state.pc.entriesFilter = 'open';
            renderDashboard('[data-focus-key="btn-pc-f-open"]');
        });

        var content = document.getElementById('kg-pc-content');
        var shown = [];
        for (i = 0; i < totalPc; i++) {
            ent = pc.entries[i];
            var isBlk = ent.enabled && ent.blocked;
            if (pc.entriesFilter === 'blocked' && !isBlk) continue;
            if (pc.entriesFilter === 'open' && isBlk) continue;
            shown.push(ent);
        }

        if (shown.length === 0) {
            content.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Правила ПК пока не получены</div><div>Убедитесь, что ПК включён и во вкладке Настройки указан код комнаты (' + escapeHtml(getConfiguredPcRoom()) + ').</div></div>';
            return;
        }

        var listEl = document.createElement('div');
        listEl.className = 'kg-list';
        for (i = 0; i < shown.length; i++) {
            (function (item) {
                var row = document.createElement('div');
                row.className = 'kg-row kg-focusable';
                var fKey = 'pcrule-' + item.name;
                row.setAttribute('data-focus-key', fKey);

                var lim = item.limit || {};
                var hasLim = (lim.daily > 0) || (lim.total > 0) || (lim.from && lim.to);
                var stCls = !item.enabled ? 'is-open' : (item.blocked ? 'is-blocked' : 'is-limited');
                var stTxt = !item.enabled
                    ? 'ОТКРЫТО'
                    : (item.blocked ? 'ЗАБЛОКИРОВАНО' : (lim.from && lim.to ? ('ОКНО ' + lim.from + '–' + lim.to) : (lim.daily > 0 ? ('ЛИМИТ ' + lim.daily + ' МИН') : 'АКТИВНО')));

                var subs = [];
                if (item.todaySec > 0) subs.push('Сегодня: ' + formatMinutesRu(Math.floor(item.todaySec / 60)));
                if (lim.daily > 0) subs.push('Лимит: ' + lim.daily + ' мин/день');
                if (lim.from && lim.to) subs.push('Окно: ' + lim.from + '–' + lim.to);
                if (item.text) subs.push(item.text);
                if (subs.length === 0) subs.push(hasLim ? 'Настроен лимит' : (item.enabled ? 'Постоянная блокировка' : 'Доступ открыт полностью'));

                row.innerHTML = '' +
                    '<div class="kg-row-main">' +
                        '<div class="kg-row-title">' + escapeHtml(item.name) + '</div>' +
                        '<div class="kg-row-sub">' + escapeHtml(subs.join(' • ')) + '</div>' +
                    '</div>' +
                    '<div class="kg-row-right">' +
                        '<div class="kg-row-state ' + stCls + '">' + escapeHtml(stTxt) + '</div>' +
                    '</div>';
                var act = function () { openLimitDrawer('pc_entry', item.name, fKey); };
                row.kgAction = act;
                row.onclick = act;
                listEl.appendChild(row);
            })(shown[i]);
        }
        content.appendChild(listEl);
    }

    // --- TAB 6: CHAT & ALERTS ---
    function renderChatTab(container) {
        container.innerHTML = '' +
            '<div class="kg-actions-grid" id="kg-chat-custom"></div>' +
            '<div style="font-size:13px; text-transform:uppercase; letter-spacing:0.06em; color:#94A3B8; margin-bottom:10px;">Быстрые фразы с пульта (на телефон ребёнка)</div>' +
            '<div class="kg-actions-grid" id="kg-chat-quick"></div>' +
            '<div style="font-size:13px; text-transform:uppercase; letter-spacing:0.06em; color:#94A3B8; margin:14px 0 10px 0;">Лента сообщений и тревог</div>' +
            '<div id="kg-events-wrap"></div>';

        var customBox = document.getElementById('kg-chat-custom');
        createActionButton(customBox, 'Написать на телефон ребёнка', 'is-primary', 'btn-chat-phone', function () {
            openLampaInput('Сообщение для ' + state.child.name, '', function (val) {
                if (val) sendChildChat(val);
            });
        });
        createActionButton(customBox, 'Написать на Windows ПК', '', 'btn-chat-pc', function () {
            openLampaInput('Сообщение на Windows ПК', '', function (val) {
                if (val) sendPcChat(val);
            });
        });
        createActionButton(customBox, 'Громкая сирена', 'is-amber', 'btn-chat-siren', triggerChildSiren);

        var quickBox = document.getElementById('kg-chat-quick');
        var qi;
        for (qi = 0; qi < QUICK_PHRASES.length; qi++) {
            (function (phrase, idx) {
                createActionButton(quickBox, phrase, 'is-small', 'btn-phrase-' + idx, function () {
                    sendChildChat(phrase);
                });
            })(QUICK_PHRASES[qi], qi);
        }

        var wrap = document.getElementById('kg-events-wrap');
        if (state.events.length === 0) {
            wrap.innerHTML = '<div class="kg-empty">Сообщений и тревог пока нет. Новые SOS-сигналы и сообщения от ребёнка будут появляться здесь и поверх экрана Lampa.</div>';
            return;
        }

        var list = document.createElement('div');
        list.className = 'kg-list';
        var ei, ev;
        for (ei = 0; ei < state.events.length; ei++) {
            ev = state.events[ei];
            var item = document.createElement('div');
            item.className = 'kg-event-item';
            var isSos = ev.kind === 'sos' || ev.kind === 'alert';
            item.innerHTML = '' +
                '<div class="kg-event-head' + (isSos ? ' is-sos' : '') + '">' +
                    '<span>' + escapeHtml(ev.title) + '</span>' +
                    '<span>' + escapeHtml(formatClock(ev.ts)) + '</span>' +
                '</div>' +
                '<div class="kg-event-text">' + escapeHtml(ev.text) + '</div>';
            list.appendChild(item);
        }
        wrap.appendChild(list);
    }

    // --- TAB 7: BUILT-IN PROTECTED SETTINGS TAB (Masked Passwords & PIN, Never Exits Panel!) ---
    function renderSettingsTab(container) {
        var childCode = formatPairingCode(getConfiguredChildCode()) || 'Не задан';
        var pcRoom = getConfiguredPcRoom();
        var pcPwdMasked = maskSecret(getConfiguredPcPassword(), 'Не задан');
        var tvPinMasked = maskSecret(getConfiguredTvPin(), 'Отключён');
        var notyOn = isNotyEnabled();

        container.innerHTML = '<div class="kg-list" id="kg-settings-list"></div>';
        var list = document.getElementById('kg-settings-list');

        function addSettingRow(focusKey, title, desc, badgeText, badgeCls, onSelect) {
            var row = document.createElement('div');
            row.className = 'kg-row kg-focusable';
            row.setAttribute('data-focus-key', focusKey);
            row.innerHTML = '' +
                '<div class="kg-row-main">' +
                    '<div class="kg-row-title">' + escapeHtml(title) + '</div>' +
                    '<div class="kg-row-sub">' + escapeHtml(desc) + '</div>' +
                '</div>' +
                '<div class="kg-row-right"><div class="kg-row-state ' + (badgeCls || 'is-open') + '">' + escapeHtml(badgeText) + '</div></div>';
            row.kgAction = onSelect;
            row.onclick = onSelect;
            list.appendChild(row);
        }

        addSettingRow(
            'set-child-code',
            'Код привязки телефона ребёнка',
            '6 цифр из KidsGuard на телефоне ребёнка (например, 122-394)',
            childCode,
            normalizeCode(getConfiguredChildCode()) ? 'is-open' : 'is-limited',
            function () {
                openLampaInput('Код привязки телефона ребёнка', getConfiguredChildCode(), function (val) {
                    setStorage(STORAGE_KEYS.CHILD_CODE, formatPairingCode(val));
                    resubscribeAll();
                    renderDashboard('[data-focus-key="set-child-code"]');
                });
            }
        );

        addSettingRow(
            'set-pc-room',
            'Код комнаты Windows ПК',
            'Код подключения из KidsGuard Hosts Blocker (по умолчанию 101-701)',
            pcRoom,
            'is-open',
            function () {
                openLampaInput('Код комнаты Windows ПК', getConfiguredPcRoom(), function (val) {
                    setStorage(STORAGE_KEYS.PC_ROOM, trimStr(val) || '101-701');
                    resubscribeAll();
                    renderDashboard('[data-focus-key="set-pc-room"]');
                });
            }
        );

        addSettingRow(
            'set-pc-pass',
            'Пароль панели Windows ПК (скрыт)',
            'Используется для блокировки и лимитов на ПК — вводится и хранится скрыто',
            pcPwdMasked,
            getConfiguredPcPassword() ? 'is-open' : 'is-limited',
            function () {
                openLampaInput('Введите пароль панели Windows ПК', '', function (val) {
                    setStorage(STORAGE_KEYS.PC_PASSWORD, trimStr(val));
                    state.pc.authError = '';
                    showLampaToast(val ? 'Пароль панели ПК обновлён (скрыт)' : 'Пароль панели ПК очищен');
                    renderDashboard('[data-focus-key="set-pc-pass"]');
                }, { password: true });
            }
        );

        addSettingRow(
            'set-tv-pin',
            'PIN-код входа в KidsGuard на ТВ (скрыт)',
            'Запрашивается 1 раз после запуска Lampa; введите пустое значение, чтобы отключить',
            tvPinMasked,
            getConfiguredTvPin() ? 'is-open' : 'is-limited',
            function () {
                openLampaInput('Новый PIN-код (пусто — отключить)', '', function (val) {
                    var clean = trimStr(val);
                    setStorage(STORAGE_KEYS.TV_PIN, clean);
                    if (clean) pinUnlockedThisSession = true;
                    showLampaToast(clean ? 'PIN-код обновлён (скрыт)' : 'PIN-защита отключена');
                    renderDashboard('[data-focus-key="set-tv-pin"]');
                }, { password: true });
            }
        );

        addSettingRow(
            'set-child-master-pin',
            'Мастер-PIN телефона ребёнка (офлайн-разблокировка)',
            'Сохраняется локально на телефоне ребёнка и работает для разблокировки программ и экрана даже без интернета',
            'ИЗМЕНИТЬ PIN',
            'is-limited',
            function () {
                openLampaInput('Новый мастер-PIN ребёнка (4–8 цифр)', '', function (val) {
                    if (val) setChildMasterPin(val);
                    renderDashboard('[data-focus-key="set-child-master-pin"]');
                }, { password: true });
            }
        );

        addSettingRow(
            'set-firebase-sync',
            'Облачный канал Firebase Firestore',
            state.firebase.connected
                ? ('Подключено • Последняя синхронизация: ' + formatAgo(state.firebase.lastSyncMs))
                : ('Не подключено' + (state.firebase.lastError ? (' (' + state.firebase.lastError + ')') : '')),
            state.firebase.connected ? 'ОНЛАЙН • СИНХР.' : 'ПРОВЕРИТЬ',
            state.firebase.connected ? 'is-open' : 'is-limited',
            function () {
                fsTestConnection(function (ok) {
                    if (ok) {
                        fsSyncNow(true);
                        showLampaToast('Firebase Firestore подключён — данные обновлены');
                    } else {
                        showLampaToast('Ошибка подключения к Firebase: ' + (state.firebase.lastError || 'нет сети'));
                    }
                    renderDashboard('[data-focus-key="set-firebase-sync"]');
                });
            }
        );

        addSettingRow(
            'set-noty',
            'Всплывающие уведомления SOS и чата',
            'Показывать тревоги и сообщения ребёнка поверх фильмов в Lampa',
            notyOn ? 'ВКЛЮЧЕНЫ' : 'ОТКЛЮЧЕНЫ',
            notyOn ? 'is-open' : 'is-blocked',
            function () {
                setStorage(STORAGE_KEYS.NOTY_ENABLED, !notyOn);
                renderDashboard('[data-focus-key="set-noty"]');
            }
        );

        if (getConfiguredTvPin()) {
            addSettingRow(
                'set-lock-session',
                'Заблокировать панель сейчас (сбросить PIN-сессию)',
                'Сразу закрыть KidsGuard и потребовать ввод PIN при следующем открытии',
                'ЗАБЛОКИРОВАТЬ',
                'is-blocked',
                lockPinSessionNow
            );
        }

        var curSha = getLoadedCommitSha();
        var shaLabel = curSha ? (' • #' + curSha.slice(0, 7)) : '';
        var updBadge = state.updater.checking
            ? 'ПРОВЕРКА…'
            : (state.updater.hasUpdate ? 'ОБНОВИТЬ (ПЕРЕЗАПУСК)' : 'ПРОВЕРИТЬ');
        var updClass = state.updater.checking
            ? 'is-limited'
            : (state.updater.hasUpdate ? 'is-open' : 'is-limited');

        addSettingRow(
            'set-plugin-update',
            'Обновление плагина KidsGuard (v' + PLUGIN_VERSION + shaLabel + ')',
            state.updater.statusText,
            updBadge,
            updClass,
            function () {
                if (state.updater.hasUpdate) {
                    applyPluginUpdate();
                } else {
                    checkPluginUpdate(function () {
                        renderDashboard('[data-focus-key="set-plugin-update"]');
                    });
                }
            }
        );
    }

    // =========================================================================
    // 10. SUB-LAYERS: LIMIT EDITOR DRAWER & FULLSCREEN VIEWER
    // =========================================================================

    function renderLimitDrawerLayer(panelRoot) {
        if (!limitDrawer) return;
        var bg = document.createElement('div');
        bg.className = 'kg-drawer-bg';
        var box = document.createElement('div');
        box.className = 'kg-drawer';
        bg.appendChild(box);
        panelRoot.appendChild(bg);

        var closeDrawer = function () {
            var retKey = limitDrawer ? limitDrawer.returnFocusKey : '';
            limitDrawer = null;
            renderDashboard(retKey ? ('[data-focus-key="' + retKey + '"]') : null);
        };

        if (limitDrawer.target === 'phone_app') {
            var app = null, i;
            for (i = 0; i < state.child.apps.length; i++) {
                if (state.child.apps[i].packageName === limitDrawer.key) {
                    app = state.child.apps[i];
                    break;
                }
            }
            if (!app) { closeDrawer(); return; }
            var activeTempRem = (app.tempAllowUntilMs && app.tempAllowUntilMs > nowMs())
                ? Math.max(1, Math.ceil((app.tempAllowUntilMs - nowMs()) / 60000))
                : 0;
            box.innerHTML = '' +
                '<div class="kg-drawer-title">' + escapeHtml(app.appName) + '</div>' +
                '<div class="kg-drawer-sub">' + escapeHtml(app.packageName) + ' • Сегодня: ' + escapeHtml(formatMinutesRu(app.usedMinutesToday)) + ' • Дневной лимит: ' + (app.dailyLimitMinutes > 0 ? escapeHtml(formatMinutesRu(app.dailyLimitMinutes)) : 'Без лимита') + (activeTempRem > 0 ? (' • Разово: ~' + activeTempRem + ' мин') : '') + '</div>' +
                '<div class="kg-drawer-sec">Доступ к программе</div>' +
                '<div class="kg-actions-grid" id="kg-dr-access"></div>' +
                '<div class="kg-drawer-sec">Разовое разрешение (1 раз, затем автоматически обнулится)</div>' +
                '<div class="kg-actions-grid" id="kg-dr-temp"></div>' +
                '<div class="kg-drawer-sec">Дневной лимит времени (повторяется каждый день)</div>' +
                '<div class="kg-actions-grid" id="kg-dr-limits"></div>';

            var acc = document.getElementById('kg-dr-access');
            createActionButton(
                acc,
                app.isBlocked ? 'Разблокировать программу' : 'Заблокировать программу',
                app.isBlocked ? 'is-success' : 'is-danger',
                'dr-app-block',
                function () {
                    setChildAppBlock(app.packageName, !app.isBlocked);
                    closeDrawer();
                }
            );
            createActionButton(acc, 'Назад', 'is-small', 'dr-close', closeDrawer);

            var tmpBox = document.getElementById('kg-dr-temp');
            var tempPresets = [
                { label: '+5 мин разово', min: 5 },
                { label: '+10 мин разово', min: 10 },
                { label: '+15 мин разово', min: 15 },
                { label: '+30 мин разово', min: 30 }
            ];
            for (i = 0; i < tempPresets.length; i++) {
                (function (p) {
                    createActionButton(tmpBox, p.label, 'is-success is-small', 'dr-tmp-' + p.min, function () {
                        grantChildAppTempAllow(app.packageName, p.min);
                        closeDrawer();
                    });
                })(tempPresets[i]);
            }
            createActionButton(tmpBox, 'Своё разовое (мин)…', 'is-amber is-small', 'dr-tmp-custom', function () {
                openLampaInput('Разовое разрешение для ' + app.appName + ' (минут, 1 раз и обнулится)', '10', function (val) {
                    var n = parseInt(val, 10);
                    if (!isNaN(n) && n > 0) {
                        grantChildAppTempAllow(app.packageName, n);
                    }
                    closeDrawer();
                });
            });
            if (activeTempRem > 0) {
                createActionButton(tmpBox, 'Отменить разовое', 'is-danger is-small', 'dr-tmp-cancel', function () {
                    grantChildAppTempAllow(app.packageName, 0);
                    closeDrawer();
                });
            }

            var lims = document.getElementById('kg-dr-limits');
            var presets = [
                { label: 'Без лимита', min: 0 },
                { label: '15 мин', min: 15 },
                { label: '30 мин', min: 30 },
                { label: '60 мин', min: 60 },
                { label: '120 мин', min: 120 }
            ];
            for (i = 0; i < presets.length; i++) {
                (function (p) {
                    createActionButton(lims, p.label, app.dailyLimitMinutes === p.min ? 'is-primary is-small' : 'is-small', 'dr-lim-' + p.min, function () {
                        setChildAppLimit(app.packageName, p.min);
                        closeDrawer();
                    });
                })(presets[i]);
            }
            createActionButton(lims, 'Своё значение (мин)…', 'is-amber is-small', 'dr-lim-custom', function () {
                openLampaInput('Лимит минут в день для ' + app.appName + ' (0 — без лимита)', String(app.dailyLimitMinutes || ''), function (val) {
                    var n = parseInt(val, 10);
                    if (!isNaN(n) && n >= 0) {
                        setChildAppLimit(app.packageName, n);
                    }
                    closeDrawer();
                });
            });
            return;
        }

        if (limitDrawer.target === 'phone_daily') {
            var curLim = state.child.dailyScreenLimitMinutes || 0;
            box.innerHTML = '' +
                '<div class="kg-drawer-title">Общий дневной лимит телефона</div>' +
                '<div class="kg-drawer-sub">Текущий лимит: ' + (curLim > 0 ? escapeHtml(formatMinutesRu(curLim)) : 'Без лимита') + '</div>' +
                '<div class="kg-actions-grid" id="kg-dr-daily"></div>';
            var dBox = document.getElementById('kg-dr-daily');
            var dPresets = [
                { label: 'Без лимита', min: 0 },
                { label: '60 мин (1 ч)', min: 60 },
                { label: '90 мин (1.5 ч)', min: 90 },
                { label: '120 мин (2 ч)', min: 120 },
                { label: '180 мин (3 ч)', min: 180 },
                { label: '240 мин (4 ч)', min: 240 }
            ];
            var di;
            for (di = 0; di < dPresets.length; di++) {
                (function (p) {
                    createActionButton(dBox, p.label, curLim === p.min ? 'is-primary is-small' : 'is-small', 'dr-day-' + p.min, function () {
                        setChildDailyScreenLimit(p.min);
                        closeDrawer();
                    });
                })(dPresets[di]);
            }
            createActionButton(dBox, 'Своё значение (мин)…', 'is-amber is-small', 'dr-day-custom', function () {
                openLampaInput('Общий лимит телефона в минутах (0 — снять)', String(curLim || ''), function (val) {
                    var n = parseInt(val, 10);
                    if (!isNaN(n) && n >= 0) setChildDailyScreenLimit(n);
                    closeDrawer();
                });
            });
            createActionButton(dBox, 'Назад', 'is-small', 'dr-close', closeDrawer);
            return;
        }

        if (limitDrawer.target === 'pc_entry') {
            var ent = findPcEntry(limitDrawer.key);
            if (!ent) { closeDrawer(); return; }
            var lim = ent.limit || {};
            box.innerHTML = '' +
                '<div class="kg-drawer-title">ПК: ' + escapeHtml(ent.name) + '</div>' +
                '<div class="kg-drawer-sub">Сегодня: ' + escapeHtml(formatMinutesRu(Math.floor((ent.todaySec || 0) / 60))) +
                    ' • Лимит: ' + (lim.daily > 0 ? (lim.daily + ' мин/день') : 'нет') +
                    (lim.from && lim.to ? (' • Окно: ' + escapeHtml(lim.from + '–' + lim.to)) : '') +
                '</div>' +
                '<div class="kg-drawer-sec">Режим блокировки</div>' +
                '<div class="kg-actions-grid" id="kg-dr-pc-mode"></div>' +
                '<div class="kg-drawer-sec">Быстро разрешить на время (авто-окно с текущего часа)</div>' +
                '<div class="kg-actions-grid" id="kg-dr-pc-hours"></div>' +
                '<div class="kg-drawer-sec">Дневной лимит минут и расписание</div>' +
                '<div class="kg-actions-grid" id="kg-dr-pc-lims"></div>';

            var pm = document.getElementById('kg-dr-pc-mode');
            createActionButton(pm, 'Открыть полностью', 'is-success is-small', 'dr-pc-open', function () {
                setPcEntryOpenCompletely(ent.name);
                closeDrawer();
            });
            createActionButton(pm, 'Заблокировать постоянно', 'is-danger is-small', 'dr-pc-block', function () {
                setPcEntryBlockedPermanently(ent.name);
                closeDrawer();
            });
            createActionButton(pm, 'Назад', 'is-small', 'dr-close', closeDrawer);

            var ph = document.getElementById('kg-dr-pc-hours');
            var hrs = [1, 2, 3];
            var hi;
            for (hi = 0; hi < hrs.length; hi++) {
                (function (h) {
                    createActionButton(ph, 'Разрешить +' + h + ' ч', 'is-primary is-small', 'dr-pc-h-' + h, function () {
                        allowPcEntryForHours(ent.name, h);
                        closeDrawer();
                    });
                })(hrs[hi]);
            }

            var pl = document.getElementById('kg-dr-pc-lims');
            var pcMins = [15, 30, 60, 120];
            var pi;
            for (pi = 0; pi < pcMins.length; pi++) {
                (function (m) {
                    createActionButton(pl, m + ' мин/день', lim.daily === m ? 'is-amber is-small' : 'is-small', 'dr-pc-m-' + m, function () {
                        setPcEntryLimit(ent.name, m, lim.total || 0, lim.from || '', lim.to || '');
                        closeDrawer();
                    });
                })(pcMins[pi]);
            }
            createActionButton(pl, 'Свой лимит (мин)…', 'is-small', 'dr-pc-m-custom', function () {
                openLampaInput('Лимит минут в день на ПК для ' + ent.name, String(lim.daily || ''), function (val) {
                    var n = parseInt(val, 10);
                    if (!isNaN(n) && n >= 0) {
                        setPcEntryLimit(ent.name, n, lim.total || 0, lim.from || '', lim.to || '');
                    }
                    closeDrawer();
                });
            });
            createActionButton(pl, 'Окно С (' + (lim.from || '—') + ')', 'is-small', 'dr-pc-from', function () {
                openLampaInput('Разрешено С (ЧЧ:ММ, например 14:00)', lim.from || '', function (val) {
                    var norm = normalizeHmTime(val);
                    if (norm !== null) {
                        setPcEntryLimit(ent.name, lim.daily || 0, lim.total || 0, norm, lim.to || '');
                    } else {
                        showLampaToast('Формат времени: ЧЧ:ММ (например, 14:00)');
                    }
                    closeDrawer();
                });
            });
            createActionButton(pl, 'Окно До (' + (lim.to || '—') + ')', 'is-small', 'dr-pc-to', function () {
                openLampaInput('Разрешено ДО (ЧЧ:ММ, например 18:00)', lim.to || '', function (val) {
                    var norm = normalizeHmTime(val);
                    if (norm !== null) {
                        setPcEntryLimit(ent.name, lim.daily || 0, lim.total || 0, lim.from || '', norm);
                    } else {
                        showLampaToast('Формат времени: ЧЧ:ММ (например, 18:00)');
                    }
                    closeDrawer();
                });
            });
            return;
        }

        if (limitDrawer.target === 'pc_full') {
            var fl = state.pc.fullLock;
            box.innerHTML = '' +
                '<div class="kg-drawer-title">Лимит и расписание всего Windows ПК</div>' +
                '<div class="kg-drawer-sub">Дневной лимит: ' + (fl.daily > 0 ? (fl.daily + ' мин') : 'без лимита') +
                    ' • Окно доступа: ' + (fl.from && fl.to ? escapeHtml(fl.from + '–' + fl.to) : 'без окна') + '</div>' +
                '<div class="kg-drawer-sec">Дневной лимит компьютера</div>' +
                '<div class="kg-actions-grid" id="kg-dr-pcfull-mins"></div>' +
                '<div class="kg-drawer-sec">Расписание доступа ПК</div>' +
                '<div class="kg-actions-grid" id="kg-dr-pcfull-sched"></div>';

            var fm = document.getElementById('kg-dr-pcfull-mins');
            var fPresets = [
                { label: 'Без лимита', min: 0 },
                { label: '60 мин (1 ч)', min: 60 },
                { label: '120 мин (2 ч)', min: 120 },
                { label: '180 мин (3 ч)', min: 180 }
            ];
            var fi;
            for (fi = 0; fi < fPresets.length; fi++) {
                (function (p) {
                    createActionButton(fm, p.label, fl.daily === p.min ? 'is-primary is-small' : 'is-small', 'dr-pcf-' + p.min, function () {
                        savePcFullLockSchedule(p.min, fl.total || 0, fl.from || '', fl.to || '');
                        closeDrawer();
                    });
                })(fPresets[fi]);
            }
            createActionButton(fm, 'Своё значение (мин)…', 'is-amber is-small', 'dr-pcf-custom', function () {
                openLampaInput('Дневной лимит ПК в минутах (0 — снять)', String(fl.daily || ''), function (val) {
                    var n = parseInt(val, 10);
                    if (!isNaN(n) && n >= 0) savePcFullLockSchedule(n, fl.total || 0, fl.from || '', fl.to || '');
                    closeDrawer();
                });
            });

            var fs = document.getElementById('kg-dr-pcfull-sched');
            createActionButton(fs, 'Окно С (' + (fl.from || '—') + ')', 'is-small', 'dr-pcf-from', function () {
                openLampaInput('ПК разрешён С (ЧЧ:ММ)', fl.from || '', function (val) {
                    var norm = normalizeHmTime(val);
                    if (norm !== null) savePcFullLockSchedule(fl.daily || 0, fl.total || 0, norm, fl.to || '');
                    closeDrawer();
                });
            });
            createActionButton(fs, 'Окно До (' + (fl.to || '—') + ')', 'is-small', 'dr-pcf-to', function () {
                openLampaInput('ПК разрешён ДО (ЧЧ:ММ)', fl.to || '', function (val) {
                    var norm = normalizeHmTime(val);
                    if (norm !== null) savePcFullLockSchedule(fl.daily || 0, fl.total || 0, fl.from || '', norm);
                    closeDrawer();
                });
            });
            createActionButton(fs, 'Назад', 'is-small', 'dr-close', closeDrawer);
        }
    }

    function renderFullscreenLayer(panelRoot) {
        var layer = document.createElement('div');
        layer.className = 'kg-fs-layer';
        layer.innerHTML = '' +
            '<div class="kg-fs-stage" id="kg-fs-stage"></div>' +
            '<div class="kg-fs-bar">' +
                '<div class="kg-fs-meta" id="kg-fs-meta"></div>' +
                '<div class="kg-fs-btns" id="kg-fs-btns"></div>' +
            '</div>';
        panelRoot.appendChild(layer);

        var stage = document.getElementById('kg-fs-stage');
        var meta = document.getElementById('kg-fs-meta');
        var btns = document.getElementById('kg-fs-btns');
        var exitFs = function () {
            var leaving = fullscreenView;
            fullscreenView = '';
            if (leaving === 'pc_screen' && state.pc.liveStreamActive && !state.pc.manualStreamLock) {
                setPcLiveStream(false);
            }
            renderDashboard(null);
        };

        if (fullscreenView === 'child_screen') {
            var ch = state.child;
            meta.innerHTML = escapeHtml(ch.name + ' • ' + (ch.screenAppName || 'Экран телефона') + (ch.screenReceivedAtMs ? (' • ' + formatClock(ch.screenReceivedAtMs)) : ''));
            if (ch.screenBase64) {
                var src = ch.screenBase64.indexOf('data:image') === 0 ? ch.screenBase64 : ('data:image/jpeg;base64,' + ch.screenBase64);
                stage.innerHTML = '<img class="' + (fullscreenFit === 'cover' ? 'kg-fs-img-cover' : 'kg-fs-img-contain') + '" src="' + src + '" alt="Экран телефона" />';
            } else {
                stage.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Ожидание кадра…</div><div>Нажмите «Обновить кадр» или «Живой поток».</div></div>';
            }
            createActionButton(btns, 'Обновить кадр', 'is-primary is-small', 'fs-shot', requestChildScreenshot);
            createActionButton(btns, ch.liveStreamActive ? 'Стоп поток' : 'Живой поток', ch.liveStreamActive ? 'is-danger is-small' : 'is-success is-small', 'fs-live', function () {
                setChildLiveStream(!state.child.liveStreamActive);
            });
            createActionButton(btns, ch.isLocked ? 'Разблокировать' : 'Заблокировать', ch.isLocked ? 'is-success is-small' : 'is-danger is-small', 'fs-lock', function () {
                setChildScreenLock(!state.child.isLocked);
            });
            createActionButton(btns, fullscreenFit === 'cover' ? 'По размеру' : 'Заполнить', 'is-small', 'fs-fit', function () {
                fullscreenFit = fullscreenFit === 'cover' ? 'contain' : 'cover';
                renderDashboard('[data-focus-key="fs-fit"]');
            });
            createActionButton(btns, 'Назад', 'is-small', 'fs-exit', exitFs);
            return;
        }

        if (fullscreenView === 'pc_screen') {
            var pc = state.pc;
            var fsPreset = getPcScreenPreset();
            meta.innerHTML = escapeHtml(
                pc.pcName +
                ' • ' + fsPreset.label +
                (pc.screenByteKb ? (' (' + pc.screenByteKb + ' КБ)') : '') +
                (pc.activeWindow ? (' • ' + pc.activeWindow) : '') +
                (pc.screenReceivedAtMs ? (' • ' + formatClock(pc.screenReceivedAtMs)) : '')
            );
            if (pc.screenBase64) {
                var pMime = pc.screenMime || 'image/jpeg';
                var psrc = pc.screenBase64.indexOf('data:image') === 0 ? pc.screenBase64 : ('data:' + pMime + ';base64,' + pc.screenBase64);
                stage.innerHTML = '<img class="' + (fullscreenFit === 'cover' ? 'kg-fs-img-cover' : 'kg-fs-img-contain') + '" src="' + psrc + '" alt="Экран ПК" />';
            } else {
                stage.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Загрузка экрана ПК (' + escapeHtml(fsPreset.label) + ')…</div></div>';
            }
            createActionButton(btns, 'Обновить (' + fsPreset.shortLabel + ')', 'is-primary is-small', 'fs-pc-shot', requestPcScreen);
            createActionButton(btns, pc.liveStreamActive ? 'Стоп поток' : 'Живой поток', pc.liveStreamActive ? 'is-danger is-small' : 'is-success is-small', 'fs-pc-live', function () {
                setPcLiveStream(!state.pc.liveStreamActive);
            });
            createActionButton(btns, 'Качество: ' + fsPreset.shortLabel, 'is-amber is-small', 'fs-pc-qual', function () {
                cyclePcScreenPreset('fs-pc-qual');
            });
            createActionButton(btns, pc.fullLocked ? 'Разблокировать ПК' : 'Заблокировать ПК', pc.fullLocked ? 'is-success is-small' : 'is-danger is-small', 'fs-pc-lock', togglePcFullLock);
            createActionButton(btns, fullscreenFit === 'cover' ? 'По размеру' : 'Заполнить', 'is-small', 'fs-fit', function () {
                fullscreenFit = fullscreenFit === 'cover' ? 'contain' : 'cover';
                renderDashboard('[data-focus-key="fs-fit"]');
            });
            createActionButton(btns, 'Назад', 'is-small', 'fs-exit', exitFs);
            return;
        }

        if (fullscreenView === 'map') {
            var mch = state.child;
            meta.innerHTML = escapeHtml((mch.address || 'Карта GPS') + ' • Обновлено: ' + formatAgo(mch.locationUpdatedAtMs));
            var fw = (typeof window !== 'undefined' && window.innerWidth > 300) ? window.innerWidth : 1280;
            var fh = (typeof window !== 'undefined' && window.innerHeight > 300) ? (window.innerHeight - 76) : 644;
            renderTileMapInto(stage, fw, fh);
            createActionButton(btns, state.map.layer === 'satellite' ? 'Схема' : 'Спутник', 'is-primary is-small', 'fs-map-layer', function () {
                state.map.layer = state.map.layer === 'satellite' ? 'scheme' : 'satellite';
                renderDashboard('[data-focus-key="fs-map-layer"]');
            });
            createActionButton(btns, '+', 'is-small', 'fs-map-zin', function () {
                state.map.zoom = Math.min(18, (state.map.zoom || 15) + 1);
                renderDashboard('[data-focus-key="fs-map-zin"]');
            });
            createActionButton(btns, '−', 'is-small', 'fs-map-zout', function () {
                state.map.zoom = Math.max(3, (state.map.zoom || 15) - 1);
                renderDashboard('[data-focus-key="fs-map-zout"]');
            });
            createActionButton(btns, 'Центр', 'is-small', 'fs-map-center', function () {
                if (isValidGpsCoord(state.child.lat, state.child.lng)) {
                    state.map.centerLat = state.child.lat;
                    state.map.centerLng = state.child.lng;
                    state.map.selectedIdx = -1;
                    renderDashboard('[data-focus-key="fs-map-center"]');
                }
            });
            createActionButton(btns, 'Обновить GPS', 'is-success is-small', 'fs-map-gps', requestChildGpsNow);
            createActionButton(btns, 'Назад', 'is-small', 'fs-exit', exitFs);
        }
    }

    // =========================================================================
    // 11. LAMPA HOST INTEGRATION (Lampa.Head + Masked Lampa.SettingsApi)
    // =========================================================================

    function updateHeadBadge() {
        if (!headButtonEl) return;
        var dot = headButtonEl.querySelector('.kg-head-dot');
        if (!dot) return;
        if (state.unreadAlerts > 0) {
            dot.className = 'kg-head-dot is-alert';
        } else if (state.child.online || state.pc.online) {
            dot.className = 'kg-head-dot is-online';
        } else {
            dot.className = 'kg-head-dot';
        }
    }

    function mountHeadButton() {
        if (typeof document === 'undefined') return;
        var existingBtn = document.getElementById('kg-lampa-head-btn');
        if (existingBtn) {
            // If this button already belongs to our exact active version, keep it
            if (existingBtn.getAttribute && existingBtn.getAttribute('data-kg-ver') === PLUGIN_VERSION) {
                headButtonEl = existingBtn;
                updateHeadBadge();
                return;
            }
            // Otherwise remove stale button from an older cached plugin version!
            if (existingBtn.parentNode) {
                existingBtn.parentNode.removeChild(existingBtn);
            }
        }
        // Also remove any stray older .kg-head-btn nodes without our version marker
        try {
            var oldBtns = document.querySelectorAll('.kg-head-btn');
            var oi;
            for (oi = 0; oi < oldBtns.length; oi++) {
                if (oldBtns[oi].getAttribute && oldBtns[oi].getAttribute('data-kg-ver') !== PLUGIN_VERSION && oldBtns[oi].parentNode) {
                    oldBtns[oi].parentNode.removeChild(oldBtns[oi]);
                }
            }
        } catch (e) {}

        var actionsRoot = document.querySelector('.head__actions');
        if (!actionsRoot) return;

        var btn = document.createElement('div');
        btn.id = 'kg-lampa-head-btn';
        btn.className = 'head__action selector kg-head-btn';
        btn.setAttribute('data-kg-ver', PLUGIN_VERSION);
        btn.setAttribute('title', 'KidsGuard Parent v' + PLUGIN_VERSION);
        btn.innerHTML = SHIELD_SVG + '<span class="kg-head-dot"></span>';

        var openHandler = function (ev) {
            if (ev && ev.stopPropagation) ev.stopPropagation();
            openEntryFlow();
        };

        if (root.$ && typeof root.$ === 'function') {
            try {
                root.$(btn).on('hover:enter', openHandler);
            } catch (e) {
                btn.onclick = openHandler;
            }
        } else {
            btn.onclick = openHandler;
        }

        actionsRoot.insertBefore(btn, actionsRoot.firstChild);
        headButtonEl = btn;
        updateHeadBadge();
    }

    function registerLampaSettings() {
        if (!root.Lampa || !root.Lampa.SettingsApi) return;
        var api = root.Lampa.SettingsApi;
        try {
            api.addComponent({
                component: 'kidsguard',
                name: 'KidsGuard',
                icon: SHIELD_SVG
            });

            api.addParam({
                component: 'kidsguard',
                param: {
                    name: STORAGE_KEYS.CHILD_CODE,
                    type: 'input',
                    values: '',
                    default: ''
                },
                field: {
                    name: 'Код привязки телефона ребёнка',
                    description: '6 цифр из KidsGuard на телефоне ребёнка (например, 122-394)'
                },
                onChange: function (val) {
                    setStorage(STORAGE_KEYS.CHILD_CODE, formatPairingCode(val));
                    resubscribeAll();
                }
            });

            api.addParam({
                component: 'kidsguard',
                param: {
                    name: STORAGE_KEYS.PC_ROOM,
                    type: 'input',
                    values: '',
                    default: '101-701'
                },
                field: {
                    name: 'Код комнаты Windows ПК',
                    description: 'Код подключения из KidsGuard Hosts Blocker (по умолчанию 101-701)'
                },
                onChange: function (val) {
                    setStorage(STORAGE_KEYS.PC_ROOM, trimStr(val) || '101-701');
                    resubscribeAll();
                }
            });

            // Protected button (NEVER prints Windows PC password in plain text inside Lampa Settings!)
            api.addParam({
                component: 'kidsguard',
                param: {
                    name: 'kidsguard_pc_password_masked',
                    type: 'button'
                },
                field: {
                    name: 'Пароль панели Windows ПК (скрыт)',
                    description: 'Нажмите OK для скрытого ввода пароля (сам пароль никогда не показывается)'
                },
                onChange: function () {
                    openLampaInput('Пароль панели Windows ПК', '', function (val) {
                        setStorage(STORAGE_KEYS.PC_PASSWORD, trimStr(val));
                        showLampaToast(val ? 'Пароль панели ПК сохранён (скрыт)' : 'Пароль панели ПК очищен');
                    }, { password: true });
                }
            });

            // Protected button (NEVER prints TV PIN in plain text inside Lampa Settings!)
            api.addParam({
                component: 'kidsguard',
                param: {
                    name: 'kidsguard_tv_pin_masked',
                    type: 'button'
                },
                field: {
                    name: 'PIN-код входа в панель (скрыт)',
                    description: 'Запрашивается 1 раз за сессию Lampa; нажмите OK, чтобы изменить скрыто'
                },
                onChange: function () {
                    openLampaInput('Новый PIN-код (пусто — отключить)', '', function (val) {
                        setStorage(STORAGE_KEYS.TV_PIN, trimStr(val));
                        showLampaToast(val ? 'PIN-код сохранён (скрыт)' : 'PIN-защита отключена');
                    }, { password: true });
                }
            });

            api.addParam({
                component: 'kidsguard',
                param: {
                    name: STORAGE_KEYS.NOTY_ENABLED,
                    type: 'trigger',
                    default: true
                },
                field: {
                    name: 'Всплывающие уведомления SOS и чата',
                    description: 'Показывать тревоги и сообщения ребёнка поверх фильмов в Lampa'
                }
            });

            api.addParam({
                component: 'kidsguard',
                param: {
                    name: 'kidsguard_open_now',
                    type: 'button'
                },
                field: {
                    name: 'Открыть полноэкранную панель KidsGuard',
                    description: 'Управление телефоном, программами, лимитами, картой и Windows ПК'
                },
                onChange: function () {
                    openEntryFlow();
                }
            });
        } catch (e) {}
    }

    function registerPluginManifest() {
        if (!root.Lampa || !root.Lampa.Manifest) return;
        try {
            root.Lampa.Manifest.plugins = root.Lampa.Manifest.plugins || [];
            if (Array.isArray(root.Lampa.Manifest.plugins)) {
                root.Lampa.Manifest.plugins.push({
                    type: 'other',
                    version: PLUGIN_VERSION,
                    name: 'KidsGuard Parent',
                    description: 'Полноэкранный родительский контроль: телефон, лимиты, карта и Windows ПК',
                    component: 'kidsguard'
                });
            }
        } catch (e) {}
    }

    function hydrateStateFromStorage() {
        var cachedId = parseInt(getStorage(STORAGE_KEYS.CHILD_ID_CACHE, '0'), 10);
        if (!isNaN(cachedId) && cachedId > 0) {
            state.child.id = cachedId;
        }
        var cachedName = trimStr(getStorage(STORAGE_KEYS.CHILD_NAME_CACHE, ''));
        if (cachedName) {
            state.child.name = cachedName;
        }
        state.child.pairingCode = formatPairingCode(getConfiguredChildCode());
        state.pc.room = getConfiguredPcRoom();
    }

    function destroyInstance() {
        try { closeActiveOverlay(); } catch (e) {}
        try {
            if (liveStreamKeepAliveTimer) { clearInterval(liveStreamKeepAliveTimer); liveStreamKeepAliveTimer = null; }
            if (pcLiveStreamKeepAliveTimer) { clearInterval(pcLiveStreamKeepAliveTimer); pcLiveStreamKeepAliveTimer = null; }
            if (statusWatchdogTimer) { clearInterval(statusWatchdogTimer); statusWatchdogTimer = null; }
            if (firebasePollTimer) { clearInterval(firebasePollTimer); firebasePollTimer = null; }
            var si;
            for (si = 0; si < sockets.length; si++) {
                if (sockets[si]) {
                    try {
                        if (typeof sockets[si].stop === 'function') {
                            sockets[si].stop();
                        } else if (sockets[si].ws) {
                            sockets[si].ws.close();
                        }
                    } catch (e2) {}
                }
            }
            sockets = [];
        } catch (e3) {}
    }

    var initialized = false;
    function initPlugin() {
        if (initialized) return;
        initialized = true;

        hydrateStateFromStorage();
        injectStyles();
        registerPluginManifest();
        registerLampaSettings();
        mountHeadButton();

        setTimeout(mountHeadButton, 1500);
        setTimeout(mountHeadButton, 4000);

        uiListeners.push(function () {
            updateHeadBadge();
            if (activeModalMode === 'panel' && !isInputOpen) {
                renderDashboard(null);
            }
        });

        startMqttEngine();
    }

    if (typeof window !== 'undefined' && root.Lampa) {
        var existingVer = trimStr(window.__KG_LAMPA_ACTIVE_VERSION__ || (window.KidsGuardLampa && window.KidsGuardLampa.VERSION) || '');
        var canTakeOver = !window[PLUGIN_ID] || !existingVer || compareSemver(PLUGIN_VERSION, existingVer) >= 0;

        if (canTakeOver) {
            // Tear down any older version (e.g., cached v1.0.0 / v1.0.1 left in Lampa Extensions)
            if (typeof window.__KG_LAMPA_DESTROY__ === 'function') {
                try { window.__KG_LAMPA_DESTROY__(); } catch (e) {}
            }
            try {
                if (typeof document !== 'undefined') {
                    var staleOverlays = document.querySelectorAll('.kg-overlay');
                    var soi;
                    for (soi = 0; soi < staleOverlays.length; soi++) {
                        if (staleOverlays[soi].parentNode) staleOverlays[soi].parentNode.removeChild(staleOverlays[soi]);
                    }
                }
            } catch (e2) {}

            window[PLUGIN_ID] = true;
            window.__KG_LAMPA_ACTIVE_VERSION__ = PLUGIN_VERSION;
            window.__KG_LAMPA_BOOT_SEQ__ = (window.__KG_LAMPA_BOOT_SEQ__ || 0) + 1;
            window.__KG_LAMPA_DESTROY__ = destroyInstance;

            var domReadyNow = !!(window.appready || (typeof document !== 'undefined' && document.querySelector && document.querySelector('.head__actions')));
            if (domReadyNow) {
                initPlugin();
            } else {
                if (root.Lampa.Listener && typeof root.Lampa.Listener.follow === 'function') {
                    root.Lampa.Listener.follow('app', function (e) {
                        if (e && e.type === 'ready') {
                            initPlugin();
                        }
                    });
                }
                setTimeout(initPlugin, 1200);
            }
        }
    }

    var exported = {
        VERSION: PLUGIN_VERSION,
        TOPIC_V34: TOPIC_V34,
        TOPIC_V33: TOPIC_V33,
        MqttCodec: MqttCodec,
        MapMath: MapMath,
        utf8Encode: utf8Encode,
        utf8Decode: utf8Decode,
        normalizeCode: normalizeCode,
        formatPairingCode: formatPairingCode,
        maskSecret: maskSecret,
        normalizeHmTime: normalizeHmTime,
        computeQuickAllowWindow: computeQuickAllowWindow,
        state: state,
        openPanel: openEntryFlow,
        openSettings: openKidsGuardSettings,
        openFullscreen: openFullscreenViewer,
        handleBack: handlePanelBack,
        lockSession: lockPinSessionNow,
        handleIncomingMqtt: handleIncomingMqtt,
        setChildScreenLock: setChildScreenLock,
        setChildGpsTracking: setChildGpsTracking,
        setChildNetworkLocation: setChildNetworkLocation,
        setChildAllowMobileData: setChildAllowMobileData,
        setChildStudyMode: setChildStudyMode,
        setChildMasterPin: setChildMasterPin,
        setChildAppBlock: setChildAppBlock,
        setChildAppLimit: setChildAppLimit,
        setChildDailyScreenLimit: setChildDailyScreenLimit,
        clusterLocationHistoryToStays: clusterLocationHistoryToStays,
        fsNormalizeCode: fsNormalizeCode,
        fsBuildCommandCommitBody: fsBuildCommandCommitBody,
        fsSyncNow: fsSyncNow,
        allowPcEntryForHours: allowPcEntryForHours,
        setPcEntryLimit: setPcEntryLimit,
        setPcEntryOpenCompletely: setPcEntryOpenCompletely,
        setPcEntryBlockedPermanently: setPcEntryBlockedPermanently,
        savePcFullLockSchedule: savePcFullLockSchedule,
        sendPcCommand: sendPcCommand,
        requestPcScreen: requestPcScreen,
        setPcLiveStream: setPcLiveStream,
        cyclePcScreenPreset: cyclePcScreenPreset,
        initPlugin: initPlugin,
        checkPluginUpdate: checkPluginUpdate,
        applyPluginUpdate: applyPluginUpdate,
        isPinUnlocked: function () { return pinUnlockedThisSession; },
        submitPinForTest: function (digits) {
            var i;
            for (i = 0; i < digits.length; i++) handlePinDigit(digits.charAt(i));
        }
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (typeof window !== 'undefined') {
        window.KidsGuardLampa = exported;
    }
})(typeof window !== 'undefined' ? window : global);
