package dev.jason.gboardpatches.extension.webclipboard;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Modern Apple AirDrop / Google Quick Share style Bottom Sheet for Android Share Sheet.
 * Discovers nearby Quick Share peers over LAN mDNS and sends shared files using the standalone
 * Rust nekodrop-quickshare engine (zero GMS, zero root).
 */
public final class GboardQuickShareActivity extends Activity implements GboardQuickShareBridge.UiListener {
    private static final int[] AVATAR_COLORS = new int[]{
            0xFF0A84FF, 0xFF30D158, 0xFF5E5CE6, 0xFFFF9F0A, 0xFFBF5AF2, 0xFF64D2FF
    };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<GboardQuickShareBridge.Peer> currentPeers = new ArrayList<>();
    private final List<String> stagedPaths = new ArrayList<>();

    private GboardQuickShareBridge bridge;
    private boolean startedTemporarily = false;
    private boolean darkMode = true;
    private float density = 3f;

    // Theme colors
    private int colorSurface;
    private int colorCard;
    private int colorCardStroke;
    private int colorTextPrimary;
    private int colorTextSecondary;
    private int colorAccent;
    private int colorPillBg;
    private int colorSuccess;
    private int colorDanger;

    // Root views
    private LinearLayout sheetCard;
    private TextView subtitleView;

    // Discovery mode views
    private LinearLayout discoveryContainer;
    private LinearLayout emptyRadarContainer;
    private RadarPulseView radarPulseView;
    private TextView emptyTitleView;
    private TextView emptyHintView;
    private ScrollView peersScrollView;
    private LinearLayout peersListContainer;

    // Transfer mode views
    private LinearLayout transferContainer;
    private CircularProgressAvatarView transferAvatarView;
    private TextView transferPeerNameView;
    private TextView transferStatusView;
    private TextView transferPinBadge;
    private TextView transferActionBtn;

    private String activeJobId;
    private GboardQuickShareBridge.Peer activePeer;
    private long stagedTotalBytes = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        density = getResources().getDisplayMetrics().density;
        int nightFlags = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        darkMode = (nightFlags == Configuration.UI_MODE_NIGHT_YES);
        initPalette();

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

        configureWindow();
        setContentView(buildBottomSheetRoot(uris.size()));
        animateSheetIn();

        bridge.setUiListener(this);
        bridge.setLooking(true);
        stageSharedFilesAsync(uris);
    }

    private void initPalette() {
        if (darkMode) {
            colorSurface = 0xFF1C1C1E;
            colorCard = 0xFF2C2C2E;
            colorCardStroke = 0x1FFFFFFF;
            colorTextPrimary = 0xFFF5F5F7;
            colorTextSecondary = 0xFF98989F;
            colorAccent = 0xFF0A84FF;
            colorPillBg = 0xFF263547;
            colorSuccess = 0xFF30D158;
            colorDanger = 0xFFFF453A;
        } else {
            colorSurface = 0xFFFFFFFF;
            colorCard = 0xFFF2F2F7;
            colorCardStroke = 0x14000000;
            colorTextPrimary = 0xFF1C1C1E;
            colorTextSecondary = 0xFF6E6E73;
            colorAccent = 0xFF007AFF;
            colorPillBg = 0xFFE5F1FF;
            colorSuccess = 0xFF34C759;
            colorDanger = 0xFFFF3B30;
        }
    }

    private void configureWindow() {
        Window w = getWindow();
        if (w == null) return;
        w.setBackgroundDrawableResource(android.R.color.transparent);
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = WindowManager.LayoutParams.MATCH_PARENT;
        lp.dimAmount = 0.45f;
        lp.gravity = Gravity.BOTTOM;
        w.setAttributes(lp);
    }

    private View buildBottomSheetRoot(int initialFileCount) {
        FrameLayout backdrop = new FrameLayout(this);
        backdrop.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        backdrop.setOnClickListener(v -> finish());

        sheetCard = new LinearLayout(this);
        sheetCard.setOrientation(LinearLayout.VERTICAL);
        sheetCard.setClickable(true);
        sheetCard.setPadding(dp(20), dp(10), dp(20), dp(28));

        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(colorSurface);
        float r = dp(28);
        sheetBg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        sheetCard.setBackground(sheetBg);
        sheetCard.setElevation(dp(16));

        // Drag handle pill
        View handle = new View(this);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(darkMode ? 0x44FFFFFF : 0x33000000);
        handleBg.setCornerRadius(dp(3));
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(16);
        sheetCard.addView(handle, handleLp);

        // Header row
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView titleView = new TextView(this);
        titleView.setText("Quick Share");
        titleView.setTextColor(colorTextPrimary);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        titleCol.addView(titleView);

        subtitleView = new TextView(this);
        subtitleView.setText("Đang chuẩn bị " + initialFileCount + " tệp...");
        subtitleView.setTextColor(colorTextSecondary);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        titleCol.addView(subtitleView, subLp);
        header.addView(titleCol, titleColLp);

        // Circular close button
        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(colorTextSecondary);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        closeBtn.setGravity(Gravity.CENTER);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setShape(GradientDrawable.OVAL);
        closeBg.setColor(colorCard);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> finish());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));

        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.bottomMargin = dp(16);
        sheetCard.addView(header, headerLp);

        // Discovery container (radar empty state + peer cards)
        discoveryContainer = new LinearLayout(this);
        discoveryContainer.setOrientation(LinearLayout.VERTICAL);

        emptyRadarContainer = new LinearLayout(this);
        emptyRadarContainer.setOrientation(LinearLayout.VERTICAL);
        emptyRadarContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyRadarContainer.setPadding(dp(12), dp(14), dp(12), dp(18));

        radarPulseView = new RadarPulseView(this, colorAccent);
        emptyRadarContainer.addView(radarPulseView, new LinearLayout.LayoutParams(dp(112), dp(112)));

        emptyTitleView = new TextView(this);
        emptyTitleView.setText("Đang tìm thiết bị xung quanh...");
        emptyTitleView.setTextColor(colorTextPrimary);
        emptyTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        emptyTitleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        emptyTitleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        etLp.topMargin = dp(10);
        emptyRadarContainer.addView(emptyTitleView, etLp);

        emptyHintView = new TextView(this);
        emptyHintView.setText("Mở Quick Share (Mọi người) trên máy nhận (Wi-Fi hoặc Bluetooth)");
        emptyHintView.setTextColor(colorTextSecondary);
        emptyHintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        emptyHintView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ehLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ehLp.topMargin = dp(4);
        emptyRadarContainer.addView(emptyHintView, ehLp);

        discoveryContainer.addView(emptyRadarContainer);

        peersScrollView = new ScrollView(this);
        peersScrollView.setVisibility(View.GONE);
        peersScrollView.setVerticalScrollBarEnabled(false);
        peersListContainer = new LinearLayout(this);
        peersListContainer.setOrientation(LinearLayout.VERTICAL);
        peersScrollView.addView(peersListContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        discoveryContainer.addView(peersScrollView, scrollLp);

        sheetCard.addView(discoveryContainer);

        // Transfer container (AirDrop-style circular progress around avatar + PIN pill)
        transferContainer = new LinearLayout(this);
        transferContainer.setOrientation(LinearLayout.VERTICAL);
        transferContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        transferContainer.setPadding(dp(8), dp(12), dp(8), dp(6));
        transferContainer.setVisibility(View.GONE);

        transferAvatarView = new CircularProgressAvatarView(this, colorAccent, colorCard);
        transferContainer.addView(transferAvatarView, new LinearLayout.LayoutParams(dp(92), dp(92)));

        transferPeerNameView = new TextView(this);
        transferPeerNameView.setTextColor(colorTextPrimary);
        transferPeerNameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        transferPeerNameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        transferPeerNameView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tpLp.topMargin = dp(12);
        transferContainer.addView(transferPeerNameView, tpLp);

        transferStatusView = new TextView(this);
        transferStatusView.setTextColor(colorTextSecondary);
        transferStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        transferStatusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsLp.topMargin = dp(4);
        transferContainer.addView(transferStatusView, tsLp);

        transferPinBadge = new TextView(this);
        transferPinBadge.setTextColor(colorAccent);
        transferPinBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        transferPinBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        transferPinBadge.setGravity(Gravity.CENTER);
        transferPinBadge.setPadding(dp(20), dp(10), dp(20), dp(10));
        GradientDrawable pinBg = new GradientDrawable();
        pinBg.setColor(colorPillBg);
        pinBg.setCornerRadius(dp(16));
        transferPinBadge.setBackground(pinBg);
        transferPinBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pinLp.topMargin = dp(14);
        transferContainer.addView(transferPinBadge, pinLp);

        transferActionBtn = new TextView(this);
        transferActionBtn.setText("Hủy");
        transferActionBtn.setTextColor(colorTextPrimary);
        transferActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        transferActionBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        transferActionBtn.setGravity(Gravity.CENTER);
        transferActionBtn.setPadding(dp(24), dp(12), dp(24), dp(12));
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(colorCard);
        btnBg.setCornerRadius(dp(22));
        transferActionBtn.setBackground(btnBg);
        transferActionBtn.setOnClickListener(v -> handleTransferButtonClick());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(20);
        transferContainer.addView(transferActionBtn, btnLp);

        sheetCard.addView(transferContainer);

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        backdrop.addView(sheetCard, sheetLp);
        return backdrop;
    }

    private void animateSheetIn() {
        sheetCard.setTranslationY(dp(260));
        sheetCard.setAlpha(0f);
        sheetCard.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(260L)
                .setInterpolator(new DecelerateInterpolator(2.2f))
                .start();
    }

    private void rebuildPeerCards() {
        peersListContainer.removeAllViews();
        if (currentPeers.isEmpty()) {
            emptyRadarContainer.setVisibility(View.VISIBLE);
            peersScrollView.setVisibility(View.GONE);
            radarPulseView.startPulse();
            return;
        }
        emptyRadarContainer.setVisibility(View.GONE);
        peersScrollView.setVisibility(View.VISIBLE);
        radarPulseView.stopPulse();

        for (int i = 0; i < currentPeers.size(); i++) {
            final GboardQuickShareBridge.Peer peer = currentPeers.get(i);
            peersListContainer.addView(buildPeerCard(peer, i));
        }
    }

    private View buildPeerCard(GboardQuickShareBridge.Peer peer, int index) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colorCard);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), colorCardStroke);
        card.setBackground(bg);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(10);
        card.setLayoutParams(cardLp);

        // Circular avatar with initial
        int avatarColor = AVATAR_COLORS[Math.abs(peer.name.hashCode() + index) % AVATAR_COLORS.length];
        TextView avatar = new TextView(this);
        avatar.setText(extractInitial(peer.name));
        avatar.setTextColor(Color.WHITE);
        avatar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        avatar.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        avatar.setGravity(Gravity.CENTER);
        GradientDrawable avatarBg = new GradientDrawable();
        avatarBg.setShape(GradientDrawable.OVAL);
        avatarBg.setColor(avatarColor);
        avatar.setBackground(avatarBg);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        avLp.rightMargin = dp(14);
        card.addView(avatar, avLp);

        // Name & address column
        LinearLayout infoCol = new LinearLayout(this);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView nameTv = new TextView(this);
        nameTv.setText(peer.name);
        nameTv.setTextColor(colorTextPrimary);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(nameTv);

        TextView addrTv = new TextView(this);
        String sub = peer.address.isEmpty() ? "Quick Share • Bluetooth" : "Quick Share • " + peer.address;
        addrTv.setText(sub);
        addrTv.setTextColor(colorTextSecondary);
        addrTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        addrTv.setSingleLine(true);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        infoCol.addView(addrTv, subLp);
        card.addView(infoCol, infoLp);

        // Modern pill send button
        TextView sendPill = new TextView(this);
        sendPill.setText("Gửi");
        sendPill.setTextColor(Color.WHITE);
        sendPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        sendPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        sendPill.setPadding(dp(16), dp(8), dp(16), dp(8));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(colorAccent);
        pillBg.setCornerRadius(dp(18));
        sendPill.setBackground(pillBg);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.leftMargin = dp(10);
        card.addView(sendPill, pillLp);

        card.setOnClickListener(v -> {
            if (activeJobId != null) return;
            if (stagedPaths.isEmpty()) {
                Toast.makeText(this, "Đang chuẩn bị tệp, chờ 1 giây...", Toast.LENGTH_SHORT).show();
                return;
            }
            v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80L).withEndAction(() -> {
                v.animate().scaleX(1f).scaleY(1f).setDuration(80L).start();
                startSendingTo(peer, avatarColor);
            }).start();
        });

        return card;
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
                stagedTotalBytes = finalTotal;
                if (stagedPaths.isEmpty()) {
                    subtitleView.setText("Không đọc được tệp đã chọn");
                } else {
                    subtitleView.setText(stagedPaths.size() + " tệp • "
                            + GboardQuickShareBridge.formatSize(stagedTotalBytes));
                }
            });
        }, "QuickShareStage").start();
    }

    private void startSendingTo(GboardQuickShareBridge.Peer peer, int avatarColor) {
        activePeer = peer;
        activeJobId = "qs-send-" + UUID.randomUUID().toString().substring(0, 8);

        discoveryContainer.setVisibility(View.GONE);
        transferContainer.setVisibility(View.VISIBLE);
        radarPulseView.stopPulse();

        transferAvatarView.configure(extractInitial(peer.name), avatarColor, colorAccent);
        transferAvatarView.setIndeterminate(true);
        transferPeerNameView.setText(peer.name);
        transferStatusView.setTextColor(colorTextSecondary);
        transferStatusView.setText("Đang kết nối...");
        transferPinBadge.setVisibility(View.GONE);
        transferActionBtn.setText("Hủy");

        bridge.sendFiles(activeJobId, peer.id, new ArrayList<>(stagedPaths));
    }

    private void handleTransferButtonClick() {
        if (activeJobId != null) {
            bridge.cancel(activeJobId);
            activeJobId = null;
            returnToDiscovery();
        } else {
            returnToDiscovery();
        }
    }

    private void returnToDiscovery() {
        activeJobId = null;
        activePeer = null;
        transferAvatarView.setIndeterminate(false);
        transferContainer.setVisibility(View.GONE);
        discoveryContainer.setVisibility(View.VISIBLE);
        rebuildPeerCards();
    }

    @Override
    public void onPeersChanged(List<GboardQuickShareBridge.Peer> peers) {
        mainHandler.post(() -> {
            currentPeers.clear();
            currentPeers.addAll(peers);
            if (activeJobId == null && transferContainer.getVisibility() != View.VISIBLE) {
                rebuildPeerCards();
            }
        });
    }

    @Override
    public void onSendPin(String jobId, String pin) {
        if (!jobId.equals(activeJobId)) return;
        mainHandler.post(() -> {
            String spaced = formatSpacedPin(pin);
            transferPinBadge.setText("PIN  " + spaced);
            transferPinBadge.setVisibility(View.VISIBLE);
            transferStatusView.setText("Đang chờ " + (activePeer != null ? activePeer.name : "máy nhận") + " chấp nhận...");
        });
    }

    @Override
    public void onSendState(String jobId, String state, long done, long total, String reason) {
        if (!jobId.equals(activeJobId)) return;
        mainHandler.post(() -> {
            switch (state) {
                case "sending":
                    float fraction = total > 0L ? Math.min(1f, (float) done / (float) total) : 0f;
                    int pct = Math.round(fraction * 100f);
                    transferAvatarView.setIndeterminate(false);
                    transferAvatarView.setProgress(fraction);
                    transferStatusView.setTextColor(colorTextSecondary);
                    transferStatusView.setText("Đang gửi " + pct + "% • "
                            + GboardQuickShareBridge.formatSize(done) + " / "
                            + GboardQuickShareBridge.formatSize(total));
                    break;
                case "sent":
                    activeJobId = null;
                    transferAvatarView.setIndeterminate(false);
                    transferAvatarView.setRingColor(colorSuccess);
                    transferAvatarView.setProgress(1f);
                    transferStatusView.setTextColor(colorSuccess);
                    transferStatusView.setText("✓ Đã gửi xong!");
                    transferActionBtn.setText("Xong");
                    mainHandler.postDelayed(this::finish, 1100L);
                    break;
                case "declined":
                    activeJobId = null;
                    transferAvatarView.setIndeterminate(false);
                    transferAvatarView.setRingColor(colorDanger);
                    transferStatusView.setTextColor(colorDanger);
                    transferStatusView.setText("Máy nhận đã từ chối");
                    transferActionBtn.setText("Chọn máy khác");
                    break;
                case "cancelled":
                    activeJobId = null;
                    transferAvatarView.setIndeterminate(false);
                    transferStatusView.setTextColor(colorTextSecondary);
                    transferStatusView.setText("Đã hủy gửi");
                    transferActionBtn.setText("Chọn máy khác");
                    break;
                default:
                    activeJobId = null;
                    transferAvatarView.setIndeterminate(false);
                    transferAvatarView.setRingColor(colorDanger);
                    transferStatusView.setTextColor(colorDanger);
                    transferStatusView.setText("Gửi thất bại" + (reason.isEmpty() ? "" : " • " + reason));
                    transferActionBtn.setText("Chọn máy khác");
                    break;
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (radarPulseView != null) {
            radarPulseView.stopPulse();
        }
        if (transferAvatarView != null) {
            transferAvatarView.setIndeterminate(false);
        }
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
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * density);
    }

    private static String extractInitial(String name) {
        if (name == null || name.trim().isEmpty()) return "Q";
        return name.trim().substring(0, 1).toUpperCase(Locale.US);
    }

    private static String formatSpacedPin(String pin) {
        if (pin == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pin.length(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(pin.charAt(i));
        }
        return sb.toString();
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

    /**
     * Smooth AirDrop-style expanding concentric radar rings while scanning for devices.
     */
    private static final class RadarPulseView extends View {
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int accentColor;
        private ValueAnimator animator;
        private float phase = 0f;

        RadarPulseView(Activity ctx, int accentColor) {
            super(ctx);
            this.accentColor = accentColor;
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 2.2f);
            corePaint.setStyle(Paint.Style.FILL);
            corePaint.setColor(accentColor);
            dotPaint.setStyle(Paint.Style.STROKE);
            dotPaint.setColor(Color.WHITE);
            dotPaint.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 2.2f);
            dotPaint.setStrokeCap(Paint.Cap.ROUND);
            startPulse();
        }

        void startPulse() {
            if (animator != null && animator.isRunning()) return;
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(1900L);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(a -> {
                phase = (float) a.getAnimatedValue();
                invalidate();
            });
            animator.start();
        }

        void stopPulse() {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float maxR = Math.min(cx, cy) - 6f;
            float coreR = maxR * 0.34f;

            for (int i = 0; i < 2; i++) {
                float p = (phase + i * 0.5f) % 1f;
                float r = coreR + (maxR - coreR) * p;
                int alpha = Math.max(0, Math.min(180, Math.round((1f - p) * 165f)));
                ringPaint.setColor((accentColor & 0x00FFFFFF) | (alpha << 24));
                canvas.drawCircle(cx, cy, r, ringPaint);
            }

            canvas.drawCircle(cx, cy, coreR, corePaint);

            // Crisp wireless waves inside center circle
            float waveR1 = coreR * 0.38f;
            float waveR2 = coreR * 0.64f;
            RectF arc1 = new RectF(cx - waveR1, cy - waveR1, cx + waveR1, cy + waveR1);
            RectF arc2 = new RectF(cx - waveR2, cy - waveR2, cx + waveR2, cy + waveR2);
            canvas.drawArc(arc1, -135f, 90f, false, dotPaint);
            canvas.drawArc(arc2, -135f, 90f, false, dotPaint);
            dotPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy + coreR * 0.25f, coreR * 0.11f, dotPaint);
            dotPaint.setStyle(Paint.Style.STROKE);
        }
    }

    /**
     * Circular avatar with an AirDrop-style progress ring around its border.
     */
    private static final class CircularProgressAvatarView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF ringRect = new RectF();

        private String initial = "Q";
        private float progress = 0f;
        private boolean indeterminate = false;
        private float spinAngle = 0f;
        private ValueAnimator spinAnimator;

        CircularProgressAvatarView(Activity ctx, int ringColor, int trackColor) {
            super(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(ringColor);

            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(d * 4f);
            trackPaint.setColor(trackColor);

            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(d * 4f);
            ringPaint.setStrokeCap(Paint.Cap.ROUND);
            ringPaint.setColor(ringColor);

            textPaint.setColor(Color.WHITE);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(d * 28f);
            textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        }

        void configure(String initial, int avatarColor, int ringColor) {
            this.initial = initial;
            this.bgPaint.setColor(avatarColor);
            this.ringPaint.setColor(ringColor);
            this.progress = 0f;
            invalidate();
        }

        void setRingColor(int color) {
            this.ringPaint.setColor(color);
            invalidate();
        }

        void setProgress(float fraction) {
            this.progress = Math.max(0f, Math.min(1f, fraction));
            invalidate();
        }

        void setIndeterminate(boolean on) {
            this.indeterminate = on;
            if (on) {
                if (spinAnimator == null) {
                    spinAnimator = ValueAnimator.ofFloat(0f, 360f);
                    spinAnimator.setDuration(1100L);
                    spinAnimator.setRepeatCount(ValueAnimator.INFINITE);
                    spinAnimator.setInterpolator(new LinearInterpolator());
                    spinAnimator.addUpdateListener(a -> {
                        spinAngle = (float) a.getAnimatedValue();
                        invalidate();
                    });
                    spinAnimator.start();
                }
            } else if (spinAnimator != null) {
                spinAnimator.cancel();
                spinAnimator = null;
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float stroke = ringPaint.getStrokeWidth();
            float outerR = Math.min(cx, cy) - stroke;
            float innerR = outerR - stroke * 1.8f;

            ringRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR);
            canvas.drawCircle(cx, cy, outerR, trackPaint);
            if (indeterminate) {
                canvas.drawArc(ringRect, spinAngle - 90f, 95f, false, ringPaint);
            } else if (progress > 0f) {
                canvas.drawArc(ringRect, -90f, 360f * progress, false, ringPaint);
            }

            canvas.drawCircle(cx, cy, innerR, bgPaint);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float textY = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(initial, cx, textY, textPaint);
        }
    }
}
