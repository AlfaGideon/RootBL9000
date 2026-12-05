package com.rootbl9000.assistant;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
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
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;

public class MainActivity extends Activity {

    private static final int REQ_PICK_IMAGE = 1001;
    private static final int REQ_SAVE_SCRIPT = 1002;

    private WebView webView;
    private String pendingScriptContent = "";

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

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new NativeBridge(), "AndroidBridge");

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
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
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

                // Check root / su binaries
                String[] suPaths = new String[]{
                        "/system/bin/su",
                        "/system/xbin/su",
                        "/sbin/su",
                        "/product/bin/su",
                        "/apex/com.android.runtime/bin/su",
                        "/data/local/xbin/su",
                        "/data/local/bin/su",
                        "/data/adb/magisk",
                        "/debug_ramdisk/su"
                };
                JSONArray foundSu = new JSONArray();
                for (int i = 0; i < suPaths.length; i++) {
                    File f = new File(suPaths[i]);
                    if (f.exists()) {
                        foundSu.put(suPaths[i]);
                    }
                }

                boolean magiskInstalled = isPackageInstalled("com.topjohnwu.magisk")
                        || isPackageInstalled("io.github.vvb2060.magisk")
                        || isPackageInstalled("io.github.huskydg.magisk");
                boolean ksuInstalled = isPackageInstalled("me.weishu.kernelsu");
                boolean apatchInstalled = isPackageInstalled("me.bmax.apatch");

                boolean isBl9000 = model.toUpperCase().contains("BL9000")
                        || device.toUpperCase().contains("BL9000")
                        || product.toUpperCase().contains("BL9000");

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
                json.put("oemUnlockAllowed", oemUnlockAllowed);
                json.put("dynamicPartitions", dynamicPartitions);

                json.put("adbEnabled", adbEnabled == 1);
                json.put("devOptionsEnabled", devOptionsEnabled == 1);
                json.put("suPaths", foundSu);
                json.put("hasSuBinary", foundSu.length() > 0);
                json.put("magiskInstalled", magiskInstalled);
                json.put("ksuInstalled", ksuInstalled);
                json.put("apatchInstalled", apatchInstalled);
                json.put("isBl9000", isBl9000);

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
                BufferedReader outReader = new BufferedReader(new InputStreamReader(p.getInputStream()));
                BufferedReader errReader = new BufferedReader(new InputStreamReader(p.getErrorStream()));
                String outLine = outReader.readLine();
                String errLine = errReader.readLine();
                int exitCode = p.waitFor();
                outReader.close();
                errReader.close();

                boolean granted = exitCode == 0 && outLine != null && outLine.contains("uid=0");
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
        public void openDeveloperSettings() {
            try {
                Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable t) {
                openDeviceInfoSettings();
            }
        }

        @JavascriptInterface
        public void openDeviceInfoSettings() {
            try {
                Intent intent = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable t) {
                try {
                    Intent fallback = new Intent(Settings.ACTION_SETTINGS);
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(fallback);
                } catch (Throwable ignored) {
                }
            }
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
