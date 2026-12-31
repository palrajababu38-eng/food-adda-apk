package com.foodadda.pos;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String APP_URL = "https://billing12.is-great.org";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final String PREFS = "fa_bt_prefs";
    private static final String KEY_MAC = "printer_mac";
    private static final String KEY_NAME = "printer_name";
    private static final int REQ_BT = 101;
    private static final int REQ_MIC = 102;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Object btLock = new Object();
    private BluetoothSocket activeSocket = null;
    private String activeMac = null;
    private String pendingBase64Png = null;

    private final ActivityResultLauncher<Intent> filePicker =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (fileCallback == null) return;
                Uri[] uris = null;
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri data = result.getData().getData();
                    if (data != null) uris = new Uri[]{data};
                }
                fileCallback.onReceiveValue(uris);
                fileCallback = null;
            });

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cm.setAcceptThirdPartyCookies(webView, true);
        }

        webView.addJavascriptInterface(new AndroidPrintBridge(), "AndroidPrint");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() != null ? uri.getScheme() : "";
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    if (uri.getHost() != null && uri.getHost().contains("wa.me")) {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    }
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "App not installed", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView wv, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                filePicker.launch(Intent.createChooser(intent, "Image chunein"));
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED) {
                        ActivityCompat.requestPermissions(MainActivity.this,
                                new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                        request.deny();
                    } else {
                        request.grant(request.getResources());
                    }
                });
            }
        });

        requestMicIfNeeded();
        webView.loadUrl(APP_URL);

        // App khulte hi earbuds ki tarah saved printer se silently auto-connect!
        autoConnectSavedPrinter();
    }

    private void autoConnectSavedPrinter() {
        if (!hasBtPermission()) return;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        String savedMac = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_MAC, "");
        if (savedMac == null || savedMac.isEmpty()) return;
        executor.execute(() -> {
            synchronized (btLock) {
                try {
                    ensureConnectedLocked(adapter, savedMac);
                } catch (Exception ignored) {
                    // Silent background warm-up; print time par retry hoga
                }
            }
        });
    }

    private void requestMicIfNeeded() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        }
    }

    private boolean hasBtPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestBtPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.requestPermissions(this, new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN
            }, REQ_BT);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT && pendingBase64Png != null) {
            if (hasBtPermission()) {
                String data = pendingBase64Png;
                pendingBase64Png = null;
                handlePrintPng(data);
            } else {
                pendingBase64Png = null;
                sendStatus("Bluetooth permission allow karein.", true);
            }
        }
    }

    private void sendStatus(String msg, boolean isErr) {
        final String safe = msg.replace("\\", "\\\\").replace("'", "\\'");
        runOnUiThread(() -> webView.evaluateJavascript(
                "if(typeof faSetPrintStatus==='function'){faSetPrintStatus('" + safe + "'," + isErr + ");}",
                null
        ));
    }

    private void closeSocketLocked() {
        if (activeSocket != null) {
            try { activeSocket.close(); } catch (Exception ignored) {}
            activeSocket = null;
        }
        activeMac = null;
    }

    @SuppressLint("MissingPermission")
    private BluetoothSocket openPrinterSocket(BluetoothAdapter adapter, BluetoothDevice device) throws Exception {
        adapter.cancelDiscovery();
        Exception last = null;

        // Method 1: Standard Secure SPP
        try {
            BluetoothSocket s = device.createRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            return s;
        } catch (Exception e) { last = e; }

        // Method 2: Insecure SPP (thermal printers par sabse reliable)
        try {
            Thread.sleep(250);
            BluetoothSocket s = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
            s.connect();
            return s;
        } catch (Exception e) { last = e; }

        // Method 3: Direct RFCOMM Channel 1 reflection fallback (fixes "read ret: -1")
        try {
            Thread.sleep(250);
            Method m = device.getClass().getMethod("createRfcommSocket", int.class);
            BluetoothSocket s = (BluetoothSocket) m.invoke(device, 1);
            s.connect();
            return s;
        } catch (Exception e) { last = e; }

        throw last != null ? last : new Exception("Printer connect fail");
    }

    @SuppressLint("MissingPermission")
    private BluetoothSocket ensureConnectedLocked(BluetoothAdapter adapter, String mac) throws Exception {
        if (activeSocket != null && activeSocket.isConnected() && mac.equals(activeMac)) {
            return activeSocket;
        }
        closeSocketLocked();
        BluetoothDevice device = adapter.getRemoteDevice(mac);
        BluetoothSocket s = openPrinterSocket(adapter, device);
        activeSocket = s;
        activeMac = mac;
        return s;
    }

    private void handlePrintPng(String dataUrl) {
        if (!hasBtPermission()) {
            pendingBase64Png = dataUrl;
            requestBtPermission();
            return;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            sendStatus("Phone mein Bluetooth nahi hai.", true);
            return;
        }
        if (!adapter.isEnabled()) {
            sendStatus("Pehle phone ka Bluetooth ON karein.", true);
            return;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String savedMac = prefs.getString(KEY_MAC, "");
        if (savedMac != null && !savedMac.isEmpty()) {
            printToMac(adapter, savedMac, prefs.getString(KEY_NAME, "Printer"), dataUrl);
        } else {
            runOnUiThread(() -> showPrinterPicker(adapter, dataUrl));
        }
    }

    @SuppressLint("MissingPermission")
    private void showPrinterPicker(BluetoothAdapter adapter, String dataUrl) {
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        if (bonded == null || bonded.isEmpty()) {
            sendStatus("Settings > Bluetooth mein Printer001 pair karein (PIN 0000).", true);
            return;
        }
        List<BluetoothDevice> list = new ArrayList<>(bonded);
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            String nm = list.get(i).getName();
            labels[i] = (nm != null ? nm : "Unknown") + " (" + list.get(i).getAddress() + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("Bluetooth Printer Chunein")
                .setItems(labels, (d, idx) -> {
                    BluetoothDevice dev = list.get(idx);
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(KEY_MAC, dev.getAddress())
                            .putString(KEY_NAME, dev.getName() != null ? dev.getName() : "Printer")
                            .apply();
                    printToMac(adapter, dev.getAddress(), dev.getName(), dataUrl);
                })
                .setNegativeButton("Cancel", (d, w) -> sendStatus("Printer select nahi hua.", true))
                .show();
    }

    private void writeBitmapBands(OutputStream os, Bitmap bmp) throws Exception {
        os.write(new byte[]{0x1B, 0x40});
        os.flush();
        Thread.sleep(60);

        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int widthBytes = (w + 7) / 8;
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);

        int bandH = 24;
        for (int y0 = 0; y0 < h; y0 += bandH) {
            int bh = Math.min(bandH, h - y0);
            ByteArrayOutputStream band = new ByteArrayOutputStream();
            band.write(0x1D); band.write(0x76); band.write(0x30); band.write(0x00);
            band.write(widthBytes & 0xFF); band.write((widthBytes >> 8) & 0xFF);
            band.write(bh & 0xFF); band.write((bh >> 8) & 0xFF);

            for (int dy = 0; dy < bh; dy++) {
                int y = y0 + dy;
                for (int xb = 0; xb < widthBytes; xb++) {
                    int b = 0;
                    for (int bit = 0; bit < 8; bit++) {
                        int x = xb * 8 + bit;
                        if (x < w) {
                            int c = pixels[y * w + x];
                            int lum = (int) (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c));
                            if (lum < 175) b |= (0x80 >> bit);
                        }
                    }
                    band.write(b);
                }
            }
            byte[] data = band.toByteArray();
            int step = 256;
            for (int i = 0; i < data.length; i += step) {
                os.write(data, i, Math.min(step, data.length - i));
                os.flush();
            }
            Thread.sleep(25);
        }

        // Feed 3 lines + partial cut
        os.write(new byte[]{0x1B, 0x64, 0x03, 0x1D, 0x56, 0x42, 0x00});
        os.flush();
    }

    @SuppressLint("MissingPermission")
    private void printToMac(BluetoothAdapter adapter, String mac, String name, String dataUrl) {
        sendStatus((name != null ? name : "Printer") + " se print ho raha hai...", false);
        executor.execute(() -> {
            try {
                String b64 = dataUrl;
                int comma = b64.indexOf(',');
                if (comma != -1) b64 = b64.substring(comma + 1);
                byte[] imgBytes = Base64.decode(b64, Base64.DEFAULT);
                Bitmap bmp = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length);
                if (bmp == null) throw new Exception("Receipt image decode fail");
                if (bmp.getWidth() != 576) {
                    int newH = Math.max(1, Math.round(bmp.getHeight() * (576f / bmp.getWidth())));
                    bmp = Bitmap.createScaledBitmap(bmp, 576, newH, true);
                }

                // 2 attempts: pehle existing earbud-style socket se instant print; toot gaya ho to silent reconnect + retry!
                Exception lastErr = null;
                for (int attempt = 1; attempt <= 2; attempt++) {
                    synchronized (btLock) {
                        try {
                            BluetoothSocket socket = ensureConnectedLocked(adapter, mac);
                            writeBitmapBands(socket.getOutputStream(), bmp);
                            sendStatus("Bill print ho gaya!", false);
                            return;
                        } catch (Exception e) {
                            lastErr = e;
                            closeSocketLocked();
                            if (attempt == 1) {
                                sendStatus("Reconnect karke dobara print ho raha hai...", false);
                                Thread.sleep(350);
                            }
                        }
                    }
                }
                throw lastErr != null ? lastErr : new Exception("Printer connect fail");
            } catch (Exception e) {
                sendStatus("Print fail: " + e.getMessage() + " (Printer ON check karein)", true);
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        synchronized (btLock) {
            closeSocketLocked();
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    public class AndroidPrintBridge {
        @JavascriptInterface
        public void printPng(String dataUrl) {
            handlePrintPng(dataUrl);
        }

        @JavascriptInterface
        public void forgetPrinter() {
            synchronized (btLock) {
                closeSocketLocked();
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().clear().apply();
            sendStatus("Printer reset ho gaya. Agle print par naya printer chunein.", false);
        }

        @JavascriptInterface
        public boolean isReady() {
            return true;
        }
    }
}
