package tw.edu.nqu.ladmfield;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * LADM 外業調查：把離線網頁程式（assets/index.html）包成 App。
 * - 網頁放在 https://app.ladm.local/ 下（由 App 自己提供，不連網），所以定位與 localStorage 都能正常使用。
 * - AndroidGnss：用藍牙 SPP 連 RTK 接收機，逐行把 NMEA 交給網頁的 window.__nmea()。
 * - AndroidFiles：匯出檔存到手機的「下載」資料夾。
 */
public class MainActivity extends Activity {
    private static final String HOST = "app.ladm.local";
    private static final String START = "https://" + HOST + "/index.html";
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private static final int REQ_LOCATION = 1, REQ_BLUETOOTH = 2, REQ_STORAGE = 3, REQ_FILE = 10;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;           // 這次拍照要寫入的位置（相簿「圖片/LADM外業調查」）
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private String pendingConnect;
    private volatile BluetoothSocket socket;
    private volatile Thread reader;
    private volatile OutputStream btOut;      // 寫進接收機（RTK 改正數）
    private volatile String lastGga;          // 接收機最新 GGA（送給 e-GNSS）
    private final Ntrip ntrip = new Ntrip();
    private volatile Uri lastSaved;           // 最近匯出的檔案（給「傳送」用）
    private volatile String lastMime;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // 平台伺服器若用 http（區域網路測試），允許 https 頁面連 http
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                String path = u.getPath() == null || u.getPath().equals("/") ? "index.html" : u.getPath().substring(1);
                try {
                    InputStream in = getAssets().open(path);
                    return new WebResourceResponse(mime(path), "UTF-8", in);
                } catch (IOException e) {
                    return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", null, null);
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return !HOST.equals(req.getUrl().getHost());   // 不離開 App
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (hasLocation()) {
                    callback.invoke(origin, true, false);
                } else {
                    geoOrigin = origin;
                    geoCallback = callback;
                    requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                cameraUri = null;
                boolean image = false;
                for (String t : params.getAcceptTypes()) if (t != null && t.startsWith("image")) image = true;
                boolean multiple = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
                Intent camera = image ? cameraIntent() : null;
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType(image ? "image/*" : "*/*");
                if (multiple) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    if (camera != null && params.isCaptureEnabled()) {
                        startActivityForResult(camera, REQ_FILE);              // 「拍照」：直接開相機
                    } else {
                        Intent chooser = Intent.createChooser(pick, image ? "選擇照片" : "選擇檔案");
                        if (camera != null) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{camera});
                        startActivityForResult(chooser, REQ_FILE);
                    }
                } catch (Exception e) {
                    dropCameraUri();
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Gnss(), "AndroidGnss");
        web.addJavascriptInterface(new Files(), "AndroidFiles");
        if (state != null) web.restoreState(state); else web.loadUrl(START);
    }

    private static String mime(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "application/javascript";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".json") || path.endsWith(".webmanifest")) return "application/json";
        return "application/octet-stream";
    }

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBluetooth() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (code == REQ_LOCATION && geoCallback != null) {
            geoCallback.invoke(geoOrigin, ok, false);
            geoCallback = null;
        } else if (code == REQ_BLUETOOTH) {
            String addr = pendingConnect;
            pendingConnect = null;
            if (ok && addr != null) startConnect(addr);
            else status("error", "沒有藍牙權限：請在系統設定允許「附近的裝置」。");
            js("window.__gnssPermission && window.__gnssPermission(" + ok + ")");
        }
    }

    /** 相機拍照的 Intent：照片寫到相簿「圖片/LADM外業調查」（原始照片留在手簿，App 內另存縮小版） */
    private Intent cameraIntent() {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "LADM_" + System.currentTimeMillis() + ".jpg");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29) {
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/LADM外業調查");
            } else if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
                return null;                                                // 這次只能從相簿選；允許後再按一次即可拍照
            }
            cameraUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (cameraUri == null) return null;
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return i;
        } catch (Exception e) {
            dropCameraUri();
            return null;
        }
    }

    private void dropCameraUri() {
        if (cameraUri != null) {
            try { getContentResolver().delete(cameraUri, null, null); } catch (Exception ignored) { }
            cameraUri = null;
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_FILE && fileCallback != null) {
            List<Uri> out = new ArrayList<>();
            if (result == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) for (int k = 0; k < clip.getItemCount(); k++) out.add(clip.getItemAt(k).getUri());
                else if (data.getData() != null) out.add(data.getData());
            }
            if (out.isEmpty() && result == RESULT_OK && cameraUri != null) { out.add(cameraUri); cameraUri = null; }   // 相機拍的（不回傳 data）
            dropCameraUri();                                                // 取消或改選相簿時，刪掉沒用到的空白照片
            fileCallback.onReceiveValue(out.isEmpty() ? null : out.toArray(new Uri[0]));
            fileCallback = null;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        js("window.__onBack ? window.__onBack() : false", "exit");
    }

    @Override
    protected void onDestroy() {
        closeSocket();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    //  與網頁溝通
    // ------------------------------------------------------------------
    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    /** 返回鍵：網頁回傳 true 表示已處理（例如關閉對話框），否則結束 App */
    private void js(String code, String tag) {
        runOnUiThread(() -> web.evaluateJavascript(code, v -> {
            if (!"true".equals(v)) finish();
        }));
    }

    private void ntripStatus(String state, String msg, long bytes) {
        js("window.__ntripStatus && window.__ntripStatus(" + JSONObject.quote(state) + "," + JSONObject.quote(msg == null ? "" : msg) + "," + bytes + ")");
    }

    private void status(String state, String msg) {
        js("window.__gnssStatus && window.__gnssStatus(" + JSONObject.quote(state) + "," + JSONObject.quote(msg == null ? "" : msg) + ")");
    }

    // ------------------------------------------------------------------
    //  藍牙 RTK 接收機（SPP）
    // ------------------------------------------------------------------
    private BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    @SuppressLint("MissingPermission")
    private void startConnect(String address) {
        closeSocket();
        Thread t = new Thread(() -> {
            BluetoothAdapter ad = adapter();
            if (ad == null) { status("error", "這台裝置沒有藍牙。"); return; }
            if (!ad.isEnabled()) { status("error", "藍牙沒有開啟。"); return; }
            BluetoothDevice dev;
            try { dev = ad.getRemoteDevice(address); } catch (IllegalArgumentException e) { status("error", "接收機位址不正確。"); return; }
            status("connecting", dev.getName());
            try { ad.cancelDiscovery(); } catch (SecurityException ignored) { }
            BluetoothSocket sk = null;
            try {
                sk = dev.createRfcommSocketToServiceRecord(SPP);
                sk.connect();
            } catch (IOException | SecurityException first) {
                // 部分接收機只接受頻道 1 的連線
                try {
                    if (sk != null) sk.close();
                    Method m = dev.getClass().getMethod("createRfcommSocket", int.class);
                    sk = (BluetoothSocket) m.invoke(dev, 1);
                    sk.connect();
                } catch (Exception second) {
                    status("error", "連不上接收機（" + first.getMessage() + "）。請確認接收機開機、已配對，且沒有被其他程式連著。");
                    return;
                }
            }
            final BluetoothSocket mine = sk;
            if (Thread.currentThread().isInterrupted()) { try { mine.close(); } catch (IOException ignored) { } return; }
            socket = mine;
            try { btOut = mine.getOutputStream(); } catch (IOException e) { btOut = null; }
            status("connected", dev.getName());
            try (BufferedReader br = new BufferedReader(new InputStreamReader(mine.getInputStream(), StandardCharsets.US_ASCII))) {
                String line;
                while (!Thread.currentThread().isInterrupted() && (line = br.readLine()) != null) {
                    int d = line.indexOf('$');
                    if (d < 0) continue;
                    if (d > 0) line = line.substring(d);                    // 改正數與 NMEA 混在同一條線時，去掉前面的雜訊
                    if (line.length() > 6 && line.startsWith("GGA,", 3)) lastGga = line.trim();
                    js("window.__nmea && window.__nmea(" + JSONObject.quote(line) + ")");
                }
                if (socket == mine) status("closed", "接收機已斷線。");
            } catch (IOException e) {
                if (socket == mine) status("closed", "接收機已斷線（" + e.getMessage() + "）。");
            } finally {
                // 只關自己這條連線：重新連線時舊執行緒結束，不能把新連線關掉
                if (socket == mine) closeSocket(); else try { mine.close(); } catch (IOException ignored) { }
            }
        }, "gnss-reader");
        reader = t;
        t.start();
    }

    private void closeSocket() {
        ntrip.stop();
        btOut = null;
        lastGga = null;
        BluetoothSocket sk = socket;
        socket = null;
        Thread t = reader;
        reader = null;
        if (t != null) t.interrupt();
        if (sk != null) try { sk.close(); } catch (IOException ignored) { }
    }

    public class Gnss {
        @JavascriptInterface
        public boolean available() {
            return adapter() != null;
        }

        @JavascriptInterface
        public boolean hasPermission() {
            return hasBluetooth();
        }

        /** 已配對的藍牙裝置：[{name, address}]；沒有權限時回傳 {"error":"permission"} */
        @SuppressLint("MissingPermission")
        @JavascriptInterface
        public String listPaired() {
            try {
                if (!hasBluetooth()) return "{\"error\":\"permission\"}";
                BluetoothAdapter ad = adapter();
                if (ad == null) return "{\"error\":\"nobluetooth\"}";
                if (!ad.isEnabled()) return "{\"error\":\"off\"}";
                JSONArray arr = new JSONArray();
                Set<BluetoothDevice> set = ad.getBondedDevices();
                List<BluetoothDevice> list = new ArrayList<>(set);
                for (BluetoothDevice d : list) {
                    JSONObject o = new JSONObject();
                    o.put("name", d.getName() == null ? d.getAddress() : d.getName());
                    o.put("address", d.getAddress());
                    arr.put(o);
                }
                return arr.toString();
            } catch (Exception e) {
                return "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
            }
        }

        @JavascriptInterface
        public void requestPermission() {
            if (Build.VERSION.SDK_INT >= 31) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BLUETOOTH));
            }
        }

        @JavascriptInterface
        public void connect(String address) {
            if (!hasBluetooth()) {
                pendingConnect = address;
                requestPermission();
                return;
            }
            startConnect(address);
        }

        @JavascriptInterface
        public void disconnect() {
            closeSocket();
            status("closed", "");
        }

        // ---------------- e-GNSS（NTRIP）改正數 ----------------
        private Ntrip.Config config(String json) throws org.json.JSONException {
            JSONObject o = new JSONObject(json);
            Ntrip.Config c = new Ntrip.Config();
            c.host = o.optString("host", "").trim();
            c.port = o.optInt("port", 2101);
            c.mount = o.optString("mount", "").trim().replaceFirst("^/", "");
            c.user = o.optString("user", "");
            c.pass = o.optString("pass", "");
            return c;
        }

        /** 開始接收改正數並寫進接收機（接收機要先連上） */
        @JavascriptInterface
        public void ntripStart(String json) {
            final Ntrip.Config c;
            try { c = config(json); } catch (Exception e) { ntripStatus("error", "設定格式錯誤", 0); return; }
            ntrip.start(c, new Ntrip.Sink() {
                @Override public void rtcm(byte[] buf, int len) throws IOException {
                    OutputStream o = btOut;
                    if (o == null) return;
                    synchronized (o) { o.write(buf, 0, len); o.flush(); }
                }
                @Override public String gga() { return lastGga; }
                @Override public void status(String state, String msg, long bytes) { ntripStatus(state, msg, bytes); }
            });
        }

        @JavascriptInterface
        public void ntripStop() {
            ntrip.stop();
        }

        /** 取得掛載點清單，結果送到 window.__ntripTable({mounts:[[名稱,說明,格式,GGA]]} 或 {error}) */
        @JavascriptInterface
        public void ntripSourceTable(String json) {
            new Thread(() -> {
                String res;
                try {
                    JSONArray arr = new JSONArray();
                    for (String[] m : Ntrip.sourceTable(config(json))) {
                        JSONArray a = new JSONArray();
                        for (String x : m) a.put(x);
                        arr.put(a);
                    }
                    res = "{\"mounts\":" + arr + "}";
                } catch (Exception e) {
                    String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    if (e instanceof java.net.UnknownHostException) m = "找不到伺服器（手簿有網路嗎？）";
                    res = "{\"error\":" + JSONObject.quote(m) + "}";
                }
                js("window.__ntripTable && window.__ntripTable(" + res + ")");
            }, "ntrip-table").start();
        }

        @JavascriptInterface
        public void openBluetoothSettings() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)); } catch (Exception ignored) { }
            });
        }
    }

    // ------------------------------------------------------------------
    //  存檔到「下載」
    // ------------------------------------------------------------------
    public class Files {
        /** 回傳存檔位置（給使用者看）；失敗時回傳以 "ERROR:" 開頭的訊息 */
        @JavascriptInterface
        public String save(String name, String content, String mime) {
            return write(name, content.getBytes(StandardCharsets.UTF_8), mime);
        }

        /** 二進位檔（含照片的 .zip）：內容以 base64 傳入 */
        @JavascriptInterface
        public String saveBase64(String name, String base64, String mime) {
            try {
                return write(name, Base64.decode(base64, Base64.DEFAULT), mime);
            } catch (IllegalArgumentException e) {
                return "ERROR:檔案內容錯誤";
            }
        }

        /** 用 LINE、Email、雲端硬碟、藍牙等傳送剛匯出的檔案 */
        @JavascriptInterface
        public boolean canShare() { return lastSaved != null; }

        @JavascriptInterface
        public void share(String title) {
            final Uri u = lastSaved;
            if (u == null) return;
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(lastMime == null ? "application/octet-stream" : lastMime);
                    i.putExtra(Intent.EXTRA_STREAM, u);
                    i.putExtra(Intent.EXTRA_SUBJECT, title);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "傳送檔案"));
                } catch (Exception ignored) { }
            });
        }

        private String write(String name, byte[] data, String mime) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LADM外業調查");
                    v.put(MediaStore.MediaColumns.IS_PENDING, 1);           // 寫完才讓電腦（USB）與其他 App 看到
                    ContentResolver r = getContentResolver();
                    Uri uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return "ERROR:無法建立檔案";
                    try (OutputStream os = r.openOutputStream(uri)) {
                        if (os == null) return "ERROR:無法寫入檔案";
                        os.write(data);
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    done.put(MediaStore.MediaColumns.SIZE, data.length);
                    r.update(uri, done, null, null);
                    lastSaved = uri; lastMime = mime;
                    return "下載/LADM外業調查/" + name;
                }
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE));
                    return "ERROR:請允許儲存權限後再匯出一次";
                }
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LADM外業調查");
                if (!dir.exists() && !dir.mkdirs()) return "ERROR:無法建立資料夾";
                File f = new File(dir, name);
                try (FileOutputStream os = new FileOutputStream(f)) {
                    os.write(data);
                }
                // Android 9 以前：通知系統有新檔案，電腦（USB）才看得到；同時取得可傳送的位址
                lastSaved = null; lastMime = mime;
                MediaScannerConnection.scanFile(MainActivity.this, new String[]{f.getAbsolutePath()}, new String[]{mime}, (path, u) -> { if (u != null) lastSaved = u; });
                return "下載/LADM外業調查/" + name;
            } catch (Exception e) {
                return "ERROR:" + e.getMessage();
            }
        }
    }
}
