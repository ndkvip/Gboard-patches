package dev.jason.gboardpatches.extension.webclipboard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Share Sheet target ("Quick Share (LAN)") embedded inside Gboard.
 * Discovers nearby Google Quick Share / Windows Quick Share / NearDrop peers over LAN mDNS
 * and sends shared files using the standalone Rust nekodrop-quickshare engine (zero GMS).
 */
public final class GboardQuickShareActivity extends Activity implements GboardQuickShareBridge.UiListener {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<GboardQuickShareBridge.Peer> currentPeers = new ArrayList<>();
    private final List<String> stagedPaths = new ArrayList<>();

    private GboardQuickShareBridge bridge;
    private boolean startedTemporarily = false;
    private AlertDialog dialog;
    private TextView statusView;
    private TextView pinView;
    private ProgressBar progressBar;
    private ListView peerListView;
    private ArrayAdapter<String> peerAdapter;
    private String activeJobId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (!GboardQuickShareBridge.isNativeAvailable()) {
            Toast.makeText(this, "Không tải được thư viện Quick Share native", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        List<Uri> uris = extractSharedUris(getIntent());
        if (uris.isEmpty()) {
            Toast.makeText(this, "Không có tệp nào để gửi qua Quick Share", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        boolean wasRunning = GboardQuickShareBridge.active() != null;
        bridge = GboardQuickShareBridge.ensureStarted(this);
        if (bridge == null) {
            Toast.makeText(this, "Cần kết nối Wi-Fi/LAN để dùng Quick Share", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        startedTemporarily = !wasRunning;

        showChooserDialog(uris.size());
        stageSharedFilesAsync(uris);
    }

    private void showChooserDialog(int fileCount) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        statusView = new TextView(this);
        statusView.setText("Đang chuẩn bị " + fileCount + " tệp & quét Quick Share trên LAN...");
        statusView.setTextSize(14f);
        root.addView(statusView);

        pinView = new TextView(this);
        pinView.setTextSize(18f);
        pinView.setGravity(Gravity.CENTER_HORIZONTAL);
        pinView.setPadding(0, pad / 2, 0, pad / 2);
        pinView.setVisibility(TextView.GONE);
        root.addView(pinView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setIndeterminate(true);
        root.addView(progressBar);

        peerAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        peerListView = new ListView(this);
        peerListView.setAdapter(peerAdapter);
        peerListView.setOnItemClickListener((parent, view, position, id) -> {
            if (activeJobId != null || stagedPaths.isEmpty()) return;
            if (position < 0 || position >= currentPeers.size()) return;
            GboardQuickShareBridge.Peer peer = currentPeers.get(position);
            startSendingTo(peer);
        });
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (int) (220 * getResources().getDisplayMetrics().density));
        listParams.topMargin = pad / 2;
        root.addView(peerListView, listParams);

        dialog = new AlertDialog.Builder(this)
                .setTitle("Quick Share (LAN)")
                .setView(root)
                .setNegativeButton("Đóng", (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .create();
        dialog.show();

        bridge.setUiListener(this);
        bridge.setLooking(true);
    }

    private void stageSharedFilesAsync(List<Uri> uris) {
        new Thread(() -> {
            File stageDir = new File(getCacheDir(), "qs_out_" + System.currentTimeMillis());
            //noinspection ResultOfMethodCallIgnored
            stageDir.mkdirs();
            ContentResolver resolver = getContentResolver();
            List<String> out = new ArrayList<>();
            long totalSize = 0L;
            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                String name = resolveDisplayName(resolver, uri, "file_" + (i + 1));
                File dst = uniqueFile(stageDir, name);
                try (InputStream in = resolver.openInputStream(uri);
                     FileOutputStream fos = new FileOutputStream(dst)) {
                    if (in == null) continue;
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        totalSize += n;
                    }
                    fos.flush();
                    out.add(dst.getAbsolutePath());
                } catch (Throwable ignored) {
                }
            }
            long finalTotal = totalSize;
            mainHandler.post(() -> {
                stagedPaths.clear();
                stagedPaths.addAll(out);
                if (stagedPaths.isEmpty()) {
                    statusView.setText("Không đọc được tệp đã chọn.");
                    progressBar.setVisibility(ProgressBar.GONE);
                } else {
                    statusView.setText("Sẵn sàng gửi " + stagedPaths.size() + " tệp ("
                            + GboardQuickShareBridge.formatSize(finalTotal)
                            + "). Chọn thiết bị Quick Share bên dưới:");
                }
            });
        }, "QuickShareStage").start();
    }

    private void startSendingTo(GboardQuickShareBridge.Peer peer) {
        activeJobId = "qs-send-" + UUID.randomUUID().toString().substring(0, 8);
        statusView.setText("Đang kết nối tới " + peer.name + "...");
        progressBar.setIndeterminate(true);
        peerListView.setEnabled(false);
        bridge.sendFiles(activeJobId, peer.id, new ArrayList<>(stagedPaths));
    }

    @Override
    public void onPeersChanged(List<GboardQuickShareBridge.Peer> peers) {
        mainHandler.post(() -> {
            currentPeers.clear();
            currentPeers.addAll(peers);
            List<String> labels = new ArrayList<>();
            for (GboardQuickShareBridge.Peer p : peers) {
                String label = p.name + (p.address.isEmpty() ? "" : " (" + p.address + ")");
                labels.add(label);
            }
            peerAdapter.clear();
            peerAdapter.addAll(labels);
            peerAdapter.notifyDataSetChanged();
            if (activeJobId == null && !stagedPaths.isEmpty()) {
                if (peers.isEmpty()) {
                    statusView.setText("Đang quét thiết bị Quick Share trên cùng Wi-Fi... (nhớ bật chế độ Mọi người ở máy nhận)");
                } else {
                    statusView.setText("Tìm thấy " + peers.size() + " thiết bị Quick Share — chạm để gửi:");
                }
            }
        });
    }

    @Override
    public void onSendPin(String jobId, String pin) {
        if (!jobId.equals(activeJobId)) return;
        mainHandler.post(() -> {
            pinView.setText("Mã PIN xác nhận: " + pin);
            pinView.setVisibility(TextView.VISIBLE);
            statusView.setText("Đang chờ máy nhận bấm Chấp nhận...");
        });
    }

    @Override
    public void onSendState(String jobId, String state, long done, long total, String reason) {
        if (!jobId.equals(activeJobId)) return;
        mainHandler.post(() -> {
            switch (state) {
                case "sending":
                    progressBar.setIndeterminate(false);
                    int pct = total > 0L ? (int) Math.min(100L, (done * 100L) / total) : 0;
                    progressBar.setProgress(pct);
                    statusView.setText("Đang gửi: " + pct + "% ("
                            + GboardQuickShareBridge.formatSize(done) + " / "
                            + GboardQuickShareBridge.formatSize(total) + ")");
                    break;
                case "sent":
                    progressBar.setIndeterminate(false);
                    progressBar.setProgress(100);
                    statusView.setText("Đã gửi xong qua Quick Share!");
                    Toast.makeText(this, "Đã gửi xong qua Quick Share!", Toast.LENGTH_SHORT).show();
                    mainHandler.postDelayed(this::finish, 1200L);
                    break;
                case "declined":
                    statusView.setText("Máy nhận đã từ chối.");
                    resetForRetry();
                    break;
                case "cancelled":
                    statusView.setText("Đã hủy gửi.");
                    resetForRetry();
                    break;
                default:
                    statusView.setText("Gửi thất bại" + (reason.isEmpty() ? "" : " (" + reason + ")"));
                    resetForRetry();
                    break;
            }
        });
    }

    private void resetForRetry() {
        activeJobId = null;
        peerListView.setEnabled(true);
        progressBar.setIndeterminate(true);
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) {
            if (activeJobId != null) {
                bridge.cancel(activeJobId);
            }
            bridge.setLooking(false);
            bridge.setUiListener(null);
            if (startedTemporarily) {
                bridge.stop();
            }
        }
        for (String p : stagedPaths) {
            File f = new File(p);
            File parent = f.getParentFile();
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            if (parent != null && parent.getName().startsWith("qs_out_")) {
                //noinspection ResultOfMethodCallIgnored
                parent.delete();
            }
        }
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
        super.onDestroy();
    }

    private static List<Uri> extractSharedUris(Intent intent) {
        List<Uri> out = new ArrayList<>();
        if (intent == null) return out;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri single = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (single != null) out.add(single);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) {
                for (Uri u : list) {
                    if (u != null) out.add(u);
                }
            }
        }
        return out;
    }

    private static String resolveDisplayName(ContentResolver resolver, Uri uri, String fallback) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) {
                    return n.replace('/', '_').replace('\\', '_');
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static File uniqueFile(File dir, String name) {
        File candidate = new File(dir, name);
        int idx = 1;
        while (candidate.exists() && idx < 999) {
            int dot = name.lastIndexOf('.');
            String next = dot > 0
                    ? name.substring(0, dot) + "_" + idx + name.substring(dot)
                    : name + "_" + idx;
            candidate = new File(dir, next);
            idx++;
        }
        return candidate;
    }
}
