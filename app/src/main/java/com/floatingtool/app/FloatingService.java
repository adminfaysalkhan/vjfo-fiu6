package com.floatingtool.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class FloatingService extends Service {

    private static final String CHANNEL_ID = "floating_channel";
    private static final int NOTIF_ID = 101;

    private WindowManager wm;
    private ImageView icon;
    private WindowManager.LayoutParams lp;
    private int sizePx;

    // ---- পপ-আপ প্যানেল ----
    private static final String PREFS = "tool_prefs";
    public static final String KEY_CREATED_ENTRIES = "created_accounts_list";
    public static final String KEY_PASSWORD = "password";
    private FrameLayout panel;
    private TextView tvCount, tvEntries;
    private EditText etPass;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground();
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        showIcon();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "টুলস", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }

        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("ফ্লোটিং টুল চালু আছে")
                .setContentText("বন্ধ করতে অ্যাপ খুলে সুইচ অফ করুন")
                .setSmallIcon(R.drawable.ic_star)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void showIcon() {
        if (icon != null) return;

        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        float d = getResources().getDisplayMetrics().density;
        sizePx = (int) (60 * d);

        icon = new ImageView(this);
        icon.setBackgroundResource(R.drawable.bg_float_icon);
        icon.setImageResource(R.drawable.ic_star);
        int pad = (int) (14 * d);
        icon.setPadding(pad, pad, pad, pad);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        lp = new WindowManager.LayoutParams(
                sizePx, sizePx, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        lp.x = dm.widthPixels - sizePx - (int) (12 * d);
        lp.y = (int) (240 * d);

        icon.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                DisplayMetrics m = getResources().getDisplayMetrics();
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = lp.x;
                        startY = lp.y;
                        touchX = e.getRawX();
                        touchY = e.getRawY();
                        moved = false;
                        v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(100).start();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getRawX() - touchX) > 10 * m.density
                                || Math.abs(e.getRawY() - touchY) > 10 * m.density) moved = true;
                        int nx = startX + (int) (e.getRawX() - touchX);
                        int ny = startY + (int) (e.getRawY() - touchY);
                        lp.x = Math.max(0, Math.min(nx, m.widthPixels - sizePx));
                        lp.y = Math.max(0, Math.min(ny, m.heightPixels - sizePx));
                        wm.updateViewLayout(v, lp);
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
                        if (!moved) openPanel();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
                        return true;
                }
                return false;
            }
        });

        wm.addView(icon, lp);

        icon.setScaleX(0f);
        icon.setScaleY(0f);
        icon.animate().scaleX(1f).scaleY(1f).setDuration(450)
                .setInterpolator(new OvershootInterpolator(2.2f)).start();
    }

    @Override
    public void onDestroy() {
        closePanel();
        if (icon != null && wm != null) {
            try {
                wm.removeView(icon);
            } catch (Exception ignored) {
            }
            icon = null;
        }
        super.onDestroy();
    }

    // =====================================================================
    //                         পপ-আপ প্যানেল
    // =====================================================================

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private class PanelRoot extends FrameLayout {
        PanelRoot(Context c) {
            super(c);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
                closePanel();
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
    }

    private TextView label(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(13);
        tv.setPadding(dp(4), dp(12), 0, dp(6));
        return tv;
    }

    public static synchronized void appendCreatedAccount(Context c, String number, String twoFaKey) {
        if (number == null || number.trim().isEmpty()) return;
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String existing = sp.getString(KEY_CREATED_ENTRIES, "");
        String cleanNum = number.trim();
        String clean2fa = twoFaKey == null ? "" : twoFaKey.trim();
        String row = clean2fa.isEmpty() ? cleanNum : (cleanNum + " | " + clean2fa);

        if (!existing.isEmpty()) {
            for (String line : existing.split("\n")) {
                if (line.trim().equals(row)) return;
            }
        }
        String updated = existing.isEmpty() ? row : (existing + "\n" + row);
        sp.edit().putString(KEY_CREATED_ENTRIES, updated).apply();
    }

    private String getSavedEntriesText() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_CREATED_ENTRIES, "").trim();
    }

    private void openPanel() {
        if (panel != null) return;

        panel = new PanelRoot(this);
        panel.setBackgroundColor(0x99000000);
        panel.setOnClickListener(v -> closePanel());

        ScrollView outerSv = new ScrollView(this);
        outerSv.setFillViewport(false);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        svLp.gravity = Gravity.CENTER;
        svLp.leftMargin = dp(18);
        svLp.rightMargin = dp(18);
        outerSv.setLayoutParams(svLp);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF6A11CB, 0xFFDD2476, 0xFFFF512F});
        bg.setCornerRadius(dp(22));
        card.setBackground(bg);
        card.setPadding(dp(18), dp(16), dp(18), dp(18));
        card.setOnClickListener(v -> { /* বাইরের ক্লিকে বন্ধ হওয়া আটকাতে */ });

        TextView title = new TextView(this);
        title.setText("✨ ফ্লোটিং টুল");
        title.setTextColor(Color.WHITE);
        title.setTextSize(20);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(title);

        // ১) সবার উপরে অ্যাকাউন্ট তৈরির পাসওয়ার্ড দেওয়ার অপশন
        card.addView(label("🔐 অ্যাকাউন্ট পাসওয়ার্ড (সবার উপরে)"));
        etPass = new EditText(this);
        etPass.setHint("নতুন অ্যাকাউন্টের পাসওয়ার্ড লিখুন...");
        etPass.setTextColor(Color.WHITE);
        etPass.setHintTextColor(0xBBFFFFFF);
        etPass.setTextSize(14);
        etPass.setSingleLine(true);
        etPass.setPadding(dp(14), dp(11), dp(14), dp(11));
        GradientDrawable passBg = new GradientDrawable();
        passBg.setColor(0x38000000);
        passBg.setCornerRadius(dp(12));
        passBg.setStroke(dp(1), 0x88FFFFFF);
        etPass.setBackground(passBg);
        final SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        etPass.setText(sp.getString(KEY_PASSWORD, ""));
        etPass.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) { }

            @Override
            public void afterTextChanged(Editable s) {
                sp.edit().putString(KEY_PASSWORD, s.toString()).apply();
            }
        });
        card.addView(etPass);

        // ২) নাম্বারের অবস্থা
        card.addView(label("📄 নাম্বার ফাইল"));
        tvCount = new TextView(this);
        tvCount.setTextColor(Color.WHITE);
        tvCount.setTextSize(14);
        tvCount.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable cg = new GradientDrawable();
        cg.setColor(0x33000000);
        cg.setCornerRadius(dp(12));
        tvCount.setBackground(cg);
        card.addView(tvCount);
        showCounts();

        Button btnOpen = new Button(this);
        btnOpen.setText("📂 নাম্বার আপলোড করতে অ্যাপ খুলুন");
        btnOpen.setTextColor(Color.WHITE);
        btnOpen.setTextSize(13);
        btnOpen.setAllCaps(false);
        btnOpen.setBackgroundResource(R.drawable.bg_button_ghost);
        btnOpen.setOnClickListener(v -> {
            Intent oi = new Intent(this, MainActivity.class);
            oi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(oi);
            closePanel();
        });
        LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        oLp.topMargin = dp(8);
        card.addView(btnOpen, oLp);

        // ৩) নির্দিষ্ট উচ্চতার স্ক্রলযোগ্য বক্স (নাম্বার + টুএফকি) এবং পাশে অল কপি বাটন
        card.addView(label("📱 সফল নাম্বার ও টুএফকি তালিকা"));

        LinearLayout listRow = new LinearLayout(this);
        listRow.setOrientation(LinearLayout.HORIZONTAL);
        listRow.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(165));
        listRow.setLayoutParams(rowLp);

        ScrollView innerScroll = new ScrollView(this);
        innerScroll.setFillViewport(true);
        innerScroll.setVerticalScrollBarEnabled(true);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(0x40000000);
        boxBg.setCornerRadius(dp(12));
        boxBg.setStroke(dp(1), 0x66FFFFFF);
        innerScroll.setBackground(boxBg);
        innerScroll.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        boxLp.rightMargin = dp(8);
        innerScroll.setLayoutParams(boxLp);

        tvEntries = new TextView(this);
        tvEntries.setTextColor(Color.WHITE);
        tvEntries.setTextSize(13);
        tvEntries.setTextIsSelectable(true);
        refreshEntriesView();
        innerScroll.addView(tvEntries);
        listRow.addView(innerScroll);

        Button btnAllCopy = new Button(this);
        btnAllCopy.setText("📋\nঅল কপি");
        btnAllCopy.setTextColor(Color.WHITE);
        btnAllCopy.setTextSize(13);
        btnAllCopy.setAllCaps(false);
        btnAllCopy.setGravity(Gravity.CENTER);
        btnAllCopy.setBackgroundResource(R.drawable.bg_button);
        btnAllCopy.setOnClickListener(v -> copyAllEntries());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                dp(78), LinearLayout.LayoutParams.MATCH_PARENT);
        btnAllCopy.setLayoutParams(copyLp);
        listRow.addView(btnAllCopy);

        card.addView(listRow);

        // ৪) তালিকা ক্লিয়ার বাটন
        Button btnClearList = new Button(this);
        btnClearList.setText("🗑 তালিকা মুছুন");
        btnClearList.setTextColor(0xFFFFB4AB);
        btnClearList.setTextSize(13);
        btnClearList.setAllCaps(false);
        btnClearList.setBackgroundResource(R.drawable.bg_button_danger);
        btnClearList.setOnClickListener(v -> {
            sp.edit().remove(KEY_CREATED_ENTRIES).apply();
            refreshEntriesView();
            Toast.makeText(this, "তালিকা মুছে ফেলা হয়েছে", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        clrLp.topMargin = dp(10);
        card.addView(btnClearList, clrLp);

        outerSv.addView(card);
        panel.addView(outerSv);

        int overlayFlag = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        WindowManager.LayoutParams plp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayFlag,
                0,
                PixelFormat.TRANSLUCENT);
        plp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        wm.addView(panel, plp);

        panel.setScaleX(0.85f);
        panel.setScaleY(0.85f);
        panel.setAlpha(0f);
        panel.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(220).start();
        panel.requestFocus();
    }

    private void refreshEntriesView() {
        if (tvEntries == null) return;
        String raw = getSavedEntriesText();
        if (raw.isEmpty()) {
            tvEntries.setText("সাকসেসফুল ওটিপি আসলে নাম্বার ও টুএফকি এখানে সিরিয়াল অনুযায়ী জমা হবে...");
            tvEntries.setTextColor(0xBBFFFFFF);
            return;
        }
        String[] lines = raw.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(i + 1).append(". ").append(lines[i].trim());
        }
        tvEntries.setText(sb.toString());
        tvEntries.setTextColor(Color.WHITE);
    }

    private void copyAllEntries() {
        String raw = getSavedEntriesText();
        if (raw.isEmpty()) {
            Toast.makeText(this, "কপি করার মতো কোনো তথ্য নেই", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] lines = raw.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(i + 1).append(". ").append(lines[i].trim());
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("number_2fa_list", sb.toString()));
            Toast.makeText(this, "সব তথ্য সিরিয়াল অনুযায়ী কপি হয়েছে ✔", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "কপি করা যায়নি", Toast.LENGTH_SHORT).show();
        }
    }

    private void closePanel() {
        if (panel != null && wm != null) {
            try {
                wm.removeView(panel);
            } catch (Exception ignored) {
            }
        }
        panel = null;
        tvEntries = null;
        etPass = null;
    }

    private void showCounts() {
        int total = AutoFillService.loadNumbers(this).size();
        int used = Math.min(total, getSharedPreferences(PREFS, MODE_PRIVATE)
                .getInt(AutoFillService.KEY_IDX, 0));
        tvCount.setText(total == 0
                ? "কোনো নাম্বার আপলোড করা নেই"
                : "মোট: " + total + "   •   ব্যবহার: " + used + "   •   বাকি: " + (total - used));
    }
}
