package com.floatingtool.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

public class AutoFillService extends AccessibilityService {

    public static final String PREFS = "tool_prefs";
    public static final String KEY_ON = "autofill_on";
    public static final String KEY_PREFIX = "strip_prefix";
    public static final String KEY_IDX = "num_idx";

    private static final int TARGET_YEAR = 2000;
    private static final long POLL_MAX_MS = 3 * 60 * 1000L;
    private static final long FILL_WINDOW_MS = 90 * 1000L;

    private static final int RESEND_CLICKS = 4;
    private static final long RESEND_GAP_MS = 3000L;
    private static final long RESEND_FIRST_WAIT_MS = 60 * 1000L;
    private static final long RESEND_NEXT_WAIT_MS = 30 * 1000L;
    private static final int MAX_SKIP_RETRIES = 25;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final AtomicInteger session = new AtomicInteger(0);
    private volatile String pendingOtp = null;
    private long otpAtMs = 0;
    private boolean scheduled = false;
    private long lastFillMs = 0;
    private volatile boolean busyFlow = false;
    private volatile boolean pollingRunning = false;

    private static final String[] GET_STARTED_META_WORDS = {
            "get started with meta ai", "get started with meta al", "get started with meta"
    };
    private static final String[] NEXT_WORDS = {
            "next", "continue", "পরবর্তী", "এগিয়ে", "এগিয়ে"
    };
    private static final String[] CONFIRM_WORDS = {
            "confirm", "কনফার্ম", "নিশ্চিত"
    };
    private static final String[] SET_DATE_BTN_WORDS = {
            "set", "ok", "done", "সেট"
    };
    private static final String[] PHONE_WORDS = {
            "phone", "mobile", "msisdn", "number", "ফোন", "মোবাইল", "নম্বর", "নাম্বার", "নাম্বর"
    };
    private static final String[] PASSWORD_WORDS = {
            "password", "passcode", "পাসওয়ার্ড", "পাসওয়ার্ড", "পাস কোড"
    };
    private static final String[] DOB_WORDS = {
            "birth", "birthday", "date of birth", "dob", "set date", "জন্ম", "তারিখ", "বয়স", "বয়স"
    };
    private static final String[] FORGOT_WORDS = {
            "forgot", "forget", "ফরগেট", "ভুলে গেছেন", "ভুলে গেছ", "find your account", "recover"
    };
    private static final String[] OTP_WORDS = {
            "otp", "code", "verif", "pin", "sms", "কোড", "ওটিপি", "ভেরিফ", "confirm your account", "6-digit code"
    };
    private static final String[] RESEND_WORDS = {
            "try again", "send code again", "send code", "resend", "send again", "send otp",
            "আবার", "পুনরায়", "পুনরায়", "কোড পাঠ", "রিসেন্ড"
    };
    private static final String[] NOT_PHONE_WORDS = {
            "card", "account", "nid", "password", "পাসওয়ার্ড", "পাসওয়ার্ড", "কার্ড"
    };

    private boolean isMetaAiPackage(String pkg) {
        if (pkg == null) return false;
        String lower = pkg.toLowerCase(Locale.US);
        return lower.equals("com.facebook.meta.ai")
                || lower.equals("com.meta.ai")
                || lower.contains("meta.ai")
                || lower.contains("meta_ai")
                || lower.contains("metaai");
    }

    public static ArrayList<String> loadNumbers(Context c) {
        ArrayList<String> list = new ArrayList<>();
        try (InputStream in = c.openFileInput("numbers.txt");
             BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) list.add(line);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private SharedPreferences sp() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private synchronized String nextNumber() {
        ArrayList<String> list = loadNumbers(this);
        int idx = sp().getInt(KEY_IDX, 0);
        if (idx >= list.size()) return null;
        sp().edit().putInt(KEY_IDX, idx + 1).apply();
        return list.get(idx);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev == null) return;
        CharSequence pkg = ev.getPackageName();
        boolean pkgMatch = pkg != null && isMetaAiPackage(pkg.toString());
        if (!pkgMatch) {
            try {
                AccessibilityNodeInfo r = getRootInActiveWindow();
                if (r != null && r.getPackageName() != null && isMetaAiPackage(r.getPackageName().toString())) {
                    pkgMatch = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (!pkgMatch) return;

        if (ev.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (sp().getBoolean("ready_for_fresh_cycle", false)) {
                sp().edit().putBoolean("ready_for_fresh_cycle", false)
                        .remove("two_fa_key").apply();
                busyFlow = false;
                pollingRunning = false;
                lastFillMs = 0;
                pendingOtp = null;
            }
        }
        if (!sp().getBoolean(KEY_ON, true)) return;
        if (!scheduled) {
            scheduled = true;
            h.postDelayed(() -> {
                scheduled = false;
                process();
            }, 90);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Toast.makeText(this, "✔ অ্যাক্সেসিবিলিটি চালু হয়েছে (শুধু Meta AI)", Toast.LENGTH_SHORT).show();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Toast.makeText(this, "✖ অ্যাক্সেসিবিলিটি বন্ধ হয়েছে", Toast.LENGTH_SHORT).show();
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
    }

    private void process() {
        try {
            if (!sp().getBoolean(KEY_ON, true)) return;
            if (pendingOtp != null && System.currentTimeMillis() - otpAtMs > FILL_WINDOW_MS) {
                endSession();
                return;
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            CharSequence rp = root.getPackageName();
            if (rp == null || !isMetaAiPackage(rp.toString())) return;

            if (pendingOtp != null) {
                if (fillOtpBoxes(root, pendingOtp)) {
                    onOtpFilledSuccess();
                }
                return;
            }

            if (busyFlow) {
                if (System.currentTimeMillis() - lastFillMs > 25000L && !pollingRunning) {
                    busyFlow = false;
                } else {
                    return;
                }
            }

            // Confirm your account / OTP screen detected -> start polling API immediately for this number
            if (hasOtpScreen(root) && !pollingRunning) {
                String api = MainActivity.getSavedApi(this);
                String num = extractPhoneFromConfirmScreen(root);
                if (num.isEmpty()) num = sp().getString("last_active_number", "");
                if (!num.isEmpty()) sp().edit().putString("last_active_number", num).apply();
                if (!api.isEmpty() && !num.isEmpty()) {
                    busyFlow = true;
                    final int sid = session.incrementAndGet();
                    startOtpAndResendSession(sid, num);
                    return;
                }
            }

            if (System.currentTimeMillis() - lastFillMs < 2500) return;

            AccessibilityNodeInfo confirmBtn = findConfirmButton(root, 0);
            if (confirmBtn != null) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                if (forceTap(confirmBtn)) {
                    Toast.makeText(this, "Confirm ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                }
                h.postDelayed(() -> busyFlow = false, 800);
                return;
            }

            if (hasYearWheelOrDatePicker(root)) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                final int sid = session.incrementAndGet();
                setYear2000AndPasswordFlow(sid, "", "", 0);
                return;
            }

            AccessibilityNodeInfo getStartedBtn = findAnyMatchingNode(root, GET_STARTED_META_WORDS, 0);
            if (getStartedBtn != null) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                final int sid = session.incrementAndGet();
                if (forceTap(getStartedBtn)) {
                    Toast.makeText(this, "Get started with Meta AI ক্লিক হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> afterGetStarted(sid, 0), 750);
                } else {
                    busyFlow = false;
                }
                return;
            }

            AccessibilityNodeInfo phoneField = findPhoneInput(root, false);
            if (phoneField != null) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                runNumberPasswordNextFlow(phoneField, false, 0);
                return;
            }

            AccessibilityNodeInfo fallbackNext = findNextActionButton(root, 0);
            if (fallbackNext != null && System.currentTimeMillis() - lastFillMs > 3000) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                if (forceTap(fallbackNext)) {
                    Toast.makeText(this, "Next ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                }
                h.postDelayed(() -> busyFlow = false, 900);
            }
        } catch (Exception ignored) {
            busyFlow = false;
        }
    }

    private String extractPhoneFromConfirmScreen(AccessibilityNodeInfo root) {
        String all = collectAllText(root);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\+?\\d{8,15}").matcher(all);
        while (m.find()) {
            String digits = m.group().replaceAll("[^0-9]", "");
            if (digits.length() >= 8 && digits.length() <= 15) return digits;
        }
        return "";
    }

    private void onOtpFilledSuccess() {
        String activeNum = sp().getString("last_active_number", "");
        String twoFaKey = sp().getString("two_fa_key", "");
        FloatingService.appendCreatedAccount(this, activeNum, twoFaKey);
        Toast.makeText(this, "OTP বসানো হয়েছে — 2FA সেটআপ শুরু হচ্ছে ✔", Toast.LENGTH_SHORT).show();
        pendingOtp = null;
        pollingRunning = false;
        final int fSid = session.incrementAndGet();
        h.postDelayed(() -> runTwoFaPostOtpFlow(fSid, 0), 1200);
    }

    private void afterGetStarted(final int sid, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo phoneField = findPhoneInput(root, false);
                if (phoneField != null) {
                    runNumberPasswordNextFlow(phoneField, false, 0);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 8) {
            h.postDelayed(() -> afterGetStarted(sid, attempt + 1), 450);
        } else {
            busyFlow = false;
        }
    }

    private void runNumberPasswordNextFlow(AccessibilityNodeInfo phoneField, boolean replaceExisting, final int skipCount) {
        if (skipCount >= MAX_SKIP_RETRIES) {
            Toast.makeText(this, "অনেকগুলো নাম্বারে ফরগেট এসেছে, থামানো হলো", Toast.LENGTH_LONG).show();
            busyFlow = false;
            return;
        }

        String raw = nextNumber();
        if (raw == null) {
            Toast.makeText(this, "ফাইলে আর নাম্বার নেই", Toast.LENGTH_LONG).show();
            busyFlow = false;
            return;
        }
        final String fullNumber = raw.replaceAll("[^0-9]", "");
        sp().edit().putString("last_active_number", fullNumber).apply();
        String showNumber = fullNumber;
        String strip = sp().getString(KEY_PREFIX, "").replaceAll("[^0-9]", "");
        if (!strip.isEmpty() && showNumber.startsWith(strip) && showNumber.length() > strip.length()) {
            showNumber = showNumber.substring(strip.length());
        }

        if (replaceExisting) {
            clearFieldText(phoneField);
        }

        boolean numOk = setText(phoneField, showNumber, true);
        if (!numOk) {
            busyFlow = false;
            return;
        }

        lastFillMs = System.currentTimeMillis();
        final String password = sp().getString("password", "");
        final int sid = session.incrementAndGet();
        pendingOtp = null;

        h.postDelayed(() -> clickNextAndCheckScreen(sid, fullNumber, password, skipCount, 0), 400);
    }

    private void clickNextAndCheckScreen(final int sid, final String fullNumber, final String password,
                                         final int skipCount, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                if (hasPasswordOrDobInput(root) || hasOtpScreen(root) || hasForgotScreen(root)) {
                    h.postDelayed(() -> inspectPostNextScreen(sid, fullNumber, password, skipCount, 0), 450);
                    return;
                }
                AccessibilityNodeInfo nextBtn = findNextActionButton(root, 0);
                if (nextBtn != null && tapNode(nextBtn)) {
                    Toast.makeText(this, "Next ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> inspectPostNextScreen(sid, fullNumber, password, skipCount, 0), 850);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 8) {
            h.postDelayed(() -> clickNextAndCheckScreen(sid, fullNumber, password, skipCount, attempt + 1), 400);
        } else {
            inspectPostNextScreen(sid, fullNumber, password, skipCount, 0);
        }
    }

    private void inspectPostNextScreen(final int sid, final String fullNumber, final String password,
                                       final int skipCount, final int pollAttempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                boolean hasPassOrDob = hasPasswordOrDobInput(root);
                boolean hasOtp = hasOtpScreen(root);
                boolean hasForgot = hasForgotScreen(root);

                if (hasPassOrDob) {
                    if (hasYearWheelOrDatePicker(root)) {
                        setYear2000AndPasswordFlow(sid, fullNumber, password, 0);
                        return;
                    }
                    AccessibilityNodeInfo bdayField = findBirthdayPickerTrigger(root);
                    if (bdayField != null) {
                        tapNode(bdayField);
                        Toast.makeText(this, "Birthday খোলা হচ্ছে...", Toast.LENGTH_SHORT).show();
                        h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, 0), 500);
                        return;
                    }
                    AccessibilityNodeInfo passField = findPasswordInput(root);
                    if (passField != null && !password.isEmpty()) {
                        if (setText(passField, password, true)) {
                            Toast.makeText(this, "পাসওয়ার্ড বসানো হয়েছে ✔", Toast.LENGTH_SHORT).show();
                        }
                        h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, 0), 450);
                    } else {
                        startOtpAndResendSession(sid, fullNumber);
                    }
                    return;
                }

                if (hasForgot && !hasOtp) {
                    Toast.makeText(this, "ফরগেট এসেছে — ব্যাক করে পরের নাম্বার বসানো হচ্ছে ↺", Toast.LENGTH_SHORT).show();
                    performBackAndRetryNextNumber(sid, skipCount + 1, 0);
                    return;
                }

                if (hasOtp) {
                    startOtpAndResendSession(sid, fullNumber);
                    return;
                }
            }
        } catch (Exception ignored) {
        }

        if (pollAttempt < 6) {
            h.postDelayed(() -> inspectPostNextScreen(sid, fullNumber, password, skipCount, pollAttempt + 1), 500);
        } else {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName())) && hasForgotScreen(root)) {
                Toast.makeText(this, "ফরগেট এসেছে — ব্যাক করে পরের নাম্বার বসানো হচ্ছে ↺", Toast.LENGTH_SHORT).show();
                performBackAndRetryNextNumber(sid, skipCount + 1, 0);
            } else {
                startOtpAndResendSession(sid, fullNumber);
            }
        }
    }

    /**
     * ডেট অফ বার্থ পিকারে মাস ও দিন ঠিক রেখে নিচের দিকে ধরে টেনে (swipe bottom -> top)
     * ওপর থেকে 2000 সাল নিয়ে আসে, তারপর SET চাপবে এবং পাসওয়ার্ড বসাবে।
     */
    private void setYear2000AndPasswordFlow(final int sid, final String fullNumber, final String password, final int step) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo yearWheel = findYearWheelNode(root);
                if (yearWheel != null) {
                    int currentYear = extractCenterOrWheelYear(yearWheel);
                    if (currentYear == TARGET_YEAR) {
                        AccessibilityNodeInfo setBtn = findSetDateButton(root, 0);
                        if (setBtn != null) {
                            forceTap(setBtn);
                            Toast.makeText(this, "2000 সাল সেট করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                            h.postDelayed(() -> fillPasswordAndClickContinue(sid, fullNumber, password, 0), 550);
                            return;
                        }
                    } else if (currentYear > 0 && step < 90) {
                        boolean goDownToSmallerYear = currentYear > TARGET_YEAR;
                        swipeYearWheelPullUpward(yearWheel, goDownToSmallerYear, Math.abs(currentYear - TARGET_YEAR));
                        h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, step + 1), 240);
                        return;
                    } else if (step < 14) {
                        swipeYearWheelPullUpward(yearWheel, true, 24 - step);
                        h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, step + 1), 260);
                        return;
                    } else {
                        AccessibilityNodeInfo setBtn = findSetDateButton(root, 0);
                        if (setBtn != null) {
                            forceTap(setBtn);
                            Toast.makeText(this, "2000 সাল সেট করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                            h.postDelayed(() -> fillPasswordAndClickContinue(sid, fullNumber, password, 0), 550);
                            return;
                        }
                    }
                } else {
                    AccessibilityNodeInfo setBtn = findSetDateButton(root, 0);
                    if (setBtn != null && step >= 2) {
                        forceTap(setBtn);
                        h.postDelayed(() -> fillPasswordAndClickContinue(sid, fullNumber, password, 0), 550);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (step < 15) {
            h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, step + 1), 350);
        } else {
            fillPasswordAndClickContinue(sid, fullNumber, password, 0);
        }
    }

    private int extractCenterOrWheelYear(AccessibilityNodeInfo wheel) {
        if (wheel == null) return -1;
        Rect wr = new Rect();
        wheel.getBoundsInScreen(wr);
        int bestYear = -1;
        int bestDist = Integer.MAX_VALUE;
        int centerY = wr.centerY();
        for (int i = 0; i < wheel.getChildCount(); i++) {
            AccessibilityNodeInfo ch = wheel.getChild(i);
            if (ch == null) continue;
            int y = extractYearFromNode(ch);
            if (y >= 1900 && y <= 2100) {
                Rect cr = new Rect();
                ch.getBoundsInScreen(cr);
                int dist = Math.abs(cr.centerY() - centerY);
                if (dist < bestDist) {
                    bestDist = dist;
                    bestYear = y;
                }
            }
        }
        return bestYear != -1 ? bestYear : extractYearFromNode(wheel);
    }

    /**
     * "নিচ থেকে ধরে টানবে, ওপর থেকে সংখ্যাগুলো আসবে" -> নিচ (bottom) থেকে ওপর (top) সোয়াইপ
     */
    private void swipeYearWheelPullUpward(AccessibilityNodeInfo wheel, boolean goSmallerYear, int diffYears) {
        if (wheel == null) return;
        Rect r = new Rect();
        wheel.getBoundsInScreen(r);
        if (!r.isEmpty() && Build.VERSION.SDK_INT >= 24) {
            float cx = r.exactCenterX();
            float startY = goSmallerYear ? (r.bottom - r.height() * 0.15f) : (r.top + r.height() * 0.15f);
            float endY = goSmallerYear ? (r.top + r.height() * 0.15f) : (r.bottom - r.height() * 0.15f);
            int dur = diffYears > 15 ? 250 : 180;
            Path p = new Path();
            p.moveTo(cx, startY);
            p.lineTo(cx, endY);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, dur);
            GestureDescription.Builder gb = new GestureDescription.Builder();
            gb.addStroke(s);
            dispatchGesture(gb.build(), null, null);
            return;
        }
        if (goSmallerYear) {
            wheel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        } else {
            wheel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        }
    }

    private void fillPasswordAndClickContinue(final int sid, final String fullNumber, final String password, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        String pwd = password.isEmpty() ? sp().getString("password", "") : password;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo passField = findPasswordInput(root);
                if (passField != null) {
                    if (!pwd.isEmpty() && setText(passField, pwd, true)) {
                        Toast.makeText(this, "পাসওয়ার্ড বসানো হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    }
                    h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, 0), 450);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 6) {
            h.postDelayed(() -> fillPasswordAndClickContinue(sid, fullNumber, pwd, attempt + 1), 350);
        } else {
            clickFinalNextAndStartOtp(sid, fullNumber, 0);
        }
    }

    private int extractYearFromNode(AccessibilityNodeInfo n) {
        if (n == null) return -1;
        StringBuilder sb = new StringBuilder();
        if (n.getText() != null) sb.append(n.getText()).append(' ');
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                if (ch.getText() != null) sb.append(ch.getText()).append(' ');
                if (ch.getContentDescription() != null) sb.append(ch.getContentDescription()).append(' ');
            }
        }
        String digits = sb.toString().replaceAll("[^0-9]", " ").trim();
        for (String tok : digits.split("\\s+")) {
            if (tok.length() == 4) {
                try {
                    int y = Integer.parseInt(tok);
                    if (y >= 1900 && y <= 2100) return y;
                } catch (Exception ignored) {
                }
            }
        }
        return -1;
    }

    private AccessibilityNodeInfo findYearWheelNode(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> wheels = new ArrayList<>();
        collectYearWheels(root, wheels, 0);
        if (wheels.isEmpty()) return null;
        AccessibilityNodeInfo best = wheels.get(0);
        Rect bestR = new Rect();
        best.getBoundsInScreen(bestR);
        for (int i = 1; i < wheels.size(); i++) {
            AccessibilityNodeInfo cand = wheels.get(i);
            Rect cr = new Rect();
            cand.getBoundsInScreen(cr);
            if (cr.centerX() > bestR.centerX()) {
                best = cand;
                bestR = cr;
            }
        }
        return best;
    }

    private void collectYearWheels(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 30) return;
        int y = extractYearFromNode(node);
        if (y >= 1900 && y <= 2100 && node.isVisibleToUser()) {
            out.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectYearWheels(node.getChild(i), out, depth + 1);
        }
    }

    private boolean hasYearWheelOrDatePicker(AccessibilityNodeInfo root) {
        if (findYearWheelNode(root) != null) return true;
        return containsVisibleWords(root, new String[]{"set date"}, 0);
    }

    private AccessibilityNodeInfo findBirthdayPickerTrigger(AccessibilityNodeInfo root) {
        return findClickableOrNodeByWords(root, new String[]{"birthday", "date of birth", "জন্ম"}, 0);
    }

    private AccessibilityNodeInfo findSetDateButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty()) {
                for (String w : SET_DATE_BTN_WORDS) {
                    if (t.equals(w) || t.startsWith(w + " ")) return node;
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findSetDateButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findConfirmButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, CONFIRM_WORDS)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findConfirmButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findClickableOrNodeByWords(AccessibilityNodeInfo node, String[] words, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, words)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findClickableOrNodeByWords(node.getChild(i), words, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private void performBackAndRetryNextNumber(final int sid, final int nextSkipCount, final int stepAttempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        if (stepAttempt == 0) {
            performGlobalAction(GLOBAL_ACTION_BACK);
            h.postDelayed(() -> performBackAndRetryNextNumber(sid, nextSkipCount, 1), 850);
            return;
        }

        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo phoneField = findPhoneInput(root, true);
                if (phoneField != null) {
                    runNumberPasswordNextFlow(phoneField, true, nextSkipCount);
                    return;
                }
                if (stepAttempt == 3 && hasForgotScreen(root)) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                }
            }
        } catch (Exception ignored) {
        }

        if (stepAttempt < 8) {
            h.postDelayed(() -> performBackAndRetryNextNumber(sid, nextSkipCount, stepAttempt + 1), 500);
        } else {
            busyFlow = false;
        }
    }

    private void clickFinalNextAndStartOtp(final int sid, final String fullNumber, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                if (hasOtpScreen(root)) {
                    startOtpAndResendSession(sid, fullNumber);
                    return;
                }
                AccessibilityNodeInfo nextBtn = findNextActionButton(root, 0);
                if (nextBtn != null && tapNode(nextBtn)) {
                    Toast.makeText(this, "Next / Continue ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> startOtpAndResendSession(sid, fullNumber), 550);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 6) {
            h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, attempt + 1), 400);
        } else {
            startOtpAndResendSession(sid, fullNumber);
        }
    }

    private void startOtpAndResendSession(final int sid, final String number) {
        if (session.get() != sid) {
            busyFlow = false;
            pollingRunning = false;
            return;
        }
        final String api = MainActivity.getSavedApi(this);
        if (api.isEmpty()) {
            busyFlow = false;
            pollingRunning = false;
            Toast.makeText(this, "API সেভ করা নেই — অ্যাপে গিয়ে API সেভ করুন", Toast.LENGTH_LONG).show();
            return;
        }
        pollingRunning = true;
        final long after = System.currentTimeMillis() / 1000 - 120;
        beginPolling(sid, number, api, after);
        h.postDelayed(() -> clickStep(sid, number, api, after, 0,
                System.currentTimeMillis() + RESEND_FIRST_WAIT_MS), 1500);
    }

    private boolean hasPasswordOrDobInput(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo n : edits) {
            if (isPasswordField(n)) return true;
            String s = meta(n);
            if (hasAny(s, DOB_WORDS)) return true;
        }
        return containsVisibleWords(root, DOB_WORDS, 0);
    }

    private boolean hasForgotScreen(AccessibilityNodeInfo root) {
        return containsVisibleWords(root, FORGOT_WORDS, 0);
    }

    private boolean containsVisibleWords(AccessibilityNodeInfo node, String[] words, int depth) {
        if (node == null || depth > 30) return false;
        if (node.isVisibleToUser()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, words)) return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (containsVisibleWords(node.getChild(i), words, depth + 1)) return true;
        }
        return false;
    }

    private boolean hasOtpScreen(AccessibilityNodeInfo root) {
        String all = collectAllText(root).toLowerCase(Locale.US);
        if (all.contains("confirm your account") || all.contains("6-digit code")) return true;
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        int boxes = 0;
        for (AccessibilityNodeInfo n : edits) {
            if (maxLen(n) == 1) boxes++;
            else {
                String s = meta(n);
                int cls = n.getInputType() & InputType.TYPE_MASK_CLASS;
                int ml = maxLen(n);
                if (hasAny(s, OTP_WORDS)
                        || (cls == InputType.TYPE_CLASS_NUMBER && ml >= 4 && ml <= 8)) return true;
            }
        }
        return boxes >= 4 && boxes <= 8;
    }

    private AccessibilityNodeInfo findResendButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase();
            if (!t.trim().isEmpty() && hasAny(t, RESEND_WORDS)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findResendButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private void clickStep(final int id, final String number, final String api, final long after,
                           final int done, final long deadline) {
        if (session.get() != id || pendingOtp != null) return;
        if (done >= RESEND_CLICKS) {
            busyFlow = false;
            return;
        }
        boolean clicked = false;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                AccessibilityNodeInfo btn = findResendButton(root, 0);
                if (btn != null && forceTap(btn)) clicked = true;
            }
        } catch (Exception ignored) {
        }
        if (clicked) {
            final int n = done + 1;
            Toast.makeText(this, "রিসেন্ড ক্লিক " + n + "/" + RESEND_CLICKS, Toast.LENGTH_SHORT).show();
            h.postDelayed(() -> clickStep(id, number, api, after, n,
                    System.currentTimeMillis() + RESEND_NEXT_WAIT_MS), RESEND_GAP_MS);
        } else if (System.currentTimeMillis() < deadline) {
            h.postDelayed(() -> clickStep(id, number, api, after, done, deadline), 500);
        } else {
            busyFlow = false;
        }
    }

    private boolean forceTap(AccessibilityNodeInfo n) {
        if (n == null) return false;
        if (clickNode(n)) return true;
        if (Build.VERSION.SDK_INT >= 24) {
            Rect rect = new Rect();
            n.getBoundsInScreen(rect);
            AccessibilityNodeInfo cur = n;
            int guard = 0;
            while (rect.isEmpty() && cur != null && guard++ < 6) {
                cur = cur.getParent();
                if (cur != null) cur.getBoundsInScreen(rect);
            }
            if (!rect.isEmpty()) {
                float cx = rect.exactCenterX();
                float cy = rect.exactCenterY();
                Path path = new Path();
                path.moveTo(cx, cy);
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(path, 0, 90);
                GestureDescription.Builder gb = new GestureDescription.Builder();
                gb.addStroke(stroke);
                return dispatchGesture(gb.build(), null, null);
            }
        }
        return false;
    }

    private void beginPolling(final int id, final String number, final String api, final long after) {
        new Thread(() -> {
            long end = System.currentTimeMillis() + POLL_MAX_MS;
            try {
                while (session.get() == id && System.currentTimeMillis() < end) {
                    String otp = fetchOtp(api, number, after);
                    if (otp != null && !otp.isEmpty()) {
                        if (session.get() == id) {
                            final String o = otp;
                            h.post(() -> {
                                pendingOtp = o;
                                otpAtMs = System.currentTimeMillis();
                                Toast.makeText(this, "OTP পাওয়া গেছে: " + o + " — বসানো হচ্ছে", Toast.LENGTH_SHORT).show();
                                clickOtpBoxAndFill(id, o, 0);
                            });
                        }
                        return;
                    }
                    Thread.sleep(1500);
                }
            } catch (InterruptedException ignored) {
            } finally {
                pollingRunning = false;
            }
        }).start();
    }

    private void clickOtpBoxAndFill(final int id, final String otp, final int attempt) {
        if (session.get() != id) return;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                if (fillOtpBoxes(root, otp)) {
                    onOtpFilledSuccess();
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 30) {
            h.postDelayed(() -> clickOtpBoxAndFill(id, otp, attempt + 1), 350);
        } else {
            pollingRunning = false;
            busyFlow = false;
        }
    }

    private void endSession() {
        busyFlow = false;
        pollingRunning = false;
        session.incrementAndGet();
        pendingOtp = null;
    }

    private String fetchOtp(String api, String number, long after) {
        HttpURLConnection c = null;
        try {
            String cleanNum = number.replaceAll("[^0-9]", "");
            String sep = api.contains("?") ? "&" : "?";
            String[] urlsToTry = new String[]{
                    api + sep + "number=" + URLEncoder.encode(cleanNum, "UTF-8") + "&after=" + after + "&limit=1",
                    api + sep + "phone=" + URLEncoder.encode(cleanNum, "UTF-8") + "&limit=1",
                    api + sep + "number=" + URLEncoder.encode(cleanNum, "UTF-8") + "&limit=1",
                    api + sep + "limit=1"
            };

            for (String u : urlsToTry) {
                try {
                    c = (HttpURLConnection) new URL(u).openConnection();
                    c.setConnectTimeout(9000);
                    c.setReadTimeout(9000);
                    c.setRequestMethod("GET");
                    if (c.getResponseCode() != 200) {
                        c.disconnect();
                        continue;
                    }
                    BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null && sb.length() < 30000) sb.append(line);
                    br.close();
                    c.disconnect();

                    String rawBody = sb.toString().trim();
                    String parsed = parseOtpFromJsonOrText(rawBody);
                    if (parsed != null && !parsed.isEmpty()) {
                        return parsed;
                    }
                } catch (Exception ignored) {
                    if (c != null) c.disconnect();
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String parseOtpFromJsonOrText(String body) {
        try {
            JSONObject j = new JSONObject(body);
            JSONArray arr = j.optJSONArray("otps");
            if (arr != null && arr.length() > 0) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item != null) {
                        String code = item.optString("otp", item.optString("code", ""))
                                .replaceAll("[^0-9]", "");
                        if (code.length() >= 4 && code.length() <= 8) return code;
                        String msg = item.optString("message", item.optString("text", ""));
                        String fromMsg = extractCodeDigits(msg);
                        if (!fromMsg.isEmpty()) return fromMsg;
                    }
                }
            }
            String direct = j.optString("otp", j.optString("code", "")).replaceAll("[^0-9]", "");
            if (direct.length() >= 4 && direct.length() <= 8) return direct;
            JSONObject dataObj = j.optJSONObject("data");
            if (dataObj != null) {
                String dCode = dataObj.optString("otp", dataObj.optString("code", "")).replaceAll("[^0-9]", "");
                if (dCode.length() >= 4 && dCode.length() <= 8) return dCode;
            }
        } catch (Exception ignored) {
        }
        return extractCodeDigits(body);
    }

    private String extractCodeDigits(String text) {
        if (text == null || text.isEmpty()) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b\\d{6}\\b").matcher(text);
        if (m.find()) return m.group();
        java.util.regex.Matcher m4 = java.util.regex.Pattern.compile("\\b\\d{4,8}\\b").matcher(text);
        if (m4.find()) return m4.group();
        return "";
    }

    /**
     * Confirm your account স্ক্রিনের ৬টি বক্সে (বা একক OTP বক্সে) নিজে থেকে ওটিপি বসায়
     */
    private boolean fillOtpBoxes(AccessibilityNodeInfo root, String otp) {
        if (otp == null || otp.isEmpty()) return false;
        String cleanOtp = otp.replaceAll("[^0-9A-Za-z]", "");
        if (cleanOtp.isEmpty()) return false;

        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("otp", cleanOtp));
        } catch (Exception ignored) {
        }

        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);

        // Filter out phone / password inputs if any
        List<AccessibilityNodeInfo> candidateBoxes = new ArrayList<>();
        for (AccessibilityNodeInfo n : edits) {
            if (!isPhoneField(n) && !n.isPassword()) {
                candidateBoxes.add(n);
            }
        }

        // Sort candidate boxes left-to-right, top-to-bottom
        java.util.Collections.sort(candidateBoxes, (a, b) -> {
            Rect ra = new Rect(), rb = new Rect();
            a.getBoundsInScreen(ra);
            b.getBoundsInScreen(rb);
            if (Math.abs(ra.centerY() - rb.centerY()) > 40) {
                return Integer.compare(ra.centerY(), rb.centerY());
            }
            return Integer.compare(ra.left, rb.left);
        });

        if (candidateBoxes.size() >= 4 && candidateBoxes.size() <= 8) {
            int cnt = Math.min(candidateBoxes.size(), cleanOtp.length());
            boolean anySet = false;
            for (int i = 0; i < cnt; i++) {
                AccessibilityNodeInfo box = candidateBoxes.get(i);
                forceTap(box);
                box.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                String ch = cleanOtp.substring(i, i + 1);
                if (setText(box, ch, false)) {
                    anySet = true;
                }
            }
            if (anySet) return true;
        }

        // Single OTP box or custom node
        AccessibilityNodeInfo target = null;
        for (AccessibilityNodeInfo n : candidateBoxes) {
            if (isOtpField(n)) {
                target = n;
                break;
            }
        }
        if (target == null && !candidateBoxes.isEmpty()) {
            target = candidateBoxes.get(0);
        }
        if (target != null) {
            forceTap(target);
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (setText(target, cleanOtp, false)) return true;
        }

        // Fallback: tap first box coordinate in the 6-box OTP row (screenshot: around y=24% of screen height)
        if (Build.VERSION.SDK_INT >= 24) {
            Rect sr = new Rect();
            root.getBoundsInScreen(sr);
            if (!sr.isEmpty()) {
                int cols = Math.min(6, cleanOtp.length());
                float startX = sr.left + sr.width() * 0.10f;
                float endX = sr.left + sr.width() * 0.90f;
                float y = sr.top + sr.height() * 0.245f;
                for (int i = 0; i < cols; i++) {
                    float x = cols == 1 ? sr.exactCenterX() : (startX + (endX - startX) * i / (cols - 1));
                    Path p = new Path();
                    p.moveTo(x, y);
                    GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 60);
                    GestureDescription.Builder gb = new GestureDescription.Builder();
                    gb.addStroke(s);
                    dispatchGesture(gb.build(), null, null);
                    final String digit = cleanOtp.substring(i, i + 1);
                    h.postDelayed(() -> {
                        AccessibilityNodeInfo r2 = getRootInActiveWindow();
                        if (r2 != null) {
                            AccessibilityNodeInfo f = r2.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                            if (f != null && f.isEditable()) {
                                setText(f, digit, false);
                            }
                        }
                    }, 110 + i * 130L);
                }
                return true;
            }
        }
        return false;
    }

    private AccessibilityNodeInfo findPhoneInput(AccessibilityNodeInfo root, boolean allowFilled) {
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null && f.isEditable() && (allowFilled || isEmptyField(f)) && isPhoneField(f)) return f;
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo n : edits) {
            if ((allowFilled || isEmptyField(n)) && isPhoneField(n)) return n;
        }
        return null;
    }

    private AccessibilityNodeInfo findPasswordInput(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo n : edits) {
            if (isEmptyField(n) && isPasswordField(n)) return n;
        }
        return null;
    }

    private boolean isPasswordField(AccessibilityNodeInfo n) {
        if (n.isPassword()) return true;
        String s = meta(n);
        if (hasAny(s, OTP_WORDS)) return false;
        if (hasAny(s, PASSWORD_WORDS)) return true;
        int variation = n.getInputType() & InputType.TYPE_MASK_VARIATION;
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                || variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }

    private AccessibilityNodeInfo findNextActionButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && !hasAny(t, RESEND_WORDS) && hasAny(t, NEXT_WORDS)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findNextActionButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private boolean clickNode(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isEnabled() && cur.isClickable()
                    && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            cur = cur.getParent();
        }
        return false;
    }

    private boolean tapNode(AccessibilityNodeInfo n) {
        if (clickNode(n)) return true;
        if (Build.VERSION.SDK_INT >= 24) {
            Rect rect = new Rect();
            n.getBoundsInScreen(rect);
            if (!rect.isEmpty()) {
                float cx = rect.exactCenterX();
                float cy = rect.exactCenterY();
                Path path = new Path();
                path.moveTo(cx, cy);
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(path, 0, 65);
                GestureDescription.Builder gb = new GestureDescription.Builder();
                gb.addStroke(stroke);
                return dispatchGesture(gb.build(), null, null);
            }
        }
        return false;
    }

    private void collectEditable(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 30) return;
        if (node.isEditable() && node.isVisibleToUser()) out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collectEditable(node.getChild(i), out, depth + 1);
        }
    }

    private void clearFieldText(AccessibilityNodeInfo n) {
        tapNode(n);
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    private boolean setText(AccessibilityNodeInfo n, String text, boolean focusFirst) {
        if (focusFirst) {
            tapNode(n);
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        }
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("t", text));
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            return n.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        } catch (Exception e) {
            return false;
        }
    }

    private int maxLen(AccessibilityNodeInfo n) {
        return n.getMaxTextLength();
    }

    private boolean isEmptyField(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t == null || t.length() == 0) return true;
        return Build.VERSION.SDK_INT >= 26 && n.isShowingHintText();
    }

    private String meta(AccessibilityNodeInfo n) {
        StringBuilder sb = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 26 && n.getHintText() != null) sb.append(n.getHintText()).append(' ');
        if (n.getText() != null && !(Build.VERSION.SDK_INT >= 26 && n.isShowingHintText())) sb.append(n.getText()).append(' ');
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        if (n.getViewIdResourceName() != null) sb.append(n.getViewIdResourceName());
        return sb.toString().toLowerCase();
    }

    private boolean hasAny(String s, String[] words) {
        for (String w : words) if (s.contains(w)) return true;
        return false;
    }

    private boolean isPhoneField(AccessibilityNodeInfo n) {
        if (n.isPassword()) return false;
        String s = meta(n);
        if (hasAny(s, OTP_WORDS) || hasAny(s, NOT_PHONE_WORDS)) return false;
        int cls = n.getInputType() & InputType.TYPE_MASK_CLASS;
        if (cls == InputType.TYPE_CLASS_PHONE) return true;
        return hasAny(s, PHONE_WORDS);
    }

    private boolean isOtpField(AccessibilityNodeInfo n) {
        if (n.isPassword() && !hasAny(meta(n), OTP_WORDS)) return false;
        if (!isEmptyField(n)) return false;
        String s = meta(n);
        if (hasAny(s, OTP_WORDS)) return true;
        int cls = n.getInputType() & InputType.TYPE_MASK_CLASS;
        int ml = maxLen(n);
        return cls == InputType.TYPE_CLASS_NUMBER && ml >= 4 && ml <= 8;
    }

    // ---------- TOTP (2FA 6-digit code) Generator ----------
    private static String generateTotp6(String secretRaw) {
        try {
            String b32 = secretRaw == null ? "" : secretRaw.replaceAll("[^A-Za-z2-7]", "").toUpperCase();
            if (b32.length() < 8) return "";
            byte[] key = decodeBase32(b32);
            if (key == null || key.length == 0) return "";
            long counter = (System.currentTimeMillis() / 1000L) / 30L;
            byte[] msg = new byte[8];
            for (int i = 7; i >= 0; i--) {
                msg[i] = (byte) (counter & 0xFFL);
                counter >>= 8;
            }
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(msg);
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                    | ((hash[offset + 1] & 0xFF) << 16)
                    | ((hash[offset + 2] & 0xFF) << 8)
                    | (hash[offset + 3] & 0xFF);
            int otp = binary % 1000000;
            return String.format(Locale.US, "%06d", otp);
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] decodeBase32(String s) {
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        int buffer = 0, bitsLeft = 0;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            int val = alphabet.indexOf(s.charAt(i));
            if (val < 0) continue;
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out.write((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out.toByteArray();
    }

    private String extract2FaKeyFromScreen(AccessibilityNodeInfo root) {
        String all = collectAllText(root);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b[A-Z2-7]{3,8}(?:\\s+[A-Z2-7]{3,8}){2,6}\\b")
                .matcher(all.toUpperCase(Locale.US));
        while (m.find()) {
            String candidate = m.group().trim();
            String compact = candidate.replaceAll("\\s+", "");
            if (compact.length() >= 12 && !compact.equals("INSTRUCTIONS")
                    && !compact.equals("AUTHENTICATOR") && !compact.equals("ENTERCODE")) {
                return candidate;
            }
        }
        return "";
    }

    private String collectAllText(AccessibilityNodeInfo node) {
        StringBuilder sb = new StringBuilder();
        collectTextRecursive(node, sb, 0);
        return sb.toString();
    }

    private void collectTextRecursive(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 35) return;
        if (node.isVisibleToUser()) {
            if (node.getText() != null) sb.append(node.getText()).append(' ');
            if (node.getContentDescription() != null) sb.append(node.getContentDescription()).append(' ');
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectTextRecursive(node.getChild(i), sb, depth + 1);
        }
    }

    /**
     * স্ক্রিনশট অনুযায়ী:
     * ১. মেনু বাটনে ক্লিক -> সেটিংস গিয়ার বাটনে ক্লিক -> নিচ থেকে ওপরে সোয়াইপ করে Meta Account ক্লিক -> Login and security -> Two-factor authentication -> Get started
     * ২. Copy key একবার ক্লিক করে key সেভ -> Next বাটনে ক্লিক করতে থাকবে যতক্ষণ না দ্বিতীয় (Enter code) পেজে যায়
     * ৩. দ্বিতীয় পেজে গিয়ে 6-digit TOTP কোড বসিয়ে Next/Done বাটনে ক্লিক -> Meta AI অ্যাপ থেকে অটো এক্সিট।
     */
    private void runTwoFaPostOtpFlow(final int sid, final int step) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null || !isMetaAiPackage(String.valueOf(root.getPackageName()))) {
                if (step < 40) h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 650);
                else busyFlow = false;
                return;
            }

            String screenLower = collectAllText(root).toLowerCase(Locale.US);

            // Second page: "Enter code" screen -> generate 6-digit code from copied/saved 2FA key, fill box, tap Next/Done, and exit Meta AI
            if (screenLower.contains("enter the 6-digit code") || (screenLower.contains("enter code") && !screenLower.contains("copy key"))) {
                AccessibilityNodeInfo codeBox = findCodeInputBox(root);
                String twoFaKey = getActive2FaKey(root);
                String code = generateTotp6(twoFaKey);
                if (!code.isEmpty()) {
                    if (codeBox != null) {
                        setText(codeBox, code, true);
                    } else {
                        fillOtpBoxes(root, code);
                    }
                    Toast.makeText(this, "2FA কোড বসানো হয়েছে: " + code, Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> tapDoneOrNextAndExitMeta(sid, 0), 550);
                    return;
                }
            }

            // First 2FA key page: "Instructions for setup" / "Copy key" -> tap Copy key ONCE, then keep tapping Next until second page opens
            if (screenLower.contains("copy key") || screenLower.contains("instructions for setup")) {
                String foundKey = extract2FaKeyFromScreen(root);
                if (!foundKey.isEmpty()) {
                    sp().edit().putString("two_fa_key", foundKey).apply();
                    String activeNum = sp().getString("last_active_number", "");
                    if (!activeNum.isEmpty()) {
                        FloatingService.appendCreatedAccount(this, activeNum, foundKey);
                    }
                }
                boolean alreadyCopied = sp().getBoolean("two_fa_key_copied_" + sid, false);
                if (!alreadyCopied) {
                    AccessibilityNodeInfo copyBtn = findNodeByWords(root, new String[]{"copy key"}, 0);
                    if (copyBtn != null) {
                        forceTap(copyBtn);
                        sp().edit().putBoolean("two_fa_key_copied_" + sid, true).apply();
                        Toast.makeText(this, "2FA Key কপি করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    }
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 450);
                    return;
                }

                // Keep tapping Next (or Enter code / Next) repeatedly until screen moves to second page
                AccessibilityNodeInfo nextBtn = findAnyMatchingNode(root, new String[]{"next", "continue", "enter code"}, 0);
                if (nextBtn != null) {
                    forceTap(nextBtn);
                }
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 500);
                return;
            }

            // "Set up extra protection" screen -> tap "Get started"
            AccessibilityNodeInfo getStarted = findAnyMatchingNode(root, new String[]{"get started", "next", "continue"}, 0);
            if (getStarted != null && screenLower.contains("extra protection")) {
                forceTap(getStarted);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // "Login and security" screen -> tap "Two-factor authentication"
            AccessibilityNodeInfo twoFaOpt = findAnyMatchingNode(root, new String[]{"two-factor authentication", "two factor", "2fa"}, 0);
            if (twoFaOpt != null) {
                forceTap(twoFaOpt);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // "Meta Account" screen -> tap "Login and security"
            AccessibilityNodeInfo loginSec = findAnyMatchingNode(root, new String[]{"login and security", "password and security"}, 0);
            if (loginSec != null) {
                forceTap(loginSec);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // "Settings" screen -> pull up (swipe bottom->top) until "Meta Account" is visible and tap it
            if (screenLower.contains("settings") || screenLower.contains("data & privacy") || screenLower.contains("app info")) {
                AccessibilityNodeInfo metaAcc = findAnyMatchingNode(root, new String[]{"meta account", "accounts center"}, 0);
                if (metaAcc != null && !screenLower.contains("control how your account works")) {
                    forceTap(metaAcc);
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 750);
                    return;
                }
                swipeBottomToTop(root);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 600);
                return;
            }

            // Drawer / menu screen (with "New chat", "Devices") -> tap bottom-right Settings gear icon
            if (screenLower.contains("new chat") || screenLower.contains("devices") || screenLower.contains("artifacts")) {
                if (tapBottomRightSettingsGear(root)) {
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 750);
                    return;
                }
            }

            // Main Meta AI screen -> tap top-left menu button (hamburger icon)
            if (!screenLower.contains("login and security") && !screenLower.contains("two-factor")) {
                AccessibilityNodeInfo menuBtn = findTopLeftMenuButton(root);
                if (menuBtn != null && forceTap(menuBtn)) {
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 750);
                    return;
                } else if (Build.VERSION.SDK_INT >= 24) {
                    Rect sr = new Rect();
                    root.getBoundsInScreen(sr);
                    if (!sr.isEmpty()) {
                        Path p = new Path();
                        p.moveTo(sr.left + sr.width() * 0.085f, sr.top + sr.height() * 0.068f);
                        GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 80);
                        GestureDescription.Builder gb = new GestureDescription.Builder();
                        gb.addStroke(s);
                        dispatchGesture(gb.build(), null, null);
                        h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 750);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (step < 40) {
            h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 650);
        } else {
            busyFlow = false;
        }
    }

    private String getActive2FaKey(AccessibilityNodeInfo root) {
        String saved = sp().getString("two_fa_key", "");
        if (!saved.isEmpty()) return saved;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (cs != null && cs.toString().replaceAll("[^A-Za-z2-7]", "").length() >= 8) {
                    return cs.toString();
                }
            }
        } catch (Exception ignored) {
        }
        return extract2FaKeyFromScreen(root);
    }

    private AccessibilityNodeInfo findCodeInputBox(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo e : edits) {
            if (e.isEditable() && e.isVisibleToUser() && !isPhoneField(e) && !e.isPassword()) return e;
        }
        return null;
    }

    private AccessibilityNodeInfo findTopLeftMenuButton(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collectClickableOrAll(root, all, 0);
        Rect screen = new Rect();
        root.getBoundsInScreen(screen);
        int maxX = screen.width() > 0 ? (int) (screen.width() * 0.25f) : 250;
        int maxY = screen.height() > 0 ? (int) (screen.height() * 0.16f) : 320;
        for (AccessibilityNodeInfo n : all) {
            if (!n.isVisibleToUser()) continue;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (!r.isEmpty() && r.left < maxX && r.top < maxY && r.width() >= 24 && r.height() >= 24) {
                return n;
            }
        }
        return null;
    }

    private boolean tapBottomRightSettingsGear(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo gearNode = findAnyMatchingNode(root, new String[]{"settings", "সেটিংস", "gear"}, 0);
        if (gearNode != null && forceTap(gearNode)) return true;
        Rect screen = new Rect();
        root.getBoundsInScreen(screen);
        if (!screen.isEmpty() && Build.VERSION.SDK_INT >= 24) {
            float cx = screen.right - screen.width() * 0.15f;
            float cy = screen.bottom - screen.height() * 0.055f;
            Path p = new Path();
            p.moveTo(cx, cy);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 80);
            GestureDescription.Builder gb = new GestureDescription.Builder();
            gb.addStroke(s);
            return dispatchGesture(gb.build(), null, null);
        }
        return false;
    }

    /**
     * নিচ থেকে আঙুল টেনে ওপরে নেওয়া (bottom -> top) যাতে নিচের অপশনগুলো ওপরে আসে
     */
    private void swipeBottomToTop(AccessibilityNodeInfo root) {
        if (root != null && Build.VERSION.SDK_INT >= 24) {
            Rect r = new Rect();
            root.getBoundsInScreen(r);
            if (!r.isEmpty()) {
                float cx = r.exactCenterX();
                float sy = r.top + r.height() * 0.78f;
                float ey = r.top + r.height() * 0.25f;
                Path p = new Path();
                p.moveTo(cx, sy);
                p.lineTo(cx, ey);
                GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 220);
                GestureDescription.Builder gb = new GestureDescription.Builder();
                gb.addStroke(s);
                dispatchGesture(gb.build(), null, null);
                return;
            }
        }
        if (root != null) root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
    }

    private void collectClickableOrAll(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 35) return;
        out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collectClickableOrAll(node.getChild(i), out, depth + 1);
        }
    }

    private void tapDoneOrNextAndExitMeta(final int sid, final int attempt) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && isMetaAiPackage(String.valueOf(root.getPackageName())) && attempt == 0) {
                AccessibilityNodeInfo doneBtn = findAnyMatchingNode(root, new String[]{"done", "next", "continue", "finish", "save"}, 0);
                if (doneBtn != null) forceTap(doneBtn);
            }
        } catch (Exception ignored) {
        }
        h.postDelayed(() -> {
            performGlobalAction(GLOBAL_ACTION_HOME);
            sp().edit().putBoolean("ready_for_fresh_cycle", true).apply();
            busyFlow = false;
            pollingRunning = false;
            session.incrementAndGet();
            pendingOtp = null;
            Toast.makeText(this, "2FA সম্পন্ন — Meta AI থেকে বের হওয়া হয়েছে ✔", Toast.LENGTH_SHORT).show();
        }, attempt == 0 ? 900 : 200);
    }

    private AccessibilityNodeInfo findAnyMatchingNode(AccessibilityNodeInfo node, String[] words, int depth) {
        if (node == null || depth > 35) return null;
        if (node.isVisibleToUser()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, words)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findAnyMatchingNode(node.getChild(i), words, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findNodeByWords(AccessibilityNodeInfo node, String[] words, int depth) {
        return findAnyMatchingNode(node, words, depth);
    }
}
