package tw.edu.nqu.ladmfield;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NTRIP 用戶端（e-GNSS 等 RTK 改正數服務）。
 * 用手簿網路連到 NTRIP 伺服器，定時把接收機的 GGA 位置送上去（VBS-RTK／VRS 需要），
 * 收到的 RTCM 改正數交給 Sink 寫進藍牙接收機。斷線會自動重連；帳號錯誤等設定問題則停止並回報。
 * 不使用 Android API，方便在電腦上測試。
 */
public final class Ntrip {

    public interface Sink {
        /** 收到的改正數（寫進接收機） */
        void rtcm(byte[] buf, int len) throws IOException;
        /** 接收機最新一筆 GGA（沒有則 null） */
        String gga();
        /** state：connecting、connected、data、retry、error、stopped */
        void status(String state, String msg, long bytes);
    }

    public static final class Config {
        public String host = "", mount = "", user = "", pass = "";
        public int port = 2101;
        public int ggaSec = 10;

        public String label() { return host + ":" + port + "/" + mount; }
    }

    /** 設定錯誤（帳號、掛載點）：不重連 */
    static final class Fatal extends IOException {
        private static final long serialVersionUID = 1L;
        Fatal(String m) { super(m); }
    }

    static final String AGENT = "NTRIP LADMField/1.2";
    private volatile boolean run;
    private volatile Socket sock;
    private Thread thread;
    private long total;

    public synchronized void start(Config c, Sink s) {
        stop();
        run = true;
        total = 0;
        Thread t = new Thread(() -> loop(c, s), "ntrip");
        thread = t;
        t.start();
    }

    public synchronized void stop() {
        run = false;
        Socket k = sock;
        if (k != null) try { k.close(); } catch (IOException ignored) { }
        if (thread != null) thread.interrupt();
        thread = null;
    }

    public boolean running() { return run; }

    private void loop(Config c, Sink s) {
        int wait = 3;
        boolean started = false;
        while (run) {
            try {
                session(c, s);
                wait = 3;
            } catch (Fatal f) {
                if (run) s.status("error", f.getMessage(), total);
                run = false;
                return;
            } catch (IOException e) {
                if (!run) break;
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (e instanceof java.net.UnknownHostException) why = "找不到伺服器 " + c.host + "（手簿有網路嗎？）";
                else if (e instanceof java.net.ConnectException) why = "連不上 " + c.host + ":" + c.port;
                else if (e instanceof SocketTimeoutException) why = "伺服器沒有回應";
                else if (why.contains("reset") || why.contains("closed") || why.contains("Broken pipe")) why = "連線中斷";
                s.status("retry", why + "，" + wait + " 秒後重連", total);
            } finally {
                Socket k = sock;
                sock = null;
                if (k != null) try { k.close(); } catch (IOException ignored) { }
            }
            try { Thread.sleep(wait * 1000L); } catch (InterruptedException ie) { break; }
            wait = Math.min(wait * 2, 30);
        }
        s.status("stopped", "", total);
    }

    private void session(Config c, Sink s) throws IOException {
        if (c.host.isEmpty()) throw new Fatal("請在設定填 e-GNSS 伺服器位址");
        if (c.mount.isEmpty()) throw new Fatal("請在設定填掛載點（可按「取得掛載點清單」）");
        s.status("connecting", c.label(), total);
        Socket k = new Socket();
        sock = k;
        k.connect(new InetSocketAddress(c.host, c.port), 10000);
        k.setSoTimeout(1000);
        OutputStream out = k.getOutputStream();
        InputStream in = new BufferedInputStream(k.getInputStream());
        out.write(request(c, c.mount).getBytes(StandardCharsets.ISO_8859_1));
        long lastGga = 0;
        String g = s.gga();
        if (g != null) { out.write((g + "\r\n").getBytes(StandardCharsets.US_ASCII)); lastGga = now(); }
        out.flush();

        String first = readLine(in, 15000);
        if (first == null) throw new IOException("伺服器沒有回應");
        String up = first.toUpperCase(Locale.ROOT);
        if (up.startsWith("ICY 200")) {
            // NTRIP 1.0：後面直接是資料
        } else if (up.startsWith("HTTP/1.")) {
            int code = parseCode(first);
            boolean table = false;
            String h;
            while ((h = readLine(in, 5000)) != null && !h.isEmpty()) {
                if (h.toLowerCase(Locale.ROOT).startsWith("content-type:") && h.toLowerCase(Locale.ROOT).contains("sourcetable")) table = true;
            }
            if (code == 401) throw new Fatal("帳號或密碼錯誤");
            if (code == 404 || (code == 200 && table)) throw new Fatal("找不到掛載點「" + c.mount + "」，請按「取得掛載點清單」重新選擇");
            if (code != 200) throw new Fatal("伺服器拒絕連線：" + first.trim());
        } else if (up.startsWith("SOURCETABLE")) {
            throw new Fatal("找不到掛載點「" + c.mount + "」，請按「取得掛載點清單」重新選擇");
        } else if (up.contains("401") || up.contains("UNAUTHORIZED")) {
            throw new Fatal("帳號或密碼錯誤");
        } else {
            throw new Fatal("伺服器回應無法辨識：" + first.trim());
        }
        s.status("connected", c.label(), total);

        byte[] buf = new byte[4096];
        long lastData = now(), lastReport = 0, opened = now();
        while (run) {
            long t = now();
            if (t - lastGga >= c.ggaSec * 1000L) {
                g = s.gga();
                if (g != null) { out.write((g + "\r\n").getBytes(StandardCharsets.US_ASCII)); out.flush(); lastGga = t; }
            }
            int n;
            try { n = in.read(buf); } catch (SocketTimeoutException e) { n = 0; }
            if (n < 0) throw new IOException("伺服器關閉連線");
            if (n > 0) {
                try { s.rtcm(buf, n); } catch (IOException ignored) { /* 接收機斷線由藍牙端處理 */ }
                total += n;
                lastData = now();
            }
            if (now() - lastData > 30000) {
                throw new IOException(s.gga() == null && lastGga == 0 && now() - opened > 30000
                        ? "30 秒沒收到改正數（接收機還沒輸出 GGA 位置）" : "30 秒沒收到改正數");
            }
            if (now() - lastReport >= 2000) { s.status("data", c.label(), total); lastReport = now(); }
        }
    }

    // ------------------------------------------------------------------
    //  掛載點清單（sourcetable）
    // ------------------------------------------------------------------
    /** 回傳 [掛載點, 說明, 格式, 是否需要 GGA("1"/"0")] 的清單 */
    public static List<String[]> sourceTable(Config c) throws IOException {
        if (c.host.isEmpty()) throw new IOException("請先填伺服器位址");
        List<String[]> out = new ArrayList<>();
        try (Socket k = new Socket()) {
            k.connect(new InetSocketAddress(c.host, c.port), 10000);
            k.setSoTimeout(15000);
            k.getOutputStream().write(request(c, "").getBytes(StandardCharsets.ISO_8859_1));
            k.getOutputStream().flush();
            InputStream in = new BufferedInputStream(k.getInputStream());
            String first = readLine(in, 15000);
            if (first == null) throw new IOException("伺服器沒有回應");
            if (parseCode(first) == 401 || first.contains("401")) throw new IOException("帳號或密碼錯誤");
            String line;
            long until = System.currentTimeMillis() + 20000;
            while ((line = readLine(in, 15000)) != null && System.currentTimeMillis() < until) {
                if (line.startsWith("ENDSOURCETABLE")) break;
                if (!line.startsWith("STR;")) continue;
                String[] f = line.split(";", -1);
                if (f.length < 4) continue;
                out.add(new String[]{f[1], f.length > 2 ? f[2] : "", f[3] + (f.length > 4 && !f[4].isEmpty() ? " " + f[4] : ""), f.length > 11 ? f[11] : ""});
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    static String request(Config c, String mount) {
        StringBuilder r = new StringBuilder();
        r.append("GET /").append(mount).append(" HTTP/1.0\r\n");
        r.append("Host: ").append(c.host).append("\r\n");
        r.append("User-Agent: ").append(AGENT).append("\r\n");
        r.append("Accept: */*\r\n");
        if (!c.user.isEmpty()) r.append("Authorization: Basic ").append(base64((c.user + ":" + c.pass).getBytes(StandardCharsets.UTF_8))).append("\r\n");
        r.append("Connection: close\r\n\r\n");
        return r.toString();
    }

    static int parseCode(String statusLine) {
        String[] p = statusLine.trim().split("\\s+");
        try { return p.length > 1 ? Integer.parseInt(p[1]) : -1; } catch (NumberFormatException e) { return -1; }
    }

    /** 讀一行（到 \n），逾時拋出 SocketTimeoutException；連線結束回傳 null */
    static String readLine(InputStream in, int timeoutMs) throws IOException {
        StringBuilder b = new StringBuilder();
        long until = System.currentTimeMillis() + timeoutMs;
        while (true) {
            int ch;
            try { ch = in.read(); } catch (SocketTimeoutException e) {
                if (System.currentTimeMillis() > until) throw e;
                continue;
            }
            if (ch < 0) return b.length() == 0 ? null : b.toString();
            if (ch == '\n') break;
            if (ch != '\r') b.append((char) ch);
            if (b.length() > 8192) break;
        }
        return b.toString();
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String base64(byte[] d) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int b = (d[i] & 0xff) << 16 | (i + 1 < d.length ? (d[i + 1] & 0xff) << 8 : 0) | (i + 2 < d.length ? d[i + 2] & 0xff : 0);
            s.append(B64[b >> 18 & 63]).append(B64[b >> 12 & 63]).append(i + 1 < d.length ? B64[b >> 6 & 63] : '=').append(i + 2 < d.length ? B64[b & 63] : '=');
        }
        return s.toString();
    }

    private static long now() { return System.currentTimeMillis(); }
}
