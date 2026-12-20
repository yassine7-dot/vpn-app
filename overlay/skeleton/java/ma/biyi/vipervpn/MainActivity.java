package ma.biyi.vipervpn;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.blinkt.openvpn.VpnProfile;
import de.blinkt.openvpn.core.ConfigParser;
import de.blinkt.openvpn.core.ConnectionStatus;
import de.blinkt.openvpn.core.IOpenVPNServiceInternal;
import de.blinkt.openvpn.core.OpenVPNService;
import de.blinkt.openvpn.core.ProfileManager;
import de.blinkt.openvpn.core.VPNLaunchHelper;
import de.blinkt.openvpn.core.VpnStatus;

/**
 * Viper VPN — Powered by YASSINE BIYI
 * Interface (WebView) + moteur OpenVPN (ics-openvpn) + serveurs publics VPN Gate.
 */
public class MainActivity extends Activity implements VpnStatus.StateListener, VpnStatus.ByteCountListener {

    private static final int REQ_VPN = 70;
    private static final String PROFILE_NAME = "Viper VPN";
    private static final String[] API_URLS = {
            "https://www.vpngate.net/api/iphone/",
            "http://www.vpngate.net/api/iphone/"
    };

    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, String> configs = new HashMap<>();
    private String pendingId = null;
    private String lastLevel = "LEVEL_NOTCONNECTED";

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#0b0d17"));
        getWindow().setNavigationBarColor(Color.parseColor("#0b0d17"));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0b0d17"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Viper");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 5);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        VpnStatus.addStateListener(this);
        VpnStatus.addByteCountListener(this);
    }

    @Override
    protected void onPause() {
        VpnStatus.removeStateListener(this);
        VpnStatus.removeByteCountListener(this);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        js("onBack()");
    }

    private void js(final String code) {
        ui.post(() -> { if (web != null) web.evaluateJavascript(code, null); });
    }

    private static String q(String v) {
        return JSONObject.quote(v == null ? "" : v);
    }

    // ---------- VPN status from the engine ----------
    @Override
    public void updateState(String state, String logmessage, int localizedResId, ConnectionStatus level, Intent intent) {
        lastLevel = level == null ? "LEVEL_NOTCONNECTED" : level.name();
        js("onState(" + q(lastLevel) + "," + q(state) + ")");
    }

    @Override
    public void setConnectedVPN(String uuid) { }

    @Override
    public void updateByteCount(long in, long out, long diffIn, long diffOut) {
        js("onBytes(" + in + "," + out + "," + diffIn + "," + diffOut + ")");
    }

    // ---------- Servers (VPN Gate) ----------
    private void fetchServers() {
        new Thread(() -> {
            String body = null;
            for (String u : API_URLS) {
                try {
                    body = download(u);
                    if (body != null && body.contains("#HostName")) break;
                } catch (Exception ignored) { body = null; }
            }
            if (body == null) { js("onServersError()"); return; }
            try {
                JSONArray arr = new JSONArray();
                BufferedReader br = new BufferedReader(new StringReader(body));
                String line;
                synchronized (configs) { configs.clear(); }
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith("*") || line.startsWith("#")) continue;
                    String[] c = line.split(",");
                    if (c.length < 15 || c[14].length() < 100) continue;
                    String id = c[0] + "_" + c[1];
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("host", c[0]);
                    o.put("ip", c[1]);
                    o.put("score", parseL(c[2]));
                    o.put("ping", parseL(c[3]));
                    o.put("speed", parseL(c[4]));
                    o.put("country", c[5]);
                    o.put("cc", c[6]);
                    o.put("sessions", parseL(c[7]));
                    arr.put(o);
                    synchronized (configs) { configs.put(id, c[14]); }
                }
                js("onServers(" + arr + ")");
            } catch (Exception e) {
                js("onServersError()");
            }
        }).start();
    }

    private static long parseL(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    private static String download(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("User-Agent", "ViperVPN/1.0");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(con.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[16384];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            return sb.toString();
        } finally {
            con.disconnect();
        }
    }

    // ---------- Connect / disconnect ----------
    private void requestConnect(String id) {
        pendingId = id;
        Intent prep = VpnService.prepare(this);
        if (prep != null) {
            try {
                startActivityForResult(prep, REQ_VPN);
            } catch (Exception e) {
                js("onError('vpn_denied')");
            }
        } else {
            onActivityResult(REQ_VPN, RESULT_OK, null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_VPN) return;
        if (resultCode != RESULT_OK) { js("onError('vpn_denied')"); return; }
        final String id = pendingId;
        new Thread(() -> startProfile(id)).start();
    }

    private void startProfile(String id) {
        try {
            String b64;
            synchronized (configs) { b64 = configs.get(id); }
            if (b64 == null) { js("onError('no_server')"); return; }
            String conf = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
            conf = conf + "\ndata-ciphers AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305:AES-128-CBC\n";

            ConfigParser cp = new ConfigParser();
            cp.parseConfig(new StringReader(conf));
            VpnProfile vp = cp.convertProfile();
            vp.mName = PROFILE_NAME;

            ProfileManager pm = ProfileManager.getInstance(this);
            for (VpnProfile old : new ArrayList<>(pm.getProfiles())) {
                if (PROFILE_NAME.equals(old.mName)) pm.removeProfile(this, old);
            }
            pm.addProfile(vp);
            ProfileManager.saveProfile(this, vp);
            pm.saveProfileList(this);

            VPNLaunchHelper.startOpenVpn(vp, getApplicationContext(), "Viper VPN", true);
        } catch (Exception e) {
            js("onError(" + q(String.valueOf(e.getMessage())) + ")");
        }
    }

    private void stopVpn() {
        Intent intent = new Intent(this, OpenVPNService.class);
        intent.setAction(OpenVPNService.START_SERVICE);
        final Context app = getApplicationContext();
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                try {
                    IOpenVPNServiceInternal s = IOpenVPNServiceInternal.Stub.asInterface(service);
                    s.stopVPN(false);
                } catch (Exception ignored) { }
                try { app.unbindService(this); } catch (Exception ignored) { }
            }
            @Override
            public void onServiceDisconnected(ComponentName name) { }
        };
        try {
            app.bindService(intent, conn, Context.BIND_AUTO_CREATE);
        } catch (Exception ignored) { }
        ProfileManager.setConnectedVpnProfileDisconnected(this);
    }

    // ---------- JS bridge ----------
    private class Bridge {
        @JavascriptInterface public void loadServers() { fetchServers(); }
        @JavascriptInterface public void connect(String id) { ui.post(() -> requestConnect(id)); }
        @JavascriptInterface public void disconnect() { ui.post(MainActivity.this::stopVpn); }
        @JavascriptInterface public String level() { return lastLevel; }
        @JavascriptInterface public void exit() { ui.post(MainActivity.this::moveTaskToBack_); }
    }

    private void moveTaskToBack_() { moveTaskToBack(true); }
}
