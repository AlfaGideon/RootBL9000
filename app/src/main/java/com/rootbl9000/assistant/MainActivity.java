package com.rootbl9000.assistant;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    private static final int REQ_PICK_IMAGE = 1001;
    private static final int REQ_SAVE_SCRIPT = 1002;
    private static final int REQ_INSTALL_PERMISSION = 1003;
    private static final int REQ_NEARBY_WIFI_PERMISSION = 1004;
    static final String EXTRA_TOOL_ID = "com.rootbl9000.assistant.extra.TOOL_ID";
    private static final String UPDATE_MANIFEST_URL =
            "https://github.com/AlfaGideon/RootBL9000/raw/main/releases/update.json";
    private static final String UPDATE_APK_PREFIX =
            "https://github.com/AlfaGideon/RootBL9000/raw/main/releases/";

    // The selected releases are pinned (not a moving "latest" URL) and verified by SHA-256.
    private static final ToolRelease[] OFFICIAL_TOOL_RELEASES = new ToolRelease[]{
            new ToolRelease("magisk", "Magisk", "v30.7", "com.topjohnwu.magisk",
                    "Magisk-v30.7.apk",
                    "https://github.com/topjohnwu/Magisk/releases/download/v30.7/Magisk-v30.7.apk",
                    "e0d32d2123532860f97123d927b1bb86c4e08e6fd8a48bfc6b5bee0afae9ebd5", 11613864L, 0L),
            new ToolRelease("kernelsu", "KernelSU", "v3.3.0", "me.weishu.kernelsu",
                    "KernelSU_v3.3.0_32601-release.apk",
                    "https://github.com/tiann/KernelSU/releases/download/v3.3.0/KernelSU_v3.3.0_32601-release.apk",
                    "c197060ecb89702e7d54a4c95e29cf5e8d97369bbbb436979ab7fd6bcde7b077", 10777987L, 0L),
            new ToolRelease("apatch", "APatch", "11282", "me.bmax.apatch",
                    "APatch_11282_e8e4651_HEAD-release-signed.apk",
                    "https://github.com/bmax121/APatch/releases/download/11282/APatch_11282_e8e4651_HEAD-release-signed.apk",
                    "d6bf0dbcab95fb9a3aa111c35efd945267bcce3a41377c3297c3c1a9eab421a5", 6716426L, 0L)
    };

    private static volatile MainActivity resumedActivity;
    private static volatile String queuedInstallToolId;
    private static volatile int queuedInstallStatus = -1;
    private static volatile String queuedInstallMessage = "";
    private final Set<String> activeToolDownloads = new HashSet<String>();
    private WebView webView;
    private WifiPhoneLink wifiPhoneLink;
    private volatile String wifiLinkState = "idle";
    private volatile String wifiLinkMessage = "Выберите роль и подключите оба телефона к одной Wi-Fi-сети.";
    private volatile boolean wifiLinkVersionsMatch;
    private volatile boolean wifiLinkTargetIsBv8900;
    private int pendingWifiStartMode;
    private boolean pendingDeveloperSettingsActivation;
    private String pendingScriptContent = "";
    private File pendingInstallApk;
    private ToolRelease pendingInstallTool;
    private volatile ToolRelease availableAssistantUpdate;
    private volatile boolean updateCheckRunning;

    private static final class ToolRelease {
        final String id;
        final String name;
        final String version;
        final String packageName;
        final String fileName;
        final String downloadUrl;
        final String sha256;
        final long expectedSize;
        final long expectedVersionCode;

        ToolRelease(String id, String name, String version, String packageName,
                    String fileName, String downloadUrl, String sha256, long expectedSize,
                    long expectedVersionCode) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.packageName = packageName;
            this.fileName = fileName;
            this.downloadUrl = downloadUrl;
            this.sha256 = sha256;
            this.expectedSize = expectedSize;
            this.expectedVersionCode = expectedVersionCode;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumedActivity = this;
        String toolId = queuedInstallToolId;
        int status = queuedInstallStatus;
        String message = queuedInstallMessage;
        if (toolId != null && status >= 0) {
            queuedInstallToolId = null;
            queuedInstallStatus = -1;
            queuedInstallMessage = "";
            publishInstallResult(this, toolId, status, message);
        }
        if (pendingDeveloperSettingsActivation) {
            pendingDeveloperSettingsActivation = false;
            if (isDeveloperOptionsEnabled()) {
                showToast("Режим разработчика включён. Открываю его настройки.");
                openDeveloperSettingsScreen();
            } else {
                showToast("Режим разработчика не включён. В разделе «О телефоне» нажмите «Номер сборки» 7 раз.");
            }
        }
        refreshDiagnosticsAfterResume();
    }

    @Override
    protected void onPause() {
        if (resumedActivity == this) resumedActivity = null;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (wifiPhoneLink != null) wifiPhoneLink.destroy();
        super.onDestroy();
    }

    private boolean isDeveloperOptionsEnabled() {
        try {
            return Settings.Global.getInt(getContentResolver(),
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void openDeveloperSettingsScreen() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            startActivity(intent);
        } catch (Throwable ignored) {
            openDeviceInfoSettingsScreen();
        }
    }

    private void openDeviceInfoSettingsScreen() {
        try {
            Intent intent = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
            startActivity(intent);
        } catch (Throwable ignored) {
            try {
                Intent fallback = new Intent(Settings.ACTION_SETTINGS);
                startActivity(fallback);
            } catch (Throwable ignoredAgain) {
            }
        }
    }

    private void openDeveloperSettingsOrSetup() {
        if (isDeveloperOptionsEnabled()) {
            openDeveloperSettingsScreen();
            return;
        }
        // Android exposes the general device-info screen, not a stable intent for the Build number row.
        pendingDeveloperSettingsActivation = true;
        showToast("Откроется «О телефоне». Найдите «Номер сборки» и нажмите 7 раз.");
        openDeviceInfoSettingsScreen();
    }

    private void startWifiPairing(boolean source) {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                != PackageManager.PERMISSION_GRANTED) {
            pendingWifiStartMode = source ? 1 : 2;
            requestPermissions(new String[]{Manifest.permission.NEARBY_WIFI_DEVICES},
                    REQ_NEARBY_WIFI_PERMISSION);
            return;
        }
        pendingWifiStartMode = 0;
        if (wifiPhoneLink == null) return;
        if (source) wifiPhoneLink.startSource();
        else wifiPhoneLink.startTarget();
    }

    private void publishWifiLinkStatus(final String state, final String message,
                                       final boolean versionsMatch, final boolean targetIsBv8900) {
        wifiLinkState = state;
        wifiLinkMessage = message;
        wifiLinkVersionsMatch = versionsMatch;
        wifiLinkTargetIsBv8900 = targetIsBv8900;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                renderWifiLinkStatusInWebView();
            }
        });
    }

    private void renderWifiLinkStatusInWebView() {
        if (webView == null) return;
        JSONObject data = new JSONObject();
        try {
            data.put("state", wifiLinkState);
            data.put("message", wifiLinkMessage);
            data.put("versionsMatch", wifiLinkVersionsMatch);
            data.put("targetIsBv8900", wifiLinkTargetIsBv8900);
        } catch (Exception ignored) {
            return;
        }
        webView.evaluateJavascript(
                "if (typeof onWifiLinkStatus === 'function') onWifiLinkStatus("
                        + data.toString() + ");", null);
    }

    private void refreshDiagnosticsAfterResume() {
        final WebView currentWebView = webView;
        if (currentWebView == null) return;
        currentWebView.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (webView == currentWebView) {
                    currentWebView.evaluateJavascript(
                            "if (typeof refreshAll === 'function') refreshAll();", null);
                }
            }
        }, 250L);
    }

    static void publishInstallResult(final Context context, final String toolId,
                                     final int status, final String statusMessage) {
        final MainActivity activity = resumedActivity;
        if (activity != null) {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (status == PackageInstaller.STATUS_SUCCESS) {
                        activity.notifyToolStatus(toolId, "installed", 100,
                                "Установка завершена. " + statusMessage);
                    } else {
                        activity.notifyToolStatus(toolId, "error", 100,
                                "Установка отменена или не выполнена: " + statusMessage);
                    }
                }
            });
        } else {
            queuedInstallToolId = toolId;
            queuedInstallStatus = status;
            queuedInstallMessage = statusMessage != null ? statusMessage : "";
            String message = status == PackageInstaller.STATUS_SUCCESS
                    ? "Приложение установлено. Откройте его из списка приложений."
                    : "Установка не завершена: " + statusMessage;
            Toast.makeText(context.getApplicationContext(), message, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        try {
            if (Build.VERSION.SDK_INT >= 21) {
                Method setStatusBarColor = Window.class.getMethod("setStatusBarColor", int.class);
                setStatusBarColor.invoke(getWindow(), Color.parseColor("#0B1120"));
                Method setNavBarColor = Window.class.getMethod("setNavigationBarColor", int.class);
                setNavBarColor.invoke(getWindow(), Color.parseColor("#0B1120"));
            }
        } catch (Throwable ignored) {
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0B1120"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setDefaultTextEncodingName("UTF-8");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                renderWifiLinkStatusInWebView();
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new NativeBridge(), "AndroidBridge");
        wifiPhoneLink = new WifiPhoneLink(this, new WifiPhoneLink.Listener() {
            @Override
            public void onStatus(String state, String message,
                                 boolean versionsMatch, boolean targetIsBv8900) {
                publishWifiLinkStatus(state, message, versionsMatch, targetIsBv8900);
            }
        });

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NEARBY_WIFI_PERMISSION) return;
        int requestedMode = pendingWifiStartMode;
        pendingWifiStartMode = 0;
        if (requestedMode == 0) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startWifiPairing(requestedMode == 1);
        } else {
            publishWifiLinkStatus("permission_denied",
                    "Разрешите доступ «Устройства поблизости», чтобы обнаружить BV8900 в Wi-Fi-сети.",
                    false, requestedMode == 2);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_INSTALL_PERMISSION) {
            ToolRelease tool = pendingInstallTool;
            File apk = pendingInstallApk;
            pendingInstallTool = null;
            pendingInstallApk = null;
            if (tool == null || apk == null) return;
            if (Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) {
                installVerifiedTool(tool, apk);
            } else {
                notifyToolStatus(tool.id, "error", 0,
                        "Не разрешена установка APK из приложения. Разрешите её в настройках Android и повторите.");
            }
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_PICK_IMAGE) {
            String reportJson = inspectBootImageUri(uri);
            sendJsonToJs("window.onBootImageInspected", reportJson);
        } else if (requestCode == REQ_SAVE_SCRIPT) {
            boolean ok = writeTextToUri(uri, pendingScriptContent);
            showToast(ok ? "Файл успешно сохранён!" : "Ошибка при сохранении файла");
        }
    }

    private void sendJsonToJs(final String fnName, final String rawJson) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView == null) return;
                String escaped = rawJson
                        .replace("\\", "\\\\")
                        .replace("'", "\\'")
                        .replace("\n", "\\n")
                        .replace("\r", "");
                webView.loadUrl("javascript:" + fnName + "('" + escaped + "');");
            }
        });
    }

    private void showToast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private long getInstalledAppVersionCode() throws Exception {
        return getPackageInfoVersionCode(getPackageManager().getPackageInfo(getPackageName(), 0));
    }

    private long getPackageInfoVersionCode(PackageInfo packageInfo) {
        if (Build.VERSION.SDK_INT >= 28) return packageInfo.getLongVersionCode();
        return packageInfo.versionCode;
    }

    private String getInstalledAppVersionName() {
        try {
            String versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return versionName != null ? versionName : "unknown";
        } catch (Exception ignored) {
            return "unknown";
        }
    }

    private boolean isTrustedGitHubResponse(HttpURLConnection connection) {
        if (connection == null || connection.getURL() == null
                || !"https".equalsIgnoreCase(connection.getURL().getProtocol())) return false;
        String host = connection.getURL().getHost();
        return "github.com".equalsIgnoreCase(host)
                || "raw.githubusercontent.com".equalsIgnoreCase(host);
    }

    private boolean archiveVersionMatches(ToolRelease tool, PackageInfo archiveInfo) {
        if (archiveInfo == null || !tool.packageName.equals(archiveInfo.packageName)) return false;
        if (tool.expectedVersionCode > 0L
                && getPackageInfoVersionCode(archiveInfo) != tool.expectedVersionCode) return false;
        return !"assistant-update".equals(tool.id)
                || tool.version.equals(archiveInfo.versionName);
    }

    private void checkForAssistantUpdates() {
        synchronized (this) {
            if (updateCheckRunning) return;
            updateCheckRunning = true;
        }
        availableAssistantUpdate = null;
        notifyToolStatus("assistant-update", "checking", 0, "Проверяю доступность обновления…");
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL(UPDATE_MANIFEST_URL).openConnection();
                    connection.setInstanceFollowRedirects(true);
                    connection.setConnectTimeout(20000);
                    connection.setReadTimeout(20000);
                    connection.setUseCaches(false);
                    connection.setRequestProperty("Cache-Control", "no-cache");
                    connection.setRequestProperty("User-Agent", "Blackview-Root-Assistant/1.3.4");
                    connection.setRequestProperty("Accept", "application/json");
                    int responseCode = connection.getResponseCode();
                    if (responseCode != HttpURLConnection.HTTP_OK) {
                        throw new Exception("Сервер обновлений ответил HTTP " + responseCode + ".");
                    }
                    if (!isTrustedGitHubResponse(connection)) {
                        throw new Exception("Манифест обновления перенаправлен на недоверенный адрес.");
                    }

                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    InputStream input = connection.getInputStream();
                    try {
                        byte[] chunk = new byte[4096];
                        int read;
                        int total = 0;
                        while ((read = input.read(chunk)) != -1) {
                            total += read;
                            if (total > 65536) throw new Exception("Манифест обновления слишком большой.");
                            buffer.write(chunk, 0, read);
                        }
                    } finally {
                        try { input.close(); } catch (Exception ignored) { }
                    }

                    JSONObject manifest = new JSONObject(new String(buffer.toByteArray(), "UTF-8"));
                    String packageName = manifest.optString("packageName", "");
                    long targetVersionCode = manifest.optLong("versionCode", -1L);
                    String versionName = manifest.optString("versionName", "");
                    String fileName = manifest.optString("fileName", "");
                    String apkUrl = manifest.optString("apkUrl", "");
                    String sha256 = manifest.optString("sha256", "");
                    long size = manifest.optLong("size", -1L);

                    if (!getPackageName().equals(packageName)) {
                        throw new Exception("Манифест относится к другому Android-приложению.");
                    }
                    if (targetVersionCode <= 0 || versionName.length() > 64
                            || !versionName.matches("[A-Za-z0-9][A-Za-z0-9.+_-]{0,63}")) {
                        throw new Exception("В манифесте некорректно указана версия приложения.");
                    }
                    if (!fileName.matches("[A-Za-z0-9._-]+\\.apk")
                            || !apkUrl.equals(UPDATE_APK_PREFIX + fileName)) {
                        throw new Exception("Ссылка обновления не совпадает с разрешённым путём репозитория.");
                    }
                    if (!sha256.matches("(?i)[0-9a-f]{64}")) {
                        throw new Exception("В манифесте некорректная SHA-256.");
                    }
                    if (size <= 0 || size > 200L * 1024L * 1024L) {
                        throw new Exception("В манифесте некорректный размер APK.");
                    }
                    if (targetVersionCode <= getInstalledAppVersionCode()) {
                        notifyToolStatus("assistant-update", "current", 0,
                                "Установлена последняя опубликованная версия (" + getInstalledAppVersionName() + ").");
                        return;
                    }

                    ToolRelease update = new ToolRelease("assistant-update", "Blackview Root Помощник",
                            versionName, packageName, fileName, apkUrl, sha256.toLowerCase(Locale.US),
                            size, targetVersionCode);
                    availableAssistantUpdate = update;
                    notifyToolStatus("assistant-update", "available", 0,
                            "Доступна версия " + versionName + ". Нажмите «Скачать и установить».");
                } catch (final Exception e) {
                    String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    notifyToolStatus("assistant-update", "error", 0,
                            "Не удалось проверить обновление: " + reason + " Проверьте интернет и повторите.");
                } finally {
                    if (connection != null) connection.disconnect();
                    synchronized (MainActivity.this) {
                        updateCheckRunning = false;
                    }
                }
            }
        }, "assistant-update-check");
        worker.start();
    }

    private ToolRelease findOfficialTool(String rawId) {
        if (rawId == null) return null;
        String id = rawId.trim().toLowerCase(Locale.US);
        if ("assistant-update".equals(id)) return availableAssistantUpdate;
        for (ToolRelease tool : OFFICIAL_TOOL_RELEASES) {
            if (tool.id.equals(id)) return tool;
        }
        return null;
    }

    private void notifyToolStatus(String toolId, String status, int progress, String message) {
        try {
            JSONObject event = new JSONObject();
            event.put("id", toolId);
            event.put("status", status);
            event.put("progress", progress);
            event.put("message", message != null ? message : "");
            String callback = "assistant-update".equals(toolId)
                    ? "window.onAssistantUpdateEvent" : "window.onOfficialToolEvent";
            sendJsonToJs(callback, event.toString());
        } catch (Exception ignored) {
        }
    }

    private void beginOfficialToolDownload(String rawId) {
        final ToolRelease tool = findOfficialTool(rawId);
        if (tool == null) {
            notifyToolStatus("", "error", 0, "Неизвестное приложение для установки.");
            return;
        }
        synchronized (activeToolDownloads) {
            if (!activeToolDownloads.add(tool.id)) {
                notifyToolStatus(tool.id, "downloading", 0, "Загрузка уже выполняется.");
                return;
            }
        }

        notifyToolStatus(tool.id, "downloading", 0,
                "Загрузка закреплённого официального APK " + tool.version + "…");
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                File partFile = null;
                HttpURLConnection connection = null;
                try {
                    File apkDirectory = new File(getFilesDir(), "official-apks");
                    if (!apkDirectory.exists() && !apkDirectory.mkdirs()) {
                        throw new Exception("Не удалось создать папку для временной загрузки.");
                    }
                    final File apkFile = new File(apkDirectory, tool.fileName);

                    if (apkFile.isFile() && apkFile.length() == tool.expectedSize
                            && tool.sha256.equals(sha256File(apkFile))) {
                        PackageInfo cachedInfo = getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
                        if (archiveVersionMatches(tool, cachedInfo)) {
                            final String cachedVersion = cachedInfo.versionName;
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    handleVerifiedToolApk(tool, apkFile, cachedVersion);
                                }
                            });
                            return;
                        }
                        apkFile.delete();
                    }

                    partFile = new File(apkDirectory, tool.fileName + ".part");
                    if (partFile.exists()) partFile.delete();
                    URL url = new URL(tool.downloadUrl);
                    connection = (HttpURLConnection) url.openConnection();
                    connection.setInstanceFollowRedirects(true);
                    connection.setConnectTimeout(25000);
                    connection.setReadTimeout(45000);
                    connection.setUseCaches(false);
                    connection.setRequestProperty("User-Agent", "Blackview-Root-Assistant/1.3.4");
                    connection.setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream");

                    int responseCode = connection.getResponseCode();
                    if (responseCode != HttpURLConnection.HTTP_OK) {
                        throw new Exception("Сервер вернул HTTP " + responseCode + ". Повторите позже.");
                    }
                    if ("assistant-update".equals(tool.id) && !isTrustedGitHubResponse(connection)) {
                        throw new Exception("Ссылка обновления перенаправлена на недоверенный адрес.");
                    }
                    if (connection.getURL() == null || !"https".equalsIgnoreCase(connection.getURL().getProtocol())) {
                        throw new Exception("Ссылка загрузки не использует защищённое HTTPS-соединение.");
                    }
                    long contentLength = connection.getContentLengthLong();
                    if (contentLength > 0 && contentLength != tool.expectedSize) {
                        throw new Exception("Размер файла не совпал с зафиксированным релизом; установка отменена.");
                    }

                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    InputStream input = connection.getInputStream();
                    FileOutputStream output = new FileOutputStream(partFile);
                    try {
                        byte[] buffer = new byte[32768];
                        long total = 0;
                        int read;
                        int lastReported = -5;
                        while ((read = input.read(buffer)) != -1) {
                            total += read;
                            if (total > tool.expectedSize) {
                                throw new Exception("Загруженный файл больше ожидаемого размера.");
                            }
                            digest.update(buffer, 0, read);
                            output.write(buffer, 0, read);
                            int progress = (int) Math.min(99L, total * 100L / tool.expectedSize);
                            if (progress >= lastReported + 5) {
                                lastReported = progress;
                                notifyToolStatus(tool.id, "downloading", progress,
                                        "Загрузка " + progress + "% — " + tool.version);
                            }
                        }
                        output.flush();
                        output.getFD().sync();
                        if (total != tool.expectedSize) {
                            throw new Exception("Загрузка завершилась не полностью; файл удалён.");
                        }
                        String actualSha256 = bytesToHex(digest.digest());
                        if (!tool.sha256.equalsIgnoreCase(actualSha256)) {
                            throw new Exception("Контрольная сумма SHA-256 не совпала. Файл не будет установлен.");
                        }
                    } finally {
                        try { input.close(); } catch (Exception ignored) { }
                        try { output.close(); } catch (Exception ignored) { }
                    }

                    if (apkFile.exists() && !apkFile.delete()) {
                        throw new Exception("Не удалось заменить старый APK-файл.");
                    }
                    if (!partFile.renameTo(apkFile)) {
                        throw new Exception("Не удалось сохранить загруженный APK.");
                    }
                    partFile = null;

                    PackageInfo archiveInfo = getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
                    if (!archiveVersionMatches(tool, archiveInfo)) {
                        apkFile.delete();
                        throw new Exception("Пакет или версия APK не совпали с ожидаемым релизом " + tool.name + ".");
                    }
                    final String archiveVersion = archiveInfo.versionName;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            handleVerifiedToolApk(tool, apkFile, archiveVersion);
                        }
                    });
                } catch (final Exception e) {
                    if (partFile != null && partFile.exists()) partFile.delete();
                    final String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    notifyToolStatus(tool.id, "error", 0,
                            "Не удалось скачать/проверить APK: " + reason + " Проверьте интернет и повторите.");
                } finally {
                    if (connection != null) connection.disconnect();
                    synchronized (activeToolDownloads) {
                        activeToolDownloads.remove(tool.id);
                    }
                }
            }
        }, "official-apk-" + tool.id);
        worker.start();
    }

    private void handleVerifiedToolApk(final ToolRelease tool, final File apkFile, String archiveVersion) {
        String versionText = archiveVersion != null && !archiveVersion.isEmpty()
                ? " Версия APK: " + archiveVersion + "." : "";
        notifyToolStatus(tool.id, "verified", 100,
                "Официальный файл и SHA-256 проверены." + versionText + " Подготавливаю установку Android…");

        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pendingInstallTool = tool;
            pendingInstallApk = apkFile;
            notifyToolStatus(tool.id, "permission", 100,
                    "Разрешите установку неизвестных приложений именно для «Blackview Root Помощник», затем вернитесь назад.");
            try {
                Intent settingsIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(settingsIntent, REQ_INSTALL_PERMISSION);
            } catch (Exception e) {
                pendingInstallTool = null;
                pendingInstallApk = null;
                notifyToolStatus(tool.id, "error", 100,
                        "Не удалось открыть разрешение установки APK в настройках Android.");
            }
            return;
        }
        installVerifiedTool(tool, apkFile);
    }

    private void installVerifiedTool(ToolRelease tool, File apkFile) {
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        int sessionId = -1;
        try {
            if (apkFile == null || !apkFile.isFile() || apkFile.length() != tool.expectedSize
                    || !tool.sha256.equals(sha256File(apkFile))) {
                throw new Exception("APK отсутствует или не прошёл повторную проверку SHA-256.");
            }
            PackageInfo archiveInfo = getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
            if (!archiveVersionMatches(tool, archiveInfo)) {
                throw new Exception("Пакет или версия APK не совпали с ожидаемым релизом.");
            }

            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(tool.packageName);
            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            InputStream input = new FileInputStream(apkFile);
            OutputStream output = session.openWrite("base.apk", 0, apkFile.length());
            try {
                byte[] buffer = new byte[32768];
                int read;
                while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                output.flush();
                session.fsync(output);
            } finally {
                try { input.close(); } catch (Exception ignored) { }
                try { output.close(); } catch (Exception ignored) { }
            }

            Intent statusIntent = new Intent(this, InstallStatusReceiver.class);
            statusIntent.setAction(getPackageName() + ".INSTALL_STATUS." + sessionId);
            statusIntent.putExtra(EXTRA_TOOL_ID, tool.id);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) pendingFlags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent callback = PendingIntent.getBroadcast(this, sessionId, statusIntent, pendingFlags);
            notifyToolStatus(tool.id, "installing", 100,
                    "APK проверен. Подтвердите установку в системном окне Android.");
            session.commit(callback.getIntentSender());
            session.close();
            session = null;
        } catch (Exception e) {
            if (session != null) {
                try { session.abandon(); } catch (Exception ignored) { }
                try { session.close(); } catch (Exception ignored) { }
            } else if (sessionId >= 0) {
                try { installer.abandonSession(sessionId); } catch (Exception ignored) { }
            }
            String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            notifyToolStatus(tool.id, "error", 100, "Не удалось передать APK установщику Android: " + reason);
        }
    }

    private String sha256File(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        InputStream input = new FileInputStream(file);
        try {
            byte[] buffer = new byte[32768];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        } finally {
            input.close();
        }
        return bytesToHex(digest.digest());
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.US, "%02x", value & 0xff));
        return result.toString();
    }

    private boolean writeTextToUri(Uri uri, String content) {
        OutputStream os = null;
        try {
            os = getContentResolver().openOutputStream(uri);
            if (os == null) return false;
            os.write(content.getBytes("UTF-8"));
            os.flush();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private String inspectBootImageUri(Uri uri) {
        InputStream is = null;
        try {
            JSONObject out = new JSONObject();
            ContentResolver cr = getContentResolver();

            String displayName = "boot.img";
            long fileSize = -1L;
            Cursor cursor = null;
            try {
                cursor = cr.query(uri, null, null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx);
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) fileSize = cursor.getLong(sizeIdx);
                }
            } catch (Exception ignored) {
            } finally {
                if (cursor != null) cursor.close();
            }

            is = cr.openInputStream(uri);
            if (is == null) {
                out.put("ok", false);
                out.put("error", "Не удалось открыть выбранный файл.");
                return out.toString();
            }

            byte[] header = new byte[4096];
            int totalRead = 0;
            while (totalRead < header.length) {
                int r = is.read(header, totalRead, header.length - totalRead);
                if (r <= 0) break;
                totalRead += r;
            }

            out.put("ok", true);
            out.put("fileName", displayName);
            out.put("fileSize", fileSize);
            out.put("bytesRead", totalRead);

            if (totalRead < 64) {
                out.put("type", "UNKNOWN_TOO_SMALL");
                out.put("valid", false);
                out.put("summary", "Файл слишком мал (< 64 байт) — это не образ раздела Android.");
                return out.toString();
            }

            String magic8 = new String(header, 0, 8, "US-ASCII");
            String magic4 = new String(header, 0, 4, "US-ASCII");

            if ("ANDROID!".equals(magic8)) {
                int headerVersion = readLeInt(header, 40);
                out.put("valid", true);
                out.put("magic", "ANDROID!");
                out.put("headerVersion", headerVersion);

                if (headerVersion >= 3 && headerVersion <= 4) {
                    int kernelSize = readLeInt(header, 8);
                    int ramdiskSize = readLeInt(header, 12);
                    int osVersionRaw = readLeInt(header, 16);
                    int headerSize = readLeInt(header, 20);
                    String cmdline = readNullTermString(header, 44, Math.min(512, totalRead - 44));

                    int osMajor = (osVersionRaw >> 25) & 0x7F;
                    int osMinor = (osVersionRaw >> 18) & 0x7F;
                    int osPatch = (osVersionRaw >> 11) & 0x7F;
                    int patchYear = ((osVersionRaw >> 4) & 0x7F) + 2000;
                    int patchMonth = osVersionRaw & 0x0F;

                    out.put("type", "ANDROID_BOOT_V" + headerVersion);
                    out.put("kernelSize", kernelSize);
                    out.put("ramdiskSize", ramdiskSize);
                    out.put("headerSize", headerSize);
                    out.put("osVersion", osMajor + "." + osMinor + "." + osPatch);
                    out.put("osPatchLevel", patchYear + "-" + (patchMonth < 10 ? "0" + patchMonth : "" + patchMonth));
                    out.put("cmdline", cmdline);
                    out.put("hasRamdisk", ramdiskSize > 0);
                    out.put("hasKernel", kernelSize > 0);

                    String note;
                    if (kernelSize > 0 && ramdiskSize > 0) {
                        note = "Отлично! Стандартный образ Android Boot v" + headerVersion + " с ядром и ramdisk. Полностью подходит для патчинга в Magisk (Select and Patch a File).";
                    } else if (kernelSize > 0 && ramdiskSize == 0) {
                        note = "Образ Boot v" + headerVersion + " содержит ядро (GKI), но ramdisk = 0 байт. На некоторых прошивках Android 13/14 ramdisk вынесен в раздел init_boot (init_boot_a / init_boot_b). Проверьте в Magisk: если при патчинге этого файла рут не активируется, слейте через MTKClient также раздел init_boot активного слота!";
                    } else if (kernelSize == 0 && ramdiskSize > 0) {
                        note = "Это образ init_boot (содержит ramdisk без ядра, Boot Header v" + headerVersion + "). Идеально подходит для патчинга в Magisk на GKI Android 13/14!";
                    } else {
                        note = "Заголовок ANDROID! v" + headerVersion + " распознан.";
                    }
                    out.put("summary", note);
                } else {
                    int kernelSize = readLeInt(header, 8);
                    int ramdiskSize = readLeInt(header, 16);
                    int pageSize = readLeInt(header, 36);
                    String cmdline = readNullTermString(header, 64, Math.min(512, totalRead - 64));
                    out.put("type", "ANDROID_BOOT_V" + headerVersion);
                    out.put("kernelSize", kernelSize);
                    out.put("ramdiskSize", ramdiskSize);
                    out.put("pageSize", pageSize);
                    out.put("cmdline", cmdline);
                    out.put("hasRamdisk", ramdiskSize > 0);
                    out.put("hasKernel", kernelSize > 0);
                    out.put("summary", "Валидный образ Android Boot (Header v" + headerVersion + ", page " + pageSize + " байт). Готов к патчингу в Magisk!");
                }
            } else if ("VNDRBOOT".equals(magic8)) {
                out.put("valid", true);
                out.put("magic", "VNDRBOOT");
                out.put("type", "VENDOR_BOOT");
                out.put("summary", "Это образ раздела vendor_boot (VNDRBOOT). Обычно Magisk патчит boot или init_boot, а не vendor_boot.");
            } else if ("AVB0".equals(magic4)) {
                out.put("valid", true);
                out.put("magic", "AVB0");
                out.put("type", "VBMETA");
                out.put("summary", "Это образ раздела vbmeta (Android Verified Boot 2.0). Используется для отключения проверки подписи (--disable-verity --disable-verification), но НЕ для патчинга в Magisk.");
            } else if ("BFBF".equals(magic4)) {
                out.put("valid", true);
                out.put("magic", "BFBF");
                out.put("type", "MTK_BFBF_SIGNED");
                out.put("summary", "Обнаружен фирменный префикс подписи MediaTek (BFBF). Современный Magisk (v26+) умеет работать с MTK-образами, но обязательно сохраните резервную копию оригинала!");
            } else {
                StringBuilder hex = newBuilderHex(header, 16);
                boolean allZero = true;
                for (int i = 0; i < Math.min(totalRead, 512); i++) {
                    if (header[i] != 0) {
                        allZero = false;
                        break;
                    }
                }
                out.put("valid", false);
                out.put("magic", hex.toString());
                out.put("type", allZero ? "EMPTY_ZERO" : "UNRECOGNIZED");
                if (allZero) {
                    out.put("summary", "ВНИМАНИЕ: Первые 512 байт состоят из нулей! Дамп раздела пустой или слился некорректно. Ни в коем случае не прошивайте этот файл!");
                } else {
                    out.put("summary", "Неизвестная сигнатура заголовка (" + hex + "). Убедитесь, что выбрали распакованный .img файл раздела boot_a / boot_b / init_boot, а не архив .zip/.7z.");
                }
            }

            return out.toString();
        } catch (Exception e) {
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("error", "Ошибка чтения файла: " + e.getMessage());
                return err.toString();
            } catch (Exception ignored) {
                return "{\"ok\":false,\"error\":\"Unknown error\"}";
            }
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private int readLeInt(byte[] buf, int offset) {
        if (offset + 4 > buf.length) return 0;
        return (buf[offset] & 0xFF)
                | ((buf[offset + 1] & 0xFF) << 8)
                | ((buf[offset + 2] & 0xFF) << 16)
                | ((buf[offset + 3] & 0xFF) << 24);
    }

    private String readNullTermString(byte[] buf, int offset, int maxLen) {
        int end = offset;
        int limit = Math.min(buf.length, offset + maxLen);
        while (end < limit && buf[end] != 0) {
            end++;
        }
        try {
            return new String(buf, offset, end - offset, "UTF-8").trim();
        } catch (Exception e) {
            return "";
        }
    }

    private StringBuilder newBuilderHex(byte[] buf, int count) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(buf.length, count);
        for (int i = 0; i < n; i++) {
            String h = Integer.toHexString(buf[i] & 0xFF).toUpperCase();
            if (h.length() == 1) sb.append('0');
            sb.append(h);
            if (i + 1 < n) sb.append(' ');
        }
        return sb;
    }

    private String getSystemProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            String val = (String) get.invoke(null, key, "");
            if (val != null && val.length() > 0) {
                return val.trim();
            }
        } catch (Throwable ignored) {
        }
        Process proc = null;
        try {
            proc = Runtime.getRuntime().exec(new String[]{"getprop", key});
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()));
            String line = br.readLine();
            br.close();
            if (line != null) return line.trim();
        } catch (Throwable ignored) {
        } finally {
            if (proc != null) proc.destroy();
        }
        return "";
    }

    private int parseBooleanFlag(String rawValue) {
        if (rawValue == null) return -1;
        String value = rawValue.trim().toLowerCase(Locale.US);
        if ("1".equals(value) || "true".equals(value) || "yes".equals(value)
                || "on".equals(value) || "enabled".equals(value)) return 1;
        if ("0".equals(value) || "false".equals(value) || "no".equals(value)
                || "off".equals(value) || "disabled".equals(value)) return 0;
        return -1;
    }

    private int readOemUnlockState(String propertyValue) {
        int propertyState = parseBooleanFlag(propertyValue);
        if (propertyState >= 0) return propertyState;

        // OEMs vary: Android does not expose the OemLockManager state to ordinary apps.
        // Read vendor-published settings when available; otherwise keep the state unknown.
        String[] settingKeys = new String[]{"oem_unlock_enabled", "oem_unlock_allowed"};
        for (String key : settingKeys) {
            try {
                int state = parseBooleanFlag(Settings.Global.getString(getContentResolver(), key));
                if (state >= 0) return state;
            } catch (Throwable ignored) {
            }
            try {
                int state = parseBooleanFlag(Settings.Secure.getString(getContentResolver(), key));
                if (state >= 0) return state;
            } catch (Throwable ignored) {
            }
            try {
                int state = parseBooleanFlag(Settings.System.getString(getContentResolver(), key));
                if (state >= 0) return state;
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    public class NativeBridge {

        @JavascriptInterface
        public void downloadOfficialTool(String toolId) {
            beginOfficialToolDownload(toolId);
        }

        @JavascriptInterface
        public void checkForAssistantUpdates() {
            MainActivity.this.checkForAssistantUpdates();
        }

        @JavascriptInterface
        public void installAssistantUpdate() {
            beginOfficialToolDownload("assistant-update");
        }

        @JavascriptInterface
        public String scanDevice() {
            try {
                JSONObject json = new JSONObject();

                String manufacturer = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";
                String brand = Build.BRAND != null ? Build.BRAND : "";
                String model = Build.MODEL != null ? Build.MODEL : "";
                String device = Build.DEVICE != null ? Build.DEVICE : "";
                String product = Build.PRODUCT != null ? Build.PRODUCT : "";
                String board = Build.BOARD != null ? Build.BOARD : "";
                String hardware = Build.HARDWARE != null ? Build.HARDWARE : "";
                String displayId = Build.DISPLAY != null ? Build.DISPLAY : "";
                String fingerprint = Build.FINGERPRINT != null ? Build.FINGERPRINT : "";

                String slotSuffix = getSystemProp("ro.boot.slot_suffix");
                if (slotSuffix.isEmpty()) {
                    String abSlot = getSystemProp("ro.boot.slot");
                    if (!abSlot.isEmpty()) {
                        slotSuffix = abSlot.startsWith("_") ? abSlot : ("_" + abSlot);
                    }
                }
                boolean abUpdate = "true".equalsIgnoreCase(getSystemProp("ro.build.ab_update")) || !slotSuffix.isEmpty();

                String vbmetaState = getSystemProp("ro.boot.vbmeta.device_state");
                String flashLocked = getSystemProp("ro.boot.flash.locked");
                String verifiedBootState = getSystemProp("ro.boot.verifiedbootstate");
                String oemUnlockSupported = getSystemProp("ro.oem_unlock_supported");
                String oemUnlockAllowed = getSystemProp("sys.oem_unlock_allowed");
                if (oemUnlockAllowed.isEmpty()) oemUnlockAllowed = getSystemProp("persist.sys.oem_unlock_allowed");
                if (oemUnlockAllowed.isEmpty()) oemUnlockAllowed = getSystemProp("ro.boot.oem_unlock_allowed");
                int oemUnlockState = readOemUnlockState(oemUnlockAllowed);
                int oemUnlockSupportedState = parseBooleanFlag(oemUnlockSupported);
                String dynamicPartitions = getSystemProp("ro.boot.dynamic_partitions");
                String platform = getSystemProp("ro.board.platform");
                String socModel = getSystemProp("ro.soc.model");
                String securityPatch = getSystemProp("ro.build.version.security_patch");
                String kernelVersion = System.getProperty("os.version", "");
                String dokeOs = getSystemProp("ro.blackview.os.version");
                if (dokeOs.isEmpty()) dokeOs = getSystemProp("ro.doke.os.version");

                int adbEnabled = 0;
                int devOptionsEnabled = 0;
                try {
                    adbEnabled = Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                } catch (Throwable ignored) {
                }
                try {
                    devOptionsEnabled = Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0);
                } catch (Throwable ignored) {
                }

                boolean nfcFeaturePresent = getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC);
                boolean nfcAdapterPresent = false;
                Boolean nfcEnabled = null;
                try {
                    NfcAdapter nfcAdapter = NfcAdapter.getDefaultAdapter(MainActivity.this);
                    nfcAdapterPresent = nfcAdapter != null;
                    if (nfcAdapter != null) {
                        nfcEnabled = nfcAdapter.isEnabled();
                    }
                } catch (Throwable ignored) {
                }
                String nfcStatus;
                if (nfcAdapterPresent) {
                    nfcStatus = nfcEnabled != null ? (nfcEnabled ? "enabled" : "disabled") : "state_unavailable";
                } else {
                    nfcStatus = nfcFeaturePresent ? "adapter_unavailable" : "not_reported";
                }

                // A filesystem path is only a clue; it does not prove this app can obtain uid=0.
                String[] suCandidatePaths = new String[]{
                        "/system/bin/su",
                        "/system/xbin/su",
                        "/sbin/su",
                        "/product/bin/su",
                        "/apex/com.android.runtime/bin/su",
                        "/data/local/xbin/su",
                        "/data/local/bin/su",
                        "/debug_ramdisk/su"
                };
                JSONArray foundSuCandidates = new JSONArray();
                for (int i = 0; i < suCandidatePaths.length; i++) {
                    File candidate = new File(suCandidatePaths[i]);
                    if (candidate.isFile()) {
                        foundSuCandidates.put(suCandidatePaths[i]);
                    }
                }

                boolean magiskInstalled = isPackageInstalled("com.topjohnwu.magisk")
                        || isPackageInstalled("io.github.vvb2060.magisk")
                        || isPackageInstalled("io.github.huskydg.magisk");
                boolean ksuInstalled = isPackageInstalled("me.weishu.kernelsu");
                boolean apatchInstalled = isPackageInstalled("me.bmax.apatch");

                String modelIdentifiers = (model + " " + device + " " + product).toUpperCase(Locale.ROOT);
                boolean isBl9000 = modelIdentifiers.contains("BL9000");
                boolean isBv8900 = modelIdentifiers.contains("BV8900");

                boolean bootloaderUnlocked = "unlocked".equalsIgnoreCase(vbmetaState)
                        || "0".equals(flashLocked)
                        || "orange".equalsIgnoreCase(verifiedBootState);

                json.put("manufacturer", manufacturer);
                json.put("brand", brand);
                json.put("model", model);
                json.put("device", device);
                json.put("product", product);
                json.put("board", board);
                json.put("hardware", hardware);
                json.put("platform", platform);
                json.put("socModel", socModel);
                json.put("displayId", displayId);
                json.put("fingerprint", fingerprint);
                json.put("androidRelease", Build.VERSION.RELEASE);
                json.put("appVersion", BuildConfig.VERSION_NAME);
                json.put("sdkInt", Build.VERSION.SDK_INT);
                json.put("securityPatch", securityPatch);
                json.put("kernelVersion", kernelVersion);
                json.put("dokeOs", dokeOs);

                json.put("slotSuffix", slotSuffix);
                json.put("abUpdate", abUpdate);
                json.put("vbmetaState", vbmetaState);
                json.put("flashLocked", flashLocked);
                json.put("verifiedBootState", verifiedBootState);
                json.put("bootloaderUnlocked", bootloaderUnlocked);
                json.put("oemUnlockSupported", oemUnlockSupported);
                json.put("oemUnlockSupportedState", oemUnlockSupportedState);
                json.put("oemUnlockAllowed", oemUnlockAllowed);
                json.put("oemUnlockState", oemUnlockState);
                json.put("oemUnlockStateKnown", oemUnlockState >= 0);
                json.put("oemUnlockEnabled", oemUnlockState == 1);
                json.put("dynamicPartitions", dynamicPartitions);

                json.put("adbEnabled", adbEnabled == 1);
                json.put("devOptionsEnabled", devOptionsEnabled == 1);
                json.put("nfcFeaturePresent", nfcFeaturePresent);
                json.put("nfcAdapterPresent", nfcAdapterPresent);
                json.put("nfcEnabled", nfcEnabled != null ? nfcEnabled : JSONObject.NULL);
                json.put("nfcStatus", nfcStatus);
                json.put("suPathCandidates", foundSuCandidates);
                json.put("suFileCandidateDetected", foundSuCandidates.length() > 0);
                json.put("magiskInstalled", magiskInstalled);
                json.put("ksuInstalled", ksuInstalled);
                json.put("apatchInstalled", apatchInstalled);
                json.put("isBl9000", isBl9000);
                json.put("isBv8900", isBv8900);

                return json.toString();
            } catch (Exception e) {
                return "{\"error\":\"" + e.getMessage() + "\"}";
            }
        }

        @JavascriptInterface
        public String testSuExecution() {
            Process p = null;
            try {
                JSONObject res = new JSONObject();
                p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
                if (!p.waitFor(45, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    res.put("granted", false);
                    res.put("exitCode", -1);
                    res.put("output", "Тайм-аут: su не завершилась за 45 секунд. Проверьте, не ожидает ли менеджер root подтверждения.");
                    return res.toString();
                }
                BufferedReader outReader = new BufferedReader(new InputStreamReader(p.getInputStream()));
                BufferedReader errReader = new BufferedReader(new InputStreamReader(p.getErrorStream()));
                String outLine = outReader.readLine();
                String errLine = errReader.readLine();
                int exitCode = p.exitValue();
                outReader.close();
                errReader.close();

                boolean uidIsZero = outLine != null && ("uid=0".equals(outLine)
                        || outLine.startsWith("uid=0(") || outLine.startsWith("uid=0 "));
                boolean granted = exitCode == 0 && uidIsZero;
                res.put("granted", granted);
                res.put("exitCode", exitCode);
                res.put("output", outLine != null ? outLine : (errLine != null ? errLine : ""));
                return res.toString();
            } catch (Throwable t) {
                try {
                    JSONObject res = new JSONObject();
                    res.put("granted", false);
                    res.put("exitCode", -1);
                    res.put("output", t.getClass().getSimpleName() + ": " + t.getMessage());
                    return res.toString();
                } catch (Exception ignored) {
                    return "{\"granted\":false,\"output\":\"su not found\"}";
                }
            } finally {
                if (p != null) p.destroy();
            }
        }

        @JavascriptInterface
        public void copyText(String label, String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText(label, text));
                    showToast("Скопировано в буфер обмена!");
                }
            } catch (Throwable t) {
                showToast("Не удалось скопировать: " + t.getMessage());
            }
        }

        @JavascriptInterface
        public void startWifiSourcePairing() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startWifiPairing(true);
                }
            });
        }

        @JavascriptInterface
        public void startWifiTargetPairing() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startWifiPairing(false);
                }
            });
        }

        @JavascriptInterface
        public void openDeveloperSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openDeveloperSettingsOrSetup();
                }
            });
        }

        @JavascriptInterface
        public void openDeviceInfoSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openDeviceInfoSettingsScreen();
                }
            });
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable t) {
                showToast("Не удалось открыть ссылку");
            }
        }

        @JavascriptInterface
        public void pickBootImageForCheck() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                        intent.setType("*/*");
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        startActivityForResult(Intent.createChooser(intent, "Выберите boot.img / init_boot.img"), REQ_PICK_IMAGE);
                    } catch (Throwable t) {
                        showToast("Файловый менеджер недоступен: " + t.getMessage());
                    }
                }
            });
        }

        @JavascriptInterface
        public void saveScriptFile(final String fileName, final String content) {
            pendingScriptContent = content != null ? content : "";
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent intent = new Intent("android.intent.action.CREATE_DOCUMENT");
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("text/plain");
                        intent.putExtra(Intent.EXTRA_TITLE, fileName);
                        startActivityForResult(intent, REQ_SAVE_SCRIPT);
                    } catch (Throwable t) {
                        copyText(fileName, pendingScriptContent);
                        showToast("Сохранение через диалог недоступно — скрипт скопирован в буфер!");
                    }
                }
            });
        }
    }
}
