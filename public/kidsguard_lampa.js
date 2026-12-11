/**
 * KidsGuard Parent Plugin for Lampa TV (Universal: Android TV, Samsung Tizen, LG WebOS, Web)
 * Version: 1.0.0 (Protocol compatible with KidsGuard 3.3.37 Pro 9 & Windows Hosts Blocker v5/v6)
 *
 * Permanent CDN URL (after GitHub push):
 *   https://cdn.jsdelivr.net/gh/donmax76/KidsGuard2@main/kidsguard_lampa.js
 *
 * Self-contained ES5 script with zero external dependencies and built-in MQTT 3.1.1 over WSS.
 */
(function (root) {
    'use strict';

    var PLUGIN_VERSION = '1.0.1';
    var PLUGIN_ID = 'kidsguard_lampa_parent';

    var TOPIC_V34 = 'kidsguard/eb6ecfcf/v34_p2p';
    var TOPIC_V33 = 'kidsguard/eb6ecfcf/v33_p2p';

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
                parts.push(new Uint8Array([0x00])); // QoS 0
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

        /**
         * Parses zero or more complete MQTT packets from a byte buffer.
         * Returns { packets: Array, remaining: Uint8Array }
         */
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
                        // Malformed packet: drop buffer cleanly
                        return { packets: packets, remaining: new Uint8Array(0) };
                    }
                }

                if (incomplete || idx + remLen > len) {
                    break;
                }

                var payloadStart = idx;
                var payloadEnd = idx + remLen;

                if (pktType === 2) {
                    // CONNACK
                    packets.push({
                        type: 'CONNACK',
                        returnCode: remLen >= 2 ? buffer[payloadStart + 1] : 0
                    });
                } else if (pktType === 3) {
                    // PUBLISH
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

        ws.onerror = function () {
            // handled by onclose
        };

        ws.onclose = function () {
            if (self.ws !== ws) return;
            var wasConnected = self.connected;
            self.connected = false;
            self.clearTimers();
            if (!wasConnected) {
                // Alternate subprotocol mode on failed handshake for older Smart TV WebViews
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
            child: {
                id: cachedId,
                name: trimStr(getStorage(STORAGE_KEYS.CHILD_NAME_CACHE, '')) || 'Ребёнок',
                pairingCode: formatPairingCode(getStorage(STORAGE_KEYS.CHILD_CODE, '')),
                online: false,
                screenOn: false,
                battery: -1,
                activeApp: '—',
                isLocked: false,
                lockUpdatedAtMs: 0,
                lastContactMs: 0,
                apps: [],
                appsFilter: 'all', // 'all' | 'blocked'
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
                childAccount: '',
                entries: [],
                screenBase64: '',
                screenReceivedAtMs: 0,
                lastContactMs: 0,
                authError: '',
                pendingAction: ''
            },
            events: [], // { id, kind: 'sos'|'alert'|'chat_child'|'chat_parent'|'chat_pc', title, text, ts }
            unreadAlerts: 0,
            lastStatusNote: ''
        };
    }

    var state = createInitialState();
    var sockets = [];
    var seenPacketKeys = {};
    var seenOrder = [];
    var uiListeners = [];
    var liveStreamKeepAliveTimer = null;
    var statusWatchdogTimer = null;
    var lastNotyTs = 0;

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
            TOPIC_V34 + '/pc_chat/' + pcRoom,
            TOPIC_V33 + '/pc_state/' + pcRoom,
            TOPIC_V33 + '/pc_screen/' + pcRoom,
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
            if (String(tail) === String(state.child.id)) {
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
        if (type === 'PC_SCREEN' || topic.indexOf('/pc_screen/') !== -1) {
            handlePcScreen(msg);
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

        if (type === 'CHILD_PONG' || type === 'CHILD_STATE' || type === 'CHILD_PATCH' || topic.indexOf(TOPIC_V34 + '/state/') === 0) {
            if (type === 'CHILD_DELETE') return;
            var isLivePong = (type === 'CHILD_PONG') && (msg.live === true || Math.abs(now - pktTs) < 60000);
            if (msg.name && trimStr(msg.name).toLowerCase() !== 'test') {
                state.child.name = trimStr(msg.name);
                setStorage(STORAGE_KEYS.CHILD_NAME_CACHE, state.child.name);
            }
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
            }
            if (!isRetain || isLivePong || Math.abs(now - pktTs) < 90000) {
                state.child.online = true;
                state.child.lastContactMs = now;
            }
            // Live CHILD_PONG lock reconciliation (KidsGuard 3.3.37 Pro 9 parity)
            if (type === 'CHILD_PONG' && typeof msg.isDeviceLocked === 'boolean') {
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

        if (type === 'LOCK_STATE' || topic.indexOf(TOPIC_V34 + '/lock/') === 0) {
            var locked = !!msg.isDeviceLocked;
            // Protect against stale retained LOCK_STATE=true older than 10 minutes
            if (locked && isRetain && (now - pktTs) > 600000) return;
            if (pktTs >= state.child.lockUpdatedAtMs) {
                state.child.isLocked = locked;
                state.child.lockUpdatedAtMs = pktTs;
                state.child.pendingCmd = '';
                notifyUI('child_lock');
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
            if (msg.blockedPackages && msg.blockedPackages.length !== undefined && state.child.apps.length > 0) {
                var blockedMap = {};
                var bi;
                for (bi = 0; bi < msg.blockedPackages.length; bi++) {
                    blockedMap[String(msg.blockedPackages[bi])] = true;
                }
                for (bi = 0; bi < state.child.apps.length; bi++) {
                    state.child.apps[bi].isBlocked = !!blockedMap[state.child.apps[bi].packageName];
                }
            }
            notifyUI('policy_sync');
            return;
        }

        if (type === 'APPS_LIST') {
            var arr = msg.apps || msg.list || [];
            if (arr && arr.length > 0) {
                var normalized = [];
                var ai, a;
                for (ai = 0; ai < arr.length; ai++) {
                    a = arr[ai];
                    if (!a || !a.packageName) continue;
                    normalized.push({
                        packageName: String(a.packageName),
                        appName: trimStr(a.appName || a.name || a.packageName),
                        isBlocked: !!a.isBlocked,
                        usedMinutesToday: parseInt(a.usedMinutesToday || 0, 10) || 0
                    });
                }
                normalized.sort(function (x, y) {
                    if (x.isBlocked !== y.isBlocked) return x.isBlocked ? -1 : 1;
                    return x.appName.toLowerCase() < y.appName.toLowerCase() ? -1 : 1;
                });
                state.child.apps = normalized;
                notifyUI('apps_list');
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
            if (Math.abs(now - pktTs) > 900000) return; // ignore alerts older than 15m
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
            var ei, ent;
            for (ei = 0; ei < msg.entries.length; ei++) {
                ent = msg.entries[ei];
                if (!ent || !ent.name) continue;
                list.push({
                    name: trimStr(ent.name),
                    enabled: !!ent.enabled,
                    blocked: !!ent.blocked,
                    text: trimStr(ent.text || '')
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

    function handlePcScreen(msg) {
        var cfgRoom = normalizeCode(getConfiguredPcRoom());
        var msgCode = normalizeCode(msg.pairing_code || '');
        if (msgCode && msgCode !== cfgRoom) return;
        var b64 = trimStr(msg.screen_b64 || '');
        if (!b64) return;
        var now = nowMs();
        var pktTs = extractTimestampMs(msg);
        if (pktTs > 0 && Math.abs(now - pktTs) > 180000 && !state.pc.online) return;
        state.pc.screenBase64 = b64;
        state.pc.screenReceivedAtMs = now;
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
    // 5. COMMAND DISPATCHERS (Child Android & Windows PC)
    // =========================================================================

    function getChildTargetIds() {
        var ids = [];
        if (state.child.id > 0) ids.push(state.child.id);
        if (ids.indexOf(1) === -1) ids.push(1);
        if (ids.indexOf(2) === -1) ids.push(2);
        return ids;
    }

    function sendChildCommand(command, payload) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) {
            showLampaToast('Сначала укажите код привязки ребёнка в Настройки → KidsGuard');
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
        return ok;
    }

    function setChildScreenLock(lock) {
        var cfgCode = formatPairingCode(getConfiguredChildCode());
        var cleanCode = normalizeCode(cfgCode);
        if (!cleanCode) {
            showLampaToast('Укажите код привязки ребёнка в Настройки → KidsGuard');
            return false;
        }
        var now = nowMs();
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        var targets = getChildTargetIds();

        state.child.isLocked = !!lock;
        state.child.lockUpdatedAtMs = now;
        state.child.pendingCmd = lock ? 'Блокировка…' : 'Разблокировка…';
        notifyUI('child_lock_optimistic');

        // 1. Direct CMD (non-retained)
        sendChildCommand(lock ? 'LOCK' : 'UNLOCK', '');

        // 2. Authoritative LOCK_STATE (retained across slots & code topic)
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

        // 3. PARENT_POLICY_SYNC so second parent phones update immediately
        publishPolicySync(primaryId, cfgCode, cleanCode, !!lock, now);
        showLampaToast(lock ? 'KidsGuard: Экран ребёнка заблокирован' : 'KidsGuard: Экран ребёнка разблокирован');
        return true;
    }

    function publishPolicySync(primaryId, cfgCode, cleanCode, isLocked, lockTs) {
        var blocked = [];
        var i;
        for (i = 0; i < state.child.apps.length; i++) {
            if (state.child.apps[i].isBlocked) {
                blocked.push(state.child.apps[i].packageName);
            }
        }
        var policyPkt = {
            type: 'PARENT_POLICY_SYNC',
            childId: primaryId,
            pairingCode: cfgCode,
            blockedPackages: blocked,
            isDeviceLocked: !!isLocked,
            lockUpdatedAtMs: lockTs || state.child.lockUpdatedAtMs || nowMs(),
            timestamp: nowMs()
        };
        publishAllBrokers(TOPIC_V34 + '/data/policy_' + primaryId, policyPkt, true);
        if (cleanCode && cleanCode.length >= 6) {
            publishAllBrokers(TOPIC_V34 + '/data/policy_code_' + cleanCode, policyPkt, true);
        }
    }

    function toggleChildAppBlock(packageName) {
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
        target.isBlocked = !target.isBlocked;
        sendChildCommand(target.isBlocked ? 'BLOCK_APP' : 'UNBLOCK_APP', packageName);
        var primaryId = state.child.id > 0 ? state.child.id : 1;
        publishPolicySync(primaryId, cfgCode, cleanCode, state.child.isLocked, state.child.lockUpdatedAtMs);
        showLampaToast((target.isBlocked ? 'Заблокировано: ' : 'Разблокировано: ') + target.appName);
        notifyUI('apps_toggle');
        return true;
    }

    function triggerChildSiren() {
        if (sendChildCommand('LOUD_RING', '1')) {
            showLampaToast('KidsGuard: Сигнал сирены отправлен на телефон ребёнка');
            return true;
        }
        return false;
    }

    function wakeAndRefreshChild() {
        state.child.pendingCmd = 'Запрос статуса…';
        notifyUI('child_refresh');
        sendChildCommand('PING', '1');
        sendChildCommand('QUERY_ACTIVE_APP', '');
        sendChildCommand('REQUEST_APPS', '');
        setTimeout(function () {
            if (state.child.pendingCmd === 'Запрос статуса…') {
                state.child.pendingCmd = '';
                notifyUI('child_refresh_done');
            }
        }, 4000);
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
            showLampaToast('Укажите код привязки ребёнка в Настройки → KidsGuard');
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

    // --- WINDOWS PC COMMANDS ---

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
        state.pc.pendingAction = 'Запрос кадра ПК…';
        notifyUI('pc_screen_req');
        sendPcCommand('/api/screen', {}, false);
    }

    function togglePcFullLock() {
        var nextLock = !state.pc.fullLocked;
        state.pc.fullLocked = nextLock;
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

    function togglePcRule(ruleName) {
        var i, target = null;
        for (i = 0; i < state.pc.entries.length; i++) {
            if (state.pc.entries[i].name === ruleName) {
                target = state.pc.entries[i];
                break;
            }
        }
        if (!target) return;
        target.enabled = !target.enabled;
        target.blocked = target.enabled;
        notifyUI('pc_rule_toggle');
        // Pro.96 safety: send /api/toggle strictly to single broker & single observed topic with cmd_id
        sendPcCommand('/api/toggle', { name: target.name, enabled: target.enabled }, true);
        showLampaToast((target.enabled ? 'ПК: заблокировано «' : 'ПК: разрешено «') + target.name + '»');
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
                if (state.child.online && state.child.lastContactMs > 0 && (now - state.child.lastContactMs) > 95000) {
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
            wakeAndRefreshChild();
        }
        requestPcSync();
        notifyUI('resubscribe');
    }

    // =========================================================================
    // 7. 10-FOOT TV UI STYLES & DOM HELPERS (Clean Dark Slate Lampa Design)
    // =========================================================================

    function injectStyles() {
        if (typeof document === 'undefined') return;
        if (document.getElementById('kg-lampa-styles')) return;

        var css = '' +
            '.kg-head-btn { position: relative; display: inline-flex; align-items: center; justify-content: center; }' +
            '.kg-head-btn svg { width: 1.45em; height: 1.45em; }' +
            '.kg-head-dot { position: absolute; top: 0.25em; right: 0.25em; width: 0.55em; height: 0.55em; border-radius: 50%; background: #D97706; border: 2px solid #0F172A; }' +
            '.kg-head-dot.is-online { background: #16A34A; }' +
            '.kg-head-dot.is-alert { background: #DC2626; }' +

            '.kg-overlay { position: fixed; top: 0; left: 0; right: 0; bottom: 0; z-index: 45; background: rgba(6, 10, 18, 0.92); display: flex; align-items: center; justify-content: center; padding: 2.2%; box-sizing: border-box; font-family: inherit; color: #F1F5F9; }' +
            '.kg-panel { width: 100%; max-width: 1120px; height: 90%; max-height: 760px; background: #0F172A; border: 1px solid rgba(255,255,255,0.12); border-radius: 14px; display: flex; flex-direction: column; overflow: hidden; box-sizing: border-box; }' +

            '.kg-topbar { display: flex; align-items: center; justify-content: space-between; padding: 18px 24px; border-bottom: 1px solid rgba(255,255,255,0.10); background: #111C33; }' +
            '.kg-brand { display: flex; align-items: center; gap: 12px; }' +
            '.kg-brand-icon { width: 32px; height: 32px; color: #38BDF8; flex-shrink: 0; }' +
            '.kg-brand-title { font-size: 22px; font-weight: 700; letter-spacing: 0.01em; color: #F8FAFC; }' +
            '.kg-brand-sub { font-size: 13px; color: #94A3B8; margin-top: 2px; font-variant-numeric: tabular-nums; }' +
            '.kg-top-right { display: flex; align-items: center; gap: 12px; }' +
            '.kg-status-chip { font-size: 13px; font-weight: 600; padding: 6px 12px; border-radius: 8px; border: 1px solid rgba(255,255,255,0.10); background: #1E293B; color: #CBD5E1; font-variant-numeric: tabular-nums; }' +
            '.kg-status-chip.is-green { border-color: rgba(22,163,74,0.45); color: #86EFAC; background: rgba(22,163,74,0.12); }' +
            '.kg-status-chip.is-red { border-color: rgba(220,38,38,0.45); color: #FCA5A5; background: rgba(220,38,38,0.14); }' +
            '.kg-status-chip.is-amber { border-color: rgba(217,119,6,0.45); color: #FCD34D; background: rgba(217,119,6,0.12); }' +

            '.kg-tabs { display: flex; gap: 8px; padding: 12px 24px; border-bottom: 1px solid rgba(255,255,255,0.08); background: #0F172A; }' +
            '.kg-tab { padding: 10px 18px; border-radius: 8px; font-size: 16px; font-weight: 600; color: #94A3B8; background: transparent; border: 2px solid transparent; cursor: pointer; white-space: nowrap; }' +
            '.kg-tab.is-active { background: #1E293B; color: #F8FAFC; border-color: rgba(56,189,248,0.35); }' +
            '.kg-tab.focus { outline: none; border-color: #FFFFFF; background: #1E293B; color: #FFFFFF; }' +

            '.kg-body { flex: 1; overflow-y: auto; padding: 20px 24px; box-sizing: border-box; }' +
            '.kg-metrics-row { display: flex; gap: 14px; margin-bottom: 20px; }' +
            '.kg-metric { flex: 1; background: #1E293B; border: 1px solid rgba(255,255,255,0.08); border-radius: 10px; padding: 14px 16px; }' +
            '.kg-metric-label { font-size: 12px; text-transform: uppercase; letter-spacing: 0.06em; color: #94A3B8; margin-bottom: 6px; }' +
            '.kg-metric-val { font-size: 20px; font-weight: 700; color: #F8FAFC; font-variant-numeric: tabular-nums; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-metric-val.is-green { color: #4ADE80; }' +
            '.kg-metric-val.is-red { color: #F87171; }' +
            '.kg-metric-val.is-amber { color: #FBBF24; }' +

            '.kg-actions-grid { display: flex; flex-wrap: wrap; gap: 12px; margin-bottom: 18px; }' +
            '.kg-btn { display: inline-flex; align-items: center; justify-content: center; gap: 8px; padding: 14px 20px; border-radius: 10px; font-size: 16px; font-weight: 600; background: #1E293B; color: #F8FAFC; border: 2px solid rgba(255,255,255,0.10); cursor: pointer; box-sizing: border-box; min-width: 170px; }' +
            '.kg-btn.is-danger { background: rgba(220,38,38,0.18); border-color: rgba(220,38,38,0.50); color: #FECACA; }' +
            '.kg-btn.is-success { background: rgba(22,163,74,0.18); border-color: rgba(22,163,74,0.50); color: #BBF7D0; }' +
            '.kg-btn.is-amber { background: rgba(217,119,6,0.18); border-color: rgba(217,119,6,0.50); color: #FDE68A; }' +
            '.kg-btn.is-primary { background: rgba(56,189,248,0.16); border-color: rgba(56,189,248,0.45); color: #E0F2FE; }' +
            '.kg-btn.is-small { padding: 9px 14px; font-size: 14px; min-width: auto; }' +
            '.kg-btn.focus { outline: none; border-color: #FFFFFF; background: #334155; color: #FFFFFF; transform: scale(1.02); }' +
            '.kg-btn.is-danger.focus { background: #DC2626; color: #FFFFFF; border-color: #FFFFFF; }' +
            '.kg-btn.is-success.focus { background: #16A34A; color: #FFFFFF; border-color: #FFFFFF; }' +
            '.kg-btn.is-amber.focus { background: #D97706; color: #FFFFFF; border-color: #FFFFFF; }' +

            '.kg-list { border: 1px solid rgba(255,255,255,0.08); border-radius: 10px; overflow: hidden; background: #131D33; }' +
            '.kg-row { display: flex; align-items: center; justify-content: space-between; padding: 12px 16px; border-bottom: 1px solid rgba(255,255,255,0.07); border-left: 3px solid transparent; cursor: pointer; }' +
            '.kg-row:last-child { border-bottom: none; }' +
            '.kg-row.focus { background: #1E293B; border-left-color: #38BDF8; outline: 2px solid #FFFFFF; outline-offset: -2px; }' +
            '.kg-row-main { flex: 1; min-width: 0; padding-right: 12px; }' +
            '.kg-row-title { font-size: 16px; font-weight: 600; color: #F8FAFC; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }' +
            '.kg-row-sub { font-size: 13px; color: #94A3B8; margin-top: 2px; font-variant-numeric: tabular-nums; }' +
            '.kg-row-state { font-size: 14px; font-weight: 700; padding: 5px 12px; border-radius: 6px; white-space: nowrap; }' +
            '.kg-row-state.is-blocked { background: rgba(220,38,38,0.18); color: #FCA5A5; }' +
            '.kg-row-state.is-open { background: rgba(22,163,74,0.18); color: #86EFAC; }' +

            '.kg-screen-stage { background: #090E1A; border: 1px solid rgba(255,255,255,0.10); border-radius: 10px; min-height: 320px; max-height: 430px; display: flex; align-items: center; justify-content: center; overflow: hidden; position: relative; }' +
            '.kg-screen-img { max-width: 100%; max-height: 420px; object-fit: contain; display: block; }' +
            '.kg-empty { padding: 34px 24px; text-align: center; color: #94A3B8; font-size: 16px; line-height: 1.5; }' +
            '.kg-empty-title { font-size: 20px; font-weight: 700; color: #F1F5F9; margin-bottom: 8px; }' +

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

            '.kg-footer { padding: 10px 24px; border-top: 1px solid rgba(255,255,255,0.08); font-size: 13px; color: #64748B; display: flex; justify-content: space-between; font-variant-numeric: tabular-nums; }';

        var style = document.createElement('style');
        style.id = 'kg-lampa-styles';
        style.type = 'text/css';
        style.appendChild(document.createTextNode(css));
        document.head.appendChild(style);
    }

    // =========================================================================
    // 8. PIN GATE & FULL D-PAD REMOTE CONTROLLER
    // =========================================================================

    var activeOverlay = null;
    var activeModalMode = ''; // '' | 'pin' | 'panel'
    var currentTab = 'phone'; // 'phone' | 'apps' | 'screen' | 'pc' | 'chat'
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
        if (state.child.liveStreamActive) {
            setChildLiveStream(false);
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
        var nodes = container.querySelectorAll('.kg-focusable');
        var i;
        for (i = 0; i < nodes.length; i++) {
            focusItems.push(nodes[i]);
        }
        var targetIdx = 0;
        if (preferredSelector) {
            var pref = container.querySelector(preferredSelector);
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

    // Physical remote number keys + safe Back/Escape fallback so user is never trapped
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
        // Fallback escape for Escape (27), Tizen Return (10009), WebOS Back (461)
        if ((code === 27 || code === 10009 || code === 461) && (nowMs() - modalOpenedAtMs > 350)) {
            try {
                var curCtrl = root.Lampa && root.Lampa.Controller && root.Lampa.Controller.enabled ? root.Lampa.Controller.enabled() : null;
                if (!curCtrl || (curCtrl.name !== 'kidsguard_pin' && curCtrl.name !== 'kidsguard_panel')) {
                    closeActiveOverlay();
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

    function openEntryFlow() {
        var now = nowMs();
        // Never toggle-close on duplicate hover:enter + click from Lampa.Head
        if (activeOverlay || (now - lastOpenTriggerMs < 500)) {
            return;
        }
        lastOpenTriggerMs = now;
        prevControllerName = getCurrentLampaController();
        hydrateStateFromStorage();
        var pin = getConfiguredTvPin();
        if (pin && pin.length > 0) {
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
            activeOverlay.className = 'kg-overlay';
            document.body.appendChild(activeOverlay);
        }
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
                    if (nowMs() - modalOpenedAtMs < 350) return;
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
                '<div class="kg-pin-sub">' + (pinError ? 'Неверный PIN-код. Попробуйте снова.' : 'Защита родительской панели от ребёнка') + '</div>' +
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
                grid.appendChild(btn);
            })(keys[i]);
        }
        collectFocusables(activeOverlay, null);
        if (prevIdx >= 0 && prevIdx < focusItems.length) {
            applyFocus(prevIdx);
        }
    }

    // =========================================================================
    // 9. MAIN 5-TAB PARENT DASHBOARD PANEL
    // =========================================================================

    function openDashboardPanel() {
        activeModalMode = 'panel';
        modalOpenedAtMs = nowMs();
        state.unreadAlerts = 0;
        hydrateStateFromStorage();
        updateHeadBadge();

        if (!activeOverlay) {
            activeOverlay = document.createElement('div');
            activeOverlay.className = 'kg-overlay';
            document.body.appendChild(activeOverlay);
        }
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
                    if (nowMs() - modalOpenedAtMs < 350) return;
                    closeActiveOverlay();
                }
            });
            root.Lampa.Controller.toggle('kidsguard_panel');
            activateControllerDeferred('kidsguard_panel');
        }
    }

    function openLampaInput(title, currentValue, onDone) {
        if (!root.Lampa || !root.Lampa.Input || typeof root.Lampa.Input.edit !== 'function') {
            showLampaToast('Введите значение в Настройки → KidsGuard');
            return;
        }
        if (isInputOpen) return;

        isInputOpen = true;
        var cancelledByBack = false;
        var finished = false;

        // Hide our overlay while Lampa's native keyboard is open so it is never covered or trapped
        if (activeOverlay) {
            activeOverlay.style.display = 'none';
        }

        function restoreAfterInput(shouldSubmit, valueStr) {
            if (finished) return;
            finished = true;
            clearInputWatcher();

            if (activeOverlay && activeModalMode === 'panel') {
                activeOverlay.style.display = 'flex';
            }
            // Wait 80ms so Lampa's input.js back() finishes toggling settings_component, then reclaim panel focus
            setTimeout(function () {
                if (activeModalMode === 'panel' && root.Lampa && root.Lampa.Controller) {
                    try {
                        root.Lampa.Controller.toggle('kidsguard_panel');
                    } catch (e) {}
                }
            }, 80);

            if (shouldSubmit && typeof onDone === 'function') {
                onDone(trimStr(valueStr));
            }
        }

        var kb = null;
        try {
            kb = root.Lampa.Input.edit({
                title: title,
                value: currentValue || '',
                free: true,
                nosave: true
            }, function (newVal) {
                setTimeout(function () {
                    restoreAfterInput(!cancelledByBack, newVal);
                }, 10);
            });
        } catch (err) {
            restoreAfterInput(false, '');
            return;
        }

        // Lampa calls Input.edit callback on BOTH Enter and Back; detect Back so user exits cleanly without sending
        if (kb && kb.listener && typeof kb.listener.follow === 'function') {
            try {
                kb.listener.follow('back', function () {
                    cancelledByBack = true;
                });
            } catch (e2) {}
        }

        // Safety watcher: if Lampa keyboard closes via system back without firing callback, restore panel automatically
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

    function openKidsGuardSettings() {
        closeActiveOverlay();
        try {
            if (root.Lampa && root.Lampa.Settings && typeof root.Lampa.Settings.create === 'function') {
                root.Lampa.Settings.create('kidsguard');
                return;
            }
        } catch (e) {}
        showLampaToast('Откройте Настройки → KidsGuard');
    }

    function switchTab(tabId) {
        if (currentTab === 'screen' && tabId !== 'screen' && state.child.liveStreamActive) {
            setChildLiveStream(false);
        }
        currentTab = tabId;
        if (tabId === 'pc') {
            requestPcSync();
        } else if (tabId === 'apps' && state.child.apps.length === 0) {
            sendChildCommand('REQUEST_APPS', '');
        } else if (tabId === 'chat') {
            state.unreadAlerts = 0;
            updateHeadBadge();
        }
        renderDashboard('.kg-tab[data-tab="' + tabId + '"]');
    }

    function renderDashboard(preferredFocusSelector) {
        if (!activeOverlay || activeModalMode !== 'panel') return;

        var activeEl = focusItems[focusIndex];
        var savedKey = activeEl ? activeEl.getAttribute('data-focus-key') : '';

        var connectedCount = getConnectedBrokerCount();
        var brokerLabel = connectedCount > 0
            ? ('Канал: ' + (state.brokers.emqx ? 'EMQX' : '') + (state.brokers.emqx && state.brokers.hivemq ? ' + ' : '') + (state.brokers.hivemq ? 'HiveMQ' : ''))
            : 'Подключение к облаку…';

        var childChipClass = state.child.isLocked ? 'is-red' : (state.child.online ? 'is-green' : 'is-amber');
        var childChipText = state.child.isLocked
            ? 'Экран заблокирован'
            : (state.child.online ? (state.child.screenOn ? 'Ребёнок активен' : 'Режим ожидания') : 'Нет связи с телефоном');

        var html = '' +
            '<div class="kg-panel">' +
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
                        '<div class="kg-btn is-small kg-focusable" data-focus-key="btn-settings" id="kg-btn-settings">Настройки</div>' +
                        '<div class="kg-btn is-small kg-focusable" data-focus-key="btn-close" id="kg-btn-close">Закрыть</div>' +
                    '</div>' +
                '</div>' +
                '<div class="kg-tabs" id="kg-tabs"></div>' +
                '<div class="kg-body" id="kg-body"></div>' +
                '<div class="kg-footer">' +
                    '<span>' + escapeHtml(brokerLabel) + '</span>' +
                    '<span>KidsGuard Lampa v' + PLUGIN_VERSION + ' • Назад — выход</span>' +
                '</div>' +
            '</div>';

        activeOverlay.innerHTML = html;

        // Top buttons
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

        // Tabs
        var tabsContainer = document.getElementById('kg-tabs');
        var tabs = [
            { id: 'phone', label: 'Телефон' },
            { id: 'apps', label: 'Программы (' + state.child.apps.length + ')' },
            { id: 'screen', label: 'Экран' },
            { id: 'pc', label: 'ПК Windows' },
            { id: 'chat', label: 'Чат и Тревоги' + (state.events.length > 0 ? ' (' + state.events.length + ')' : '') }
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

        // Body content per tab
        var bodyEl = document.getElementById('kg-body');
        if (currentTab === 'phone') renderPhoneTab(bodyEl);
        else if (currentTab === 'apps') renderAppsTab(bodyEl);
        else if (currentTab === 'screen') renderScreenTab(bodyEl);
        else if (currentTab === 'pc') renderPcTab(bodyEl);
        else if (currentTab === 'chat') renderChatTab(bodyEl);

        var selector = preferredFocusSelector || (savedKey ? '[data-focus-key="' + savedKey + '"]' : null);
        collectFocusables(activeOverlay, selector);
    }

    function createActionButton(parent, label, extraClass, focusKey, handler) {
        var btn = document.createElement('div');
        btn.className = 'kg-btn kg-focusable ' + (extraClass || '');
        if (focusKey) btn.setAttribute('data-focus-key', focusKey);
        btn.innerHTML = escapeHtml(label);
        btn.kgAction = handler;
        btn.onclick = handler;
        parent.appendChild(btn);
        return btn;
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
        createActionButton(box, 'Открыть настройки KidsGuard', '', 'btn-open-cfg', openKidsGuardSettings);
    }

    function renderPhoneTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        var ch = state.child;
        var batText = ch.battery >= 0 ? (ch.battery + '%') : '—';
        var batClass = ch.battery >= 0 && ch.battery <= 20 ? 'is-red' : (ch.battery >= 50 ? 'is-green' : '');
        var lockText = ch.isLocked ? 'ЗАБЛОКИРОВАН' : 'ОТКРЫТ';
        var lockClass = ch.isLocked ? 'is-red' : 'is-green';

        container.innerHTML = '' +
            '<div class="kg-metrics-row">' +
                '<div class="kg-metric"><div class="kg-metric-label">Статус телефона</div><div class="kg-metric-val ' + (ch.online ? 'is-green' : 'is-amber') + '">' + (ch.online ? (ch.screenOn ? 'Онлайн (активен)' : 'Онлайн (сон)') : 'Оффлайн') + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Батарея</div><div class="kg-metric-val ' + batClass + '">' + escapeHtml(batText) + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Блокировка</div><div class="kg-metric-val ' + lockClass + '">' + lockText + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Активное окно</div><div class="kg-metric-val">' + escapeHtml(ch.activeApp || '—') + '</div></div>' +
            '</div>' +
            '<div class="kg-actions-grid" id="kg-phone-actions"></div>' +
            '<div style="font-size:14px; color:#94A3B8; font-variant-numeric:tabular-nums;">Последний контакт: ' + escapeHtml(formatAgo(ch.lastContactMs)) + (ch.pendingCmd ? ' • ' + escapeHtml(ch.pendingCmd) : '') + '</div>';

        var actions = document.getElementById('kg-phone-actions');
        createActionButton(
            actions,
            ch.isLocked ? 'Разблокировать экран' : 'Заблокировать экран',
            ch.isLocked ? 'is-success' : 'is-danger',
            'btn-phone-lock',
            function () { setChildScreenLock(!state.child.isLocked); }
        );
        createActionButton(actions, 'Громкая сирена', 'is-amber', 'btn-phone-siren', triggerChildSiren);
        createActionButton(actions, 'Разбудить / Обновить', 'is-primary', 'btn-phone-wake', wakeAndRefreshChild);
        createActionButton(actions, 'Снимок экрана', '', 'btn-phone-shot', function () {
            switchTab('screen');
            requestChildScreenshot();
        });
        createActionButton(actions, 'Написать ребёнку', '', 'btn-phone-msg', function () {
            openLampaInput('Сообщение для ' + state.child.name, '', function (val) {
                if (val) sendChildChat(val);
            });
        });
    }

    function renderAppsTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        container.innerHTML = '<div class="kg-actions-grid" id="kg-apps-toolbar"></div><div id="kg-apps-list"></div>';
        var tb = document.getElementById('kg-apps-toolbar');
        createActionButton(tb, 'Все программы', state.child.appsFilter === 'all' ? 'is-primary is-small' : 'is-small', 'btn-apps-all', function () {
            state.child.appsFilter = 'all';
            renderDashboard('[data-focus-key="btn-apps-all"]');
        });
        createActionButton(tb, 'Только заблокированные', state.child.appsFilter === 'blocked' ? 'is-danger is-small' : 'is-small', 'btn-apps-blocked', function () {
            state.child.appsFilter = 'blocked';
            renderDashboard('[data-focus-key="btn-apps-blocked"]');
        });
        createActionButton(tb, 'Обновить список', 'is-small', 'btn-apps-refresh', function () {
            sendChildCommand('REQUEST_APPS', '');
            showLampaToast('Запрошен список приложений ребёнка…');
        });

        var listWrap = document.getElementById('kg-apps-list');
        var filtered = [];
        var i;
        for (i = 0; i < state.child.apps.length; i++) {
            if (state.child.appsFilter === 'blocked' && !state.child.apps[i].isBlocked) continue;
            filtered.push(state.child.apps[i]);
        }

        if (filtered.length === 0) {
            listWrap.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Список приложений пуст</div><div>Нажмите «Обновить список», чтобы загрузить установленные программы с телефона ребёнка.</div></div>';
            return;
        }

        var listEl = document.createElement('div');
        listEl.className = 'kg-list';
        var limit = Math.min(filtered.length, 60);
        for (i = 0; i < limit; i++) {
            (function (app) {
                var row = document.createElement('div');
                row.className = 'kg-row kg-focusable';
                row.setAttribute('data-focus-key', 'app-' + app.packageName);
                row.innerHTML = '' +
                    '<div class="kg-row-main">' +
                        '<div class="kg-row-title">' + escapeHtml(app.appName) + '</div>' +
                        '<div class="kg-row-sub">' + escapeHtml(app.packageName) + (app.usedMinutesToday > 0 ? ' • Сегодня: ' + app.usedMinutesToday + ' мин' : '') + '</div>' +
                    '</div>' +
                    '<div class="kg-row-state ' + (app.isBlocked ? 'is-blocked' : 'is-open') + '">' + (app.isBlocked ? 'ЗАБЛОКИРОВАНО' : 'РАЗРЕШЕНО') + '</div>';
                var act = function () { toggleChildAppBlock(app.packageName); };
                row.kgAction = act;
                row.onclick = act;
                listEl.appendChild(row);
            })(filtered[i]);
        }
        listWrap.appendChild(listEl);
    }

    function renderScreenTab(container) {
        if (!normalizeCode(getConfiguredChildCode())) {
            renderUnpairedEmpty(container);
            return;
        }
        var ch = state.child;
        container.innerHTML = '' +
            '<div class="kg-actions-grid" id="kg-screen-actions"></div>' +
            '<div class="kg-screen-stage" id="kg-screen-stage"></div>' +
            '<div style="font-size:13px; color:#94A3B8; margin-top:10px; font-variant-numeric:tabular-nums;">' +
                (ch.screenReceivedAtMs > 0
                    ? ('Кадр получен в ' + formatClock(ch.screenReceivedAtMs) + ' • Окно: ' + escapeHtml(ch.screenAppName))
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
        } else {
            stage.innerHTML = '<div class="kg-empty"><div class="kg-empty-title">Нет активного кадра</div><div>Экран ребёнка появится здесь сразу после получения скриншота.</div></div>';
        }
    }

    function renderPcTab(container) {
        var pc = state.pc;
        container.innerHTML = '' +
            '<div class="kg-metrics-row">' +
                '<div class="kg-metric"><div class="kg-metric-label">Windows ПК (' + escapeHtml(getConfiguredPcRoom()) + ')</div><div class="kg-metric-val ' + (pc.online ? 'is-green' : 'is-amber') + '">' + (pc.online ? escapeHtml(pc.pcName) : 'Оффлайн') + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Полная блокировка ПК</div><div class="kg-metric-val ' + (pc.fullLocked ? 'is-red' : 'is-green') + '">' + (pc.fullLocked ? 'ЗАБЛОКИРОВАН' : 'РАЗРЕШЁН') + '</div></div>' +
                '<div class="kg-metric"><div class="kg-metric-label">Активное окно / Пользователь</div><div class="kg-metric-val">' + escapeHtml((pc.activeUser ? pc.activeUser + ': ' : '') + (pc.activeWindow || '—')) + '</div></div>' +
            '</div>' +
            (pc.authError ? '<div style="margin-bottom:14px; padding:10px 14px; border-radius:8px; background:rgba(220,38,38,0.16); border:1px solid rgba(220,38,38,0.45); color:#FCA5A5; font-size:14px;">Ошибка пароля панели ПК: ' + escapeHtml(pc.authError) + ' — проверьте пароль в Настройки → KidsGuard.</div>' : '') +
            '<div class="kg-actions-grid" id="kg-pc-actions"></div>' +
            '<div id="kg-pc-content"></div>';

        var actions = document.getElementById('kg-pc-actions');
        createActionButton(
            actions,
            pc.fullLocked ? 'Разблокировать ПК' : 'Полная блокировка ПК',
            pc.fullLocked ? 'is-success' : 'is-danger',
            'btn-pc-lock',
            togglePcFullLock
        );
        createActionButton(actions, 'Снимок экрана ПК', 'is-primary', 'btn-pc-screen', requestPcScreen);
        createActionButton(actions, 'Обновить статус ПК', '', 'btn-pc-sync', requestPcSync);
        createActionButton(actions, 'Сообщение на ПК', '', 'btn-pc-chat', function () {
            openLampaInput('Сообщение на экран Windows ПК', '', function (val) {
                if (val) sendPcChat(val);
            });
        });

        var content = document.getElementById('kg-pc-content');

        if (pc.screenBase64) {
            var src = pc.screenBase64.indexOf('data:image') === 0 ? pc.screenBase64 : ('data:image/jpeg;base64,' + pc.screenBase64);
            var scrBox = document.createElement('div');
            scrBox.className = 'kg-screen-stage';
            scrBox.style.marginBottom = '16px';
            scrBox.style.minHeight = '220px';
            scrBox.innerHTML = '<img class="kg-screen-img" style="max-height:300px;" src="' + src + '" alt="Экран ПК" />';
            content.appendChild(scrBox);
        }

        if (pc.entries.length === 0) {
            var empty = document.createElement('div');
            empty.className = 'kg-empty';
            empty.innerHTML = '<div class="kg-empty-title">Правила ПК пока не получены</div><div>Убедитесь, что ПК включён и в «Настройки → KidsGuard» указан верный код комнаты (' + escapeHtml(getConfiguredPcRoom()) + ').</div>';
            content.appendChild(empty);
            return;
        }

        var listEl = document.createElement('div');
        listEl.className = 'kg-list';
        var i;
        for (i = 0; i < pc.entries.length; i++) {
            (function (ent) {
                var row = document.createElement('div');
                row.className = 'kg-row kg-focusable';
                row.setAttribute('data-focus-key', 'pcrule-' + ent.name);
                row.innerHTML = '' +
                    '<div class="kg-row-main">' +
                        '<div class="kg-row-title">' + escapeHtml(ent.name) + '</div>' +
                        '<div class="kg-row-sub">' + escapeHtml(ent.text || (ent.enabled ? 'Правило активно' : 'Доступ открыт')) + '</div>' +
                    '</div>' +
                    '<div class="kg-row-state ' + (ent.enabled ? 'is-blocked' : 'is-open') + '">' + (ent.enabled ? 'ЗАБЛОКИРОВАНО' : 'ОТКРЫТО') + '</div>';
                var act = function () { togglePcRule(ent.name); };
                row.kgAction = act;
                row.onclick = act;
                listEl.appendChild(row);
            })(pc.entries[i]);
        }
        content.appendChild(listEl);
    }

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

    // =========================================================================
    // 10. LAMPA HOST INTEGRATION (Lampa.Head + Lampa.SettingsApi)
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
        if (document.getElementById('kg-lampa-head-btn')) return;

        var actionsRoot = document.querySelector('.head__actions');
        if (!actionsRoot) return;

        var btn = document.createElement('div');
        btn.id = 'kg-lampa-head-btn';
        btn.className = 'head__action selector kg-head-btn';
        btn.setAttribute('title', 'KidsGuard Parent');
        btn.innerHTML = SHIELD_SVG + '<span class="kg-head-dot"></span>';

        var openHandler = function (ev) {
            if (ev && ev.stopPropagation) ev.stopPropagation();
            openEntryFlow();
        };

        // Lampa Head converts clicks/taps/OK into 'hover:enter' on .selector elements;
        // binding BOTH hover:enter and click caused double-trigger flash-close!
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

            api.addParam({
                component: 'kidsguard',
                param: {
                    name: STORAGE_KEYS.PC_PASSWORD,
                    type: 'input',
                    values: '',
                    default: ''
                },
                field: {
                    name: 'Пароль панели Windows ПК',
                    description: 'Пароль для изменения правил и полной блокировки ПК'
                },
                onChange: function (val) {
                    setStorage(STORAGE_KEYS.PC_PASSWORD, trimStr(val));
                }
            });

            api.addParam({
                component: 'kidsguard',
                param: {
                    name: STORAGE_KEYS.TV_PIN,
                    type: 'input',
                    values: '',
                    default: '0000'
                },
                field: {
                    name: 'PIN-код входа в панель на ТВ',
                    description: 'Защита от ребёнка (по умолчанию 0000; оставьте пустым, чтобы отключить)'
                },
                onChange: function (val) {
                    setStorage(STORAGE_KEYS.TV_PIN, trimStr(val));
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
                    name: 'Открыть панель KidsGuard сейчас',
                    description: 'Быстрый переход к управлению телефоном ребёнка и Windows ПК'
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
                    description: 'Родительский контроль телефона ребёнка и Windows ПК прямо с пульта Lampa',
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

    var initialized = false;
    function initPlugin() {
        if (initialized) return;
        initialized = true;

        hydrateStateFromStorage();
        injectStyles();
        registerPluginManifest();
        registerLampaSettings();
        mountHeadButton();

        // Retry head button mount briefly if DOM head renders slightly later on slow Smart TVs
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

    // Boot hook for Lampa TV / Web
    if (typeof window !== 'undefined' && root.Lampa) {
        if (!window[PLUGIN_ID]) {
            window[PLUGIN_ID] = true;
            if (window.appready) {
                initPlugin();
            } else if (root.Lampa.Listener && typeof root.Lampa.Listener.follow === 'function') {
                root.Lampa.Listener.follow('app', function (e) {
                    if (e && e.type === 'ready') {
                        initPlugin();
                    }
                });
            } else {
                setTimeout(initPlugin, 1000);
            }
        }
    }

    // Expose testable API for Node.js verification and debugging
    var exported = {
        VERSION: PLUGIN_VERSION,
        TOPIC_V34: TOPIC_V34,
        TOPIC_V33: TOPIC_V33,
        MqttCodec: MqttCodec,
        utf8Encode: utf8Encode,
        utf8Decode: utf8Decode,
        normalizeCode: normalizeCode,
        formatPairingCode: formatPairingCode,
        state: state,
        openPanel: openEntryFlow,
        handleIncomingMqtt: handleIncomingMqtt,
        setChildScreenLock: setChildScreenLock,
        sendPcCommand: sendPcCommand,
        initPlugin: initPlugin
    };

    if (typeof module !== 'undefined' && module.exports) {
        module.exports = exported;
    } else if (typeof window !== 'undefined') {
        window.KidsGuardLampa = exported;
    }
})(typeof window !== 'undefined' ? window : global);
