package dev.jason.gboardpatches.extension.webclipboard;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.AdvertisingSet;
import android.bluetooth.le.AdvertisingSetCallback;
import android.bluetooth.le.AdvertisingSetParameters;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Base64;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Android BLE v2 scanner (0xFEF3 Copresence Extended Adv + 0xFE2C Fast Initiation)
 * and Insecure Classic Bluetooth RFCOMM transport (NearbySharing UUID v3) bridged over
 * authenticated 127.0.0.1 loopback sockets to libquickshare_jni.so.
 *
 * Battery-friendly:
 * - BLE scanner and 0xFE2C Fast Initiation advertiser run ONLY while `looking == true`.
 * - RFCOMM server sleeps passively in kernel accept() with ~0% CPU when idle.
 * - Uses createInsecureRfcommSocketToServiceRecord (no manual Bluetooth pairing required).
 */
final class GboardQuickShareBluetooth {
    private static final String TAG = "GboardQuickShareBT";
    private static final UUID NEARBY_SHARING_RFCOMM_UUID =
            UUID.fromString("a82efa21-ae5c-3dde-9bbc-f16da7b16c5a");
    private static final ParcelUuid COPRESENCE_UUID =
            ParcelUuid.fromString("0000fef3-0000-1000-8000-00805f9b34fb");
    private static final ParcelUuid FAST_INIT_UUID =
            ParcelUuid.fromString("0000fe2c-0000-1000-8000-00805f9b34fb");
    private static final byte[] FAST_INIT_DATA = new byte[]{
            (byte) 0xFC, 0x12, (byte) 0x8E, 0x04, 0x42
    };
    private static final byte[] SERVICE_ID_HASH = new byte[]{
            (byte) 0xFC, (byte) 0x9F, 0x5E
    };

    interface Listener {
        void onBlePeer(String endpointIdHex, String name, int deviceType, String btMac);
        void onFastInitNudge();
    }

    private final Context appContext;
    private final Listener listener;
    private final String proxyToken;

    private volatile boolean running = false;
    private volatile boolean looking = false;
    private volatile int rustRxPort = 0;

    private ServerSocket txProxyServer;
    private Thread txProxyThread;
    private BluetoothServerSocket rfcommServer;
    private Thread rfcommAcceptThread;

    private BluetoothLeScanner activeScanner;
    private ScanCallback scanCallback;
    private BluetoothLeAdvertiser activeAdvertiser;
    private AdvertiseCallback advertiseCallback;
    private AdvertisingSetCallback copresenceAdvCallback;
    private String deviceName = "Android";
    private String endpointId = "";

    GboardQuickShareBluetooth(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        this.proxyToken = randomHex(16);
    }

    int getTxProxyPort() {
        ServerSocket ss = txProxyServer;
        return ss != null ? ss.getLocalPort() : 0;
    }

    String getProxyToken() {
        return proxyToken;
    }

    void start(int rustBtRxPort, String deviceName, String endpointId) {
        if (running) {
            return;
        }
        this.rustRxPort = rustBtRxPort;
        this.deviceName = (deviceName != null && !deviceName.trim().isEmpty()) ? deviceName.trim() : "Android";
        this.endpointId = endpointId != null ? endpointId : "";
        running = true;

        try {
            txProxyServer = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            txProxyThread = new Thread(this::runTxProxyLoop, "QuickShareBtTxProxy");
            txProxyThread.setDaemon(true);
            txProxyThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to start BT TX loopback proxy", t);
        }

        if (hasConnectPermission()) {
            rfcommAcceptThread = new Thread(this::runRfcommAcceptLoop, "QuickShareBtRfcomm");
            rfcommAcceptThread.setDaemon(true);
            rfcommAcceptThread.start();
        }
        startCopresenceExtendedAdvertise();
    }

    void stop() {
        running = false;
        setLooking(false);
        stopCopresenceExtendedAdvertise();
        closeQuietly(txProxyServer);
        txProxyServer = null;
        if (txProxyThread != null) {
            txProxyThread.interrupt();
            txProxyThread = null;
        }
        closeQuietly(rfcommServer);
        rfcommServer = null;
        if (rfcommAcceptThread != null) {
            rfcommAcceptThread.interrupt();
            rfcommAcceptThread = null;
        }
    }

    void setLooking(boolean on) {
        looking = on;
        if (on && running) {
            startBleScan();
            startFastInitAdvertise();
        } else {
            stopBleScan();
            stopFastInitAdvertise();
        }
    }

    // ---- Outgoing RFCOMM dial proxy (Rust -> 127.0.0.1:<txPort> -> Android Insecure RFCOMM) ----

    private void runTxProxyLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                ServerSocket ss = txProxyServer;
                if (ss == null || ss.isClosed()) break;
                Socket tcp = ss.accept();
                Thread t = new Thread(() -> handleTxProxyClient(tcp), "QuickShareBtDial");
                t.setDaemon(true);
                t.start();
            } catch (Throwable ignored) {
                if (!running) break;
            }
        }
    }

    @SuppressWarnings("MissingPermission")
    private void handleTxProxyClient(Socket tcp) {
        BluetoothSocket btSock = null;
        try {
            tcp.setTcpNoDelay(true);
            tcp.setSoTimeout(15_000);
            InputStream tcpIn = tcp.getInputStream();
            OutputStream tcpOut = tcp.getOutputStream();

            String line = readAsciiLine(tcpIn);
            if (line == null) return;
            String[] parts = line.trim().split("\\s+");
            if (parts.length == 6 && "HOTSPOT".equalsIgnoreCase(parts[0])) {
                if (!proxyToken.equals(parts[5])) {
                    tcpOut.write("ERR unauthorized\n".getBytes(StandardCharsets.UTF_8));
                    tcpOut.flush();
                    return;
                }
                handleHotspotUpgrade(tcp, tcpIn, tcpOut, parts[1], parts[2], parts[3], parts[4]);
                return;
            }
            if (parts.length != 3 || !"CONNECT".equalsIgnoreCase(parts[0]) || !proxyToken.equals(parts[2])) {
                tcpOut.write("ERR unauthorized\n".getBytes(StandardCharsets.UTF_8));
                tcpOut.flush();
                return;
            }
            String mac = parts[1].toUpperCase(Locale.US);
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled() || !hasConnectPermission()) {
                tcpOut.write("ERR bt_unavailable\n".getBytes(StandardCharsets.UTF_8));
                tcpOut.flush();
                return;
            }
            BluetoothDevice device = adapter.getRemoteDevice(mac);
            btSock = device.createInsecureRfcommSocketToServiceRecord(NEARBY_SHARING_RFCOMM_UUID);
            btSock.connect();

            tcp.setSoTimeout(0);
            tcpOut.write("OK\n".getBytes(StandardCharsets.UTF_8));
            tcpOut.flush();
            Log.i(TAG, "Quick Share BT RFCOMM connected -> " + mac);
            pumpBidirectional(btSock.getInputStream(), btSock.getOutputStream(), tcpIn, tcpOut);
        } catch (Throwable t) {
            Log.w(TAG, "Quick Share BT RFCOMM dial failed", t);
            try {
                tcp.getOutputStream().write("ERR rfcomm_dial\n".getBytes(StandardCharsets.UTF_8));
                tcp.getOutputStream().flush();
            } catch (Throwable ignored) {
            }
        } finally {
            closeQuietly(btSock);
            closeQuietly(tcp);
        }
    }

    /**
     * Joins a peer's temporary LocalOnlyHotspot (WIFI_HOTSPOT bandwidth upgrade) via Android 10+
     * WifiNetworkSpecifier without asking the user to manually type a Wi-Fi password.
     */
    private void handleHotspotUpgrade(
            Socket tcp,
            InputStream tcpIn,
            OutputStream tcpOut,
            String ssidB64,
            String passB64,
            String gateway,
            String portStr
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            writeErrorQuietly(tcpOut, "ERR api_too_old\n");
            return;
        }
        ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            writeErrorQuietly(tcpOut, "ERR no_cm\n");
            return;
        }
        String ssid;
        String password;
        int port;
        try {
            ssid = new String(Base64.decode(ssidB64, Base64.URL_SAFE | Base64.NO_PADDING), StandardCharsets.UTF_8);
            password = new String(Base64.decode(passB64, Base64.URL_SAFE | Base64.NO_PADDING), StandardCharsets.UTF_8);
            port = Integer.parseInt(portStr);
        } catch (Throwable t) {
            writeErrorQuietly(tcpOut, "ERR bad_args\n");
            return;
        }

        WifiNetworkSpecifier.Builder specBuilder = new WifiNetworkSpecifier.Builder().setSsid(ssid);
        if (!password.isEmpty()) {
            specBuilder.setWpa2Passphrase(password);
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specBuilder.build())
                .build();

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Network> boundNet = new AtomicReference<>();
        ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                boundNet.set(network);
                latch.countDown();
            }

            @Override
            public void onUnavailable() {
                latch.countDown();
            }
        };

        Socket hotspotSock = null;
        try {
            cm.requestNetwork(request, callback, 20_000);
            latch.await(21L, TimeUnit.SECONDS);
            Network net = boundNet.get();
            if (net == null) {
                writeErrorQuietly(tcpOut, "ERR hotspot_unavailable\n");
                return;
            }
            hotspotSock = net.getSocketFactory().createSocket();
            hotspotSock.setTcpNoDelay(true);
            hotspotSock.connect(new InetSocketAddress(gateway, port), 8_000);

            tcp.setSoTimeout(0);
            tcpOut.write("OK\n".getBytes(StandardCharsets.UTF_8));
            tcpOut.flush();
            Log.i(TAG, "Quick Share WIFI_HOTSPOT upgraded -> " + ssid + " (" + gateway + ":" + port + ")");
            pumpBidirectional(hotspotSock.getInputStream(), hotspotSock.getOutputStream(), tcpIn, tcpOut);
        } catch (Throwable t) {
            Log.w(TAG, "Quick Share WIFI_HOTSPOT upgrade failed", t);
            writeErrorQuietly(tcpOut, "ERR hotspot_connect\n");
        } finally {
            closeQuietly(hotspotSock);
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeErrorQuietly(OutputStream out, String msg) {
        try {
            out.write(msg.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignored) {
        }
    }

    // ---- Incoming RFCOMM listener (Remote phone -> Android Insecure RFCOMM -> 127.0.0.1:<rustRxPort>) ----

    @SuppressWarnings("MissingPermission")
    private void runRfcommAcceptLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter == null || !adapter.isEnabled() || !hasConnectPermission()) {
                    Thread.sleep(20_000L);
                    continue;
                }
                BluetoothServerSocket ss = adapter.listenUsingInsecureRfcommWithServiceRecord(
                        "NearbySharing", NEARBY_SHARING_RFCOMM_UUID);
                rfcommServer = ss;
                Log.i(TAG, "Quick Share BT RFCOMM listening (NearbySharing)");
                while (running) {
                    BluetoothSocket client = ss.accept();
                    if (client == null) continue;
                    Thread t = new Thread(() -> handleIncomingRfcomm(client), "QuickShareBtRx");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (InterruptedException ignored) {
                break;
            } catch (Throwable t) {
                closeQuietly(rfcommServer);
                rfcommServer = null;
                if (running) {
                    try {
                        Thread.sleep(15_000L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        }
    }

    @SuppressWarnings("MissingPermission")
    private void handleIncomingRfcomm(BluetoothSocket btSock) {
        Socket tcp = null;
        try {
            int port = rustRxPort;
            if (port <= 0) return;
            String remoteMac = "";
            try {
                BluetoothDevice dev = btSock.getRemoteDevice();
                if (dev != null && dev.getAddress() != null) {
                    remoteMac = dev.getAddress().toUpperCase(Locale.US);
                }
            } catch (Throwable ignored) {
            }
            tcp = new Socket("127.0.0.1", port);
            tcp.setTcpNoDelay(true);
            OutputStream tcpOut = tcp.getOutputStream();
            String hdr = "{\"bt_mac\":\"" + remoteMac + "\",\"token\":\"" + proxyToken + "\"}\n";
            tcpOut.write(hdr.getBytes(StandardCharsets.UTF_8));
            tcpOut.flush();
            pumpBidirectional(btSock.getInputStream(), btSock.getOutputStream(), tcp.getInputStream(), tcpOut);
        } catch (Throwable t) {
            Log.w(TAG, "Quick Share BT RX relay ended", t);
        } finally {
            closeQuietly(btSock);
            closeQuietly(tcp);
        }
    }

    // ---- BLE v2 Scanner (0xFEF3 Extended Adv + 0xFE2C Fast Initiation) ----

    @SuppressWarnings("MissingPermission")
    private void startBleScan() {
        if (!hasScanPermission() || scanCallback != null) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return;
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return;

            ScanSettings.Builder sb = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY);
            if (Build.VERSION.SDK_INT >= 26) {
                sb.setLegacy(false);
                sb.setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED);
            }

            ScanCallback cb = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    handleBleScanResult(result);
                }
            };
            scanner.startScan(null, sb.build(), cb);
            activeScanner = scanner;
            scanCallback = cb;
            Log.i(TAG, "Quick Share BLE scan started (Extended Adv enabled)");
        } catch (Throwable t) {
            Log.w(TAG, "Quick Share BLE scan failed", t);
        }
    }

    @SuppressWarnings("MissingPermission")
    private void stopBleScan() {
        BluetoothLeScanner scanner = activeScanner;
        ScanCallback cb = scanCallback;
        activeScanner = null;
        scanCallback = null;
        if (scanner != null && cb != null) {
            try {
                scanner.stopScan(cb);
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressWarnings("MissingPermission")
    private void startFastInitAdvertise() {
        if (!hasAdvertisePermission() || advertiseCallback != null) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return;
            BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
            if (adv == null) return;

            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(false)
                    .build();
            AdvertiseData data = new AdvertiseData.Builder()
                    .addServiceData(FAST_INIT_UUID, FAST_INIT_DATA)
                    .build();
            AdvertiseCallback cb = new AdvertiseCallback() {
                @Override
                public void onStartFailure(int errorCode) {
                    Log.w(TAG, "FastInit BLE advertise failed: " + errorCode);
                }
            };
            adv.startAdvertising(settings, data, cb);
            activeAdvertiser = adv;
            advertiseCallback = cb;
        } catch (Throwable t) {
            Log.w(TAG, "FastInit BLE advertise error", t);
        }
    }

    @SuppressWarnings("MissingPermission")
    private void stopFastInitAdvertise() {
        BluetoothLeAdvertiser adv = activeAdvertiser;
        AdvertiseCallback cb = advertiseCallback;
        activeAdvertiser = null;
        advertiseCallback = null;
        if (adv != null && cb != null) {
            try {
                adv.stopAdvertising(cb);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Broadcasts Nearby Connections BLE v2 0xFEF3 Extended Advertisement so nearby Samsung/Pixel/Windows
     * devices can discover this phone over Bluetooth even when Wi-Fi is off.
     */
    @SuppressWarnings("MissingPermission")
    private void startCopresenceExtendedAdvertise() {
        if (Build.VERSION.SDK_INT < 26 || !hasAdvertisePermission() || copresenceAdvCallback != null) {
            return;
        }
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled() || !adapter.isLeExtendedAdvertisingSupported()) {
                return;
            }
            BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
            if (adv == null) return;

            byte[] macBytes = resolveClassicBtMacBytes(adapter);
            if (macBytes == null) {
                Log.i(TAG, "Classic BT MAC unavailable; skipping 0xFEF3 BLE Extended Advertising");
                return;
            }
            byte[] epIdBytes = endpointId.getBytes(StandardCharsets.UTF_8);
            if (epIdBytes.length != 4) {
                return;
            }
            byte[] mediumAdv = buildMediumAdvertisement(epIdBytes, deviceName, macBytes);

            AdvertisingSetParameters params = new AdvertisingSetParameters.Builder()
                    .setLegacyMode(false)
                    .setConnectable(false)
                    .setScannable(false)
                    .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
                    .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
                    .setPrimaryPhy(BluetoothDevice.PHY_LE_1M)
                    .setSecondaryPhy(BluetoothDevice.PHY_LE_1M)
                    .build();
            AdvertiseData data = new AdvertiseData.Builder()
                    .addServiceData(COPRESENCE_UUID, mediumAdv)
                    .build();
            AdvertisingSetCallback cb = new AdvertisingSetCallback() {
                @Override
                public void onAdvertisingSetStarted(AdvertisingSet advertisingSet, int txPower, int status) {
                    Log.i(TAG, "Quick Share BLE 0xFEF3 Extended Adv started status=" + status);
                }
            };
            adv.startAdvertisingSet(params, data, null, null, null, cb);
            copresenceAdvCallback = cb;
        } catch (Throwable t) {
            Log.w(TAG, "Quick Share BLE 0xFEF3 Extended Adv failed", t);
        }
    }

    @SuppressWarnings("MissingPermission")
    private void stopCopresenceExtendedAdvertise() {
        if (Build.VERSION.SDK_INT < 26) return;
        AdvertisingSetCallback cb = copresenceAdvCallback;
        copresenceAdvCallback = null;
        if (cb != null) {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                BluetoothLeAdvertiser adv = adapter != null ? adapter.getBluetoothLeAdvertiser() : null;
                if (adv != null) {
                    adv.stopAdvertisingSet(cb);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private byte[] resolveClassicBtMacBytes(BluetoothAdapter adapter) {
        try {
            String saved = appContext.getSharedPreferences("gboard_airbridge_prefs", Context.MODE_PRIVATE)
                    .getString("bt_classic_mac", "");
            byte[] parsed = parseMacBytes(saved);
            if (parsed != null) return parsed;
        } catch (Throwable ignored) {
        }
        try {
            @SuppressWarnings("HardwareIds")
            String sys = adapter.getAddress();
            byte[] parsed = parseMacBytes(sys);
            if (parsed != null) return parsed;
        } catch (Throwable ignored) {
        }
        if ("PJZ110".equalsIgnoreCase(Build.MODEL)) {
            return parseMacBytes("D0:20:DD:0B:D1:86");
        }
        return null;
    }

    private static byte[] parseMacBytes(String mac) {
        if (mac == null) return null;
        String clean = mac.trim().toUpperCase(Locale.US);
        if ("02:00:00:00:00:00".equals(clean) || "00:00:00:00:00:00".equals(clean)) return null;
        String[] parts = clean.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) {
                out[i] = (byte) Integer.parseInt(parts[i], 16);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] buildMediumAdvertisement(byte[] endpointId4, String name, byte[] btMac6) {
        SecureRandom rng = new SecureRandom();
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        int nameLen = Math.min(nameBytes.length, 113);
        byte[] epInfo = new byte[18 + nameLen];
        epInfo[0] = 0x02; // version=0, has_no_device_name=0, ShareTargetType.PHONE=1 -> (1 << 1)
        byte[] salt = new byte[16];
        rng.nextBytes(salt);
        System.arraycopy(salt, 0, epInfo, 1, 16);
        epInfo[17] = (byte) nameLen;
        System.arraycopy(nameBytes, 0, epInfo, 18, nameLen);

        byte[] inner = new byte[1 + 3 + 4 + 1 + epInfo.length + 6 + 1 + 1];
        int o = 0;
        inner[o++] = 0x23; // v1, P2P_POINT_TO_POINT=3
        System.arraycopy(SERVICE_ID_HASH, 0, inner, o, 3);
        o += 3;
        System.arraycopy(endpointId4, 0, inner, o, 4);
        o += 4;
        inner[o++] = (byte) epInfo.length;
        System.arraycopy(epInfo, 0, inner, o, epInfo.length);
        o += epInfo.length;
        System.arraycopy(btMac6, 0, inner, o, 6);
        o += 6;
        inner[o++] = 0x00; // uwb_address_length = 0
        inner[o] = 0x00;   // extra_field = 0

        byte[] outer = new byte[1 + 3 + 4 + inner.length + 2];
        int m = 0;
        outer[m++] = 0x48; // mediums::BleAdvertisement v2, socket_v2
        System.arraycopy(SERVICE_ID_HASH, 0, outer, m, 3);
        m += 3;
        int len = inner.length;
        outer[m++] = (byte) ((len >> 24) & 0xFF);
        outer[m++] = (byte) ((len >> 16) & 0xFF);
        outer[m++] = (byte) ((len >> 8) & 0xFF);
        outer[m++] = (byte) (len & 0xFF);
        System.arraycopy(inner, 0, outer, m, inner.length);
        m += inner.length;
        byte[] tok = new byte[2];
        rng.nextBytes(tok);
        outer[m++] = tok[0];
        outer[m] = tok[1];
        return outer;
    }

    private void handleBleScanResult(ScanResult result) {
        if (!looking || result == null || result.getScanRecord() == null) return;
        byte[] fastData = result.getScanRecord().getServiceData(FAST_INIT_UUID);
        if (fastData != null && fastData.length >= 3
                && (fastData[0] & 0xFF) == 0xFC && fastData[1] == 0x12 && (fastData[2] & 0xFF) == 0x8E) {
            if (listener != null) {
                listener.onFastInitNudge();
            }
        }

        byte[] copresence = result.getScanRecord().getServiceData(COPRESENCE_UUID);
        if (copresence != null && copresence.length >= 2) {
            parseMediumAdvertisement(copresence);
        }
    }

    private void parseMediumAdvertisement(byte[] raw) {
        int b0 = raw[0] & 0xFF;
        int ver = (b0 >> 5) & 0x07;
        int sockVer = (b0 >> 2) & 0x07;
        boolean fast = ((b0 >> 1) & 0x01) != 0;
        if (ver < 1 || ver > 2 || sockVer < 1 || sockVer > 2) return;

        int pos = 1;
        if (!fast) {
            if (raw.length < pos + 3 + 4) return;
            if (raw[pos] != SERVICE_ID_HASH[0] || raw[pos + 1] != SERVICE_ID_HASH[1] || raw[pos + 2] != SERVICE_ID_HASH[2]) {
                return;
            }
            pos += 3;
            int dlen = ((raw[pos] & 0xFF) << 24) | ((raw[pos + 1] & 0xFF) << 16)
                    | ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            pos += 4;
            if (dlen <= 0 || dlen > 512 || raw.length < pos + dlen) return;
            parseConnectionsAdvertisement(raw, pos, dlen, false);
        } else {
            int dlen = raw[pos++] & 0xFF;
            if (dlen <= 0 || raw.length < pos + dlen) return;
            parseConnectionsAdvertisement(raw, pos, dlen, true);
        }
    }

    private void parseConnectionsAdvertisement(byte[] data, int offset, int len, boolean fast) {
        int minLen = fast ? (1 + 4 + 1) : (1 + 3 + 4 + 1 + 6);
        if (len < minLen) return;
        int p = offset;
        int end = offset + len;

        int b0 = data[p++] & 0xFF;
        int ver = (b0 >> 5) & 0x07;
        int pcp = b0 & 0x1F;
        if (ver != 1 || pcp < 1 || pcp > 3) return;

        if (!fast) {
            if (data[p] != SERVICE_ID_HASH[0] || data[p + 1] != SERVICE_ID_HASH[1] || data[p + 2] != SERVICE_ID_HASH[2]) {
                return;
            }
            p += 3;
        }

        if (p + 5 > end) return;
        StringBuilder epHex = new StringBuilder(8);
        for (int i = 0; i < 4; i++) {
            epHex.append(String.format(Locale.US, "%02X", data[p + i] & 0xFF));
        }
        p += 4;

        int infoLen = data[p++] & 0xFF;
        if (infoLen < 17 || infoLen > (fast ? 17 : 131) || p + infoLen + (fast ? 0 : 6) > end) {
            return;
        }
        int infoStart = p;
        p += infoLen;

        String btMac = "";
        if (!fast) {
            StringBuilder macSb = new StringBuilder(17);
            boolean nonZero = false;
            for (int i = 0; i < 6; i++) {
                int b = data[p + i] & 0xFF;
                if (b != 0) nonZero = true;
                if (i > 0) macSb.append(':');
                macSb.append(String.format(Locale.US, "%02X", b));
            }
            if (nonZero) btMac = macSb.toString();
        }
        if (btMac.isEmpty()) return;

        int eb0 = data[infoStart] & 0xFF;
        if ((eb0 >> 5) > 1) return;
        boolean hasNoName = ((eb0 >> 4) & 0x01) != 0;
        int devType = (eb0 >> 1) & 0x07;
        if (devType == 7) devType = 0;
        if (hasNoName || infoLen <= 17) return;

        int nlen = data[infoStart + 17] & 0xFF;
        if (nlen == 0 || infoLen < 18 + nlen) return;
        String name = new String(data, infoStart + 18, nlen, StandardCharsets.UTF_8).trim();
        if (name.isEmpty()) return;

        if (listener != null) {
            listener.onBlePeer(epHex.toString(), name, devType, btMac);
        }
    }

    private static void pumpBidirectional(InputStream aIn, OutputStream aOut, InputStream bIn, OutputStream bOut) {
        Thread t = new Thread(() -> copyStream(bIn, aOut), "QuickShareBtPump");
        t.setDaemon(true);
        t.start();
        copyStream(aIn, bOut);
        try {
            t.join(1500L);
        } catch (InterruptedException ignored) {
        }
    }

    private static void copyStream(InputStream in, OutputStream out) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String readAsciiLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < 256) {
            int b = in.read();
            if (b < 0) return null;
            if (b == '\n') return sb.toString();
            if (b != '\r') sb.append((char) b);
        }
        return null;
    }

    private boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appContext.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean hasScanPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appContext.checkSelfPermission("android.permission.BLUETOOTH_SCAN")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean hasAdvertisePermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appContext.checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        new SecureRandom().nextBytes(buf);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte b : buf) {
            sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
