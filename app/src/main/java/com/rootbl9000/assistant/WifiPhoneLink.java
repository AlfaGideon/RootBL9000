package com.rootbl9000.assistant;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * App-to-app version check over the same local Wi-Fi network using DNS-SD and TCP.
 * This class only verifies the peer app/version; it does not transfer or flash firmware.
 */
public final class WifiPhoneLink {
    public interface Listener {
        void onStatus(String state, String message, boolean versionsMatch, boolean targetIsBv8900);
    }

    private enum Mode { NONE, SOURCE, TARGET }

    private static final String SERVICE_TYPE = "_rootbl9000._tcp.";
    private static final String SERVICE_NAME = "RootBL9000 BV8900";
    private static final String PACKAGE_NAME = "com.rootbl9000.assistant";
    private static final int PAIR_PROTOCOL_VERSION = 1;
    private static final int MAX_MESSAGE_BYTES = 8192;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int SOCKET_READ_TIMEOUT_MS = 15000;

    private final Activity activity;
    private final NsdManager nsdManager;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final SecureRandom secureRandom = new SecureRandom();

    private volatile Mode mode = Mode.NONE;
    private volatile boolean destroyed;
    private volatile long activeSession;
    private long sessionCounter;
    private volatile ServerSocket activeServerSocket;
    private volatile Socket activeSocket;

    // These listeners/state flags are created and changed on the main thread.
    private NsdManager.DiscoveryListener discoveryListener;
    private NsdManager.ResolveListener resolveListener;
    private NsdManager.RegistrationListener registrationListener;
    private boolean discoveryActive;
    private boolean serviceRegistered;
    private boolean resolveInProgress;
    private boolean sourceConnectionStarted;

    public WifiPhoneLink(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        this.nsdManager = (NsdManager) activity.getSystemService(Context.NSD_SERVICE);
    }

    public void startSource() {
        if (destroyed) return;
        final long session = beginSession(Mode.SOURCE);
        if (nsdManager == null) {
            emit(session, Mode.SOURCE, "error", "Системный поиск устройств в локальной сети недоступен.",
                    false, false);
            return;
        }
        emit(session, Mode.SOURCE, "discovering",
                "Ищу BV8900 с запущенным приложением в той же Wi-Fi-сети…", false, false);
        startSourceDiscovery(session);
    }

    public void startTarget() {
        if (destroyed) return;
        final long session = beginSession(Mode.TARGET);
        if (!isBv8900()) {
            emit(session, Mode.TARGET, "unsupported",
                    "Получателем по Wi-Fi может быть только распознанный BV8900.", false, false);
            return;
        }
        if (nsdManager == null) {
            emit(session, Mode.TARGET, "error", "Системный поиск устройств в локальной сети недоступен.",
                    false, true);
            return;
        }
        emit(session, Mode.TARGET, "target_starting",
                "Запускаю сервис обнаружения BV8900 в локальной Wi-Fi-сети…", false, true);
        try {
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    openTargetServer(session);
                }
            });
        } catch (RuntimeException error) {
            emit(session, Mode.TARGET, "error", "Не удалось запустить Wi-Fi-сервис.", false, true);
        }
    }

    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        activeSession = ++sessionCounter;
        mode = Mode.NONE;
        stopNsdOperations();
        closeActiveSocket();
        closeActiveServer();
        ioExecutor.shutdownNow();
    }

    private long beginSession(Mode nextMode) {
        long session = ++sessionCounter;
        activeSession = session;
        mode = nextMode;
        stopNsdOperations();
        closeActiveSocket();
        closeActiveServer();
        resolveInProgress = false;
        sourceConnectionStarted = false;
        return session;
    }

    private boolean isCurrent(long session, Mode expectedMode) {
        return !destroyed && activeSession == session && mode == expectedMode;
    }

    private void openTargetServer(final long session) {
        ServerSocket server = null;
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            // Leave the listener wildcard-bound: the platform DNS-SD service is advertised on
            // Wi-Fi, while the source socket is explicitly pinned to the matching Wi-Fi network.
            server.bind(new InetSocketAddress(0), 4);
            server.setSoTimeout(1000);
            if (!isCurrent(session, Mode.TARGET)) {
                server.close();
                return;
            }
            activeServerSocket = server;
            final int port = server.getLocalPort();
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    registerTargetService(session, port);
                }
            });
            acceptTargetConnections(server, session);
        } catch (final Exception error) {
            closeQuietly(server);
            if (isCurrent(session, Mode.TARGET)) {
                emit(session, Mode.TARGET, "error",
                        "Не удалось открыть Wi-Fi-порт: " + error.getClass().getSimpleName(), false, true);
            }
        } finally {
            if (activeServerSocket == server) activeServerSocket = null;
            closeQuietly(server);
        }
    }

    private void registerTargetService(final long session, int port) {
        if (!isCurrent(session, Mode.TARGET)) return;
        NsdServiceInfo service = new NsdServiceInfo();
        service.setServiceName(SERVICE_NAME);
        service.setServiceType(SERVICE_TYPE);
        service.setPort(port);

        NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
            @Override
            public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                if (registrationListener == this) {
                    registrationListener = null;
                    serviceRegistered = false;
                }
                if (isCurrent(session, Mode.TARGET)) {
                    closeActiveServer();
                    emit(session, Mode.TARGET, "error",
                            "Не удалось объявить BV8900 в Wi-Fi-сети (ошибка " + errorCode + "). "
                                    + "Проверьте, что оба телефона подключены к одной сети.", false, true);
                }
            }

            @Override
            public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                if (!isCurrent(session, Mode.TARGET)) {
                    unregisterThisService(this);
                    return;
                }
                serviceRegistered = true;
                emit(session, Mode.TARGET, "target_waiting",
                        "BV8900 доступен в локальной Wi-Fi-сети. На втором телефоне нажмите «Источник».",
                        false, true);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                if (registrationListener == this) serviceRegistered = false;
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                if (registrationListener == this && isCurrent(session, Mode.TARGET)) {
                    emit(session, Mode.TARGET, "error",
                            "Не удалось остановить объявление Wi-Fi-сервиса (ошибка " + errorCode + ").",
                            false, true);
                }
            }
        };
        registrationListener = listener;
        try {
            nsdManager.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException error) {
            if (registrationListener == listener) registrationListener = null;
            closeActiveServer();
            emit(session, Mode.TARGET, "error",
                    "Не удалось объявить BV8900 в Wi-Fi-сети: " + error.getClass().getSimpleName(),
                    false, true);
        }
    }

    private void acceptTargetConnections(final ServerSocket server, final long session) {
        while (isCurrent(session, Mode.TARGET) && !server.isClosed()) {
            Socket client = null;
            try {
                client = server.accept();
                if (!isCurrent(session, Mode.TARGET)) {
                    closeQuietly(client);
                    return;
                }
                activeSocket = client;
                client.setSoTimeout(SOCKET_READ_TIMEOUT_MS);
                client.setTcpNoDelay(true);
                emit(session, Mode.TARGET, "connecting",
                        "TCP-соединение от источника принято; проверяю приложение…", false, true);
                handleTargetHandshake(client, session);
            } catch (SocketTimeoutException ignored) {
                // Periodically re-check the mode so a role change can stop the server.
            } catch (IOException error) {
                if (isCurrent(session, Mode.TARGET) && !server.isClosed()) {
                    emit(session, Mode.TARGET, "error",
                            "Входящее Wi-Fi-соединение прервано: " + error.getClass().getSimpleName(),
                            false, true);
                }
                if (server.isClosed() || !isCurrent(session, Mode.TARGET)) return;
            } finally {
                if (activeSocket == client) activeSocket = null;
                closeQuietly(client);
            }
        }
    }

    private void startSourceDiscovery(final long session) {
        if (!isCurrent(session, Mode.SOURCE)) return;
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String serviceType) {
                if (!isCurrent(session, Mode.SOURCE)) {
                    stopThisDiscovery(this);
                    return;
                }
                discoveryActive = true;
                emit(session, Mode.SOURCE, "discovering",
                        "Ищу BV8900 с запущенным приложением в той же Wi-Fi-сети…", false, false);
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (!isCurrent(session, Mode.SOURCE) || sourceConnectionStarted || resolveInProgress
                        || !isOurTargetService(serviceInfo)) return;
                resolveTargetService(session, serviceInfo);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                if (isCurrent(session, Mode.SOURCE) && !sourceConnectionStarted) {
                    emit(session, Mode.SOURCE, "discovering",
                            "Целевое устройство больше не обнаруживается. Проверяю сеть…", false, false);
                }
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                if (discoveryListener == this) {
                    discoveryListener = null;
                    discoveryActive = false;
                }
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                if (discoveryListener == this) {
                    discoveryListener = null;
                    discoveryActive = false;
                }
                if (isCurrent(session, Mode.SOURCE)) {
                    emit(session, Mode.SOURCE, "error",
                            "Не удалось начать поиск в Wi-Fi-сети (ошибка " + errorCode + ").",
                            false, false);
                }
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                if (discoveryListener == this && isCurrent(session, Mode.SOURCE)) {
                    discoveryActive = false;
                    emit(session, Mode.SOURCE, "error",
                            "Не удалось завершить Wi-Fi-поиск (ошибка " + errorCode + ").",
                            false, false);
                }
                stopThisDiscovery(this);
            }
        };
        discoveryListener = listener;
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException error) {
            if (discoveryListener == listener) discoveryListener = null;
            emit(session, Mode.SOURCE, "error",
                    "Не удалось начать поиск BV8900: " + error.getClass().getSimpleName(), false, false);
        }
    }

    private void resolveTargetService(final long session, NsdServiceInfo service) {
        if (resolveInProgress || sourceConnectionStarted || !isCurrent(session, Mode.SOURCE)) return;
        resolveInProgress = true;
        NsdManager.ResolveListener listener = new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                if (resolveListener == this) {
                    resolveListener = null;
                    resolveInProgress = false;
                }
                if (isCurrent(session, Mode.SOURCE)) {
                    emit(session, Mode.SOURCE, "error",
                            "Найден сервис BV8900, но не удалось получить его адрес (ошибка "
                                    + errorCode + "). Нажмите «Источник», чтобы повторить поиск.",
                            false, false);
                }
            }

            @Override
            public void onServiceResolved(NsdServiceInfo serviceInfo) {
                if (resolveListener == this) {
                    resolveListener = null;
                    resolveInProgress = false;
                }
                if (!isCurrent(session, Mode.SOURCE)) return;
                InetAddress host = serviceInfo.getHost();
                int port = serviceInfo.getPort();
                if (host == null || port <= 0) {
                    emit(session, Mode.SOURCE, "error",
                            "Wi-Fi-сервис BV8900 не сообщил рабочий адрес. Повторите поиск.", false, false);
                    return;
                }
                sourceConnectionStarted = true;
                stopDiscovery();
                emit(session, Mode.SOURCE, "connecting",
                        "BV8900 найден. Проверяю приложение и точное совпадение версий…", false, false);
                try {
                    ioExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            connectAndVerify(host, port, session);
                        }
                    });
                } catch (RuntimeException error) {
                    sourceConnectionStarted = false;
                    emit(session, Mode.SOURCE, "error", "Не удалось запустить проверку Wi-Fi-связи.",
                            false, false);
                }
            }
        };
        resolveListener = listener;
        try {
            nsdManager.resolveService(service, listener);
        } catch (RuntimeException error) {
            if (resolveListener == listener) {
                resolveListener = null;
                resolveInProgress = false;
            }
            emit(session, Mode.SOURCE, "error",
                    "Не удалось разрешить Wi-Fi-сервис: " + error.getClass().getSimpleName(),
                    false, false);
        }
    }

    private void connectAndVerify(InetAddress host, int port, final long session) {
        Socket socket = null;
        boolean retrySearch = false;
        String stage = "создание TCP-соединения";
        try {
            socket = new Socket();
            activeSocket = socket;
            stage = "выбор Wi-Fi-сети";
            if (hasActiveVpn()) {
                // Do not silently bypass a user-selected VPN. Keep the Android default route;
                // the VPN must permit local-LAN traffic for this connection to work.
                stage = "маршрутизация через активный VPN";
            } else {
                Network wifiNetwork = findWifiNetwork(host);
                stage = "привязка TCP-сокета к Wi-Fi";
                wifiNetwork.bindSocket(socket);
            }
            socket.setTcpNoDelay(true);
            stage = "TCP-подключение к BV8900";
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(SOCKET_READ_TIMEOUT_MS);
            if (!isCurrent(session, Mode.SOURCE)) return;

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
            stage = "отправка запроса приложению BV8900";
            writeLine(socket.getOutputStream(), hello.toString());

            stage = "ожидание ответа приложения BV8900";
            JSONObject reply = new JSONObject(readLine(socket.getInputStream()));
            boolean identityMatches = "hello_ack".equals(reply.optString("type"))
                    && PAIR_PROTOCOL_VERSION == reply.optInt("protocol", -1)
                    && PACKAGE_NAME.equals(reply.optString("packageName"))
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
                reason = "Ответил не совместимый экземпляр RootBL9000; дальнейшие действия заблокированы.";
            } else if (!versionsMatch) {
                reason = "Версии помощника различаются: источник " + local.versionName + " ("
                        + local.versionCode + "), BV8900 " + reply.optString("versionName", "?")
                        + " (" + reply.optLong("versionCode", -1L) + "). Дальнейшие действия заблокированы.";
            } else if (!targetIsBv8900) {
                reason = "Версии совпадают, но устройство «" + targetModel
                        + "» не распознано как BV8900. Дальнейшие действия заблокированы.";
            } else {
                reason = "Wi-Fi-связь установлена; версии помощника совпадают (" + local.versionName + ", "
                        + local.versionCode + "), BV8900 распознан. Совместимость и безопасность образа "
                        + "этим не проверяются; передача и запись прошивки не реализованы.";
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
            stage = "отправка результата сверки";
            writeLine(socket.getOutputStream(), result.toString());

            String state = identityMatches && versionsMatch && targetIsBv8900 ? "matched" : "mismatch";
            emit(session, Mode.SOURCE, state, reason, versionsMatch, targetIsBv8900);
        } catch (Throwable error) {
            if (isCurrent(session, Mode.SOURCE)) {
                String errorMessage = error.getMessage();
                String detail = error instanceof SocketTimeoutException
                        ? "Таймаут на этапе «" + stage + "» при обращении к "
                                + host.getHostAddress() + ":" + port
                        : "Этап «" + stage + "»: " + (errorMessage == null || errorMessage.length() == 0
                                ? error.getClass().getSimpleName() : errorMessage);
                emit(session, Mode.SOURCE, "error",
                        "Не удалось завершить проверку Wi-Fi-связи. " + detail
                                + ". Проверьте одну Wi-Fi-сеть без гостевого режима/изоляции клиентов; "
                                + "если включён VPN, разрешите ему доступ к локальной сети или повторите без VPN. "
                                + "Прошивка не запускалась.",
                        false, false);
                retrySearch = true;
            }
        } finally {
            if (activeSocket == socket) activeSocket = null;
            closeQuietly(socket);
        }
        if (retrySearch) {
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isCurrent(session, Mode.SOURCE)) return;
                    sourceConnectionStarted = false;
                    startSourceDiscovery(session);
                }
            }, 1500L);
        }
    }

    private void handleTargetHandshake(Socket socket, long session) {
        String stage = "ожидание запроса от телефона-источника";
        try {
            JSONObject hello = new JSONObject(readLine(socket.getInputStream()));
            AppIdentity local = getAppIdentity();
            String nonce = hello.optString("nonce", "");
            boolean nonceValid = nonce.matches("[0-9a-fA-F]{32}");
            boolean sourceMatches = "hello".equals(hello.optString("type"))
                    && PAIR_PROTOCOL_VERSION == hello.optInt("protocol", -1)
                    && PACKAGE_NAME.equals(hello.optString("packageName"))
                    && "source".equals(hello.optString("role"))
                    && nonceValid;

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
            stage = "ответ источнику hello_ack";
            writeLine(socket.getOutputStream(), reply.toString());

            stage = "ожидание результата сверки от источника";
            JSONObject result = new JSONObject(readLine(socket.getInputStream()));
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
                message = "Получен некорректный ответ телефона-источника. Проверка отклонена.";
            } else if (!versionsMatch) {
                message = "Приложения связались по Wi-Fi, но версии не совпадают. Дальнейшие действия заблокированы.";
            } else {
                message = "Wi-Fi-связь работает; версии помощника совпадают (" + local.versionName + ", "
                        + local.versionCode + "). Совместимость и безопасность прошивки этим не проверяются; "
                        + "передача и запись не реализованы.";
            }
            emit(session, Mode.TARGET,
                    validResult && sourceMatches && versionsMatch ? "matched" : "mismatch",
                    message, versionsMatch, true);
        } catch (Throwable error) {
            if (isCurrent(session, Mode.TARGET)) {
                String errorMessage = error.getMessage();
                String detail = error instanceof SocketTimeoutException
                        ? "Таймаут на этапе «" + stage + "»"
                        : "Этап «" + stage + "»: " + (errorMessage == null || errorMessage.length() == 0
                                ? error.getClass().getSimpleName() : errorMessage);
                emit(session, Mode.TARGET, "error",
                        "Ошибка проверки Wi-Fi-соединения. " + detail
                                + ". BV8900 продолжает ждать источник; повторите подключение.",
                        false, true);
            }
        }
    }

    private boolean hasActiveVpn() {
        ConnectivityManager connectivityManager =
                (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null) return false;
        Network activeNetwork = connectivityManager.getActiveNetwork();
        if (activeNetwork == null) return false;
        NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(activeNetwork);
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private Network findWifiNetwork(InetAddress discoveredHost) throws IOException {
        ConnectivityManager connectivityManager =
                (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null) {
            throw new IOException("ConnectivityManager недоступен");
        }

        Network activeNetwork = connectivityManager.getActiveNetwork();
        Network onlyWifiNetwork = null;
        int wifiNetworkCount = 0;
        Network subnetMatch = null;
        boolean activeSubnetMatch = false;
        boolean ambiguousSubnetMatch = false;
        Network routeMatch = null;
        boolean activeRouteMatch = false;
        boolean ambiguousRouteMatch = false;
        int bestRoutePrefix = -1;

        for (Network network : connectivityManager.getAllNetworks()) {
            NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
            if (capabilities == null
                    || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            wifiNetworkCount++;
            if (onlyWifiNetwork == null) onlyWifiNetwork = network;

            LinkProperties properties = connectivityManager.getLinkProperties(network);
            if (properties == null) continue;

            boolean matchesSubnet = false;
            for (LinkAddress linkAddress : properties.getLinkAddresses()) {
                if (isInPrefix(discoveredHost, linkAddress.getAddress(), linkAddress.getPrefixLength())) {
                    matchesSubnet = true;
                    break;
                }
            }
            if (matchesSubnet) {
                if (subnetMatch == null) {
                    subnetMatch = network;
                } else if (!subnetMatch.equals(network)) {
                    ambiguousSubnetMatch = true;
                }
                if (network.equals(activeNetwork)) activeSubnetMatch = true;
            }

            int networkRoutePrefix = -1;
            for (RouteInfo route : properties.getRoutes()) {
                if (route != null && route.matches(discoveredHost)
                        && route.getDestination() != null) {
                    networkRoutePrefix = Math.max(networkRoutePrefix,
                            route.getDestination().getPrefixLength());
                }
            }
            if (networkRoutePrefix > bestRoutePrefix) {
                routeMatch = network;
                bestRoutePrefix = networkRoutePrefix;
                activeRouteMatch = network.equals(activeNetwork);
                ambiguousRouteMatch = false;
            } else if (networkRoutePrefix == bestRoutePrefix && networkRoutePrefix >= 0
                    && routeMatch != null && !routeMatch.equals(network)) {
                ambiguousRouteMatch = true;
                if (network.equals(activeNetwork)) activeRouteMatch = true;
            }
        }

        if (activeSubnetMatch) return activeNetwork;
        if (subnetMatch != null) {
            if (ambiguousSubnetMatch) {
                throw new IOException("Адрес BV8900 подходит к нескольким Wi-Fi-сетям");
            }
            return subnetMatch;
        }
        if (activeRouteMatch) return activeNetwork;
        if (bestRoutePrefix > 0 && routeMatch != null && !ambiguousRouteMatch) return routeMatch;
        if (wifiNetworkCount == 1) return onlyWifiNetwork;
        if (wifiNetworkCount == 0) throw new IOException("Активная Wi-Fi-сеть не найдена");
        throw new IOException("Не удалось определить Wi-Fi-сеть, в которой обнаружен BV8900");
    }

    private static boolean isInPrefix(InetAddress address, InetAddress networkAddress, int prefixLength) {
        byte[] addressBytes = address.getAddress();
        byte[] networkBytes = networkAddress.getAddress();
        if (addressBytes.length != networkBytes.length
                || prefixLength <= 0 || prefixLength > addressBytes.length * 8) return false;

        int fullBytes = prefixLength / 8;
        for (int i = 0; i < fullBytes; i++) {
            if (addressBytes[i] != networkBytes[i]) return false;
        }
        int remainingBits = prefixLength % 8;
        if (remainingBits == 0) return true;
        int mask = (0xff << (8 - remainingBits)) & 0xff;
        return (addressBytes[fullBytes] & mask) == (networkBytes[fullBytes] & mask);
    }

    private boolean isOurTargetService(NsdServiceInfo serviceInfo) {
        if (serviceInfo == null) return false;
        String type = serviceInfo.getServiceType();
        String name = serviceInfo.getServiceName();
        return type != null && SERVICE_TYPE.equalsIgnoreCase(type)
                && name != null && name.toLowerCase(Locale.ROOT)
                        .startsWith(SERVICE_NAME.toLowerCase(Locale.ROOT));
    }

    private void stopDiscovery() {
        NsdManager.DiscoveryListener current = discoveryListener;
        discoveryListener = null;
        if (current == null) return;
        if (discoveryActive) {
            discoveryActive = false;
            stopThisDiscovery(current);
        }
    }

    private void stopThisDiscovery(NsdManager.DiscoveryListener listener) {
        if (nsdManager == null || listener == null) return;
        try {
            nsdManager.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
        }
    }

    private void stopNsdOperations() {
        stopDiscovery();
        NsdManager.RegistrationListener current = registrationListener;
        registrationListener = null;
        if (current != null && serviceRegistered) {
            serviceRegistered = false;
            try {
                nsdManager.unregisterService(current);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void unregisterThisService(NsdManager.RegistrationListener listener) {
        if (nsdManager == null || listener == null) return;
        try {
            nsdManager.unregisterService(listener);
        } catch (RuntimeException ignored) {
        }
    }

    private void closeActiveSocket() {
        Socket socket = activeSocket;
        activeSocket = null;
        closeQuietly(socket);
    }

    private void closeActiveServer() {
        ServerSocket server = activeServerSocket;
        activeServerSocket = null;
        closeQuietly(server);
    }

    private void emit(final long session, final Mode expectedMode, final String state,
                      final String message, final boolean versionsMatch,
                      final boolean targetIsBv8900) {
        if (destroyed || listener == null || !isCurrent(session, expectedMode)) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!isCurrent(session, expectedMode)) return;
                listener.onStatus(state, message, versionsMatch, targetIsBv8900);
            }
        });
    }

    private AppIdentity getAppIdentity() throws Exception {
        PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        String versionName = info.versionName == null ? "" : info.versionName;
        long versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        return new AppIdentity(activity.getPackageName(), versionName, versionCode);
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

    private static void writeLine(OutputStream output, String line) throws IOException {
        byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_MESSAGE_BYTES) throw new IOException("Wi-Fi message too large");
        output.write(data);
        output.flush();
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        while (data.size() <= MAX_MESSAGE_BYTES) {
            int value = input.read();
            if (value < 0) throw new IOException("Peer closed the connection");
            if (value == '\n') return new String(data.toByteArray(), StandardCharsets.UTF_8);
            if (value != '\r') data.write(value);
        }
        throw new IOException("Wi-Fi message too large");
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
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
