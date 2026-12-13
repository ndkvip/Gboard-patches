package dev.jason.gboardpatches.extension.webclipboard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Rust Google Quick Share (Nearby Share) engine bridge for Gboard (zero GMS, zero root).
 * Wraps libquickshare_jni.so (nekodrop-quickshare) for LAN mDNS discovery, UKEY2 encryption,
 * and 2-way file transfers with Samsung, Pixel, Windows Quick Share, and NearDrop macOS.
 */
final class GboardQuickShareBridge {
    private static final String TAG = "GboardQuickShare";
    private static final String CHANNEL_ID = "gboard_quickshare_channel";
    private static final int NOTIF_OFFER_ID = 9311;
    private static final int NOTIF_PROGRESS_ID = 9312;

    static final class Peer {
        final String id;
        final String name;
        final String model;
        final String address;

        Peer(String id, String name, String model, String address) {
            this.id = id;
            this.name = name;
            this.model = model;
            this.address = address;
        }
    }

    interface UiListener {
        void onPeersChanged(List<Peer> peers);
        void onSendPin(String jobId, String pin);
        void onSendState(String jobId, String state, long done, long total, String reason);
    }

    private static volatile boolean nativeLoaded = false;
    private static volatile GboardQuickShareBridge activeInstance;

    static {
        try {
            System.loadLibrary("quickshare_jni");
            nativeLoaded = true;
        } catch (Throwable t) {
            Log.w(TAG, "libquickshare_jni.so failed to load", t);
            nativeLoaded = false;
        }
    }

    private static native int nativeStart(String deviceName, String downloadDir, String ipAddr, int prefixLen);
    private static native String nativeGetEndpointId();
    private static native void nativeSetBtProxy(int port, String token);
    private static native void nativeFoundBlePeer(String endpointIdHex, String name, int kind, String btMac);
    private static native void nativeNudge();
    private static native void nativeSetLooking(boolean on);
    private static native String nativePollEvent();
    private static native void nativeAnswer(String jobId, boolean accept);
    private static native void nativeCancel(String jobId);
    private static native void nativeSendFiles(String jobId, String peerId, String filesJson);
    private static native void nativeStop();

    private final Context appContext;
    private final Map<String, Peer> peers = new LinkedHashMap<>();
    private volatile boolean running = false;
    private volatile boolean looking = false;
    private volatile UiListener uiListener;
    private Thread pollThread;
    private WifiManager.MulticastLock multicastLock;
    private File rxStageDir;
    private GboardQuickShareBluetooth bluetoothTransport;

    GboardQuickShareBridge(Context context) {
        this.appContext = context.getApplicationContext();
    }

    static GboardQuickShareBridge active() {
        return activeInstance;
    }

    static boolean isNativeAvailable() {
        return nativeLoaded;
    }

    static synchronized GboardQuickShareBridge ensureStarted(Context context) {
        GboardQuickShareBridge inst = activeInstance;
        if (inst != null && inst.running) {
            return inst;
        }
        inst = new GboardQuickShareBridge(context);
        if (inst.start()) {
            return inst;
        }
        return null;
    }

    boolean start() {
        if (!nativeLoaded) {
            return false;
        }
        if (running) {
            return true;
        }
        String[] ipAndPrefix = findLanIpv4AndPrefix();
        String ip = ipAndPrefix != null ? ipAndPrefix[0] : "";
        int prefix = 24;
        if (ipAndPrefix != null) {
            try {
                prefix = Integer.parseInt(ipAndPrefix[1]);
            } catch (Throwable ignored) {
            }
        }
        rxStageDir = new File(appContext.getCacheDir(), "quickshare_rx");
        if (!rxStageDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            rxStageDir.mkdirs();
        }
        String deviceName = Build.MODEL != null && !Build.MODEL.trim().isEmpty()
                ? Build.MODEL.trim() : "Android";
        ensureChannel();
        if (!ip.isEmpty()) {
            acquireMulticastLock();
        }
        int btRxPort = nativeStart(deviceName, rxStageDir.getAbsolutePath(), ip, prefix);
        if (btRxPort <= 0) {
            releaseMulticastLock();
            Log.w(TAG, "nativeStart failed (ip=" + ip + "/" + prefix + ")");
            return false;
        }
        bluetoothTransport = new GboardQuickShareBluetooth(appContext, new GboardQuickShareBluetooth.Listener() {
            @Override
            public void onBlePeer(String endpointIdHex, String name, int deviceType, String btMac) {
                if (running && nativeLoaded) {
                    nativeFoundBlePeer(endpointIdHex, name, deviceType, btMac);
                }
            }

            @Override
            public void onFastInitNudge() {
                if (running && nativeLoaded) {
                    nativeNudge();
                }
            }
        });
        String epId = nativeGetEndpointId();
        bluetoothTransport.start(btRxPort, deviceName, epId != null ? epId : "");
        int txPort = bluetoothTransport.getTxProxyPort();
        if (txPort > 0) {
            nativeSetBtProxy(txPort, bluetoothTransport.getProxyToken());
        }
        running = true;
        activeInstance = this;
        pollThread = new Thread(this::runEventLoop, "GboardQuickShareEvents");
        pollThread.setDaemon(true);
        pollThread.start();
        Log.i(TAG, "Quick Share started (LAN=" + (ip.isEmpty() ? "off" : ip + "/" + prefix) + ", BT rx=" + btRxPort + " tx=" + txPort + ")");
        return true;
    }

    void stop() {
        running = false;
        looking = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        if (bluetoothTransport != null) {
            bluetoothTransport.stop();
            bluetoothTransport = null;
        }
        if (nativeLoaded) {
            try {
                nativeStop();
            } catch (Throwable ignored) {
            }
        }
        if (pollThread != null) {
            pollThread.interrupt();
            pollThread = null;
        }
        synchronized (peers) {
            peers.clear();
        }
        releaseMulticastLock();
    }

    void setUiListener(UiListener listener) {
        this.uiListener = listener;
        if (listener != null) {
            listener.onPeersChanged(snapshotPeers());
        }
    }

    void setLooking(boolean on) {
        looking = on;
        if (running && nativeLoaded) {
            nativeSetLooking(on);
        }
        if (bluetoothTransport != null) {
            bluetoothTransport.setLooking(on);
        }
    }

    void answer(String jobId, boolean accept) {
        if (running && nativeLoaded && jobId != null && !jobId.isEmpty()) {
            nativeAnswer(jobId, accept);
        }
        cancelNotification(NOTIF_OFFER_ID);
    }

    void cancel(String jobId) {
        if (running && nativeLoaded && jobId != null && !jobId.isEmpty()) {
            nativeCancel(jobId);
        }
        cancelNotification(NOTIF_OFFER_ID);
        cancelNotification(NOTIF_PROGRESS_ID);
    }

    void sendFiles(String jobId, String peerId, List<String> filePaths) {
        if (!running || !nativeLoaded || filePaths == null || filePaths.isEmpty()) {
            return;
        }
        JSONArray arr = new JSONArray();
        for (String p : filePaths) {
            arr.put(p);
        }
        nativeSendFiles(jobId, peerId, arr.toString());
    }

    List<Peer> snapshotPeers() {
        synchronized (peers) {
            return new ArrayList<>(peers.values());
        }
    }

    private void runEventLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                String raw = nativePollEvent();
                if (raw != null && !raw.isEmpty()) {
                    handleEvent(raw);
                    continue;
                }
                Thread.sleep(looking ? 120L : 500L);
            } catch (InterruptedException ignored) {
                break;
            } catch (Throwable t) {
                Log.w(TAG, "Quick Share event loop error", t);
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    private void handleEvent(String raw) {
        try {
            JSONObject obj = new JSONObject(raw);
            String event = obj.optString("event", "");
            switch (event) {
                case "peer": {
                    String id = obj.optString("id", "");
                    String name = obj.optString("name", "Quick Share");
                    String model = obj.optString("model", "Quick Share");
                    String addr = obj.optString("address", "");
                    if (!id.isEmpty()) {
                        synchronized (peers) {
                            peers.put(id, new Peer(id, name, model, addr));
                        }
                        UiListener l = uiListener;
                        if (l != null) {
                            l.onPeersChanged(snapshotPeers());
                        }
                    }
                    break;
                }
                case "peer_gone": {
                    String id = obj.optString("id", "");
                    if (!id.isEmpty()) {
                        synchronized (peers) {
                            peers.remove(id);
                        }
                        UiListener l = uiListener;
                        if (l != null) {
                            l.onPeersChanged(snapshotPeers());
                        }
                    }
                    break;
                }
                case "asked": {
                    String id = obj.optString("id", "");
                    String sender = obj.optString("sender", "Quick Share");
                    String pin = obj.optString("pin", "");
                    long total = obj.optLong("total", 0L);
                    JSONArray files = obj.optJSONArray("files");
                    String summary = buildFileSummary(files, total);
                    showOfferNotification(id, sender, pin, summary);
                    break;
                }
                case "incoming": {
                    long done = obj.optLong("done", 0L);
                    long total = obj.optLong("total", 0L);
                    showProgressNotification("Đang nhận qua Quick Share...", done, total, false);
                    break;
                }
                case "stored": {
                    String folder = obj.optString("folder", "");
                    JSONArray names = obj.optJSONArray("names");
                    exportReceivedFilesToDownloads(folder, names);
                    break;
                }
                case "pin": {
                    String id = obj.optString("id", "");
                    String pin = obj.optString("pin", "");
                    UiListener l = uiListener;
                    if (l != null) {
                        l.onSendPin(id, pin);
                    }
                    break;
                }
                case "send": {
                    String id = obj.optString("id", "");
                    String state = obj.optString("state", "");
                    long done = obj.optLong("done", 0L);
                    long total = obj.optLong("total", 0L);
                    String reason = obj.optString("reason", "");
                    UiListener l = uiListener;
                    if (l != null) {
                        l.onSendState(id, state, done, total, reason);
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to handle Quick Share event: " + raw, t);
        }
    }

    private void exportReceivedFilesToDownloads(String folder, JSONArray names) {
        if (folder == null || folder.isEmpty() || names == null || names.length() == 0) {
            cancelNotification(NOTIF_PROGRESS_ID);
            return;
        }
        int saved = 0;
        String firstName = "";
        for (int i = 0; i < names.length(); i++) {
            String name = names.optString(i, "");
            if (name.isEmpty()) continue;
            File src = new File(folder, name);
            if (!src.isFile()) continue;
            if (firstName.isEmpty()) firstName = name;
            if (copyToDownloadsQuickShare(src, name)) {
                saved++;
            }
            //noinspection ResultOfMethodCallIgnored
            src.delete();
        }
        String title = saved > 1
                ? "Quick Share: Đã nhận " + saved + " tệp"
                : "Quick Share: Đã nhận " + (firstName.isEmpty() ? "tệp" : firstName);
        showProgressNotification(title + " (Downloads/QuickShare)", 100L, 100L, true);
    }

    private boolean copyToDownloadsQuickShare(File src, String displayName) {
        String mime = GboardAirBridgeCompanion.guessMimeType(displayName);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = appContext.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
            values.put(MediaStore.Downloads.MIME_TYPE, mime);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/QuickShare");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (FileInputStream in = new FileInputStream(src);
                 OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) return false;
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } catch (Throwable t) {
                Log.w(TAG, "Copy received file to MediaStore failed", t);
                return false;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return true;
        }
        return false;
    }

    private void showOfferNotification(String jobId, String sender, String pin, String summary) {
        NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        Intent acceptIntent = new Intent(appContext, GboardQuickShareReceiver.class);
        acceptIntent.setAction(GboardQuickShareReceiver.ACTION_ACCEPT);
        acceptIntent.putExtra(GboardQuickShareReceiver.EXTRA_JOB_ID, jobId);
        PendingIntent acceptPi = PendingIntent.getBroadcast(
                appContext, 101, acceptIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent declineIntent = new Intent(appContext, GboardQuickShareReceiver.class);
        declineIntent.setAction(GboardQuickShareReceiver.ACTION_DECLINE);
        declineIntent.putExtra(GboardQuickShareReceiver.EXTRA_JOB_ID, jobId);
        PendingIntent declinePi = PendingIntent.getBroadcast(
                appContext, 102, declineIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = "Quick Share từ " + sender + (pin.isEmpty() ? "" : " • PIN: " + pin);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(appContext, CHANNEL_ID)
                : new Notification.Builder(appContext);
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(summary)
                .setAutoCancel(true)
                .addAction(new Notification.Action.Builder(0, "Chấp nhận", acceptPi).build())
                .addAction(new Notification.Action.Builder(0, "Từ chối", declinePi).build());
        nm.notify(NOTIF_OFFER_ID, b.build());
    }

    private void showProgressNotification(String text, long done, long total, boolean finished) {
        NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(appContext, CHANNEL_ID)
                : new Notification.Builder(appContext);
        b.setSmallIcon(finished ? android.R.drawable.stat_sys_download_done : android.R.drawable.stat_sys_download)
                .setContentTitle("Quick Share (LAN)")
                .setContentText(text)
                .setOnlyAlertOnce(!finished)
                .setAutoCancel(finished);
        if (!finished && total > 0L) {
            int pct = (int) Math.min(100L, (done * 100L) / total);
            b.setProgress(100, pct, false);
        }
        nm.notify(NOTIF_PROGRESS_ID, b.build());
    }

    private void cancelNotification(int id) {
        NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(id);
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Quick Share (LAN)", NotificationManager.IMPORTANCE_HIGH);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null && multicastLock == null) {
                WifiManager.MulticastLock lock = wm.createMulticastLock("GboardQuickShareMdns");
                lock.setReferenceCounted(false);
                lock.acquire();
                multicastLock = lock;
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseMulticastLock() {
        WifiManager.MulticastLock lock = multicastLock;
        multicastLock = null;
        if (lock != null) {
            try {
                if (lock.isHeld()) {
                    lock.release();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String buildFileSummary(JSONArray files, long totalBytes) {
        int count = files != null ? files.length() : 0;
        String first = (files != null && count > 0) ? files.optString(0, "tệp") : "tệp";
        String sizeStr = formatSize(totalBytes);
        if (count <= 1) {
            return first + " (" + sizeStr + ")";
        }
        return first + " và " + (count - 1) + " tệp khác (" + sizeStr + ")";
    }

    static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private static String[] findLanIpv4AndPrefix() {
        try {
            String[] fallback = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() != null ? ni.getName().toLowerCase(Locale.US) : "";
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && addr.isSiteLocalAddress()) {
                        String ip = addr.getHostAddress();
                        int prefix = ia.getNetworkPrefixLength();
                        if (prefix <= 0 || prefix > 32) prefix = 24;
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            return new String[]{ip, String.valueOf(prefix)};
                        }
                        if (fallback == null) {
                            fallback = new String[]{ip, String.valueOf(prefix)};
                        }
                    }
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
