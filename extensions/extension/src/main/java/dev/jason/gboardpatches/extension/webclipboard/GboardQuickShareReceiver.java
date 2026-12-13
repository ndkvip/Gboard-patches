package dev.jason.gboardpatches.extension.webclipboard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Handles Accept / Decline notification action buttons for incoming Quick Share transfers.
 */
public final class GboardQuickShareReceiver extends BroadcastReceiver {
    static final String ACTION_ACCEPT = "dev.jason.gboardpatches.action.QUICKSHARE_ACCEPT";
    static final String ACTION_DECLINE = "dev.jason.gboardpatches.action.QUICKSHARE_DECLINE";
    static final String EXTRA_JOB_ID = "job_id";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        String jobId = intent.getStringExtra(EXTRA_JOB_ID);
        GboardQuickShareBridge bridge = GboardQuickShareBridge.active();
        if (bridge == null || jobId == null || jobId.isEmpty()) {
            return;
        }
        if (ACTION_ACCEPT.equals(action)) {
            bridge.answer(jobId, true);
        } else if (ACTION_DECLINE.equals(action)) {
            bridge.answer(jobId, false);
        }
    }
}
