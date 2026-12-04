package com.vicsee.fanqiereader;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * JS 书源运行时：常驻 WebView（V8），把书源 html 里的 script 块加载进去，
 * 注入 flutter_inappwebview / CryptoJS / window / document 桩，
 * JS 里发起的 HTTP 经桥接交回 Java（与 Windows 版 yushang_jsbridge.js 协议对齐）。
 *
 * 调用方式（全部在后台线程）：
 *   LegadoJs rt = LegadoJs.get(ctx);
 *   rt.load(source);                       // 每个书源切换一次
 *   Object r = rt.call("search", key, page);
 */
public class LegadoJs {

    private static volatile LegadoJs INSTANCE;

    public static LegadoJs get(android.content.Context ctx) {
        if (INSTANCE == null) {
            synchronized (LegadoJs.class) {
                if (INSTANCE == null) INSTANCE = new LegadoJs(ctx.getApplicationContext());
            }
        }
        return INSTANCE;
    }

    private final android.content.Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ReentrantLock lock = new ReentrantLock();

    private WebView web;
    private String loadedSourceUrl = "";
    private boolean minimalLoaded;
    private final Set<String> functions = new HashSet<>();
    private volatile String loadError = "";

    private LegadoJs(android.content.Context app) {
        this.app = app;
    }

    // ------------------------------------------------------------- 桥接

    /** JS 里同步调用：YushangBridge.http(...) 返回响应 JSON 字符串。 */
    public class Bridge {
        @JavascriptInterface
        public String http(String method, String url, String body,
                           String headersJson, boolean follow, String contentType) {
            try {
                Map<String, String> headers = new HashMap<>();
                // 书源常见 http.Get(url, JSON.stringify(obj), true)，Http 类
                // 又会 stringify 一次，逐层解到对象为止（同 Windows 版）。
                Object parsed = headersJson;
                for (int i = 0; i < 4 && parsed instanceof String; i++) {
                    try {
                        parsed = new JSONObject((String) parsed);
                    } catch (Exception e) {
                        break;
                    }
                }
                if (parsed instanceof JSONObject) {
                    JSONObject o = (JSONObject) parsed;
                    java.util.Iterator<String> it = o.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = o.optString(k, "");
                        if (!v.isEmpty()) headers.put(k, v);
                    }
                }
                String m = method == null || method.isEmpty() ? "get" : method;
                if (body != null && !body.isEmpty()
                        && (m == null || m.equalsIgnoreCase("get"))) {
                    m = "POST";
                }
                String text = LegadoHttp.fetch(url,
                        headers.containsKey("Referer") ? headers.get("Referer") : null,
                        headers, m.toUpperCase(), body == null ? "" : body, "");
                JSONObject resp = new JSONObject();
                resp.put("data", text);
                resp.put("body", text);
                resp.put("statusCode", 200);
                resp.put("headers", new JSONObject());
                return resp.toString();
            } catch (Exception e) {
                JSONObject resp = new JSONObject();
                try {
                    resp.put("error", String.valueOf(e.getMessage()));
                    resp.put("statusCode", 0);
                } catch (Exception ignored) {
                }
                return resp.toString();
            }
        }

        @JavascriptInterface
        public String md5(String text) {
            try {
                java.security.MessageDigest md =
                        java.security.MessageDigest.getInstance("MD5");
                byte[] d = md.digest(
                        (text == null ? "" : text).getBytes("UTF-8"));
                StringBuilder sb = new StringBuilder();
                for (byte b : d) sb.append(String.format("%02x", b));
                return sb.toString();
            } catch (Exception e) {
                return "";
            }
        }

        /** AES-CBC/ECB-PKCS7：入参出参都是十六进制；iv 为空时走 ECB。 */
        @JavascriptInterface
        public String aesCbc(String hexData, String hexKey, String hexIv,
                             boolean encrypt) {
            try {
                javax.crypto.spec.SecretKeySpec key = new
                        javax.crypto.spec.SecretKeySpec(hexToBytes(hexKey), "AES");
                javax.crypto.Cipher c;
                if (hexIv == null || hexIv.trim().isEmpty()) {
                    c = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding");
                    c.init(encrypt ? javax.crypto.Cipher.ENCRYPT_MODE
                            : javax.crypto.Cipher.DECRYPT_MODE, key);
                } else {
                    javax.crypto.spec.IvParameterSpec iv = new
                            javax.crypto.spec.IvParameterSpec(hexToBytes(hexIv));
                    c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
                    c.init(encrypt ? javax.crypto.Cipher.ENCRYPT_MODE
                            : javax.crypto.Cipher.DECRYPT_MODE, key, iv);
                }
                byte[] out = c.doFinal(hexToBytes(hexData));
                StringBuilder sb = new StringBuilder();
                for (byte b : out) sb.append(String.format("%02x", b));
                return sb.toString();
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void log(String text) {
            android.util.Log.d("LegadoJs", text == null ? "" : text);
        }
    }

    private static byte[] hexToBytes(String hex) {
        hex = hex == null ? "" : hex.trim();
        if (hex.length() % 2 != 0) hex = "0" + hex;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    // ------------------------------------------------------------- 注入脚本

    /** 桩 + 工具 + 分发器，在书源脚本之前注入。 */
    private static final String STUBS =
            "window = this; " +
            "window.addEventListener = function(){}; " +
            "window.removeEventListener = function(){}; " +
            "document = {createElement:function(){return {innerHTML:'',style:{},parentNode:null,remove:function(){},appendChild:function(){}};}}; " +
            "function __yshWA(hex){ this._hex = String(hex||'').toLowerCase(); " +
            "  var w=[]; for(var k=0;k*8<this._hex.length;k++){ " +
            "    w.push(parseInt(this._hex.substr(k*8,8),16)||0); } " +
            "  this.words=w; this.sigBytes=Math.floor(this._hex.length/2); } " +
            "__yshWA.prototype.clone=function(){return new __yshWA(this._hex);}; " +
            "__yshWA.prototype.toString=function(enc){ return enc?enc.stringify(this):this._hex; }; " +
            "var CryptoJS = { " +
            "  enc:{ " +
            "    Hex:{ stringify:function(wa){return (wa&&wa._hex)||'';}, " +
            "         parse:function(s){return new __yshWA(s||'');} }, " +
            "    Utf8:{ stringify:function(wa){ " +
            "            var h=(wa&&wa._hex)||'', out=''; " +
            "            for(var i=0;i<h.length;i+=2){ " +
            "              var code=parseInt(h.substr(i,2),16); " +
            "              if(code<0x80) out+=String.fromCharCode(code); " +
            "              else if(code<0xE0){ " +
            "                out+=String.fromCharCode(((code&0x1F)<<6)|(parseInt(h.substr(i+2,2),16)&0x3F)); i+=2; } " +
            "              else { " +
            "                out+=String.fromCharCode(((code&0x0F)<<12)|((parseInt(h.substr(i+2,2),16)&0x3F)<<6)|(parseInt(h.substr(i+4,2),16)&0x3F)); i+=4; } } " +
            "            return out; }, " +
            "         parse:function(s){ " +
            "            s=String(s==null?'':s); var h=''; " +
            "            for(var i=0;i<s.length;i++){ var c=s.charCodeAt(i); " +
            "              if(c<0x80) h+=__yshByte(c); " +
            "              else if(c<0x800){ h+=__yshByte(0xC0|(c>>6)); h+=__yshByte(0x80|(c&0x3F)); } " +
            "              else { h+=__yshByte(0xE0|(c>>12)); h+=__yshByte(0x80|((c>>6)&0x3F)); h+=__yshByte(0x80|(c&0x3F)); } } " +
            "            return new __yshWA(h); } }, " +
            "    Base64:{ stringify:function(wa){ " +
            "            var h=(wa&&wa._hex)||'', bin=''; " +
            "            for(var i=0;i<h.length;i+=2) bin+=String.fromCharCode(parseInt(h.substr(i,2),16)); " +
            "            return window.__yshB64encode(bin); }, " +
            "         parse:function(s){ " +
            "            var bin=window.__yshB64decode(String(s||'')); var h=''; " +
            "            for(var i=0;i<bin.length;i++){ var c=bin.charCodeAt(i); " +
            "              h+=(c<16?'0':'')+c.toString(16); } " +
            "            return new __yshWA(h); } } }, " +
            "  MD5:function(msg){ " +
            "    var text = (msg && msg._hex !== undefined) ? msg._hex " +
            "      : String(msg==null?'':msg); " +
            "    return new __yshWA(YushangBridge.md5(text)); }, " +
            "  AES:{ " +
            "    decrypt:function(params,key,cfg){ " +
            "      var hex = params && params.ciphertext ? params.ciphertext._hex : (params&&params._hex); " +
            "      var out = YushangBridge.aesCbc(hex||'', (key&&key._hex)||'', (cfg&&cfg.iv&&cfg.iv._hex)||'', false); " +
            "      return new __yshWA(out); }, " +
            "    encrypt:function(params,key,cfg){ " +
            "      var hex = params && params.ciphertext ? params.ciphertext._hex : (params&&params._hex); " +
            "      if(hex===undefined) hex = CryptoJS.enc.Utf8.parse(String(params==null?'':params))._hex; " +
            "      var out = YushangBridge.aesCbc(hex||'', (key&&key._hex)||'', (cfg&&cfg.iv&&cfg.iv._hex)||'', true); " +
            "      return new __yshWA(out); } }, " +
            "  mode:{CBC:'CBC',ECB:'ECB'}, pad:{Pkcs7:'Pkcs7',NoPadding:'NoPadding'} }; " +
            "window.CryptoJS = CryptoJS; " +
            "function __yshByte(b){ return (b<16?'0':'')+b.toString(16); } " +
            "function __yshHexToUtf8(h){ return CryptoJS.enc.Utf8.stringify(new __yshWA(h)); } " +
            "window.__yshB64encode=function(bin){ " +
            "  var T='ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'; " +
            "  var out=''; for(var i=0;i<bin.length;i+=3){ " +
            "    var b1=bin.charCodeAt(i), b2=bin.charCodeAt(i+1), b3=bin.charCodeAt(i+2); " +
            "    out+=T.charAt(b1>>2); " +
            "    out+=T.charAt(((b1&3)<<4)|(isNaN(b2)?0:(b2>>4))); " +
            "    out+=isNaN(b2)?'=':T.charAt(((b2&15)<<2)|(isNaN(b3)?0:(b3>>6))); " +
            "    out+=isNaN(b3)?'=':T.charAt(b3&63); } return out; }; " +
            "window.__yshB64decode=function(s){ " +
            "  var T='ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'; " +
            "  var out='', buf=0, bits=0; s=s.replace(/[^A-Za-z0-9+\\/]/g,''); " +
            "  for(var i=0;i<s.length;i++){ buf=(buf<<6)|T.indexOf(s.charAt(i)); bits+=6; " +
            "    if(bits>=8){ bits-=8; out+=String.fromCharCode((buf>>bits)&0xFF); } } " +
            "  return out; }; " +
            "window.flutter_inappwebview = { " +
            "  callHandler:function(name){ " +
            "    var args = Array.prototype.slice.call(arguments,1); " +
            "    if(name==='http'){ " +
            "      var method=String(args[0]||'get'), url=String(args[1]||''); " +
            "      var body=args[2]==null?'':String(args[2]); " +
            "      var headers=args[3]; " +
            "      for(var i=0;i<4 && typeof headers==='string';i++){ " +
            "        try{ headers=JSON.parse(headers); }catch(e){ break; } } " +
            "      if(!headers || typeof headers!=='object') headers={}; " +
            "      var follow=args[4]!==false; " +
            "      var contentType=String(args[5]||''); " +
            "      var raw = YushangBridge.http(method,url,body,JSON.stringify(headers),follow,contentType); " +
            "      var resp; try{ resp=JSON.parse(raw); }catch(e){ resp={data:'',statusCode:0,error:'bad response'}; } " +
            "      return Promise.resolve(resp); } " +
            "    return Promise.resolve(null); } }; " +
            "window.$ = window.jQuery = function(){ return { length:0, find:function(){return this;}, " +
            "  text:function(){return '';}, html:function(){return '';}, attr:function(){return '';}, " +
            "  each:function(){return this;}, append:function(){return this;} }; }; " +
            "window.__yshDispatch = function(fnName, argsJson){ " +
            "  var map = { info:'bookInfo', toc:'chapter', find:'explore' }; " +
            "  var real = map[fnName] || fnName; " +
            "  var fn = window[real]; " +
            "  if(typeof fn !== 'function') return JSON.stringify({__error:'书源没有实现 '+real+'()'}); " +
            "  var args; try{ args=JSON.parse(argsJson||'[]'); }catch(e){ args=[]; } " +
            "  var value = fn.apply(null, args); " +
            "  return JSON.stringify({__ok:value===undefined?null:value}); }; " +
            "window.__yshRuleEval = function(payloadJson){ " +
            "  var p = JSON.parse(payloadJson); " +
            "  var result = p.result; var source = p.result; " +
            "  var baseUrl = p.baseUrl; " +
            "  var key = (p.vars&&p.vars.key)||''; var page = (p.vars&&p.vars.page)||''; " +
            "  var value = eval(p.code); " +
            "  var out; " +
            "  if (Array.isArray(value)) { " +
            "    out = []; for(var i=0;i<value.length;i++){ " +
            "      var v=value[i]; out.push(v===undefined||v===null?'':String(v)); } } " +
            "  else out = [value===undefined||value===null?'':String(value)]; " +
            "  return JSON.stringify({__ok:out}); }; ";

    // ------------------------------------------------------------- 生命周期

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void ensureWebView() {
        if (web != null) return;
        final CountDownLatch ready = new CountDownLatch(1);
        final WebView[] holder = new WebView[1];
        Runnable create = new Runnable() {
            @Override public void run() {
                try {
                    WebView w = new WebView(app);
                    w.getSettings().setJavaScriptEnabled(true);
                    w.getSettings().setDomStorageEnabled(false);
                    w.getSettings().setAllowFileAccess(false);
                    w.getSettings().setBlockNetworkLoads(true);
                    w.addJavascriptInterface(new Bridge(), "YushangBridge");
                    w.setWebViewClient(new WebViewClient() {
                        @Override public void onPageFinished(WebView v, String u) {
                            ready.countDown();
                        }
                    });
                    holder[0] = w;
                } catch (Exception e) {
                    loadError = "WebView 初始化失败：" + e.getMessage();
                } finally {
                    ready.countDown();
                }
            }
        };
        runOnUiThread(create);
        await(ready, 10);
        web = holder[0];
    }

    /** 加载书源（同一书源只加载一次；换书源时重载）。 */
    public void load(final LegadoSource source) throws Exception {
        lock.lock();
        try {
            ensureWebView();
            if (web == null) {
                throw new Exception(loadError.isEmpty()
                        ? "WebView 没有就绪" : loadError);
            }
            if (loadedSourceUrl.equals(source.url)) {
                if (loadError.isEmpty() && !functions.isEmpty()) return;
                if (!loadError.isEmpty()) throw new Exception(loadError);
            }
            functions.clear();
            loadError = "";
            String html = source.raw.optString("html", "");
            StringBuilder scripts = new StringBuilder();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<script\\b([^>]*)>([\\s\\S]*?)</script>",
                            java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(html);
            boolean found = false;
            while (m.find()) {
                String attrs = m.group(1) == null ? "" : m.group(1);
                if (attrs.matches("(?i).*\\bsrc\\s*=.*")) continue;
                scripts.append(m.group(2)).append("\n;\n");
                found = true;
            }
            if (!found) throw new Exception("书源 html 里没有可执行的 script");

            StringBuilder doc = new StringBuilder();
            doc.append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
                    .append("<script>").append(STUBS).append("</script>")
                    .append("<script>").append(scripts).append("</script>")
                    .append("</head><body>loaded</body></html>");
            loadDoc(doc.toString(), source.url);
            minimalLoaded = false;

            // 检查书源提供了哪些函数
            final String[] names = {"search", "info", "bookInfo", "chapter",
                    "toc", "content", "getfinds", "find", "explore"};
            for (final String fn : names) {
                final boolean[] has = new boolean[1];
                final CountDownLatch probe = new CountDownLatch(1);
                ui.post(new Runnable() {
                    @Override public void run() {
                        web.evaluateJavascript(
                                "typeof " + fn + "==='function'",
                                new android.webkit.ValueCallback<String>() {
                                    @Override public void onReceiveValue(String v) {
                                        has[0] = v != null && v.contains("true");
                                        probe.countDown();
                                    }
                                });
                    }
                });
                await(probe, 5);
                if (has[0]) functions.add(fn);
            }
            loadedSourceUrl = source.url;
            if (functions.isEmpty()) {
                loadedSourceUrl = "";
                throw new Exception("书源没有 search / getfinds 函数");
            }
        } finally {
            lock.unlock();
        }
    }

    /** 往 WebView 里装载一份 HTML 文档并等待页面就绪。 */
    private void loadDoc(String docHtml, String baseUrl) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final String doc = docHtml;
        final String base = baseUrl;
        loadError = "";
        ui.post(new Runnable() {
            @Override public void run() {
                try {
                    web.loadDataWithBaseURL(base, doc,
                            "text/html", "utf-8", null);
                } catch (Exception e) {
                    loadError = String.valueOf(e.getMessage());
                    done.countDown();
                }
            }
        });
        await(done, 15);
        if (!loadError.isEmpty()) throw new Exception(loadError);
    }

    /** 调用书源函数，返回解析后的 Java 对象（JSONObject/JSONArray/String 等）。 */
    public Object call(String fn, Object... args) throws Exception {
        lock.lock();
        try {
            if (web == null) throw new Exception("JS 运行时没有就绪");
            JSONArray arr = new JSONArray();
            for (Object a : args) arr.put(a == null ? JSONObject.NULL : a);
            return dispatchCall(fn, arr);
        } finally {
            lock.unlock();
        }
    }

    /** 求值 @js: 规则；普通书源没有源脚本时先装载一个只含桩的最小文档。 */
    public Object ruleEval(String payloadJson) throws Exception {
        lock.lock();
        try {
            ensureWebView();
            if (web == null) {
                throw new Exception(loadError.isEmpty()
                        ? "WebView 没有就绪" : loadError);
            }
            if (loadedSourceUrl.isEmpty() && !minimalLoaded) {
                loadDoc("<!DOCTYPE html><html><head><meta charset='utf-8'>"
                        + "<script>" + STUBS + "</script>"
                        + "</head><body></body></html>", "about:blank");
                minimalLoaded = true;
            }
            JSONArray arr = new JSONArray();
            arr.put(payloadJson);
            return dispatchCall("__yshRuleEval", arr);
        } finally {
            lock.unlock();
        }
    }

    /** 执行一次 evaluateJavascript 并解出 __ok / __error。调用方需持有 lock。 */
    private Object dispatchCall(String fn, JSONArray args) throws Exception {
        final String expr = "window.__yshDispatch('" + fn + "',"
                + JSONObject.quote(args.toString()) + ")";
        final String[] result = new String[1];
        final CountDownLatch done = new CountDownLatch(1);
        ui.post(new Runnable() {
            @Override public void run() {
                web.evaluateJavascript(expr,
                        new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String v) {
                                result[0] = v;
                                done.countDown();
                            }
                        });
            }
        });
        await(done, 120);
        if (result[0] == null) throw new Exception("JS 调用超时或没有返回");
        Object unwrapped = new org.json.JSONTokener(result[0]).nextValue();
        if (!(unwrapped instanceof String)) {
            throw new Exception("JS 返回格式不对");
        }
        JSONObject wrapped = new JSONObject((String) unwrapped);
        if (wrapped.has("__error")) {
            throw new Exception(wrapped.optString("__error", "JS 调用失败"));
        }
        Object value = wrapped.opt("__ok");
        if (value == JSONObject.NULL || value == null) return null;
        return value;
    }

    /** 搜索 JS 书源。返回 {name, author, intro, kind, lastChapter, bookUrl, tocUrl, coverUrl} 列表。 */
    public java.util.List<JSONObject> jsSearch(LegadoSource source, String key,
                                               int page, int limit) throws Exception {
        load(source);
        if (!functions.contains("search")) {
            throw new Exception("书源没有实现 search()");
        }
        return normalize(call("search", key, page), limit);
    }

    /** JS 书源发现页分类（getfinds）。 */
    public java.util.List<JSONObject> jsFinds(LegadoSource source) throws Exception {
        load(source);
        if (!functions.contains("getfinds")) return new java.util.ArrayList<>();
        return normalize(call("getfinds"), 100);
    }

    /** JS 书源发现页书单（find / explore）。 */
    public java.util.List<JSONObject> jsFind(LegadoSource source, String url,
                                             int page, int limit) throws Exception {
        load(source);
        String fn = functions.contains("find") ? "find"
                : functions.contains("explore") ? "explore" : null;
        if (fn == null) return new java.util.ArrayList<>();
        return normalize(call(fn, url, page), limit);
    }

    public JSONObject jsBookInfo(LegadoSource source, String bookUrl)
            throws Exception {
        load(source);
        if (!functions.contains("bookInfo") && !functions.contains("info")) {
            throw new Exception("书源没有实现 bookInfo()");
        }
        String fn = functions.contains("bookInfo") ? "bookInfo" : "info";
        Object r = call(fn, bookUrl);
        if (r instanceof JSONObject) return (JSONObject) r;
        return new JSONObject();
    }

    public java.util.List<JSONObject> jsToc(LegadoSource source, String tocUrl)
            throws Exception {
        load(source);
        if (functions.contains("toc")) {
            return normalize(call("toc", tocUrl), 99999);
        }
        if (functions.contains("chapter")) {
            return normalize(call("chapter", tocUrl), 99999);
        }
        throw new Exception("书源没有实现 toc()");
    }

    public String jsChapter(LegadoSource source, String chapterUrl)
            throws Exception {
        load(source);
        if (!functions.contains("chapter") && !functions.contains("content")) {
            throw new Exception("书源没有实现 chapter()");
        }
        Object r = call(functions.contains("chapter") ? "chapter" : "content",
                chapterUrl);
        if (r instanceof String) return (String) r;
        if (r instanceof JSONObject) {
            JSONObject o = (JSONObject) r;
            String text = o.optString("content", o.optString("data", ""));
            return LegadoHttp.htmlToText(text);
        }
        return String.valueOf(r);
    }

    /** 把 JS 返回的行列表统一成 JSONObject 列表。 */
    private static java.util.List<JSONObject> normalize(Object value, int limit)
            throws Exception {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        JSONArray arr;
        if (value instanceof JSONArray) {
            arr = (JSONArray) value;
        } else if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            arr = null;
            for (String k : new String[]{"list", "data", "books", "result"}) {
                JSONArray inner = o.optJSONArray(k);
                if (inner != null) { arr = inner; break; }
            }
            if (arr == null) arr = new JSONArray().put(o);
        } else if (value instanceof String) {
            String s = ((String) value).trim();
            if (s.isEmpty()) return out;
            arr = new JSONArray(s.startsWith("[") ? s : "[" + s + "]");
        } else {
            return out;
        }
        for (int i = 0; i < arr.length() && out.size() < limit; i++) {
            Object row = arr.opt(i);
            if (row instanceof JSONObject) out.add((JSONObject) row);
            else if (row instanceof String && !((String) row).trim().isEmpty()) {
                // 某些源返回「标题 url」字符串行
                String line = ((String) row).trim();
                JSONObject o = new JSONObject();
                if (line.contains(" ")) {
                    int sp = line.lastIndexOf(' ');
                    o.put("name", line.substring(0, sp).trim());
                    o.put("bookUrl", line.substring(sp + 1).trim());
                } else {
                    o.put("name", line);
                }
                out.add(o);
            }
        }
        return out;
    }

    private void runOnUiThread(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else ui.post(r);
    }

    private static void await(CountDownLatch latch, int seconds) {
        try {
            latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
