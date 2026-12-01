package com.floatingtool.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final String PREFS = "floating_prefs";
    private static final String KEY_ON = "is_on";
    // FloatingService-ও এই ফাইল/কী থেকে API পড়তে পারবে
    public static final String TOOL_PREFS = "tool_prefs";
    public static final String KEY_API = "otp_api";
    private static final int GREEN = 0xFFB6FFB0;
    private static final int RED = 0xFFFFC9C9;

    private Switch switchToggle;
    private TextView tvState, stOverlay, stNotif, stBattery, stApi, tvApiTest;
    private Button bApiTest;
    private Switch swAuto;
    private EditText etPrefix;
    private TextView stAccess;
    private TextView tvTotal, tvUsed, tvLeft, tvFile;
    private ProgressBar pbUsed;
    private Button btnUpload;
    private EditText etApi;
    private boolean internalChange = false;
    private static final int REQ_CSV = 77;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        switchToggle = findViewById(R.id.switchToggle);
        tvState = findViewById(R.id.tvState);
        stOverlay = findViewById(R.id.stOverlay);
        stNotif = findViewById(R.id.stNotif);
        stBattery = findViewById(R.id.stBattery);

        etApi = findViewById(R.id.etApi);
        stApi = findViewById(R.id.stApi);
        Button bApiSave = findViewById(R.id.btnApiSave);
        Button bApiClear = findViewById(R.id.btnApiClear);
        etApi.setText(getSavedApi(this));
        tvApiTest = findViewById(R.id.tvApiTest);
        bApiTest = findViewById(R.id.btnApiTest);
        bApiTest.setOnClickListener(v -> testApi());
        bApiSave.setOnClickListener(v -> saveApi());
        bApiClear.setOnClickListener(v -> clearApi());

        swAuto = findViewById(R.id.swAuto);
        etPrefix = findViewById(R.id.etPrefix);
        stAccess = findViewById(R.id.stAccess);
        tvTotal = findViewById(R.id.tvTotal);
        tvUsed = findViewById(R.id.tvUsed);
        tvLeft = findViewById(R.id.tvLeft);
        tvFile = findViewById(R.id.tvFile);
        pbUsed = findViewById(R.id.pbUsed);
        btnUpload = findViewById(R.id.btnUpload);
        btnUpload.setOnClickListener(v -> pickCsv());
        findViewById(R.id.btnClearNums).setOnClickListener(v -> clearNumbers());
        SharedPreferences tp = getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE);
        swAuto.setChecked(tp.getBoolean(AutoFillService.KEY_ON, true));
        swAuto.setOnCheckedChangeListener((b, on) ->
                getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(AutoFillService.KEY_ON, on).apply());
        etPrefix.setText(tp.getString(AutoFillService.KEY_PREFIX, ""));
        etPrefix.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(android.text.Editable e) {
                getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).edit()
                        .putString(AutoFillService.KEY_PREFIX, e.toString().trim()).apply();
            }
        });
        findViewById(R.id.btnAccess).setOnClickListener(v -> {
            Toast.makeText(this, "লিস্ট থেকে \"টুলস\" বেছে চালু করুন", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        });
        findViewById(R.id.btnResetIdx).setOnClickListener(v -> {
            getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).edit()
                    .putInt(AutoFillService.KEY_IDX, 0).apply();
            updateUi();
        });

        Button bOverlay = findViewById(R.id.btnOverlay);
        Button bNotif = findViewById(R.id.btnNotif);
        Button bBattery = findViewById(R.id.btnBattery);

        bOverlay.setOnClickListener(v -> openOverlaySettings());
        bNotif.setOnClickListener(v -> askNotification());
        bBattery.setOnClickListener(v -> askBattery());

        switchToggle.setOnCheckedChangeListener((btn, checked) -> {
            if (internalChange) return;
            if (checked) {
                if (!Settings.canDrawOverlays(this)) {
                    setSwitch(false);
                    Toast.makeText(this, "আগে \"অন্য অ্যাপের উপরে দেখানো\" পারমিশন দিন", Toast.LENGTH_LONG).show();
                    openOverlaySettings();
                    return;
                }
                startFloating();
            } else {
                stopFloating();
            }
            save(checked);
            updateUi();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean on = prefs().getBoolean(KEY_ON, false);
        if (on && !Settings.canDrawOverlays(this)) {
            on = false;
            save(false);
            stopFloating();
        }
        setSwitch(on);
        if (on) startFloating();
        updateUi();
    }


    // =====================================================================
    //                    অ্যাপের ভিতর থেকে CSV নাম্বার আপলোড
    // =====================================================================

    private void pickCsv() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "text/csv", "text/comma-separated-values", "application/csv",
                "text/plain", "application/vnd.ms-excel", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_CSV);
        } catch (Exception e) {
            Toast.makeText(this, "ফাইল পিকার খোলা যায়নি", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CSV && res == RESULT_OK && data != null && data.getData() != null) {
            importNumbers(data.getData());
        }
    }

    /** ফাইল পড়ে ইউনিক নাম্বার সেভ করে; নতুন ফাইল এলে গণনা ০ থেকে শুরু হয় */
    private void importNumbers(final Uri uri) {
        btnUpload.setEnabled(false);
        btnUpload.setText("⏳  ফাইল পড়া হচ্ছে...");
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String name = queryName(uri);
            ArrayList<String> all = new ArrayList<>();
            boolean readOk = true;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    for (String cell : line.split("[,;\\t]")) {
                        String n = cell.replaceAll("[^0-9+]", "");
                        int digits = n.replace("+", "").length();
                        if (digits >= 7 && digits <= 15) all.add(n);
                    }
                }
            } catch (Exception e) {
                readOk = false;
            }

            final ArrayList<String> uniq = new ArrayList<>(new LinkedHashSet<>(all));
            boolean saved = false;
            if (readOk && !uniq.isEmpty()) {
                try (FileOutputStream out = app.openFileOutput("numbers.txt", MODE_PRIVATE)) {
                    StringBuilder sb = new StringBuilder();
                    for (String n : uniq) sb.append(n).append('\n');
                    out.write(sb.toString().getBytes("UTF-8"));
                    saved = true;
                } catch (Exception ignored) {
                }
            }
            if (saved) {
                app.getSharedPreferences(TOOL_PREFS, MODE_PRIVATE).edit()
                        .putInt("total", all.size())
                        .putInt("uploaded", uniq.size())
                        .putString("file_name", name)
                        .putInt(AutoFillService.KEY_IDX, 0)
                        .apply();
            }

            final boolean fRead = readOk, fSaved = saved;
            final int fTotal = all.size(), fUniq = uniq.size();
            runOnUiThread(() -> {
                btnUpload.setEnabled(true);
                btnUpload.setText("📤  CSV ফাইল আপলোড করুন");
                if (!fRead) {
                    Toast.makeText(this, "ফাইল পড়া যায়নি", Toast.LENGTH_LONG).show();
                } else if (fUniq == 0) {
                    Toast.makeText(this, "ফাইলে কোনো নাম্বার পাওয়া যায়নি", Toast.LENGTH_LONG).show();
                } else if (!fSaved) {
                    Toast.makeText(this, "নাম্বার সেভ করা যায়নি", Toast.LENGTH_LONG).show();
                } else {
                    String dup = fTotal > fUniq ? " (" + (fTotal - fUniq) + "টি ডুপ্লিকেট বাদ)" : "";
                    Toast.makeText(this, "✔ " + fUniq + "টি নাম্বার আপলোড হয়েছে" + dup,
                            Toast.LENGTH_LONG).show();
                }
                updateUi();
            });
        }).start();
    }

    private String queryName(Uri uri) {
        String name = "file.csv";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) name = c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private void clearNumbers() {
        deleteFile("numbers.txt");
        getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).edit()
                .remove("total").remove("uploaded").remove("file_name")
                .putInt(AutoFillService.KEY_IDX, 0).apply();
        Toast.makeText(this, "নাম্বার ফাইল মুছে ফেলা হয়েছে", Toast.LENGTH_SHORT).show();
        updateUi();
    }

    /** সেভ করা API লিংক (না থাকলে ফাঁকা স্ট্রিং) — যেকোনো জায়গা থেকে কল করা যাবে */
    public static String getSavedApi(Context c) {
        return c.getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).getString(KEY_API, "");
    }

    private void saveApi() {
        String api = etApi.getText().toString().trim();
        if (api.isEmpty()) {
            Toast.makeText(this, "আগে API লিংক পেস্ট করুন", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!api.startsWith("http://") && !api.startsWith("https://")) {
            Toast.makeText(this, "লিংক http:// বা https:// দিয়ে শুরু হতে হবে", Toast.LENGTH_LONG).show();
            return;
        }
        getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).edit().putString(KEY_API, api).apply();
        Toast.makeText(this, "API সেভ হয়েছে ✔", Toast.LENGTH_SHORT).show();
        updateUi();
    }

    private boolean isAccessibilityOn() {
        try {
            String en = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return en != null && en.contains(getPackageName() + "/");
        } catch (Exception e) {
            return false;
        }
    }

    private void showTest(String msg, boolean ok) {
        tvApiTest.setVisibility(android.view.View.VISIBLE);
        tvApiTest.setText(msg);
        tvApiTest.setTextColor(ok ? GREEN : RED);
    }

    /** সেভ করা API-তে একটা টেস্ট কল দিয়ে দেখে কাজ করছে কিনা */
    private void testApi() {
        final String saved = getSavedApi(this);
        if (saved.isEmpty()) {
            showTest("✖ আগে API সেভ করুন, তারপর টেস্ট করুন", false);
            return;
        }
        bApiTest.setEnabled(false);
        showTest("⏳ টেস্ট হচ্ছে...", true);
        new Thread(() -> {
            String msg;
            boolean ok = false;
            HttpURLConnection c = null;
            try {
                String u = saved + (saved.contains("?") ? "&" : "?") + "limit=1";
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestMethod("GET");
                int code = c.getResponseCode();
                InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
                StringBuilder sb = new StringBuilder();
                if (is != null) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                    String line;
                    while ((line = br.readLine()) != null && sb.length() < 5000) sb.append(line);
                    br.close();
                }
                String status = "", serverMsg = "";
                try {
                    JSONObject j = new JSONObject(sb.toString());
                    status = j.optString("status", "");
                    serverMsg = j.optString("message", "");
                } catch (Exception ignored) { }

                if (code == 200 && (status.equals("success") || status.equals("waiting"))) {
                    ok = true;
                    msg = "✅ সফল! API ঠিকভাবে কাজ করছে (OTP আনতে কোনো সমস্যা হবে না)";
                } else if (code == 401) {
                    msg = "❌ API Key ভুল (401) — বট থেকে সঠিক লিংক নিন";
                } else if (code == 503) {
                    msg = "❌ বটে API বন্ধ আছে (503)";
                } else if (code == 403) {
                    msg = "❌ এই ইউজার ব্যান (403)";
                } else if (code == 429) {
                    msg = "⚠️ অনেক বেশি রিকোয়েস্ট (429) — একটু পরে আবার টেস্ট করুন";
                } else if (code == 404) {
                    msg = "❌ লিংক ঠিক নয় (404) — /api/otp?key=... সহ পুরো লিংক দিন";
                } else {
                    msg = "❌ সমস্যা: HTTP " + code + (serverMsg.isEmpty() ? "" : " — " + serverMsg);
                }
            } catch (java.net.SocketTimeoutException e) {
                msg = "❌ টাইমআউট — সার্ভার সাড়া দিচ্ছে না";
            } catch (java.net.UnknownHostException e) {
                msg = "❌ সার্ভার পাওয়া যায়নি — লিংক বা ইন্টারনেট চেক করুন";
            } catch (Exception e) {
                msg = "❌ কানেক্ট হয়নি: " + e.getClass().getSimpleName();
            } finally {
                if (c != null) c.disconnect();
            }
            final String fm = msg;
            final boolean fok = ok;
            runOnUiThread(() -> {
                bApiTest.setEnabled(true);
                showTest(fm, fok);
                Toast.makeText(this, fok ? "API টেস্ট সফল ✔" : "API টেস্ট ব্যর্থ", Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private void clearApi() {
        getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE).edit().remove(KEY_API).apply();
        etApi.setText("");
        tvApiTest.setVisibility(android.view.View.GONE);
        Toast.makeText(this, "API মুছে ফেলা হয়েছে", Toast.LENGTH_SHORT).show();
        updateUi();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void save(boolean on) {
        prefs().edit().putBoolean(KEY_ON, on).apply();
    }

    private void setSwitch(boolean on) {
        internalChange = true;
        switchToggle.setChecked(on);
        internalChange = false;
    }

    private void startFloating() {
        Intent i = new Intent(this, FloatingService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    private void stopFloating() {
        stopService(new Intent(this, FloatingService.class));
    }

    private void openOverlaySettings() {
        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        startActivity(i);
    }

    private void askNotification() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            } else {
                Toast.makeText(this, "নোটিফিকেশন পারমিশন আগেই দেওয়া আছে ✔", Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(this, "এই ফোনে আলাদা পারমিশন লাগে না ✔", Toast.LENGTH_SHORT).show();
        }
    }

    private void askBattery() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "ব্যাটারি পারমিশন আগেই দেওয়া আছে ✔", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        updateUi();
    }

    private void updateUi() {
        tvState.setText(switchToggle.isChecked() ? "চালু আছে ✨" : "বন্ধ আছে");

        boolean acc = isAccessibilityOn();
        stAccess.setText(acc ? "✔ অ্যাক্সেসিবিলিটি চালু আছে" : "✖ অ্যাক্সেসিবিলিটি চালু নেই");
        stAccess.setTextColor(acc ? GREEN : RED);
        SharedPreferences tp = getSharedPreferences(TOOL_PREFS, Context.MODE_PRIVATE);
        int total = AutoFillService.loadNumbers(this).size();
        int used = Math.min(total, tp.getInt(AutoFillService.KEY_IDX, 0));
        tvTotal.setText(String.valueOf(total));
        tvUsed.setText(String.valueOf(used));
        tvLeft.setText(String.valueOf(total - used));
        pbUsed.setProgress(total == 0 ? 0 : (int) (used * 100L / total));
        String fname = tp.getString("file_name", null);
        if (total == 0 || fname == null) {
            tvFile.setText("কোনো ফাইল আপলোড করা হয়নি");
        } else {
            int raw = tp.getInt("total", total);
            tvFile.setText("📄 " + fname + (raw > total ? "  •  " + (raw - total) + "টি ডুপ্লিকেট বাদ" : ""));
        }

        boolean hasApi = !getSavedApi(this).isEmpty();
        stApi.setText(hasApi ? "✔ API সেভ আছে" : "✖ API সেভ করা নেই");
        stApi.setTextColor(hasApi ? GREEN : RED);

        setStatus(stOverlay, Settings.canDrawOverlays(this));

        boolean notif = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        setStatus(stNotif, notif);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        setStatus(stBattery, pm.isIgnoringBatteryOptimizations(getPackageName()));
    }

    private void setStatus(TextView tv, boolean ok) {
        tv.setText(ok ? "✔ দেওয়া আছে" : "✖ দেওয়া হয়নি");
        tv.setTextColor(ok ? GREEN : RED);
    }
}
