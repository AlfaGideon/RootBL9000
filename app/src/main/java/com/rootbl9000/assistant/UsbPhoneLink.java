package com.rootbl9000.assistant;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Non-destructive phone-to-phone pairing over Android Open Accessory (AOA).
 * This class only verifies the peer app/version; it does not flash firmware.
 */
public final class UsbPhoneLink {
    public interface Listener {
        void onStatus(String state, String message, boolean versionsMatch, boolean targetIsBv8900);
    }

    private enum Mode { NONE, HOST, TARGET }

    private static final String ACTION_USB_PERMISSION =
            "com.rootbl9000.assistant.action.USB_PERMISSION";
    private static final int REQUEST_DEVICE_PERMISSION = 8101;
    private static final int REQUEST_ACCESSORY_PERMISSION = 8102;
    private static final int AOA_VENDOR_ID = 0x18D1;
    private static final int AOA_PRODUCT_ACCESSORY = 0x2D00;
    private static final int AOA_PRODUCT_ACCESSORY_ADB = 0x2D01;
    private static final int AOA_GET_PROTOCOL = 51;
    private static final int AOA_SEND_STRING = 52;
    private static final int AOA_START_ACCESSORY = 53;
    private static final int PAIR_PROTOCOL_VERSION = 1;
    private static final long AOA_REENUMERATION_TIMEOUT_MS = 15000L;
    private static final long USB_DEVICE_WAIT_TIMEOUT_MS = 30000L;
    private static final String ACCESSORY_MANUFACTURER = "RootBL9000";
    private static final String ACCESSORY_MODEL = "PhoneLink";
    private static final int MAX_MESSAGE_BYTES = 8192;

    private final Activity activity;
    private final UsbManager usbManager;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final SecureRandom secureRandom = new SecureRandom();

    private volatile Mode mode = Mode.NONE;
    private volatile boolean destroyed;
    private volatile boolean hostWaitingForDevice;
    private volatile boolean hostWaitingForAoa;
    private volatile boolean hostOperationActive;
    private volatile boolean targetHandshakeActive;
    private volatile String pendingDeviceName = "";
    private volatile UsbAccessory pendingAccessory;
    private volatile UsbDeviceConnection activeConnection;
    private volatile UsbInterface activeInterface;
    private volatile ParcelFileDescriptor activeAccessoryDescriptor;
    private boolean receiverRegistered;
    private long aoaDeadline;
    private long hostDeviceDeadline;

    private final Runnable hostDeviceScanRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || mode != Mode.HOST || !hostWaitingForDevice) return;
            HashMap<String, UsbDevice> devices = usbManager == null ? null : usbManager.getDeviceList();
            if (devices != null && devices.size() == 1) {
                hostWaitingForDevice = false;
                handleHostDevice(devices.values().iterator().next());
                return;
            }
            if (devices != null && devices.size() > 1) {
                hostWaitingForDevice = false;
                emit("error", "Обнаружено несколько USB-устройств. Оставьте подключённым только второй телефон.",
                        false, false);
                return;
            }
            if (System.currentTimeMillis() >= hostDeviceDeadline) {
                hostWaitingForDevice = false;
                emit("waiting_host", "Телефон не обнаружен. Подключите кабель передачи данных и запустите поиск ещё раз.",
                        false, false);
                return;
            }
            mainHandler.postDelayed(this, 500L);
        }
    };

    private final Runnable aoaScanRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || mode != Mode.HOST || !hostWaitingForAoa) return;
            UsbDevice accessoryDevice = findAoaDevice();
            if (accessoryDevice != null) {
                hostWaitingForAoa = false;
                handleHostDevice(accessoryDevice);
                return;
            }
            if (System.currentTimeMillis() >= aoaDeadline) {
                hostWaitingForAoa = false;
                emit("unsupported",
                        "Телефон-получатель не переключился в режим Android Accessory. "
                                + "Возможно, BV8900 или его прошивка не поддерживает этот режим.",
                        false, false);
                return;
            }
            mainHandler.postDelayed(this, 500L);
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleUsbBroadcast(intent);
        }
    };

    public UsbPhoneLink(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.usbManager = (UsbManager) activity.getSystemService(Context.USB_SERVICE);
    }

    public void startHost() {
        if (destroyed) return;
        if (mode == Mode.HOST && (hostOperationActive || hostWaitingForDevice || hostWaitingForAoa
                || !pendingDeviceName.isEmpty())) {
            emit("connecting", "Проверка USB-соединения уже выполняется.", false, false);
            return;
        }
        mode = Mode.HOST;
        hostWaitingForDevice = false;
        hostWaitingForAoa = false;
        pendingDeviceName = "";
        mainHandler.removeCallbacks(hostDeviceScanRunnable);
        mainHandler.removeCallbacks(aoaScanRunnable);
        registerUsbReceiver();

        if (!activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            emit("unsupported", "Этот телефон не сообщает о поддержке USB Host / OTG.", false, false);
            return;
        }
        if (usbManager == null) {
            emit("error", "Системный USB Manager недоступен.", false, false);
            return;
        }

        HashMap<String, UsbDevice> devices = usbManager.getDeviceList();
        if (devices == null || devices.isEmpty()) {
            hostWaitingForDevice = true;
            hostDeviceDeadline = System.currentTimeMillis() + USB_DEVICE_WAIT_TIMEOUT_MS;
            emit("waiting_host", "Подключите BV8900 к этому телефону USB-C кабелем с передачей данных в течение 30 секунд.",
                    false, false);
            mainHandler.postDelayed(hostDeviceScanRunnable, 500L);
            return;
        }
        if (devices.size() != 1) {
            emit("error", "Для проверки отключите остальные USB-устройства: должен быть подключён один телефон.",
                    false, false);
            return;
        }
        handleHostDevice(devices.values().iterator().next());
    }

    public void startTarget() {
        if (destroyed) return;
        mode = Mode.TARGET;
        hostWaitingForDevice = false;
        hostWaitingForAoa = false;
        mainHandler.removeCallbacks(hostDeviceScanRunnable);
        mainHandler.removeCallbacks(aoaScanRunnable);
        registerUsbReceiver();
        if (!isBv8900()) {
            emit("unsupported", "Режим получателя доступен только на распознанном BV8900.", false, false);
            return;
        }
        if (!activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY)) {
            emit("unsupported", "Прошивка этого BV8900 не сообщает о поддержке Android USB Accessory.",
                    false, true);
            return;
        }
        if (usbManager == null) {
            emit("error", "Системный USB Manager недоступен на BV8900.", false, true);
            return;
        }
        emit("target_waiting", "BV8900 ожидает подключение телефона-источника по USB-C.", false, true);
        UsbAccessory accessory = findAccessory();
        if (accessory != null) handleTargetAccessory(accessory);
    }

    public void onResume(Intent intent) {
        if (destroyed) return;
        if (intent != null && UsbManager.ACTION_USB_ACCESSORY_ATTACHED.equals(intent.getAction())) {
            handleActivityIntent(intent);
        }
        if (mode == Mode.TARGET) {
            UsbAccessory accessory = findAccessory();
            if (accessory != null) handleTargetAccessory(accessory);
        } else if (mode == Mode.HOST && hostWaitingForDevice) {
            mainHandler.removeCallbacks(hostDeviceScanRunnable);
            mainHandler.post(hostDeviceScanRunnable);
        } else if (mode == Mode.HOST && hostWaitingForAoa) {
            mainHandler.removeCallbacks(aoaScanRunnable);
            mainHandler.post(aoaScanRunnable);
        }
    }

    public void handleActivityIntent(Intent intent) {
        if (destroyed || intent == null) return;
        if (UsbManager.ACTION_USB_ACCESSORY_ATTACHED.equals(intent.getAction())) {
            UsbAccessory accessory = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
            if (accessory != null) {
                mode = Mode.TARGET;
                hostWaitingForDevice = false;
                hostWaitingForAoa = false;
                mainHandler.removeCallbacks(hostDeviceScanRunnable);
                mainHandler.removeCallbacks(aoaScanRunnable);
                registerUsbReceiver();
                handleTargetAccessory(accessory);
            }
        }
    }

    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        mode = Mode.NONE;
        hostWaitingForDevice = false;
        hostWaitingForAoa = false;
        mainHandler.removeCallbacks(hostDeviceScanRunnable);
        mainHandler.removeCallbacks(aoaScanRunnable);
        unregisterUsbReceiver();
        closeActiveConnection();
        closeActiveAccessory();
        ioExecutor.shutdownNow();
    }

    private void registerUsbReceiver() {
        if (receiverRegistered || destroyed) return;
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(usbReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void unregisterUsbReceiver() {
        if (!receiverRegistered) return;
        try {
            activity.unregisterReceiver(usbReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        receiverRegistered = false;
    }

    private void handleUsbBroadcast(Intent intent) {
        if (intent == null || destroyed) return;
        String action = intent.getAction();
        if (ACTION_USB_PERMISSION.equals(action)) {
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            UsbAccessory accessory = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
            if (accessory != null) {
                pendingAccessory = null;
                if (mode != Mode.TARGET) return;
                if (granted) handleTargetAccessory(accessory);
                else emit("error", "Разрешение на USB Accessory не предоставлено.", false, isBv8900());
                return;
            }
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (device != null) {
                pendingDeviceName = "";
                if (mode != Mode.HOST) return;
                if (granted) handleHostDevice(device);
                else emit("error", "Разрешение Android на доступ к USB-устройству не предоставлено.",
                        false, false);
            }
            return;
        }
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action) && mode == Mode.HOST) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (device != null && (isAoaDevice(device) || !hostWaitingForAoa)) {
                hostWaitingForDevice = false;
                mainHandler.removeCallbacks(hostDeviceScanRunnable);
                if (isAoaDevice(device)) {
                    hostWaitingForAoa = false;
                    mainHandler.removeCallbacks(aoaScanRunnable);
                }
                handleHostDevice(device);
            }
            return;
        }
        if (UsbManager.ACTION_USB_ACCESSORY_ATTACHED.equals(action)) {
            UsbAccessory accessory = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
            if (accessory != null && mode != Mode.HOST) {
                mode = Mode.TARGET;
                hostWaitingForDevice = false;
                hostWaitingForAoa = false;
                mainHandler.removeCallbacks(hostDeviceScanRunnable);
                mainHandler.removeCallbacks(aoaScanRunnable);
                handleTargetAccessory(accessory);
            }
            return;
        }
        if (UsbManager.ACTION_USB_ACCESSORY_DETACHED.equals(action)) {
            closeActiveAccessory();
            targetHandshakeActive = false;
            if (mode == Mode.TARGET) {
                emit("waiting_target", "USB-кабель отключён. BV8900 ожидает повторное подключение.",
                        false, isBv8900());
            }
            return;
        }
        if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (device != null && mode == Mode.HOST && !hostWaitingForAoa) {
                emit("waiting_host", "USB-устройство отключено. Подключите телефон-получатель снова.",
                        false, false);
            }
        }
    }

    private void handleHostDevice(final UsbDevice device) {
        if (destroyed || mode != Mode.HOST || device == null || hostOperationActive) return;
        if (!isAoaDevice(device) && hostWaitingForAoa) return;
        if (!usbManager.hasPermission(device)) {
            if (device.getDeviceName().equals(pendingDeviceName)) return;
            pendingDeviceName = device.getDeviceName();
            emit("permission", "Подтвердите системный запрос Android на USB-доступ.", false, false);
            usbManager.requestPermission(device, createPermissionIntent(REQUEST_DEVICE_PERMISSION));
            return;
        }
        pendingDeviceName = "";
        hostOperationActive = true;
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (isAoaDevice(device)) connectToAoaPeer(device);
                else requestAccessoryMode(device);
            }
        });
    }

    private void requestAccessoryMode(UsbDevice device) {
        if (destroyed || mode != Mode.HOST) {
            hostOperationActive = false;
            return;
        }
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            hostOperationActive = false;
            emit("error", "Не удалось открыть USB-устройство.", false, false);
            return;
        }
        try {
            byte[] protocolBytes = new byte[2];
            int received = connection.controlTransfer(
                    UsbConstants.USB_DIR_IN | UsbConstants.USB_TYPE_VENDOR,
                    AOA_GET_PROTOCOL, 0, 0, protocolBytes, protocolBytes.length, 2000);
            if (received < 2) {
                emit("unsupported", "Подключённое устройство не ответило на проверку Android Accessory.",
                        false, false);
                return;
            }
            int protocol = (protocolBytes[0] & 0xff) | ((protocolBytes[1] & 0xff) << 8);
            if (protocol < 1) {
                emit("unsupported", "Получатель не поддерживает протокол Android Accessory.", false, false);
                return;
            }
            sendAoaString(connection, 0, ACCESSORY_MANUFACTURER);
            sendAoaString(connection, 1, ACCESSORY_MODEL);
            sendAoaString(connection, 2, "RootBL9000 phone-to-phone version check");
            sendAoaString(connection, 3, "1");
            int started = connection.controlTransfer(
                    UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR,
                    AOA_START_ACCESSORY, 0, 0, null, 0, 2000);
            if (started < 0) {
                emit("error", "Не удалось запустить режим Android Accessory на получателе.", false, false);
                return;
            }
            hostWaitingForAoa = true;
            aoaDeadline = System.currentTimeMillis() + AOA_REENUMERATION_TIMEOUT_MS;
            emit("connecting", "Совместимый USB-протокол обнаружен. Жду, пока BV8900 запустит приложение-получатель.",
                    false, false);
        } catch (Throwable error) {
            emit("error", "Ошибка безопасной USB-проверки: " + error.getClass().getSimpleName(),
                    false, false);
        } finally {
            connection.close();
            hostOperationActive = false;
        }
        if (hostWaitingForAoa) mainHandler.postDelayed(aoaScanRunnable, 500L);
    }

    private void sendAoaString(UsbDeviceConnection connection, int id, String value) throws IOException {
        byte[] raw = value.getBytes(StandardCharsets.UTF_8);
        if (raw.length >= 255) throw new IOException("Accessory descriptor is too long");
        byte[] data = new byte[raw.length + 1];
        System.arraycopy(raw, 0, data, 0, raw.length);
        int sent = connection.controlTransfer(
                UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR,
                AOA_SEND_STRING, 0, id, data, data.length, 2000);
        if (sent != data.length) throw new IOException("Accessory descriptor was not accepted");
    }

    private void connectToAoaPeer(final UsbDevice device) {
        if (destroyed || mode != Mode.HOST) {
            hostOperationActive = false;
            return;
        }
        if (!isAoaDevice(device)) {
            hostOperationActive = false;
            emit("unsupported", "USB-устройство не перешло в режим Android Accessory.", false, false);
            return;
        }
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            hostOperationActive = false;
            emit("error", "Не удалось открыть USB-канал после согласования режима.", false, false);
            return;
        }
        activeConnection = connection;
        UsbInterface usbInterface = null;
        UsbEndpoint inEndpoint = null;
        UsbEndpoint outEndpoint = null;
        try {
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface candidate = device.getInterface(i);
                UsbEndpoint candidateIn = null;
                UsbEndpoint candidateOut = null;
                for (int j = 0; j < candidate.getEndpointCount(); j++) {
                    UsbEndpoint endpoint = candidate.getEndpoint(j);
                    if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (endpoint.getDirection() == UsbConstants.USB_DIR_IN) candidateIn = endpoint;
                    else if (endpoint.getDirection() == UsbConstants.USB_DIR_OUT) candidateOut = endpoint;
                }
                if (candidateIn != null && candidateOut != null) {
                    usbInterface = candidate;
                    inEndpoint = candidateIn;
                    outEndpoint = candidateOut;
                    break;
                }
            }
            if (usbInterface == null || inEndpoint == null || outEndpoint == null
                    || !connection.claimInterface(usbInterface, true)) {
                throw new IOException("No usable accessory bulk endpoints");
            }
            activeInterface = usbInterface;
            emit("connecting", "USB-связь установлена. Сверяю приложение и его версию на обоих телефонах.",
                    false, false);
            AppIdentity local = getAppIdentity();
            String nonce = createNonce();
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("protocol", PAIR_PROTOCOL_VERSION);
            hello.put("packageName", local.packageName);
            hello.put("versionName", local.versionName);
            hello.put("versionCode", local.versionCode);
            hello.put("nonce", nonce);
            hello.put("role", "source");
            writeUsbLine(connection, outEndpoint, hello.toString());

            JSONObject reply = new JSONObject(readUsbLine(connection, inEndpoint, 10000L));
            boolean identityMatches = "hello_ack".equals(reply.optString("type"))
                    && PAIR_PROTOCOL_VERSION == reply.optInt("protocol", -1)
                    && local.packageName.equals(reply.optString("packageName"))
                    && "target".equals(reply.optString("role"))
                    && reply.optBoolean("sourceMatches", false)
                    && nonce.equals(reply.optString("nonce"));
            boolean versionsMatch = identityMatches
                    && local.versionCode == reply.optLong("versionCode", -1L)
                    && local.versionName.equals(reply.optString("versionName"));
            boolean targetIsBv8900 = reply.optBoolean("isBv8900", false);
            String targetModel = reply.optString("model", "неизвестная модель");
            String reason;
            if (!identityMatches) {
                reason = "Ответил не совместимый экземпляр RootBL9000; операция заблокирована.";
            } else if (!versionsMatch) {
                reason = "Версии помощника различаются: источник " + local.versionName + " ("
                        + local.versionCode + "), получатель " + reply.optString("versionName", "?")
                        + " (" + reply.optLong("versionCode", -1L) + "). Операция заблокирована.";
            } else if (!targetIsBv8900) {
                reason = "Версии совпадают, но получатель «" + targetModel
                        + "» не распознан как BV8900. Прошивка заблокирована.";
            } else {
                reason = "Оба приложения связались по USB; версия " + local.versionName + " ("
                        + local.versionCode + ") совпадает, получатель распознан как BV8900. "
                        + "Прошивка пока отключена: протокол загрузчика и восстановление BV8900 не подтверждены.";
            }

            JSONObject result = new JSONObject();
            result.put("type", "pair_result");
            result.put("protocol", PAIR_PROTOCOL_VERSION);
            result.put("nonce", nonce);
            result.put("role", "source");
            result.put("paired", identityMatches);
            result.put("versionsMatch", versionsMatch);
            result.put("targetIsBv8900", targetIsBv8900);
            result.put("firmwareEnabled", false);
            result.put("reason", reason);
            writeUsbLine(connection, outEndpoint, result.toString());
            emit(identityMatches && versionsMatch && targetIsBv8900 ? "matched" : "mismatch",
                    reason, versionsMatch, targetIsBv8900);
        } catch (Throwable error) {
            emit("error", "Не удалось проверить приложение второго телефона: "
                    + error.getClass().getSimpleName() + ". Прошивка не запускалась.", false, false);
        } finally {
            if (usbInterface != null) {
                try {
                    connection.releaseInterface(usbInterface);
                } catch (Throwable ignored) {
                }
            }
            connection.close();
            if (activeConnection == connection) activeConnection = null;
            activeInterface = null;
            hostOperationActive = false;
        }
    }

    private void handleTargetAccessory(final UsbAccessory accessory) {
        if (destroyed || accessory == null) return;
        mode = Mode.TARGET;
        registerUsbReceiver();
        if (!isBv8900()) {
            emit("unsupported", "USB-связь получателя разрешена только на BV8900.", false, false);
            return;
        }
        if (usbManager == null) {
            emit("error", "Системный USB Manager недоступен на BV8900.", false, true);
            return;
        }
        if (!ACCESSORY_MANUFACTURER.equals(accessory.getManufacturer())
                || !ACCESSORY_MODEL.equals(accessory.getModel())) {
            emit("unsupported", "Подключён неизвестный USB Accessory; сеанс отклонён.", false, true);
            return;
        }
        if (!usbManager.hasPermission(accessory)) {
            if (accessory.equals(pendingAccessory)) return;
            pendingAccessory = accessory;
            emit("permission", "Подтвердите системный запрос на доступ к USB Accessory.", false, true);
            usbManager.requestPermission(accessory, createPermissionIntent(REQUEST_ACCESSORY_PERMISSION));
            return;
        }
        pendingAccessory = null;
        if (targetHandshakeActive) return;
        targetHandshakeActive = true;
        ioExecutor.execute(new Runnable() {
            @Override
            public void run() {
                receiveTargetHandshake(accessory);
            }
        });
    }

    private void receiveTargetHandshake(UsbAccessory accessory) {
        ParcelFileDescriptor descriptor = usbManager.openAccessory(accessory);
        if (descriptor == null) {
            targetHandshakeActive = false;
            emit("error", "Не удалось открыть USB Accessory на BV8900.", false, true);
            return;
        }
        activeAccessoryDescriptor = descriptor;
        try {
            FileDescriptor fileDescriptor = descriptor.getFileDescriptor();
            InputStream input = new FileInputStream(fileDescriptor);
            OutputStream output = new FileOutputStream(fileDescriptor);
            JSONObject hello = new JSONObject(readAccessoryLine(input));
            AppIdentity local = getAppIdentity();
            boolean sourceMatches = "hello".equals(hello.optString("type"))
                    && PAIR_PROTOCOL_VERSION == hello.optInt("protocol", -1)
                    && local.packageName.equals(hello.optString("packageName"))
                    && "source".equals(hello.optString("role"));
            String nonce = hello.optString("nonce", "");
            JSONObject reply = new JSONObject();
            reply.put("type", "hello_ack");
            reply.put("protocol", PAIR_PROTOCOL_VERSION);
            reply.put("packageName", local.packageName);
            reply.put("versionName", local.versionName);
            reply.put("versionCode", local.versionCode);
            reply.put("nonce", nonce);
            reply.put("role", "target");
            reply.put("model", Build.MODEL == null ? "" : Build.MODEL);
            reply.put("device", Build.DEVICE == null ? "" : Build.DEVICE);
            reply.put("isBv8900", isBv8900());
            reply.put("sourceMatches", sourceMatches);
            writeAccessoryLine(output, reply.toString());

            JSONObject result = new JSONObject(readAccessoryLine(input));
            boolean versionsMatch = result.optBoolean("versionsMatch", false)
                    && hello.optLong("versionCode", -1L) == local.versionCode
                    && local.versionName.equals(hello.optString("versionName"));
            boolean validResult = "pair_result".equals(result.optString("type"))
                    && PAIR_PROTOCOL_VERSION == result.optInt("protocol", -1)
                    && "source".equals(result.optString("role"))
                    && result.optBoolean("paired", false)
                    && result.optBoolean("targetIsBv8900", false)
                    && nonce.equals(result.optString("nonce"));
            String message;
            if (!validResult || !sourceMatches) {
                message = "Получен некорректный ответ источника. Операция заблокирована.";
            } else if (!versionsMatch) {
                message = "Связь установлена, но версии приложений не совпадают. Операция заблокирована.";
            } else {
                message = "BV8900 и телефон-источник подтвердили одинаковую версию "
                        + local.versionName + " (" + local.versionCode + "). "
                        + "Прошивка остаётся отключена до проверки протокола загрузчика и восстановления.";
            }
            emit(validResult && sourceMatches && versionsMatch ? "matched" : "mismatch",
                    message, versionsMatch, true);
        } catch (Throwable error) {
            emit("error", "Ошибка USB-сеанса на BV8900: " + error.getClass().getSimpleName(),
                    false, true);
        } finally {
            closeActiveAccessory();
            targetHandshakeActive = false;
        }
    }

    private void writeUsbLine(UsbDeviceConnection connection, UsbEndpoint endpoint, String line)
            throws IOException {
        byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
        int offset = 0;
        while (offset < data.length) {
            int sent = connection.bulkTransfer(endpoint, data, offset, data.length - offset, 5000);
            if (sent <= 0) throw new IOException("USB write failed");
            offset += sent;
        }
    }

    private String readUsbLine(UsbDeviceConnection connection, UsbEndpoint endpoint, long timeoutMs)
            throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        while (System.currentTimeMillis() < deadline && result.size() <= MAX_MESSAGE_BYTES) {
            int count = connection.bulkTransfer(endpoint, buffer, buffer.length, 1000);
            if (count < 0) continue;
            for (int i = 0; i < count; i++) {
                if (buffer[i] == '\n') return new String(result.toByteArray(), StandardCharsets.UTF_8);
                if (buffer[i] != '\r') result.write(buffer[i]);
            }
        }
        throw new IOException(result.size() > MAX_MESSAGE_BYTES ? "USB message too large" : "USB reply timeout");
    }

    private String readAccessoryLine(InputStream input) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        while (result.size() <= MAX_MESSAGE_BYTES) {
            int count = input.read(buffer);
            if (count < 0) throw new IOException("Accessory detached");
            for (int i = 0; i < count; i++) {
                if (buffer[i] == '\n') return new String(result.toByteArray(), StandardCharsets.UTF_8);
                if (buffer[i] != '\r') result.write(buffer[i]);
            }
        }
        throw new IOException("Accessory message too large");
    }

    private void writeAccessoryLine(OutputStream output, String line) throws IOException {
        byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_MESSAGE_BYTES) throw new IOException("Accessory message too large");
        output.write(data);
        output.flush();
    }

    private UsbDevice findAoaDevice() {
        if (usbManager == null) return null;
        HashMap<String, UsbDevice> devices = usbManager.getDeviceList();
        if (devices == null) return null;
        for (UsbDevice device : devices.values()) {
            if (isAoaDevice(device)) return device;
        }
        return null;
    }

    private UsbAccessory findAccessory() {
        if (usbManager == null) return null;
        UsbAccessory[] accessories = usbManager.getAccessoryList();
        return accessories == null || accessories.length == 0 ? null : accessories[0];
    }

    private boolean isAoaDevice(UsbDevice device) {
        if (device == null || device.getVendorId() != AOA_VENDOR_ID) return false;
        int productId = device.getProductId();
        return productId == AOA_PRODUCT_ACCESSORY || productId == AOA_PRODUCT_ACCESSORY_ADB;
    }

    private AppIdentity getAppIdentity() throws Exception {
        PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        return new AppIdentity(activity.getPackageName(), info.versionName == null ? "" : info.versionName,
                info.getLongVersionCode());
    }

    private String createNonce() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte item : bytes) value.append(String.format(Locale.US, "%02x", item & 0xff));
        return value.toString();
    }

    private boolean isBv8900() {
        String identifiers = ((Build.MODEL == null ? "" : Build.MODEL) + " "
                + (Build.DEVICE == null ? "" : Build.DEVICE) + " "
                + (Build.PRODUCT == null ? "" : Build.PRODUCT)).toUpperCase(Locale.ROOT);
        return identifiers.contains("BV8900");
    }

    private PendingIntent createPermissionIntent(int requestCode) {
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(activity.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        // UsbManager adds the granted/device/accessory extras when it completes the permission prompt.
        // The PendingIntent must be mutable on Android 12+ for those fill-in extras to be delivered.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(activity, requestCode, intent, flags);
    }

    private void emit(final String state, final String message,
                      final boolean versionsMatch, final boolean targetIsBv8900) {
        if (destroyed || listener == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) listener.onStatus(state, message, versionsMatch, targetIsBv8900);
            }
        });
    }

    private void closeActiveConnection() {
        UsbDeviceConnection connection = activeConnection;
        UsbInterface usbInterface = activeInterface;
        activeConnection = null;
        activeInterface = null;
        if (connection != null) {
            if (usbInterface != null) {
                try {
                    connection.releaseInterface(usbInterface);
                } catch (Throwable ignored) {
                }
            }
            try {
                connection.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void closeActiveAccessory() {
        ParcelFileDescriptor descriptor = activeAccessoryDescriptor;
        activeAccessoryDescriptor = null;
        if (descriptor != null) {
            try {
                descriptor.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class AppIdentity {
        final String packageName;
        final String versionName;
        final long versionCode;

        AppIdentity(String packageName, String versionName, long versionCode) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
        }
    }
}
