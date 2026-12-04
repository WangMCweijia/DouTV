(() => {
  var __create = Object.create;
  var __defProp = Object.defineProperty;
  var __defProps = Object.defineProperties;
  var __getOwnPropDesc = Object.getOwnPropertyDescriptor;
  var __getOwnPropDescs = Object.getOwnPropertyDescriptors;
  var __getOwnPropNames = Object.getOwnPropertyNames;
  var __getOwnPropSymbols = Object.getOwnPropertySymbols;
  var __getProtoOf = Object.getPrototypeOf;
  var __hasOwnProp = Object.prototype.hasOwnProperty;
  var __propIsEnum = Object.prototype.propertyIsEnumerable;
  var __pow = Math.pow;
  var __defNormalProp = (obj, key, value) => key in obj ? __defProp(obj, key, { enumerable: true, configurable: true, writable: true, value }) : obj[key] = value;
  var __spreadValues = (a, b) => {
    for (var prop in b || (b = {}))
      if (__hasOwnProp.call(b, prop))
        __defNormalProp(a, prop, b[prop]);
    if (__getOwnPropSymbols)
      for (var prop of __getOwnPropSymbols(b)) {
        if (__propIsEnum.call(b, prop))
          __defNormalProp(a, prop, b[prop]);
      }
    return a;
  };
  var __spreadProps = (a, b) => __defProps(a, __getOwnPropDescs(b));
  var __esm = (fn, res, err) => function __init() {
    if (err) throw err[0];
    try {
      return fn && (res = (0, fn[__getOwnPropNames(fn)[0]])(fn = 0)), res;
    } catch (e) {
      throw err = [e], e;
    }
  };
  var __commonJS = (cb, mod) => function __require() {
    try {
      return mod || (0, cb[__getOwnPropNames(cb)[0]])((mod = { exports: {} }).exports, mod), mod.exports;
    } catch (e) {
      throw mod = 0, e;
    }
  };
  var __copyProps = (to, from, except, desc) => {
    if (from && typeof from === "object" || typeof from === "function") {
      for (let key of __getOwnPropNames(from))
        if (!__hasOwnProp.call(to, key) && key !== except)
          __defProp(to, key, { get: () => from[key], enumerable: !(desc = __getOwnPropDesc(from, key)) || desc.enumerable });
    }
    return to;
  };
  var __toESM = (mod, isNodeMode, target) => (target = mod != null ? __create(__getProtoOf(mod)) : {}, __copyProps(
    // If the importer is in node compatibility mode or this is not an ESM
    // file that has been converted to a CommonJS file using a Babel-
    // compatible transform (i.e. "__esModule" has not been set), then set
    // "default" to the CommonJS "module.exports" for node compatibility.
    isNodeMode || !mod || !mod.__esModule ? __defProp(target, "default", { value: mod, enumerable: true }) : target,
    mod
  ));
  var __publicField = (obj, key, value) => __defNormalProp(obj, typeof key !== "symbol" ? key + "" : key, value);
  var __async = (__this, __arguments, generator) => {
    return new Promise((resolve, reject) => {
      var fulfilled = (value) => {
        try {
          step(generator.next(value));
        } catch (e) {
          reject(e);
        }
      };
      var rejected = (value) => {
        try {
          step(generator.throw(value));
        } catch (e) {
          reject(e);
        }
      };
      var step = (x2) => x2.done ? resolve(x2.value) : Promise.resolve(x2.value).then(fulfilled, rejected);
      step((generator = generator.apply(__this, __arguments)).next());
    });
  };

  // polyfill.js
  var require_polyfill = __commonJS({
    "polyfill.js"(exports) {
      (function(G2) {
        if (typeof G2.TextDecoder === "undefined") {
          G2.TextDecoder = function() {
          };
          G2.TextDecoder.prototype.decode = function(buf) {
            var bytes = new Uint8Array(buf && buf.buffer ? buf.buffer : buf);
            var out = "";
            var i = 0;
            while (i < bytes.length) {
              var c = bytes[i++];
              if (c < 128) {
                out += String.fromCharCode(c);
              } else if (c < 224) {
                out += String.fromCharCode((c & 31) << 6 | bytes[i++] & 63);
              } else if (c < 240) {
                out += String.fromCharCode(
                  (c & 15) << 12 | (bytes[i++] & 63) << 6 | bytes[i++] & 63
                );
              } else {
                var cp = (c & 7) << 18 | (bytes[i++] & 63) << 12 | (bytes[i++] & 63) << 6 | bytes[i++] & 63;
                cp -= 65536;
                out += String.fromCharCode(55296 + (cp >> 10), 56320 + (cp & 1023));
              }
            }
            return out;
          };
        }
        if (typeof G2.TextEncoder === "undefined") {
          G2.TextEncoder = function() {
          };
          G2.TextEncoder.prototype.encode = function(str) {
            var out = [];
            for (var i = 0; i < str.length; i++) {
              var c = str.charCodeAt(i);
              if (c < 128) {
                out.push(c);
              } else if (c < 2048) {
                out.push(192 | c >> 6, 128 | c & 63);
              } else if (c >= 55296 && c <= 56319) {
                var c2 = str.charCodeAt(++i);
                var cp = 65536 + (c - 55296 << 10) + (c2 - 56320);
                out.push(
                  240 | cp >> 18,
                  128 | cp >> 12 & 63,
                  128 | cp >> 6 & 63,
                  128 | cp & 63
                );
              } else {
                out.push(224 | c >> 12, 128 | c >> 6 & 63, 128 | c & 63);
              }
            }
            return new Uint8Array(out);
          };
        }
        if (typeof G2.Buffer === "undefined") {
          G2.Buffer = {
            from: function(v) {
              if (typeof v === "string") return new G2.TextEncoder().encode(v);
              return new Uint8Array(v);
            },
            isView: function(v) {
              return typeof ArrayBuffer !== "undefined" && ArrayBuffer.isView(v);
            }
          };
        }
        if (typeof G2.crypto === "undefined") {
          G2.crypto = {};
        }
        if (typeof G2.crypto.getRandomValues === "undefined") {
          G2.crypto.getRandomValues = function(arr) {
            for (var i = 0; i < arr.length; i++) arr[i] = Math.floor(Math.random() * 256);
            return arr;
          };
        }
      })(typeof window !== "undefined" ? window : exports);
    }
  });

  // node_modules/abogus/dist/index.js
  function z(n3) {
    return new F().update(n3).digest();
  }
  function M(n3, e) {
    let t = Math.min(e.length, 256);
    if (t === 0) throw new Error("rc4DouYin: key must not be empty");
    let r = new Uint8Array(256);
    for (let s = 0; s < 256; s++) r[s] = 255 - s;
    let o = 0;
    for (let s = 0; s < 256; s++) {
      let c = r[s];
      o = o * (c + 1) + e[s % t] & 255;
      let u = r[o];
      r[s] = u, r[o] = c;
    }
    let a = new Uint8Array(n3.length), i = 0;
    o = 0;
    for (let s = 0; s < n3.length; s++) {
      i = i + 1 & 255, o = o + r[i] & 255;
      let c = r[i], u = r[o];
      r[i] = u, r[o] = c, a[s] = n3[s] ^ r[c + u & 255];
    }
    return a;
  }
  function R(n3) {
    let e = new Uint8Array(n3.length * 2), t = 0;
    for (let r = 0; r < n3.length; r++) {
      let o = n3.charCodeAt(r);
      o & 65280 ? (e[t++] = o >> 8, e[t++] = o & 255) : e[t++] = o;
    }
    return e.subarray(0, t);
  }
  function y(n3, e) {
    let t = e - n3;
    if (t <= 0) return n3;
    let r = globalThis.crypto;
    if (r == null ? void 0 : r.getRandomValues) {
      let o = new Uint32Array(1), a = Math.floor(4294967296 / t) * t, i;
      do
        r.getRandomValues(o), i = o[0];
      while (i >= a);
      return n3 + i % t;
    }
    return n3 + Math.floor(Math.random() * t);
  }
  function j(n3) {
    if (!n3) return;
    let [e] = n3.split(";"), t = e.indexOf("=");
    if (t !== -1) return { name: e.slice(0, t).trim(), value: e.slice(t + 1).trim() };
  }
  function E(n3) {
    return w.hash(n3);
  }
  function I(n3) {
    let e = typeof n3 == "string" ? Buffer.from(n3, "utf8") : n3;
    return new Uint8Array(z(e));
  }
  function C(n3, e, t, r) {
    for (let o = 0; o < r; o++) n3[e + o] = Math.floor(t / __pow(2, 8 * o)) & 255;
  }
  function Oe(n3, e) {
    let t = new Uint8Array(Math.ceil(n3.length / 3) * 4), r = 0;
    for (let o = 0; o < n3.length; o += 3) if (o + 2 < n3.length) {
      let a = e() * 1e3 & 255, i = n3[o], s = n3[o + 1], c = n3[o + 2];
      t[r++] = a & 145 | i & 110, t[r++] = a & 66 | s & 189, t[r++] = a & 44 | c & 211, t[r++] = i & 145 | s & 66 | c & 44;
    } else t[r++] = n3[o], n3[o + 1] && (t[r++] = n3[o + 1]);
    return t.subarray(0, r);
  }
  function Fe(n3, e) {
    var _a;
    return (e() * 40 >> 0) + ((_a = Te[n3.browser]) != null ? _a : Le);
  }
  function Me(n3, e) {
    if (n3.random[4] & 64) {
      let r = e() * 109 >> 0;
      return r + 110 + r % 2;
    }
    let t = e() * 240 >> 0;
    return t > 109 ? t + t % 2 + 1 : t;
  }
  function Re(n3, e) {
    let t = e() * 255 >> 0 & 77;
    return n3.permissions.own && (n3.permissions.own === "granted" && (t |= Ie), n3.permissions.sealed && (t |= je)), n3.permissions.proto && (n3.permissions.proto === "grnated" && (t |= Ee), n3.permissions.sealed && (t |= Pe)), t;
  }
  function G(n3, e, t, r) {
    let o = r() * 65535, a = o & 255, i = o >> 8 & 255;
    return e === 1 && (i = Fe(t, r)), e === 2 && (a = Me(t, r), i = Re(t, r)), Uint8Array.from([a & 170 | n3[0] & 85, a & 85 | n3[0] & 170, i & 170 | n3[1] & 85, i & 85 | n3[1] & 170]);
  }
  function _e(n3, e, t) {
    let r = e.split(".").map((o) => ~~Number(o));
    return Uint8Array.from([...G([r[0], r[1]], 0, n3, t), ...G([r[2], r[3]], 2, n3, t)]);
  }
  function Ge(n3) {
    return n3 > 10745 ? 3 : n3 > 1283 ? 4 : n3 > 139 ? 5 : 6;
  }
  function _(n3, e, t, r, o, a) {
    let i = e, s = n3[i];
    for (; s === t; ) i += 1, s = i < n3.length ? n3[i] : r;
    return o & a ? t : s;
  }
  function Ve(n3) {
    let { innerWidth: e, innerHeight: t, outerWidth: r, outerHeight: o } = n3.viewport, { availWidth: a, availHeight: i, width: s, height: c } = n3.screen;
    return [e >> 0, t >> 0, r >> 0, o >> 0, a >> 0, i >> 0, s >> 0, c >> 0, n3.platform].join("|");
  }
  function Ne(n3, e, t) {
    let r = D(e), o = new Uint8Array([t >> 8, t & 255, n3.track & 255]), a = M(r, o);
    return we.encode(a);
  }
  function He(n3, e, t) {
    let r = Ne(n3, n3.userAgent.trim(), n3.probe);
    return { params: I(I(e + Y)), body: I(I(t + Y)), probe: I(r) };
  }
  function We(n3, e, t) {
    let { env: r, now: o, initAt: a, counter: i } = n3, s = Array.from({ length: Ce }).fill(0), c = He(r, e, t);
    s[m.marker] = 41, s[m.timeBucket] = (Date.now() - ve) / 1e3 / 60 / 60 / 24 / 14 >> 0;
    let u = a > 0 ? a - 1 : 1e3;
    s[m.ink] = u, s[m.counterBucket] = Ge(i), s[m.elapsed] = a > 0 ? o - a + 3 & 255 : 2, C(s, m.now, o, 6), C(s, m.probe, r.probe, 2);
    let [f, d, p, l, b] = r.random;
    return C(s, m.randomFlags, b, 2), s[m.randomValues] = f, s[m.randomValues + 1] = d, s[m.randomValues + 2] = p, s[m.randomValues + 3] = l, C(s, m.track, r.track, 4), s[m.tampered] = r.tampered ? 3 : 12, s[m.paramsHash] = c.params[9], s[m.paramsHash + 1] = c.params[18], s[m.paramsScanStart] = 3, s[m.paramsScanResult] = _(c.params, s[m.paramsScanStart], 11, 12, b, 2), s[m.bodyHash] = c.body[10], s[m.bodyHash + 1] = c.body[19], s[m.bodyScanStart] = 4, s[m.bodyScanResult] = _(c.body, s[m.bodyScanStart], 8, 9, b, 4), s[m.probeHash] = c.probe[11], s[m.probeHash + 1] = c.probe[21], s[m.probeScanStart] = 5, s[m.probeScanResult] = _(c.probe, s[m.probeScanStart], 12, 13, b, 8), C(s, m.inkBytes, u, 6), C(s, m.pageId, r.pageId, 4), C(s, m.aid, r.aid, 4), s;
  }
  function qe(n3, e, t = "") {
    let { env: r, now: o, rng: a } = n3, i = We(n3, e, t), s = R(Ve(r)), c = R(`${o + 3 & 255},`);
    i[m.fingerprintLength] = s.length & 255, i[m.fingerprintLength + 1] = s.length >> 8 & 255, i[m.markerLength] = c.length & 255, i[m.markerLength + 1] = c.length >> 8 & 255;
    let u = _e(r, Se, a), f = [...u, ...Be.map((p) => i[p])].reduce((p, l) => p ^ l, 0);
    return { plain: Uint8Array.from([...De.map((p) => i[p]), ...s, ...c, f & 255]), versionBlock: u };
  }
  function Q(n3, e = "", t = {}) {
    var _a;
    let { env: r = {}, initAt: o, counter: a = 1, rng: i = Math.random } = t, s = __spreadProps(__spreadValues(__spreadValues({}, P), r), { screen: __spreadValues(__spreadValues({}, P.screen), r.screen), viewport: __spreadValues(__spreadValues({}, P.viewport), r.viewport), permissions: __spreadValues(__spreadValues({}, P.permissions), r.permissions) }), c = (_a = t.now) != null ? _a : Date.now(), u = typeof n3 == "string" ? n3 : new URLSearchParams(n3).toString(), { plain: f, versionBlock: d } = qe({ env: s, now: c, initAt: o != null ? o : c, counter: a, rng: i }, u, e), p = G(Ue, 1, s, i), l = Oe(f, i), b = M(Uint8Array.from([...d, ...l]), ke);
    return Ae.encode(Uint8Array.from([...p, ...b]));
  }
  function bt(n3 = Math.random) {
    let e = globalThis.crypto;
    if (e == null ? void 0 : e.randomUUID) return e.randomUUID();
    let t = Array.from({ length: 16 }, () => Math.floor(n3() * 256));
    t[6] = t[6] & 15 | 64, t[8] = t[8] & 63 | 128;
    let r = t.map((o) => o.toString(16).padStart(2, "0")).join("");
    return `${r.slice(0, 8)}-${r.slice(8, 12)}-${r.slice(12, 16)}-${r.slice(16, 20)}-${r.slice(20)}`;
  }
  function ht(n3 = {}) {
    var _a, _b, _c, _d, _e2, _f;
    let e = __spreadValues({ version: lt, fxgDid: "", uuid: bt(n3.random), collectTime: 0, aid: re, pageId: pt }, n3.custom);
    return { nWID: { navigator: __spreadValues(__spreadValues({}, g.navigator), n3.navigator), canvas: __spreadValues(__spreadValues({}, g.canvas), n3.canvas), screen: __spreadValues(__spreadValues({}, g.screen), n3.screen), extra: __spreadValues(__spreadValues({}, g.extra), n3.extra), webgl: __spreadValues(__spreadValues({}, g.webgl), n3.webgl), audio: __spreadProps(__spreadValues(__spreadValues({}, g.audio), n3.audio), { audioContext: __spreadValues(__spreadValues({}, g.audio.audioContext), (_a = n3.audio) == null ? void 0 : _a.audioContext), frequencyAnalyser: __spreadValues(__spreadValues({}, g.audio.frequencyAnalyser), (_b = n3.audio) == null ? void 0 : _b.frequencyAnalyser) }), video: __spreadValues(__spreadValues({}, g.video), n3.video), math: __spreadValues(__spreadValues({}, g.math), n3.math), envCode: (_c = n3.envCode) != null ? _c : g.envCode, ubCode: (_d = n3.ubCode) != null ? _d : g.ubCode, ms_accid: (_e2 = n3.ms_accid) != null ? _e2 : g.ms_accid, custom: JSON.stringify(e), ms_version: (_f = n3.ms_version) != null ? _f : g.ms_version }, wID: { msgType: 3 } };
  }
  function gt(n3, e) {
    let t = String.fromCharCode(e & 255), r = mt + t + $(n3, t);
    return at.encode(D(r));
  }
  function V(n3 = {}) {
    let { random: e = Math.random, key: t } = n3, r;
    typeof n3.fingerprint == "string" ? r = n3.fingerprint : n3.fingerprint ? r = JSON.stringify(n3.fingerprint) : r = JSON.stringify(ht(__spreadProps(__spreadValues({}, n3), { random: e })));
    let o = t != null ? t : Math.floor(e() * 256);
    return gt(r, o);
  }
  function yt(n3 = {}) {
    var _a, _b;
    return { magic: ct, version: ut, dataType: dt, strData: (_a = n3.strData) != null ? _a : V(n3), tspFromClient: (_b = n3.tspFromClient) != null ? _b : Date.now(), ulr: n3.ulr ? 1 : 0 };
  }
  function ne(n3 = {}) {
    var _a, _b;
    let e = new URL((_a = n3.baseUrl) != null ? _a : ft);
    return e.searchParams.set("ms_appid", String((_b = n3.aid) != null ? _b : re)), n3.msToken && e.searchParams.set("msToken", n3.msToken), { url: e.toString(), body: JSON.stringify(yt(n3)) };
  }
  function wt() {
    return __async(this, arguments, function* (n3 = "", e = B, t = "/web/common", r) {
      let { url: o, body: a } = ne({ baseUrl: new URL(t, xt).toString(), msToken: n3, navigator: { userAgent: e }, custom: r === void 0 ? void 0 : { uuid: r } }), i = yield fetch(o, { method: "POST", headers: { "Content-Type": "application/json", referer: "https://www.douyin.com", "User-Agent": e }, body: a });
      if (!i.ok) throw new Error(`msToken request failed: ${i.status} ${i.statusText}`);
      let [s = ""] = i.headers.getSetCookie(), c = j(s);
      if (!(c == null ? void 0 : c.value)) throw new Error("msToken response has no Set-Cookie");
      return c;
    });
  }
  function oe() {
    return __async(this, arguments, function* (n3 = "", e = B, t = "/web/common", r) {
      let { value: o } = yield wt(n3, e, t, r);
      return o;
    });
  }
  function xr(n3, { uifid: e, timestamp: t = Math.floor(Date.now() / 1e3) }) {
    let r = n3.indexOf("#"), o = r === -1 ? n3 : n3.slice(0, r), a = o.indexOf("?"), i = a === -1 ? o : o.slice(0, a), s = a === -1 ? "" : o.slice(a + 1);
    if (H(s, ce) !== null) return n3;
    let c = H(s, "uifid"), u = c != null ? c : e, f = [];
    c === null && f.push(`uifid=${u}`), H(s, "timestamp") === null && f.push(`timestamp=${t}`);
    let d = f.length ? s ? `${s}&${f.join("&")}` : f.join("&") : s, p = new w().update(`${u}_${t}_${Dt}_${d}`).digest("hex"), l = s ? "&" : "?";
    return `${i}${s ? `?${s}` : ""}${l}${[...f, `${ce}=${p}`].join("&")}`;
  }
  function H(n3, e) {
    for (let t of n3.split("&")) {
      let r = t.indexOf("=");
      if (r !== -1 && t.slice(0, r) === e) return t.slice(r + 1);
    }
    return null;
  }
  var x, q, F, w, $, D, pe, le, be, J, we, Ae, P, Y, Se, ve, ke, Ue, Ce, m, De, Be, Te, Le, Ie, je, Ee, Pe, B, Z, ee, te, at, ct, ut, dt, mt, ft, re, pt, lt, g, xt, Ct, Dt, ce, Bt, vr;
  var init_dist = __esm({
    "node_modules/abogus/dist/index.js"() {
      x = class {
        constructor(e = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/") {
          __publicField(this, "lookup", []);
          __publicField(this, "revLookup", []);
          this.initLookups(e);
        }
        getLens(e) {
          let t = e.length;
          if (t % 4 > 0) throw new Error("Invalid string. Length must be a multiple of 4");
          let r = e.indexOf("=");
          if (r === -1) return [t, 0];
          let o = t - r;
          if (o > 2 || e.slice(r) !== "=".repeat(o)) throw new Error('Invalid string. Padding must be one or two "=" at the end');
          return [r, o];
        }
        decodedLength(e, t) {
          return (e + t) * 3 / 4 - t;
        }
        byteLength(e) {
          let [t, r] = this.getLens(e);
          return this.decodedLength(t, r);
        }
        encode(e) {
          let t = e.length, r = t % 3, o = [], a = 16383;
          for (let i = 0; i < t - r; i += a) {
            let s = i + a > t - r ? t - r : i + a;
            o.push(this.encodeChunk(e, i, s));
          }
          if (r === 1) {
            let i = e[t - 1];
            o.push(`${this.lookup[i >> 2] + this.lookup[i << 4 & 63]}==`);
          } else if (r === 2) {
            let i = (e[t - 2] << 8) + e[t - 1];
            o.push(`${this.lookup[i >> 10] + this.lookup[i >> 4 & 63] + this.lookup[i << 2 & 63]}=`);
          }
          return o.join("");
        }
        decode(e) {
          let [t, r] = this.getLens(e), o = new Uint8Array(this.decodedLength(t, r)), a = 0, i = r > 0 ? t + r - 4 : t, s;
          for (s = 0; s < i; s += 4) {
            let c = this.revLookup[e.charCodeAt(s)] << 18 | this.revLookup[e.charCodeAt(s + 1)] << 12 | this.revLookup[e.charCodeAt(s + 2)] << 6 | this.revLookup[e.charCodeAt(s + 3)];
            o[a++] = c >> 16 & 255, o[a++] = c >> 8 & 255, o[a++] = c & 255;
          }
          if (r === 2) {
            let c = this.revLookup[e.charCodeAt(s)] << 2 | this.revLookup[e.charCodeAt(s + 1)] >> 4;
            o[a++] = c & 255;
          }
          if (r === 1) {
            let c = this.revLookup[e.charCodeAt(s)] << 10 | this.revLookup[e.charCodeAt(s + 1)] << 4 | this.revLookup[e.charCodeAt(s + 2)] >> 2;
            o[a++] = c >> 8 & 255, o[a++] = c & 255;
          }
          return o;
        }
        encodeChunk(e, t, r) {
          let o = [];
          for (let a = t; a < r; a += 3) {
            let i = e[a] << 16 | e[a + 1] << 8 | e[a + 2];
            o.push(this.lookup[i >> 18 & 63], this.lookup[i >> 12 & 63], this.lookup[i >> 6 & 63], this.lookup[i & 63]);
          }
          return o.join("");
        }
        initLookups(e) {
          if (e.length !== 64) throw new Error("Alphabet must be exactly 64 characters long");
          for (let r = 0; r < 64; r++) {
            let o = e.charCodeAt(r);
            if (o >= 55296 && o <= 57343) throw new Error("Alphabet must not contain surrogate pairs");
            if (this.revLookup[o] !== void 0) throw new Error(`Alphabet must not contain duplicate characters: "${e[r]}"`);
            this.lookup[r] = e[r], this.revLookup[o] = r;
          }
          let t = [["-", 62], ["_", 63], ["+", 62], ["/", 63]];
          for (let [r, o] of t) {
            let a = r.charCodeAt(0);
            this.revLookup[a] === void 0 && (this.revLookup[a] = o);
          }
        }
      };
      q = new x();
      F = class n {
        constructor() {
          __publicField(this, "state", new Uint32Array(8));
          __publicField(this, "block", new Uint8Array(0));
          __publicField(this, "totalBits", 0);
          __publicField(this, "finished", false);
          this.reset();
        }
        static hash(e) {
          return new n().update(e).digest();
        }
        rotl(e, t) {
          return e << t | e >>> 32 - t;
        }
        P0(e) {
          return e ^ this.rotl(e, 9) ^ this.rotl(e, 17);
        }
        P1(e) {
          return e ^ this.rotl(e, 15) ^ this.rotl(e, 23);
        }
        expandMessage(e) {
          let t = new Uint32Array(132), r = new DataView(e.buffer, e.byteOffset, e.byteLength);
          for (let o = 0; o < 16; o++) t[o] = r.getUint32(o * 4);
          for (let o = 16; o < 68; o++) t[o] = this.P1(t[o - 16] ^ t[o - 9] ^ this.rotl(t[o - 3], 15)) ^ this.rotl(t[o - 13], 7) ^ t[o - 6];
          for (let o = 0; o < 64; o++) t[o + 68] = t[o] ^ t[o + 4];
          return t;
        }
        compress(e) {
          let t = this.expandMessage(e), [r, o, a, i, s, c, u, f] = this.state;
          for (let d = 0; d < 64; d++) {
            let p = d < 16 ? 2043430169 : 2055708042, l = this.rotl(this.rotl(r, 12) + s + this.rotl(p, d % 32) >>> 0, 7), b = l ^ this.rotl(r, 12), A = this.FF(r, o, a, d) + i + b + t[d + 68] >>> 0, S = this.GG(s, c, u, d) + f + l + t[d] >>> 0;
            i = a, a = this.rotl(o, 9), o = r, r = A, f = u, u = this.rotl(c, 19), c = s, s = this.P0(S);
          }
          this.state[0] ^= r, this.state[1] ^= o, this.state[2] ^= a, this.state[3] ^= i, this.state[4] ^= s, this.state[5] ^= c, this.state[6] ^= u, this.state[7] ^= f;
        }
        FF(e, t, r, o) {
          return o < 16 ? e ^ t ^ r : e & t | e & r | t & r;
        }
        GG(e, t, r, o) {
          return o < 16 ? e ^ t ^ r : e & t | ~e & r;
        }
        digest(e) {
          if (this.finished) throw new Error("Digest already computed. Call reset() first.");
          let r = (64 - (this.totalBits / 8 + 9) % 64) % 64, o = new Uint8Array(1 + r + 8);
          o[0] = 128;
          let a = new DataView(o.buffer);
          a.setUint32(1 + r, Math.floor(this.totalBits / 4294967296)), a.setUint32(1 + r + 4, this.totalBits % 4294967296);
          let i = new Uint8Array(this.block.length + o.length);
          i.set(this.block), i.set(o, this.block.length);
          for (let u = 0; u < i.length; u += 64) this.compress(i.subarray(u, u + 64));
          let s = new Uint8Array(32), c = new DataView(s.buffer);
          for (let u = 0; u < 8; u++) c.setUint32(u * 4, this.state[u]);
          return this.finished = true, e === "hex" ? Array.from(s, (u) => u.toString(16).padStart(2, "0")).join("") : s;
        }
        reset() {
          return this.state[0] = 1937774191, this.state[1] = 1226093241, this.state[2] = 388252375, this.state[3] = 3666478592, this.state[4] = 2842636476, this.state[5] = 372324522, this.state[6] = 3817729613, this.state[7] = 2969243214, this.block = new Uint8Array(0), this.totalBits = 0, this.finished = false, this;
        }
        update(e) {
          if (this.finished) throw new Error("Digest already computed. Call reset() first.");
          let t;
          if (typeof e == "string") t = new TextEncoder().encode(e);
          else if (e instanceof ArrayBuffer) t = new Uint8Array(e);
          else if (ArrayBuffer.isView(e)) t = new Uint8Array(e.buffer, e.byteOffset, e.byteLength);
          else throw new TypeError("Data must be string, ArrayBuffer or Uint8Array");
          if (t.length === 0) return this;
          this.totalBits += t.length * 8;
          let r = new Uint8Array(this.block.length + t.length);
          r.set(this.block), r.set(t, this.block.length);
          let o = 0;
          for (; o + 64 <= r.length; ) this.compress(r.subarray(o, o + 64)), o += 64;
          return this.block = r.slice(o), this;
        }
      };
      w = class n2 {
        constructor() {
          __publicField(this, "buffer", new Uint8Array(0));
          __publicField(this, "state", new Int32Array(4));
          __publicField(this, "totalLength", 0);
          this.reset();
        }
        static hash(e) {
          return new n2().update(e).digest();
        }
        compress(e) {
          let t = new DataView(e.buffer, e.byteOffset), r = new Int32Array(16);
          for (let u = 0; u < 16; u++) r[u] = t.getInt32(u * 4, true);
          let [o, a, i, s] = this.state, c = [[0, 7, 3614090360, this.F], [1, 12, 3905402710, this.F], [2, 17, 606105819, this.F], [3, 22, 3250441966, this.F], [4, 7, 4118548399, this.F], [5, 12, 1200080426, this.F], [6, 17, 2821735955, this.F], [7, 22, 4249261313, this.F], [8, 7, 1770035416, this.F], [9, 12, 2336552879, this.F], [10, 17, 4294925233, this.F], [11, 22, 2304563134, this.F], [12, 7, 1804603682, this.F], [13, 12, 4254626195, this.F], [14, 17, 2792965006, this.F], [15, 22, 1236535329, this.F], [1, 5, 4129170786, this.G], [6, 9, 3225465664, this.G], [11, 14, 643717713, this.G], [0, 20, 3921069994, this.G], [5, 5, 3593408605, this.G], [10, 9, 38016083, this.G], [15, 14, 3634488961, this.G], [4, 20, 3889429448, this.G], [9, 5, 568446438, this.G], [14, 9, 3275163606, this.G], [3, 14, 4107603335, this.G], [8, 20, 1163531501, this.G], [13, 5, 2850285829, this.G], [2, 9, 4243563512, this.G], [7, 14, 1735328473, this.G], [12, 20, 2368359562, this.G], [5, 4, 4294588738, this.H], [8, 11, 2272392833, this.H], [11, 16, 1839030562, this.H], [14, 23, 4259657740, this.H], [1, 4, 2763975236, this.H], [4, 11, 1272893353, this.H], [7, 16, 4139469664, this.H], [10, 23, 3200236656, this.H], [13, 4, 681279174, this.H], [0, 11, 3936430074, this.H], [3, 16, 3572445317, this.H], [6, 23, 76029189, this.H], [9, 4, 3654602809, this.H], [12, 11, 3873151461, this.H], [15, 16, 530742520, this.H], [2, 23, 3299628645, this.H], [0, 6, 4096336452, this.I], [7, 10, 1126891415, this.I], [14, 15, 2878612391, this.I], [5, 21, 4237533241, this.I], [12, 6, 1700485571, this.I], [3, 10, 2399980690, this.I], [10, 15, 4293915773, this.I], [1, 21, 2240044497, this.I], [8, 6, 1873313359, this.I], [15, 10, 4264355552, this.I], [6, 15, 2734768916, this.I], [13, 21, 1309151649, this.I], [4, 6, 4149444226, this.I], [11, 10, 3174756917, this.I], [2, 15, 718787259, this.I], [9, 21, 3951481745, this.I]];
          for (let [u, f, d, p] of c) {
            let l = o + p(a, i, s) + r[u] + d;
            o = s, s = i, i = a, a = a + this.rol(l, f) | 0;
          }
          this.state[0] = this.state[0] + o | 0, this.state[1] = this.state[1] + a | 0, this.state[2] = this.state[2] + i | 0, this.state[3] = this.state[3] + s | 0;
        }
        digest(e) {
          let r = (64 - (this.totalLength / 8 + 9) % 64) % 64, o = new Uint8Array(1 + r + 8);
          o[0] = 128;
          let a = new DataView(o.buffer), i = this.totalLength & 4294967295, s = this.totalLength / 4294967296 & 4294967295;
          a.setUint32(1 + r, i, true), a.setUint32(1 + r + 4, s, true);
          let c = new Uint8Array(this.buffer.length + o.length);
          c.set(this.buffer), c.set(o, this.buffer.length);
          for (let d = 0; d < c.length; d += 64) this.compress(c.subarray(d, d + 64));
          let u = new Uint8Array(16), f = new DataView(u.buffer);
          for (let d = 0; d < 4; d++) f.setInt32(d * 4, this.state[d], true);
          return e === "hex" ? Array.from(u).map((d) => d.toString(16).padStart(2, "0")).join("") : u;
        }
        F(e, t, r) {
          return e & t | ~e & r;
        }
        G(e, t, r) {
          return e & r | t & ~r;
        }
        H(e, t, r) {
          return e ^ t ^ r;
        }
        I(e, t, r) {
          return t ^ (e | ~r);
        }
        reset() {
          return this.state = new Int32Array([1732584193, 4023233417, 2562383102, 271733878]), this.buffer = new Uint8Array(0), this.totalLength = 0, this;
        }
        rol(e, t) {
          return e << t | e >>> 32 - t;
        }
        update(e) {
          let t;
          if (typeof e == "string") t = new TextEncoder().encode(e);
          else if (e instanceof ArrayBuffer) t = new Uint8Array(e);
          else if (e instanceof Uint8Array) t = e;
          else throw new TypeError("Data must be string, ArrayBuffer or Uint8Array");
          if (t.length === 0) return this;
          this.totalLength += t.length * 8;
          let r = new Uint8Array(this.buffer.length + t.length);
          r.set(this.buffer), r.set(t, this.buffer.length);
          let o = 0;
          for (; o + 64 <= r.length; ) this.compress(r.subarray(o, o + 64)), o += 64;
          return this.buffer = r.slice(o), this;
        }
      };
      $ = (n3, e) => {
        let t = [];
        for (let i = 0; i < 256; i++) t[i] = i;
        let r = 0;
        for (let i = 0; i < 256; i++) {
          r = r + t[i] + e.charCodeAt(i % e.length) & 255;
          let s = t[i];
          t[i] = t[r], t[r] = s;
        }
        let o = 0;
        r = 0;
        let a = "";
        for (let i = 0; i < n3.length; i++) {
          o = o + 1 & 255, r = r + t[o] & 255;
          let s = t[o];
          t[o] = t[r], t[r] = s, a += String.fromCharCode(n3.charCodeAt(i) ^ t[t[o] + t[r] & 255]);
        }
        return a;
      };
      D = (n3) => {
        let e = n3.length, t = new Uint8Array(e);
        for (let r = 0; r < e; r++) t[r] = n3.charCodeAt(r) & 255;
        return t;
      };
      new TextDecoder("latin1");
      pe = new x("Dkdpgh4ZKsQB80/Mfvw36XI1R25+WUAlEi7NLboqYTOPuzmFjJnryx9HVGcaStCe");
      le = "0".repeat(32);
      be = "f".repeat(32);
      J = E(E(""));
      we = new x("ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe");
      Ae = new x("Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe");
      P = { aid: 6383, pageId: 6241, userAgent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/150.0.0.0 Safari/537.36", platform: "MacIntel", screen: { width: 1440, height: 900, availWidth: 1440, availHeight: 900 }, viewport: { innerWidth: 800, innerHeight: 600, outerWidth: 1200, outerHeight: 856 }, probe: 37, track: 14, random: [0, 0, 0, 0, 1], permissions: { own: "granted", proto: "grnated", sealed: true }, tampered: true, browser: "Chrome" };
      Y = "dhzx";
      Se = "1.0.1.19-fix.01";
      ve = 17218368e5;
      ke = Uint8Array.of(211);
      Ue = [3, 82];
      Ce = 88;
      m = { marker: 24, ink: 22, timeBucket: 26, counterBucket: 27, elapsed: 28, now: 29, probe: 35, randomFlags: 38, randomValues: 40, track: 44, paramsHash: 48, paramsScanStart: 50, paramsScanResult: 51, bodyHash: 52, bodyScanStart: 54, bodyScanResult: 55, probeHash: 56, probeScanStart: 58, probeScanResult: 59, inkBytes: 60, tampered: 66, pageId: 67, aid: 71, fingerprintLength: 79, markerLength: 84 };
      De = [34, 44, 56, 61, 73, 29, 70, 45, 35, 49, 38, 66, 51, 68, 28, 48, 64, 47, 30, 71, 26, 55, 31, 69, 59, 40, 62, 63, 27, 72, 41, 74, 57, 52, 42, 39, 33, 67, 53, 43, 65, 46, 36, 24, 60, 32, 79, 80, 84, 85];
      Be = [24, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 51, 52, 53, 55, 56, 57, 59, 60, 61, 62, 63, 64, 65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 79, 80, 84, 85];
      Te = { Chrome: 0, Firefox: 40, Safari: 81, Edge: 125, Huawei: 170 };
      Le = 210;
      Ie = 2;
      je = 16;
      Ee = 32;
      Pe = 128;
      B = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/90.0.4430.212 Safari/537.36";
      Z = y(1280, 1920);
      ee = y(720, 1080);
      y(Z, 1920);
      y(ee, 1080);
      y(1024, 1920);
      y(768, 1080);
      y(1280, 1920);
      y(800, 1080);
      y(1280, 1920);
      y(720, 1080);
      te = { navigator: { userAgent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/150.0.0.0 Safari/537.36", vendor: "Google Inc.", navToString: ["vendorSub:[object String]", "productSub:[object String]", "vendor:[object String]", "maxTouchPoints:[object Number]", "scheduling:[object Scheduling]", "userActivation:[object UserActivation]", "geolocation:[object Geolocation]", "doNotTrack:[object Null]", "webkitTemporaryStorage:[object DeprecatedStorageQuota]", "webkitPersistentStorage:[object DeprecatedStorageQuota]", "windowControlsOverlay:[object WindowControlsOverlay]", "hardwareConcurrency:[object Number]", "cookieEnabled:[object Boolean]", "appCodeName:[object String]", "appName:[object String]", "appVersion:[object String]", "platform:[object String]", "product:[object String]", "userAgent:[object String]", "language:[object String]", "languages:[object Array]", "onLine:[object Boolean]", "webdriver:[object Boolean]", "plugins:[object PluginArray]", "mimeTypes:[object MimeTypeArray]", "pdfViewerEnabled:[object Boolean]", "connection:[object NetworkInformation]", "getGamepads:[object Function]", "javaEnabled:[object Function]", "sendBeacon:[object Function]", "vibrate:[object Function]", "constructor:[object Function]", "deprecatedRunAdAuctionEnforcesKAnonymity:[object Boolean]", "protectedAudience:[object ProtectedAudience]", "bluetooth:[object Bluetooth]", "clipboard:[object Clipboard]", "credentials:[object CredentialsContainer]", "keyboard:[object Keyboard]", "managed:[object NavigatorManagedData]", "mediaDevices:[object MediaDevices]", "serviceWorker:[object ServiceWorkerContainer]", "virtualKeyboard:[object VirtualKeyboard]", "wakeLock:[object WakeLock]", "deviceMemory:[object Number]", "userAgentData:[object NavigatorUAData]", "locks:[object LockManager]", "storage:[object StorageManager]", "gpu:[object GPU]", "login:[object NavigatorLogin]", "ink:[object Ink]", "mediaCapabilities:[object MediaCapabilities]", "permissions:[object Permissions]", "devicePosture:[object DevicePosture]", "hid:[object HID]", "mediaSession:[object MediaSession]", "presentation:[object Presentation]", "serial:[object Serial]", "usb:[object USB]", "xr:[object XRSystem]", "storageBuckets:[object StorageBucketManager]", "adAuctionComponents:[object Function]", "runAdAuction:[object Function]", "canLoadAdAuctionFencedFrame:[object Function]", "canShare:[object Function]", "share:[object Function]", "clearAppBadge:[object Function]", "getBattery:[object Function]", "getUserMedia:[object Function]", "requestMIDIAccess:[object Function]", "requestMediaKeySystemAccess:[object Function]", "setAppBadge:[object Function]", "webkitGetUserMedia:[object Function]", "clearOriginJoinedAdInterestGroups:[object Function]", "createAuctionNonce:[object Function]", "joinAdInterestGroup:[object Function]", "leaveAdInterestGroup:[object Function]", "updateAdInterestGroups:[object Function]", "deprecatedReplaceInURN:[object Function]", "deprecatedURNToURL:[object Function]", "getInstalledRelatedApps:[object Function]", "getInterestGroupAdAuctionData:[object Function]", "registerProtocolHandler:[object Function]", "unregisterProtocolHandler:[object Function]", "SDKNativeWebApi:[object Object]", "pemrissions:[object Object]", "Symbol(Symbol.toStringTag):[object String]"], cookieEnabled: 1, cpuClass: "undefined", oscpu: "undefined", plugins: "internal-pdf-viewer|application/pdf|pdf,internal-pdf-viewer|text/pdf|pdf,internal-pdf-viewer|application/pdf|pdf,internal-pdf-viewer|text/pdf|pdf,internal-pdf-viewer|application/pdf|pdf,internal-pdf-viewer|text/pdf|pdf,internal-pdf-viewer|application/pdf|pdf,internal-pdf-viewer|text/pdf|pdf,internal-pdf-viewer|application/pdf|pdf,internal-pdf-viewer|text/pdf|pdf", hardwareConcurrency: 4 }, canvas: { isCanvasSupported: true, canvasWinding: "yes", crc32: "3FA823D1" }, screen: { height: 900, width: 1440, colorDepth: 24, pixelDepth: 24, availHeight: 900, availWidth: 1440, availTop: 0, availLeft: 0 }, extra: { timezone: 8, useOfSessionStorage: true, useOfLocalStorage: true, useOfIndexedDB: true, forcedColors: false, monochrome: 0, openDatabase: false, reducedMotion: false, architecture: 255, contrast: 0, colorGamut: "srgb" }, webgl: { antialias: 1, blueBits: 8, depthBits: 24, greenBits: 8, maxCombinedTextureImageUnits: 32, maxCubeMapTextureSize: 16384, maxFragmentUniformVectors: 1024, maxRenderbufferSize: 16384, maxTextureImageUnits: 16, maxTextureSize: 16384, maxVaryingVectors: 15, maxVertexAttribs: 16, maxVertexTextureImageUnits: 16, maxVertexUniformVectors: 1024, shadingLanguageVersion: "WebGL GLSL ES 1.0 (OpenGL ES GLSL ES 1.0 Chromium)", stencilBits: 0, version: "WebGL 1.0 (OpenGL ES 2.0 Chromium)", maxAnisotropy: 16, renderer: "ANGLE (Intel Inc., Intel Iris Pro OpenGL Engine, OpenGL 4.1)", vendor: "Google Inc. (Intel Inc.)" }, audio: { audioFormats: 'AAC:|HE-AAC:|video/x-ms-asf:|audio/mp4:maybe|application/vnd.ms-asf:|audio/x-matroska:maybe|audio/aacp:|audio/mpeg4-generic:|audio/MP4A-LATM:|video/quicktime:|video/x-flv:|audio/3gpp:|audio/3gpp2:|audio/AMR-NB:|audio/AMR-WB:|audio/GSM:|audio/aac:probably|audio/basic:|audio/flac:probably|audio/midi:|audio/mpeg:probably|audio/mp4; codecs="mp4a.40.2":probably|audio/mp4; codecs="ac-3":|audio/mp4; codecs="ec-3":|audio/ogg; codecs="flac":probably|audio/ogg; codecs="vorbis":probably|audio/ogg; codecs="opus":probably|audio/wav; codecs="1":probably|audio/webm; codecs="vorbis":probably|audio/webm; codecs="opus":probably|audio/x-aiff:|audio/x-mpegurl:maybe|', audioContext: { channelCount: 2, channelCountMode: "explicit", channelInterpretation: "speakers", maxChannelCount: 2, numberOfInputs: 1, numberOfOutputs: 0, sampleRate: 44100, state: "running" }, frequencyAnalyser: { channelCount: 2, channelCountMode: "max", channelInterpretation: "speakers", fftSize: 2048, frequencyBinCount: 1024, maxDecibels: -30, minDecibels: -100, numberOfInputs: 1, numberOfOutputs: 1, smoothingTimeConstant: 0.8 }, audioFp: "124.04347657808103" }, video: { videoFormats: 'video/mp4; codecs="flac":probably|video/mp4; codecs="H.264, mp3":|video/mp4; codecs="H.264, aac":|video/mpeg; codec="H.264":|video/ogg; codecs="theora":|video/ogg; codecs="opus":probably|video/webm; codecs="vp9, opus":probably|video/webm; codecs="vp8, vorbis":probably|' }, math: { acos: 1.4473588658278522, acosh: 709.889355822726, acoshPf: 355.291251501643, asin: 0.12343746096704435, asinh: 0.881373587019543, asinhPf: 0.8813735870195429, atanh: 0.5493061443340549, atanhPf: 0.5493061443340549, atan: 0.4636476090008061, sin: 0.8178819121159085, sinh: 1.1752011936438014, sinhPf: 2.534342107873324, cos: -0.8390715290095377, cosh: 1.5430806348152437, coshPf: 1.5430806348152437, tan: -1.4214488238747245, tanh: 0.7615941559557649, tanhPf: 0.7615941559557649, exp: 2.718281828459045, expm1: 1.7182818284590453, expm1Pf: 1.718281828459045, log1p: 2.3978952727983707, log1pPf: 2.3978952727983707, powPI: 19275814160560206e-66 }, envCode: 1, ubCode: 12, ms_accid: "", ms_version: "0.0.0.1" };
      at = new x("Dkdpgh4ZKsQB80/Mfvw36XI1R25+WUAlEi7NLboqYTOPuzmFjJnryx9HVGcaStCe");
      ct = 538969122;
      ut = 1;
      dt = 8;
      mt = "A";
      ft = "https://mssdk.bytedance.com/web/r/token";
      re = 6383;
      pt = 6241;
      lt = "0.0.0.1";
      g = te;
      xt = "https://mssdk.bytedance.com";
      Ct = new x("u09tbS3UvgDEe6r-ZVMXzLpsAohTn7mdINQlW412GqBjfYiyk8JORCF5/xKHwacP");
      Dt = "A96D855A08C0A9707F8BEF0D9A527E4E";
      ce = "x-secsdk-web-signature";
      Bt = { "bd-ticket-guard-version": 2, "bd-ticket-guard-iteration-version": 1, "bd-ticket-guard-ree-public-key": "BNUI7u8fBBfzAMpoyB3vv+4TRCdxiWgBnVI+ERXdVkjFuvau1+0XTALP2fRfB2VxLzIMyRLp04iz6Cy2JHGXNPA=", "bd-ticket-guard-web-version": 2 };
      vr = q.encode(D(JSON.stringify(Bt)));
    }
  });

  // entry.js
  var require_entry = __commonJS({
    "entry.js"(exports) {
      var import_polyfill = __toESM(require_polyfill());
      init_dist();
      var G2 = typeof window !== "undefined" ? window : typeof globalThis !== "undefined" ? globalThis : exports;
      G2.__dyAbogus = function(q2, body, ua) {
        return Q(q2, body || "", { env: { userAgent: ua } });
      };
      G2.__dySignUrl = function(url, uifid) {
        return xr(url, { uifid });
      };
      G2.__dyMsToken = function(ua) {
        return oe(void 0, ua);
      };
    }
  });
  require_entry();
})();
