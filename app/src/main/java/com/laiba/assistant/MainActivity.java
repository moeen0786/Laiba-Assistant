package com.laiba.assistant;

import android.app.Activity;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;





import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.animation.LinearInterpolator;

import android.os.Bundle;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

public class MainActivity extends Activity {
    private final int bg = Color.rgb(4, 7, 20);
    private final int panel = Color.rgb(19, 25, 49);
    private final int blue = Color.rgb(24, 113, 255);
    private final int cyan = Color.rgb(0, 205, 255);
    private final int purple = Color.rgb(151, 65, 255);
    private FrameLayout root;
    private LinearLayout page;
    private int setupPage = 0;
    private TextView callStatusText;

    private static final int REQUEST_MIC_PERMISSION = 741;
    private GeminiLiveWebSocketClient geminiClient;
    private GeminiAudioEngine audioEngine;
    private boolean callRunning = false;
    private boolean micMuted = false;
    private TextView callGoButton;
    private TextView callMuteButton;
    private android.window.OnBackInvokedCallback backCallback;



    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> handleBackNavigation();
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backCallback
            );
        }

        showSplash();
    }


    @Override protected void onDestroy() {

        stopGeminiCall();
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher()
                .unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        super.onDestroy();
    }


    private boolean hasInternetConnection() {
        return InternetConnectionManager.hasValidatedInternet(this);
    }


    private GradientDrawable shape(int color, int radius, int stroke, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(radius);
        if (stroke > 0) d.setStroke(stroke, strokeColor);
        return d;
    }
    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this); t.setText(s); t.setTextSize(size);
        t.setTextColor(color); t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL); return l;
    }
    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL); return l;
    }
    private void base() {
        root = new FrameLayout(this); root.setBackgroundColor(bg);
        page = column(); page.setPadding(22, 18, 22, 18);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        // Keep screens clear of the Android status and navigation bars.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int topInset;
            int bottomInset;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                int bars = android.view.WindowInsets.Type.statusBars()
                    | android.view.WindowInsets.Type.navigationBars()
                    | android.view.WindowInsets.Type.displayCutout();
                android.graphics.Insets safe = insets.getInsets(bars);
                topInset = safe.top;
                bottomInset = safe.bottom;
            } else {
                topInset = insets.getSystemWindowInsetTop();
                bottomInset = insets.getSystemWindowInsetBottom();
            }
            page.setPadding(
                dp(22), topInset + dp(18),
                dp(22), bottomInset + dp(18)
            );
            return insets;
        });
        root.requestApplyInsets();
    }
    private void gap(LinearLayout l, int h) {
        View v = new View(this); l.addView(v, new LinearLayout.LayoutParams(1, h));
    }
    private TextView pill(String label, int color) {
        TextView t = text(label, 15, Color.WHITE, true);
        t.setPadding(18, 15, 18, 15); t.setBackground(shape(color, 48, 0, color));
        return t;
    }
    private TextView orb(int size) {
        TextView o = text("✦", size, Color.WHITE, true);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{cyan, blue, purple});
        g.setShape(GradientDrawable.OVAL); g.setStroke(3, Color.rgb(105,190,255));
        o.setBackground(g); o.setElevation(18); return o;
    }

    private TextView createBackButton() {
        TextView back = text("‹", 34, Color.WHITE, true);
        back.setGravity(Gravity.CENTER);
        back.setIncludeFontPadding(false);
        back.setContentDescription("Back");

        GradientDrawable gradient = new GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            new int[]{cyan, blue, purple}
        );
        gradient.setShape(GradientDrawable.OVAL);
        gradient.setStroke(dp(1.5f), 0xffc5f4ff);

        back.setBackground(gradient);
        back.setElevation(dp(8));
        return back;
    }

    private void showSplash() {
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );

        root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        page = column();
        page.setPadding(dp(20), dp(12), dp(20), dp(12));
        page.setGravity(Gravity.CENTER_HORIZONTAL);

        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        root.addView(new SplashHeartsView(),
            new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        View topSpace = new View(this);
        page.addView(topSpace,
            new LinearLayout.LayoutParams(1, 0, 0.45f));

        SplashOrbView orb = new SplashOrbView();
        page.addView(orb,
            new LinearLayout.LayoutParams(dp(250), dp(250)));

        gap(page, 10);
        page.addView(text("Laiba", 48, Color.WHITE, true));
        page.addView(text("Your AI Assistant", 19,
            0xffc9d3f5, false));

        gap(page, 12);

        SplashWaveView wave = new SplashWaveView();
        page.addView(wave,
            new LinearLayout.LayoutParams(-1, dp(48)));

        gap(page, 18);

        LinearLayout card = column();
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(shape(panel, dp(25), dp(1), 0xff315bce));

        TextView loading = text("Preparing your AI experience",
            16, Color.WHITE, true);
        card.addView(loading);

        gap(card, 12);

        LinearLayout progressRow = row();

        ProgressBar progress = new ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgress(0);
        progress.setProgressTintList(
            android.content.res.ColorStateList.valueOf(cyan));
        progress.setProgressBackgroundTintList(
            android.content.res.ColorStateList.valueOf(0xff172653));

        progressRow.addView(progress,
            new LinearLayout.LayoutParams(0, dp(7), 1));

        TextView percent = text("0%", 16, Color.WHITE, true);
        LinearLayout.LayoutParams percentParams =
            new LinearLayout.LayoutParams(dp(48), dp(30));
        percentParams.leftMargin = dp(10);
        progressRow.addView(percent, percentParams);

        card.addView(progressRow);
        page.addView(card,
            new LinearLayout.LayoutParams(-1, -2));

        gap(page, 20);

        page.addView(text("Powered by Gemini",
            15, 0xffdbe5ff, true));

        View bottomSpace = new View(this);
        page.addView(bottomSpace,
            new LinearLayout.LayoutParams(1, 0, 0.45f));

        ValueAnimator loadingAnimator =
            ValueAnimator.ofInt(0, 100);

        loadingAnimator.setDuration(4200);
        loadingAnimator.setInterpolator(new LinearInterpolator());

        loadingAnimator.addUpdateListener(animation -> {
            int value = (int) animation.getAnimatedValue();
            progress.setProgress(value);
            percent.setText(value + "%");
        });

        loadingAnimator.addListener(
            new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(
                    android.animation.Animator animation) {
                    startStoredKeyCheck();
                }
            });

        root.post(loadingAnimator::start);
    }


    // Animated falling hearts: UI-only splash decoration.
    private class SplashHeartsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();
        private final int[] colors = {
            0xffff5b91, 0xffff83b0, 0xffe85cff, 0xffff4778
        };

        SplashHeartsView() {
            super(MainActivity.this);
            setClickable(false);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float elapsed = (System.currentTimeMillis() - start) / 1000f;
            float width = getWidth();
            float height = getHeight();

            paint.setTypeface(Typeface.DEFAULT);
            paint.setTextAlign(Paint.Align.CENTER);

            for (int i = 0; i < 16; i++) {
                float speed = dp(35 + (i % 5) * 12);
                float phase = (i * height / 16f);
                float y = (elapsed * speed + phase)
                    % (height + dp(40)) - dp(20);

                float x = width * ((i * 73 % 100) / 100f);
                x += (float)Math.sin(elapsed * 1.2f + i) * dp(9);

                paint.setColor(colors[i % colors.length]);
                paint.setAlpha(175);
                paint.setTextSize(dp(12 + (i % 4) * 2));
                canvas.drawText("♥", x, y, paint);
            }

            postInvalidateDelayed(32);
        }
    }

    private class SplashOrbView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();
        private final float radiusDp;

        SplashOrbView() {
            this(72f);
        }

        SplashOrbView(float radiusDp) {
            super(MainActivity.this);
            this.radiusDp = radiusDp;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = dp(radiusDp);
            float t = (System.currentTimeMillis() - start) / 1000f;

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.5f));

            for (int i = 0; i < 3; i++) {
                paint.setColor(i == 1 ? 0xff00cdff : 0xff674dff);
                canvas.save();
                canvas.rotate(t * (i % 2 == 0 ? 25 : -35) + i * 55,
                    cx, cy);
                canvas.drawOval(new RectF(
                    cx - r * (1.45f + i * .12f),
                    cy - r * (.42f + i * .08f),
                    cx + r * (1.45f + i * .12f),
                    cy + r * (.42f + i * .08f)
                ), paint);
                canvas.restore();
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new RadialGradient(
                cx - r * .25f, cy - r * .3f,
                r * 1.5f,
                new int[]{0xffb8ffff, 0xff00cfff,
                    0xff315bff, 0xff873bff},
                null, Shader.TileMode.CLAMP));

            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);

            paint.setColor(Color.WHITE);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            paint.setTextSize(dp(75));
            canvas.drawText("✦", cx, cy + dp(25), paint);

            paint.setColor(0xff00dfff);
            for (int i = 0; i < 12; i++) {
                float a = t + i * .523f;
                float x = cx + (float)Math.cos(a) * r * 1.65f;
                float y = cy + (float)Math.sin(a) * r * .9f;
                canvas.drawCircle(x, y, dp(2), paint);
            }

            postInvalidateDelayed(16);
        }
    }

    private class SplashWaveView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();

        SplashWaveView() {
            super(MainActivity.this);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float t = (System.currentTimeMillis() - start) / 180f;
            float center = getWidth() / 2f;
            float base = getHeight() / 2f;

            for (int i = 0; i < 25; i++) {
                float x = center + (i - 12) * dp(5);
                float h = dp(7) + dp(25) *
                    Math.abs((float)Math.sin(t + i * .55f));

                paint.setColor(i < 12 ?
                    0xff00dfff : 0xffa15bff);

                canvas.drawRoundRect(
                    x, base - h / 2,
                    x + dp(2.5f), base + h / 2,
                    dp(3), dp(3), paint);
            }

            postInvalidateDelayed(35);
        }
    }


    private void showVerification() {
        setupPage = 0;
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

        root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        page = column();
        page.setPadding(dp(22), dp(10), dp(22), dp(10));
        page.setGravity(Gravity.CENTER_HORIZONTAL);

        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        View topSpace = new View(this);
        page.addView(topSpace,
            new LinearLayout.LayoutParams(1, 0, 0.3f));

        SplashOrbView orb = new SplashOrbView();
        page.addView(orb,
            new LinearLayout.LayoutParams(dp(180), dp(180)));

        gap(page, 8);
        page.addView(text("Laiba", 38, Color.WHITE, true));
        page.addView(text("Gemini API", 19, 0xffb8d5ff, true));
        page.addView(text("Verification Required", 15, 0xffaab8df, false));

        gap(page, 12);

        SplashWaveView wave = new SplashWaveView();
        page.addView(wave,
            new LinearLayout.LayoutParams(-1, dp(38)));

        gap(page, 12);

        LinearLayout card = column();
        card.setPadding(dp(17), dp(14), dp(17), dp(14));
        card.setBackground(shape(panel, dp(25), dp(1), 0xff315bce));

        card.addView(text("Welcome to Laiba", 21, Color.WHITE, true));
        gap(card, 6);
        card.addView(text(
            "Continue with your API key to set up Laiba",
            14, 0xffb8c7e9, false));

        gap(card, 12);

        for (String s : new String[]{
            "✦   Secure & Private",
            "✦   Your Personal AI Assistant",
            "✦   Powered by Gemini"
        }) {
            TextView item = text(s, 14, 0xffdce7ff, true);
            item.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(item,
                new LinearLayout.LayoutParams(-1, dp(30)));
        }

        gap(card, 14);

        TextView api = text(
            "Use API Key", 15, 0xffe5f2ff, true);
        api.setPadding(dp(12), dp(14), dp(12), dp(14));
        api.setBackground(shape(bg, dp(18), 1, cyan));
        card.addView(api,
            new LinearLayout.LayoutParams(-1, -2));

        page.addView(card,
            new LinearLayout.LayoutParams(-1, -2));

        gap(page, 12);
        page.addView(text(
            "Your AI experience starts here",
            13, 0xff9cadd5, false));

        View bottomSpace = new View(this);
        page.addView(bottomSpace,
            new LinearLayout.LayoutParams(1, 0, 0.3f));

        api.setOnClickListener(v -> showApiKeyPage());

    }

    private void authHeader(String title) {
        LinearLayout header = row();
        TextView back = createBackButton();
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        back.setOnClickListener(v -> showVerification());

        LinearLayout labels = column();
        labels.setGravity(Gravity.CENTER_VERTICAL);
        labels.addView(text("LAIBA", 17, Color.WHITE, true));
        labels.addView(text(title, 11, cyan, true));
        header.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(orb(19), new LinearLayout.LayoutParams(dp(42), dp(42)));
        page.addView(header);
    }


    private static final String SAFE_KEY_ALIAS = "LaibaGeminiSafeKey";

    private SecretKey getSafeEncryptionKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);

        if (ks.containsAlias(SAFE_KEY_ALIAS)) {
            return (SecretKey) ks.getKey(SAFE_KEY_ALIAS, null);
        }

        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");

        generator.init(new KeyGenParameterSpec.Builder(
            SAFE_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT |
            KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(
                KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build());

        return generator.generateKey();
    }


    private void saveApiKeySecurely(String apiKey) throws Exception {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("Invalid API key");
        }

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getSafeEncryptionKey());

        byte[] encrypted = cipher.doFinal(
            apiKey.trim().getBytes(
                java.nio.charset.StandardCharsets.UTF_8));

        File safeFolder = new File(getFilesDir(), "safe");
        if (!safeFolder.exists() && !safeFolder.mkdirs()) {
            throw new Exception("Secure storage unavailable");
        }

        File keyFile = new File(safeFolder, "gemini.key");
        android.util.AtomicFile atomicFile =
            new android.util.AtomicFile(keyFile);

        FileOutputStream out = null;
        try {
            out = atomicFile.startWrite();
            out.write(Base64.encode(cipher.getIV(), Base64.NO_WRAP));
            out.write('\n');
            out.write(Base64.encode(encrypted, Base64.NO_WRAP));
            atomicFile.finishWrite(out);
            out = null;
        } catch (Exception error) {
            if (out != null) atomicFile.failWrite(out);
            throw error;
        }
    }

    private String loadApiKeySecurely() throws Exception {
        File keyFile = new File(
            new File(getFilesDir(), "safe"), "gemini.key");

        if (!keyFile.isFile()) return null;

        android.util.AtomicFile atomicFile =
            new android.util.AtomicFile(keyFile);

        try (java.io.BufferedReader reader =
                new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                        atomicFile.openRead(),
                        java.nio.charset.StandardCharsets.UTF_8))) {

            String ivLine = reader.readLine();
            String encryptedLine = reader.readLine();

            if (ivLine == null || encryptedLine == null ||
                    reader.readLine() != null) {
                throw new Exception("Secure key file is corrupted");
            }

            byte[] iv = Base64.decode(ivLine, Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(
                encryptedLine, Base64.NO_WRAP);

            if (iv.length != 12 || encrypted.length < 16) {
                throw new Exception("Invalid encrypted key data");
            }

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getSafeEncryptionKey(),
                new GCMParameterSpec(128, iv));

            String key = new String(
                cipher.doFinal(encrypted),
                java.nio.charset.StandardCharsets.UTF_8);

            if (key.trim().isEmpty()) {
                throw new Exception("Stored API key is empty");
            }

            return key;
        }
    }

    private void startStoredKeyCheck() {
        new Thread(() -> {
            try {
                String key = loadApiKeySecurely();

                if (key == null || key.trim().isEmpty()
                        || !hasInternetConnection()
                        || !verifyGoogleApiKey(key)) {
                    runOnUiThread(this::showVerification);
                    return;
                }

                runOnUiThread(this::showCallScreen);

            } catch (Exception error) {
                runOnUiThread(this::showVerification);
            }
        }, "Laiba-Gemini-Verification").start();
    }

    private boolean verifyGoogleApiKey(String apiKey) throws Exception {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(
                "https://generativelanguage.googleapis.com/v1beta/models");

            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setRequestProperty("x-goog-api-key", apiKey);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(false);

            return connection.getResponseCode() == 200;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void showApiKeyPage() {
        setupPage = 2;
        base();
        authHeader("GEMINI API SETUP");

        gap(page, dp(30));
        page.addView(orb(35),
            new LinearLayout.LayoutParams(dp(76), dp(76)));
        gap(page, dp(18));

        page.addView(text("Connect Gemini API",
            23, Color.WHITE, true));
        gap(page, dp(7));

        page.addView(text("Enter your Google Gemini API key.",
            13, 0xffaab8df, false));

        gap(page, dp(22));

        LinearLayout card = column();
        card.setPadding(dp(16), dp(20), dp(16), dp(20));
        card.setBackground(shape(panel, dp(22), dp(1), 0xff315bce));

        TextView label = text("Gemini API Key",
            14, Color.WHITE, true);
        label.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        card.addView(label);
        gap(card, dp(10));

        EditText keyInput = new EditText(this);
        keyInput.setSingleLine(true);
        keyInput.setTextSize(14);
        keyInput.setTextColor(Color.WHITE);
        keyInput.setHintTextColor(0xff8296c2);
        keyInput.setHint("Enter API key");
        keyInput.setInputType(
            android.text.InputType.TYPE_CLASS_TEXT |
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setPadding(dp(14), dp(13), dp(14), dp(13));
        keyInput.setBackground(shape(bg, dp(14), dp(1), 0xff42659d));
        card.addView(keyInput,
            new LinearLayout.LayoutParams(-1, -2));

        gap(card, dp(15));

        TextView continueButton = pill("Verify & Continue", blue);
        card.addView(continueButton,
            new LinearLayout.LayoutParams(-1, -2));

        TextView status = text("", 12, 0xffaab8df, false);
        card.addView(status);
        page.addView(card,
            new LinearLayout.LayoutParams(-1, -2));

        gap(page, dp(12));
        page.addView(text("Encrypted Android private storage",
            11, 0xff8296c2, false));

        continueButton.setOnClickListener(v -> {
            String key = keyInput.getText().toString().trim();

            if (key.isEmpty() || key.length() < 20) {
                status.setText("Please enter a valid API key.");
                return;
            }

            if (!hasInternetConnection()) {
                status.setText(
                    "No internet connection. Connect and try again."
                );
                return;
            }

            continueButton.setEnabled(false);
            status.setText("Verifying with Google...");

            new Thread(() -> {
                try {
                    if (!verifyGoogleApiKey(key)) {
                        runOnUiThread(() -> {
                            continueButton.setEnabled(true);
                            status.setText(
                                "Google rejected this API key.");
                        });
                        return;
                    }

                    saveApiKeySecurely(key);

                    runOnUiThread(() -> {
                        keyInput.setText("");
                        showCallScreen();
                    });

                } catch (Exception e) {
                    runOnUiThread(() -> {
                        continueButton.setEnabled(true);
                        status.setText(
                            "Verification or secure storage failed.");
                    });
                }
            }).start();
        });
    }


    private void startGeminiCall() {
        if (callRunning) return;

        if (android.os.Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                new String[]{android.Manifest.permission.RECORD_AUDIO},
                REQUEST_MIC_PERMISSION
            );
            if (callStatusText != null) {
                callStatusText.setText("Microphone permission required");
            }
            return;
        }

        final String apiKey;
        try {
            apiKey = loadApiKeySecurely();
        } catch (Exception e) {
            if (callStatusText != null) callStatusText.setText("API key unavailable");
            return;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            if (callStatusText != null) callStatusText.setText("Gemini API key missing");
            showApiKeyPage();
            return;
        }

        callRunning = true;
        micMuted = false;
        if (callStatusText != null) callStatusText.setText("Connecting to Gemini...");
        if (callGoButton != null) {
            callGoButton.setText("×");
            callGoButton.setTextSize(38);
            callGoButton.setBackground(shape(0xffe53945, dp(36), 0, 0));
            callGoButton.setContentDescription("End call");
        }
        if (callMuteButton != null) {
            callMuteButton.setText("🎙");
            callMuteButton.setBackground(shape(
                0xff26334f, dp(34), dp(1), 0xff52658e));
        }

        audioEngine = new GeminiAudioEngine(this,
            new GeminiAudioEngine.Listener() {
                @Override public void onPcmCaptured(short[] samples) {
                    GeminiLiveWebSocketClient client = geminiClient;
                    if (callRunning && !micMuted && client != null) {
                        client.sendAudioChunk(samples);
                    }
                }

                @Override public void onSpeechFinished() {
                    GeminiLiveWebSocketClient client = geminiClient;
                    if (callRunning && client != null && client.isSetupComplete()) {
                        client.sendTurnComplete();
                        runOnUiThread(() -> {
                            if (callRunning && callStatusText != null) {
                                callStatusText.setText("Laiba is thinking...");
                            }
                        });
                    }
                }

                @Override public void onUserSpeechStarted() {
                    runOnUiThread(() -> {
                        if (callRunning && callStatusText != null) {
                            callStatusText.setText("Listening to you...");
                        }
                    });
                }

                @Override public void onBargeInDetected() {
                    GeminiLiveWebSocketClient client = geminiClient;
                    if (client != null && client.isSetupComplete()) {
                        client.sendInterrupt();
                    }
                    runOnUiThread(() -> {
                        if (callRunning && callStatusText != null) {
                            callStatusText.setText("Listening...");
                        }
                    });
                }

                @Override public void onPlaybackFinished() {
                    runOnUiThread(() -> {
                        if (callRunning && callStatusText != null) {
                            callStatusText.setText("Listening...");
                        }
                    });
                }

                @Override public void onAudioLevel(float level) { }
                @Override public void onSpectrumData(float[] bands, float rms) { }


                @Override public void onError(String message) {
                    runOnUiThread(() -> {
                        if (callRunning && callStatusText != null) {
                            callStatusText.setText("Audio error: " + message);
                        }
                    });
                }
            });

        geminiClient = new GeminiLiveWebSocketClient();
        geminiClient.setListener(new GeminiLiveWebSocketClient.Listener() {
            @Override public void onConnected() {
                runOnUiThread(() -> {
                    if (callRunning && callStatusText != null) {
                        callStatusText.setText("Connected — setting up...");
                    }
                });
            }

            @Override public void onSetupComplete() {
                runOnUiThread(() -> {
                    if (!callRunning) return;
                    if (audioEngine != null && !audioEngine.start()) {
                        if (callStatusText != null) {
                            callStatusText.setText("Microphone could not start");
                        }
                        stopGeminiCall();
                        return;
                    }
                    if (callStatusText != null) callStatusText.setText("Listening...");
                });
            }

            @Override public void onDisconnected(String reason) {
                runOnUiThread(() -> {
                    if (!callRunning) return;
                    if (callStatusText != null) {
                        callStatusText.setText("Disconnected");
                    }
                    stopGeminiCall();
                });
            }

            @Override public void onError(String message) {
                runOnUiThread(() -> {
                    if (callRunning && callStatusText != null) {
                        callStatusText.setText("Gemini error: " + message);
                    }
                    stopGeminiCall();
                });
            }

            @Override public void onAudioResponse(short[] pcm) {
                GeminiAudioEngine engine = audioEngine;
                if (callRunning && engine != null) {
                    engine.enqueuePcm(pcm);
                    runOnUiThread(() -> {
                        if (callRunning && callStatusText != null) {
                            callStatusText.setText("Laiba is speaking...");
                        }
                    });
                }
            }

            @Override public void onInputTranscript(String text) {
                runOnUiThread(() -> {
                    if (callRunning && callStatusText != null) {
                        callStatusText.setText("You: " + text);
                    }
                });
            }

            @Override public void onOutputTranscript(String text) {
                runOnUiThread(() -> {
                    if (callRunning && callStatusText != null) {
                        callStatusText.setText("Laiba: " + text);
                    }
                });
            }

            @Override public void onTurnComplete() {
                GeminiAudioEngine engine = audioEngine;
                if (engine != null) engine.markStreamEnd();
            }

            @Override public void onInterrupted() {
                GeminiAudioEngine engine = audioEngine;
                if (engine != null) engine.interruptPlayback();
                runOnUiThread(() -> {
                    if (callRunning && callStatusText != null) {
                        callStatusText.setText("Listening...");
                    }
                });
            }
        });

        geminiClient.connect(apiKey);
    }

    private void stopGeminiCall() {
        callRunning = false;
        micMuted = false;

        GeminiAudioEngine engine = audioEngine;
        audioEngine = null;
        if (engine != null) engine.stop();

        GeminiLiveWebSocketClient client = geminiClient;
        geminiClient = null;
        if (client != null) client.close();

        if (callGoButton != null) {
            callGoButton.setText("GO");
            callGoButton.setTextSize(20);
            callGoButton.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            callGoButton.setBackground(shape(0xff159447, dp(36), 0, 0));
            callGoButton.setContentDescription("Start call");
        }
        if (callMuteButton != null) {
            callMuteButton.setText("🎙");
            callMuteButton.setBackground(shape(
                0xff26334f, dp(34), dp(1), 0xff52658e));
        }
        if (callStatusText != null && setupPage == 3) {
            callStatusText.setText("Call Mode");
        }
    }

    @Override public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC_PERMISSION) {
            if (grantResults.length > 0 &&
                    grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                startGeminiCall();
            } else if (callStatusText != null) {
                callStatusText.setText("Microphone permission denied");
            }
        }
    }

    private void showCallScreen() {
        setupPage = 3;
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );

        root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        page = column();
        page.setPadding(dp(22), dp(20), dp(22), dp(24));
        page.setGravity(Gravity.CENTER);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        TextView exitArrow = createBackButton();
        exitArrow.setText("←");
        exitArrow.setTextSize(21);
        exitArrow.setContentDescription("Exit Laiba");

        FrameLayout.LayoutParams arrowParams =
            new FrameLayout.LayoutParams(dp(42), dp(42),
                Gravity.TOP | Gravity.START);
        arrowParams.leftMargin = dp(14);
        arrowParams.topMargin = dp(14);
        root.addView(exitArrow, arrowParams);

        exitArrow.setOnClickListener(v -> exitApplication());

        View topSpace = new View(this);
        page.addView(topSpace, new LinearLayout.LayoutParams(1, 0, 1));

        page.addView(text("Laiba", 25, Color.WHITE, true));
        gap(page, dp(8));
        callStatusText = text("Call Mode", 14, 0xffaab8df, false);
        page.addView(callStatusText);
        gap(page, dp(20));

        CallOrbView callOrb = new CallOrbView();
        page.addView(callOrb,
            new LinearLayout.LayoutParams(dp(270), dp(270)));

        View middleSpace = new View(this);
        page.addView(middleSpace, new LinearLayout.LayoutParams(1, 0, 1));

        LinearLayout controls = row();
        controls.setGravity(Gravity.CENTER);

        TextView mute = text("🎙", 25, Color.WHITE, true);
        mute.setGravity(Gravity.CENTER);
        mute.setBackground(shape(0xff26334f, dp(34), dp(1), 0xff52658e));
        mute.setContentDescription("Mute microphone");
        controls.addView(mute,
            new LinearLayout.LayoutParams(dp(68), dp(68)));

        View controlGap = new View(this);
        controls.addView(controlGap,
            new LinearLayout.LayoutParams(dp(38), 1));

        TextView close = text("GO", 20, Color.WHITE, true);
        close.setGravity(Gravity.CENTER);
        close.setBackground(shape(0xff159447, dp(36), 0, 0));
        close.setContentDescription("Start call");
        controls.addView(close,
            new LinearLayout.LayoutParams(dp(68), dp(68)));

        callGoButton = close;
        callMuteButton = mute;

        page.addView(controls);
        gap(page, dp(18));

        View bottomSpace = new View(this);
        page.addView(bottomSpace, new LinearLayout.LayoutParams(1, 0, 0.25f));

        mute.setOnClickListener(v -> {
            if (!callRunning) return;
            micMuted = !micMuted;
            if (audioEngine != null) audioEngine.setMuted(micMuted);
            mute.setText(micMuted ? "🔇" : "🎙");
            mute.setBackground(shape(
                micMuted ? 0xff48516a : 0xff26334f,
                dp(34), dp(1),
                micMuted ? 0xffaab8df : 0xff52658e));
            if (callStatusText != null) {
                callStatusText.setText(micMuted ? "Microphone muted" : "Listening...");
            }
        });

        close.setOnClickListener(v -> {
            if (callRunning) {
                stopGeminiCall();
            } else {
                startGeminiCall();
            }
        });

    }










    private class CallOrbView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();

        CallOrbView() {
            super(MainActivity.this);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float time = (System.currentTimeMillis() - start) / 1000f;
            float pulse = 1f + .075f *
                (float)(.5 + .5 * Math.sin(time * 2.8f));
            float radius = dp(72) * pulse;

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.5f));
            paint.setColor(0x6656c8ff);
            canvas.drawCircle(cx, cy, radius * 1.48f, paint);

            paint.setColor(0x887f7bff);
            canvas.save();
            canvas.rotate(time * 32f, cx, cy);
            canvas.drawOval(new RectF(
                cx - radius * 1.65f, cy - radius * .62f,
                cx + radius * 1.65f, cy + radius * .62f), paint);
            canvas.restore();

            paint.setStyle(Paint.Style.FILL);
            paint.setShadowLayer(dp(24), 0, 0, 0xff168bff);
            paint.setShader(new RadialGradient(
                cx - radius * .28f, cy - radius * .34f, radius * 1.55f,
                new int[]{0xffffffff, 0xffb8efff, 0xff32aaff,
                    0xff2863ed, 0xff5638b8},
                null, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setShader(null);
            paint.clearShadowLayer();

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(0xffd8f6ff);
            canvas.drawCircle(cx, cy, radius * 1.04f, paint);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x99ffffff);
            for (int i = 0; i < 8; i++) {
                float a = time * .7f + i * (float)Math.PI / 4f;
                float x = cx + (float)Math.cos(a) * radius * 1.72f;
                float y = cy + (float)Math.sin(a) * radius * 1.72f;
                canvas.drawCircle(x, y, dp(2.2f), paint);
            }

            postInvalidateDelayed(32);
        }
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }































    private void exitApplication() {
        stopGeminiCall();
        finishAndRemoveTask();
    }

    private void handleBackNavigation() {
        if (setupPage == 3) {
            exitApplication();
        } else if (setupPage == 2) {
            showVerification();
        } else if (setupPage == 0) {
            // Verification cannot be bypassed.
        } else {
            exitApplication();
        }
    }

    @Override public void onBackPressed() {
        handleBackNavigation();
    }
}
