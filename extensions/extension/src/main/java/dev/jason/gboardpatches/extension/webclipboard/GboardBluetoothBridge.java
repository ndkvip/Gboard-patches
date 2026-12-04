package dev.jason.gboardpatches.extension.webclipboard;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Passive Classic Bluetooth RFCOMM (SPP) server running inside Gboard's Web Clipboard service.
 * Sleeps in kernel accept() with ~0% CPU/battery when idle; enables 2-way clipboard (text + image)
 * and file transfers with AirBridge macOS when Wi-Fi/LAN is unavailable.
 *
 * Binary framing protocol (matches BluetoothBridgeManager.swift):
 * - 0x01: CLIPBOARD_TEXT   [1B type][4B uint32 BE len][UTF-8 bytes]
 * - 0x02: CLIPBOARD_IMAGE  [1B type][4B uint32 BE len][image bytes]
 * - 0x03: FILE_TRANSFER    [1B type][2B uint16 BE nameLen][UTF-8 name][8B uint64 BE fileLen][file bytes]
 * - 0x04: PING             [1B type][4B uint32 BE len=0]
 */
final class GboardBluetoothBridge {
    private static final String TAG = "GboardAirBridgeBT";
    private static final String SERVICE_NAME = "AirBridge";
    private static final UUID SERVICE_UUID =
            UUID.fromString("A1B2C3D4-8771-4A7B-9C8D-0123456789AB");

    private static final byte TYPE_TEXT = 0x01;
    private static final byte TYPE_IMAGE = 0x02;
    private static final byte TYPE_FILE = 0x03;
    private static final byte TYPE_PING = 0x04;

    interface Callback {
        void onMacTextClipboard(String text);
        void onMacImageClipboard(byte[] imageBytes, String mimeType);
        void onFileProgress(String fileName, long written, long total, boolean done, Uri uri, String mime);
    }

    private static volatile GboardBluetoothBridge activeInstance;

    private final Context appContext;
    private final Callback callback;
    private final Object writeLock = new Object();
    private final Object btStateLock = new Object();

    private volatile boolean running = false;
    private Thread acceptThread;
    private volatile BluetoothServerSocket serverSocket;
    private volatile BluetoothSocket activeClientSocket;
    private volatile DataOutputStream activeOut;
    private BroadcastReceiver btStateReceiver;

    GboardBluetoothBridge(Context context, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
    }

    static GboardBluetoothBridge active() {
        return activeInstance;
    }

    boolean isClientConnected() {
        BluetoothSocket sock = activeClientSocket;
        return sock != null && sock.isConnected() && activeOut != null;
    }

    void start() {
        if (running) {
            return;
        }
        if (!hasBluetoothConnectPermission()) {
            Log.i(TAG, "BLUETOOTH_CONNECT not granted yet; Bluetooth fallback inactive");
            return;
        }
        running = true;
        activeInstance = this;
        registerBluetoothStateReceiver();
        acceptThread = new Thread(this::runAcceptLoop, "GboardAirBridgeBT");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    void stop() {
        running = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        unregisterBluetoothStateReceiver();
        synchronized (btStateLock) {
            btStateLock.notifyAll();
        }
        closeQuietly(activeClientSocket);
        activeClientSocket = null;
        activeOut = null;
        closeQuietly(serverSocket);
        serverSocket = null;
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    private void registerBluetoothStateReceiver() {
        if (btStateReceiver != null) {
            return;
        }
        btStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                    return;
                }
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    synchronized (btStateLock) {
                        btStateLock.notifyAll();
                    }
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    closeQuietly(activeClientSocket);
                    closeQuietly(serverSocket);
                }
            }
        };
        try {
            IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(btStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appContext.registerReceiver(btStateReceiver, filter);
            }
        } catch (Throwable ignored) {
        }
    }

    private void unregisterBluetoothStateReceiver() {
        BroadcastReceiver r = btStateReceiver;
        btStateReceiver = null;
        if (r != null) {
            try {
                appContext.unregisterReceiver(r);
            } catch (Throwable ignored) {
            }
        }
    }

    boolean sendText(String text) {
        if (text == null || text.isEmpty() || !isClientConnected()) {
            return false;
        }
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            DataOutputStream out = activeOut;
            if (out == null) return false;
            try {
                out.writeByte(TYPE_TEXT);
                out.writeInt(payload.length);
                out.write(payload);
                out.flush();
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "BT sendText failed", t);
                return false;
            }
        }
    }

    boolean sendImage(byte[] imageBytes) {
        if (imageBytes == null || imageBytes.length == 0
                || imageBytes.length > 12 * 1024 * 1024 || !isClientConnected()) {
            return false;
        }
        synchronized (writeLock) {
            DataOutputStream out = activeOut;
            if (out == null) return false;
            try {
                out.writeByte(TYPE_IMAGE);
                out.writeInt(imageBytes.length);
                out.write(imageBytes);
                out.flush();
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "BT sendImage failed", t);
                return false;
            }
        }
    }

    boolean sendFile(String fileName, long fileSize, InputStream in) {
        if (fileName == null || in == null || fileSize < 0L || !isClientConnected()) {
            return false;
        }
        byte[] nameBytes = fileName.getBytes(StandardCharsets.UTF_8);
        if (nameBytes.length > 65535) {
            return false;
        }
        synchronized (writeLock) {
            DataOutputStream out = activeOut;
            if (out == null) return false;
            try {
                out.writeByte(TYPE_FILE);
                out.writeShort(nameBytes.length);
                out.write(nameBytes);
                out.writeLong(fileSize);
                byte[] buf = new byte[8192];
                long remaining = fileSize;
                while (remaining > 0L) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                    remaining -= n;
                }
                out.flush();
                return remaining == 0L;
            } catch (Throwable t) {
                Log.w(TAG, "BT sendFile failed", t);
                return false;
            }
        }
    }

    @SuppressWarnings("MissingPermission")
    private void runAcceptLoop() {
        long errorBackoffMs = 5_000L;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter == null || !adapter.isEnabled() || !hasBluetoothConnectPermission()) {
                    // Event-driven wait: 0% CPU and 0 wakeups until Bluetooth turns ON or service stops
                    synchronized (btStateLock) {
                        if (running) {
                            btStateLock.wait();
                        }
                    }
                    errorBackoffMs = 5_000L;
                    continue;
                }
                BluetoothServerSocket ss = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID);
                serverSocket = ss;
                errorBackoffMs = 5_000L;
                Log.i(TAG, "Bluetooth RFCOMM server listening for AirBridge Mac");
                while (running) {
                    BluetoothSocket client = ss.accept();
                    if (client == null) continue;
                    closeQuietly(activeClientSocket);
                    activeClientSocket = client;
                    try {
                        activeOut = new DataOutputStream(client.getOutputStream());
                        handleClientLoop(client);
                    } finally {
                        if (activeClientSocket == client) {
                            activeClientSocket = null;
                            activeOut = null;
                        }
                        closeQuietly(client);
                    }
                }
            } catch (InterruptedException ignored) {
                break;
            } catch (Throwable t) {
                closeQuietly(serverSocket);
                serverSocket = null;
                if (running) {
                    try {
                        Thread.sleep(errorBackoffMs);
                        errorBackoffMs = Math.min(60_000L, errorBackoffMs * 2L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        }
    }

    private void handleClientLoop(BluetoothSocket client) {
        try {
            DataInputStream dis = new DataInputStream(new BufferedInputStream(client.getInputStream(), 16 * 1024));
            while (running && client.isConnected()) {
                int rawType = dis.read();
                if (rawType < 0) break;
                byte type = (byte) rawType;
                if (type == TYPE_TEXT || type == TYPE_IMAGE || type == TYPE_PING) {
                    int len = dis.readInt();
                    if (len < 0 || len > 16 * 1024 * 1024) break;
                    byte[] body = new byte[len];
                    dis.readFully(body);
                    if (type == TYPE_TEXT && callback != null && len > 0) {
                        callback.onMacTextClipboard(new String(body, StandardCharsets.UTF_8));
                    } else if (type == TYPE_IMAGE && callback != null && len > 0) {
                        callback.onMacImageClipboard(body, "image/png");
                    }
                } else if (type == TYPE_FILE) {
                    int nameLen = dis.readUnsignedShort();
                    byte[] nameBytes = new byte[nameLen];
                    dis.readFully(nameBytes);
                    String safeName = sanitizeFileName(new String(nameBytes, StandardCharsets.UTF_8));
                    long fileLen = dis.readLong();
                    if (fileLen < 0L) break;
                    receiveFileStream(dis, safeName, fileLen);
                } else {
                    break;
                }
            }
        } catch (EOFException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "BT client loop ended", t);
        }
    }

    private void receiveFileStream(DataInputStream dis, String safeName, long totalBytes) throws Exception {
        String mime = GboardAirBridgeCompanion.guessMimeType(safeName);
        ContentResolver resolver = appContext.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
        values.put(MediaStore.Downloads.MIME_TYPE, mime);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AirBridge");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
        }
        Uri targetUri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                : null;
        if (targetUri == null) {
            skipFully(dis, totalBytes);
            return;
        }
        long written = 0L;
        long lastNotify = 0L;
        if (callback != null) {
            callback.onFileProgress(safeName, 0L, totalBytes, false, null, mime);
        }
        try (OutputStream fos = resolver.openOutputStream(targetUri)) {
            if (fos == null) {
                skipFully(dis, totalBytes);
                return;
            }
            byte[] buf = new byte[16 * 1024];
            long remaining = totalBytes;
            while (remaining > 0L) {
                int n = dis.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) throw new EOFException();
                fos.write(buf, 0, n);
                remaining -= n;
                written += n;
                long now = System.currentTimeMillis();
                if (callback != null && now - lastNotify >= 250L) {
                    lastNotify = now;
                    callback.onFileProgress(safeName, written, totalBytes, false, null, mime);
                }
            }
            fos.flush();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(targetUri, done, null, null);
        }
        if (callback != null) {
            callback.onFileProgress(safeName, written, written, true, targetUri, mime);
        }
    }

    private static void skipFully(InputStream in, long bytes) throws Exception {
        byte[] trash = new byte[8192];
        long rem = bytes;
        while (rem > 0L) {
            int n = in.read(trash, 0, (int) Math.min(trash.length, rem));
            if (n < 0) break;
            rem -= n;
        }
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "bt_" + System.currentTimeMillis() + ".bin";
        }
        String s = raw.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        return s.isEmpty() ? "bt_file.bin" : s;
    }

    private boolean hasBluetoothConnectPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appContext.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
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
