package iq.aqeel.sillybunnygecko;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.app.AlertDialog;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ListView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebNotification;
import org.mozilla.geckoview.WebNotificationDelegate;
import org.mozilla.geckoview.WebPushDelegate;
import org.mozilla.geckoview.WebPushSubscription;
import org.mozilla.geckoview.WebRequestError;
import org.mozilla.geckoview.WebResponse;

import java.io.InputStream;
import java.io.OutputStream;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {
    static final String HOME_URL = "http://127.0.0.1:4444/";
    private static final int REQ_NOTIFICATIONS = 41;
    private static final int REQ_MEDIA = 42;

    private static GeckoRuntime sharedRuntime;
    private GeckoRuntime runtime;
    private GeckoView geckoView;
    private GeckoSession session;
    private final Deque<GeckoSession> popupStack = new ArrayDeque<>();
    private NeconyanPrompt prompt;
    private FrameLayout root;
    private LinearLayout errorView;
    private LinearLayout zoomBar;
    private TextView zoomLabel;
    private Button desktopButton;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable fadeZoomBar;

    private float zoomFactor = 1.0f;
    private boolean desktopMode = false;
    private final List<WebExtension.Port> zoomPorts = new ArrayList<>();

    private boolean canGoBack = false;
    private int imeBottomPx = 0;
    private GeckoSession.PermissionDelegate.Callback pendingAndroidCallback;
    private GeckoResult<Integer> pendingContentResult;
    private boolean pendingNotificationPermission = false;
    // "إطفاء التطبيق" from the notification closes this UI
    // process only. PollService runs in its own :poll process,
    // so notifications keep arriving while the app is off.
    private final BroadcastReceiver closeAppReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            finishAndRemoveTask();
            handler.postDelayed(() ->
                    android.os.Process.killProcess(android.os.Process.myPid()), 250);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Notify.ensureChannels(this);
        IntentFilter closeFilter = new IntentFilter(PollService.ACTION_CLOSE_APP);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(closeAppReceiver, closeFilter, RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(closeAppReceiver, closeFilter);
        }

        SharedPreferences prefs = getSharedPreferences(PollService.PREFS, MODE_PRIVATE);
        zoomFactor = prefs.getFloat("zoom_factor", 1.0f);
        desktopMode = prefs.getBoolean("desktop_mode", false);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#161716"));
        geckoView = new GeckoView(this);
        // GeckoView's own view/surface backgrounds are WHITE (source-verified);
        // any region exposed during a resize would flash white over the dark
        // page — the white strip seen when the keyboard rose. Paint it dark.
        geckoView.setBackgroundColor(0xFF191A19);
        root.addView(geckoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Keyboard (Lotus Hub v0.5.8 mechanism, proven on Aqil's
        // phone): with decorFitsSystemWindows=false, adjustResize
        // alone no longer resizes anything, so the composer stayed
        // behind the keyboard. Shrink the GeckoView by the IME
        // height via bottom margin — Gecko resizes its viewport
        // and every focused field rises above the keyboard.
        // Insets are forwarded UNCONSUMED: GeckoView's own
        // decor-root listener runs after this dispatch and must
        // see the real IME height. Only final inset values are
        // applied (no per-frame animation callback), so bounds
        // change once per keyboard state, not continuously —
        // continuous bounds updates are what shook the screen
        // (Fenix bug 1991459).
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                int imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
                boolean wasOpen = imeBottomPx > 0;
                imeBottomPx = imeBottom;
                if ((imeBottom > 0) != wasOpen) {
                    hideSystemBars();
                }
                ViewGroup.MarginLayoutParams params =
                        (ViewGroup.MarginLayoutParams) geckoView.getLayoutParams();
                if (params.bottomMargin != imeBottom) {
                    params.bottomMargin = imeBottom;
                    geckoView.setLayoutParams(params);
                }
                return insets;
            });
        }
        buildErrorView();
        buildZoomBar();
        setContentView(root);
        setupImmersiveAndKeyboard();

        GeckoRuntimeSettings settings = new GeckoRuntimeSettings.Builder()
                // Lotus Hub smoothness levers, proven on Aqil's
                // phone: input auto-zoom and automatic font
                // adjustment off, so focusing a field never
                // rescales the page under the keyboard/list.
                .inputAutoZoomEnabled(false)
                .automaticFontSizeAdjustment(false)
                .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
                .javaScriptEnabled(true)
                .webFontsEnabled(true)
                .configFilePath(writeGeckoConfig())
                .build();
        // One runtime per process, reused across activity
        // recreations: creating a second runtime/session pair
        // after Back-exit left the old page alive in the
        // background (its timers, store sync and generation
        // lock competing with the new page — send stayed
        // disabled, images stalled). Sessions are closed in
        // onDestroy; the runtime itself is process-wide.
        if (sharedRuntime == null) {
            sharedRuntime = GeckoRuntime.create(this, settings);
        }
        runtime = sharedRuntime;
        runtime.setWebNotificationDelegate(new WebNotificationDelegate() {
            @Override
            public void onShowNotification(WebNotification notification) {
                Notify.show(MainActivity.this,
                        (notification.tag + notification.title).hashCode(),
                        notification.title, notification.text);
            }

            @Override
            public void onCloseNotification(WebNotification notification) {
                // Android notifications are auto-cancelled on tap.
            }
        });
        runtime.getWebPushController().setDelegate(new PushDelegate());

        session = createSession();
        // GeckoView cover/clear colors default to WHITE; any area
        // the page has not painted (keyboard resize, load, cutout)
        // flashed as a white strip. Black only, ever.
        geckoView.coverUntilFirstPaint(Color.BLACK);
        geckoView.setSession(session);
        session.getCompositorController().setClearColor(Color.BLACK);
        trimCacheIfNeeded();
        // Load after the zoom extension is in, so its content
        // script catches the first page; fall back after 3s.
        final boolean[] loaded = {false};
        Runnable load = () -> {
            if (!loaded[0]) {
                loaded[0] = true;
                session.loadUri(HOME_URL);
            }
        };
        handler.postDelayed(load, 3000);
        installZoomExtension(load);

        // Clear the legacy v0.2.3 app-off flag: turning the app
        // off no longer stops notifications at all.
        prefs.edit().remove(PollService.KEY_APP_OFF).apply();
        if (PollService.isEnabled(this)) {
            PollService.start(this);
            requestBatteryExemptionOnce(prefs);
        }
    }

    private GeckoSession createSession() {
        GeckoSessionSettings.Builder builder = new GeckoSessionSettings.Builder()
                .usePrivateMode(false)
                .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
                .userAgentMode(desktopMode
                        ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                        : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
        GeckoSession s = new GeckoSession(builder.build());
        prompt = new NeconyanPrompt(this);
        s.setPromptDelegate(prompt);
        s.setPermissionDelegate(new PermissionDelegateImpl());
        s.setNavigationDelegate(new NavigationDelegateImpl());
        s.setContentDelegate(new ContentDelegateImpl());
        s.open(runtime);
        registerZoomDelegate(s);
        return s;
    }

    // ---- Immersive fullscreen + keyboard -------------------------------

    private void setupImmersiveAndKeyboard() {
        Window window = getWindow();
        window.setDecorFitsSystemWindows(false);
        // Edge-to-edge into the display cutout: without this the
        // window is letterboxed below the punch-hole camera and a
        // black band stays at the top even in immersive mode.
        WindowManager.LayoutParams attrs = window.getAttributes();
        if (Build.VERSION.SDK_INT >= 30) {
            attrs.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            attrs.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        window.setAttributes(attrs);
        hideSystemBars();

        // Keyboard: do NOT pad the content by the IME inset.
        // adjustResize already resizes the window, GeckoView
        // shrinks the visual viewport itself, and Neconyan ships
        // interactive-widget=resizes-visual with its own composer
        // handling. Padding on top of that shrank the layout a
        // second time, frame by frame, and the whole screen shook
        // (Fenix hit the same APZ jiggle updating GeckoView bounds
        // continuously during the IME animation, bug 1991459; the
        // fix was single-shot bounds, not continuous padding).
        root.setPadding(0, 0, 0, 0);
    }

    private void hideSystemBars() {
        Window window = getWindow();
        // Bars are BLACK, never transparent: hidden immersive they
        // take no space; resurrected by keyboard/swipe they show
        // black with light icons, never a white strip.
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
        if (Build.VERSION.SDK_INT >= 29) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                if (imeBottomPx > 0) {
                    // Keyboard open: the status bar STAYS visible
                    // (black). The white strip is painted by the
                    // IME window itself — while open it spans the
                    // full screen above the app, and with the
                    // status bar hidden immersive, the keyboard's
                    // own light status-bar background shows across
                    // the top. The real status bar is the one
                    // layer above the IME window, so showing it
                    // black covers the strip. Navigation stays
                    // hidden; the insets listener hides the status
                    // bar again when the keyboard closes.
                    controller.show(WindowInsets.Type.statusBars());
                    controller.hide(WindowInsets.Type.navigationBars());
                } else {
                    controller.hide(WindowInsets.Type.statusBars()
                            | WindowInsets.Type.navigationBars());
                }
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    // ---- Smart cache -----------------------------------------------------
    // Disk cache ON with a hard 128MB cap (Gecko's smart sizing
    // otherwise grows toward gigabytes), memory cache for icons,
    // and a weekly size check that clears ONLY caches (never
    // cookies/storage/permissions) if the profile cache passes
    // 160MB. Static Neconyan assets are immutable-stamped or
    // hour-cached by its server, so they are served from cache
    // instead of reloading on every return to the page.
    private String writeGeckoConfig() {
        try {
            java.io.File file = new java.io.File(getFilesDir(), "geckoview-config.yaml");
            String yaml = "prefs:\n"
                    + "  browser.cache.disk.enable: true\n"
                    + "  browser.cache.disk.smart_size.enabled: false\n"
                    + "  browser.cache.disk.capacity: 131072\n"
                    + "  browser.cache.memory.enable: true\n"
                    + "  browser.cache.memory.capacity: 16384\n"
                    + "  image.cache.size: 33554432\n";
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                out.write(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return file.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    private void trimCacheIfNeeded() {
        SharedPreferences prefs = getSharedPreferences(PollService.PREFS, MODE_PRIVATE);
        long last = prefs.getLong("cache_trim_at", 0);
        if (System.currentTimeMillis() - last < 7L * 24 * 3600 * 1000) return;
        prefs.edit().putLong("cache_trim_at", System.currentTimeMillis()).apply();
        new Thread(() -> {
            long size = dirSize(new java.io.File(getFilesDir(), "mozilla"));
            if (size > 160L * 1024 * 1024) {
                runOnUiThread(() -> runtime.getStorageController().clearData(
                        org.mozilla.geckoview.StorageController.ClearFlags.ALL_CACHES));
            }
        }, "neconyan-cache-trim").start();
    }

    private long dirSize(java.io.File dir) {
        long total = 0;
        java.io.File[] files = dir.listFiles();
        if (files == null) return 0;
        for (java.io.File f : files) {
            total += f.isDirectory() ? dirSize(f) : f.length();
            if (total > 200L * 1024 * 1024) return total;
        }
        return total;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ---- Error view ------------------------------------------------------

    private void buildErrorView() {
        errorView = new LinearLayout(this);
        errorView.setOrientation(LinearLayout.VERTICAL);
        errorView.setGravity(Gravity.CENTER);
        errorView.setBackgroundColor(Color.parseColor("#161716"));
        errorView.setPadding(64, 64, 64, 64);
        TextView title = new TextView(this);
        title.setText("سيرفر نيكونيان ما يشتغل");
        title.setTextColor(Color.parseColor("#F2EFE9"));
        title.setTextSize(22);
        title.setGravity(Gravity.CENTER);
        TextView body = new TextView(this);
        body.setText("شغّل نيكونيان أولاً، وبعدها اضغط إعادة المحاولة.");
        body.setTextColor(Color.parseColor("#C9C4B8"));
        body.setTextSize(16);
        body.setGravity(Gravity.CENTER);
        body.setPadding(0, 24, 0, 40);
        Button retry = new Button(this);
        retry.setText("إعادة المحاولة");
        retry.setOnClickListener(v -> {
            errorView.setVisibility(View.GONE);
            session.loadUri(HOME_URL);
        });
        errorView.addView(title);
        errorView.addView(body);
        errorView.addView(retry);
        errorView.setVisibility(View.GONE);
        root.addView(errorView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ---- Zoom bar --------------------------------------------------------

    private FrameLayout zoomWrap;
    private Button zoomMini;
    private boolean zoomHidden = false;

    private void buildZoomBar() {
        SharedPreferences prefs = getSharedPreferences(PollService.PREFS, MODE_PRIVATE);
        zoomHidden = prefs.getBoolean("zoom_hidden", false);

        zoomBar = new LinearLayout(this);
        zoomBar.setOrientation(LinearLayout.HORIZONTAL);
        zoomBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(170, 20, 20, 20));
        bg.setCornerRadius(48);
        zoomBar.setBackground(bg);
        zoomBar.setPadding(8, 2, 8, 2);

        Button handle = zoomButton("⠿");
        handle.setTextSize(13);
        Button minus = zoomButton("−");
        minus.setOnClickListener(v -> setZoom(zoomFactor - 0.05f));
        zoomLabel = new TextView(this);
        zoomLabel.setTextColor(Color.WHITE);
        zoomLabel.setTextSize(13);
        zoomLabel.setPadding(6, 0, 6, 0);
        Button plus = zoomButton("+");
        plus.setOnClickListener(v -> setZoom(zoomFactor + 0.05f));
        desktopButton = zoomButton("حاسوب");
        desktopButton.setTextSize(12);
        desktopButton.setOnClickListener(v -> setDesktop(!desktopMode));
        Button hide = zoomButton("×");
        hide.setOnClickListener(v -> setZoomHidden(true));

        zoomBar.addView(handle);
        zoomBar.addView(minus);
        zoomBar.addView(zoomLabel);
        zoomBar.addView(plus);
        zoomBar.addView(desktopButton);
        zoomBar.addView(hide);
        updateZoomLabel();

        // Small round button left behind when the bar is hidden;
        // tap to bring the bar back, drag to move it.
        zoomMini = new Button(this);
        zoomMini.setText("⛶");
        zoomMini.setTextColor(Color.WHITE);
        zoomMini.setTextSize(14);
        GradientDrawable miniBg = new GradientDrawable();
        miniBg.setShape(GradientDrawable.OVAL);
        miniBg.setColor(Color.argb(140, 20, 20, 20));
        zoomMini.setBackground(miniBg);
        zoomMini.setMinWidth(0);
        zoomMini.setMinimumWidth(0);
        zoomMini.setMinHeight(0);
        zoomMini.setMinimumHeight(0);
        zoomMini.setPadding(0, 0, 0, 0);
        zoomMini.setOnClickListener(v -> setZoomHidden(false));

        zoomWrap = new FrameLayout(this);
        zoomWrap.addView(zoomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams miniParams = new FrameLayout.LayoutParams(96, 96);
        zoomWrap.addView(zoomMini, miniParams);

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.BOTTOM | Gravity.END;
        params.setMargins(0, 0, 24, 96);
        root.addView(zoomWrap, params);

        float savedX = prefs.getFloat("zoom_x", Float.NaN);
        float savedY = prefs.getFloat("zoom_y", Float.NaN);
        if (!Float.isNaN(savedX) && !Float.isNaN(savedY)) {
            zoomWrap.setTranslationX(savedX);
            zoomWrap.setTranslationY(savedY);
        }
        makeDraggable(handle);
        makeDraggable(zoomMini);
        applyZoomHidden();
        scheduleFade();
    }

    private void setZoomHidden(boolean hidden) {
        zoomHidden = hidden;
        getSharedPreferences(PollService.PREFS, MODE_PRIVATE).edit()
                .putBoolean("zoom_hidden", hidden).apply();
        applyZoomHidden();
        scheduleFade();
    }

    private void applyZoomHidden() {
        zoomBar.setVisibility(zoomHidden ? View.GONE : View.VISIBLE);
        zoomMini.setVisibility(zoomHidden ? View.VISIBLE : View.GONE);
    }

    /** Drag the whole zoom control; a tap (no move) still clicks. */
    private void makeDraggable(View view) {
        final float[] down = new float[4];
        view.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = event.getRawX();
                    down[1] = event.getRawY();
                    down[2] = zoomWrap.getTranslationX();
                    down[3] = zoomWrap.getTranslationY();
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - down[0];
                    float dy = event.getRawY() - down[1];
                    if (Math.abs(dx) + Math.abs(dy) > 24) {
                        zoomWrap.setTranslationX(down[2] + dx);
                        zoomWrap.setTranslationY(down[3] + dy);
                        return true;
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                    getSharedPreferences(PollService.PREFS, MODE_PRIVATE).edit()
                            .putFloat("zoom_x", zoomWrap.getTranslationX())
                            .putFloat("zoom_y", zoomWrap.getTranslationY())
                            .apply();
                    return Math.abs(event.getRawX() - down[0])
                            + Math.abs(event.getRawY() - down[1]) > 24;
                default:
                    return false;
            }
        });
    }

    private Button zoomButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(20, 8, 20, 8);
        return b;
    }

    private void scheduleFade() {
        if (fadeZoomBar != null) handler.removeCallbacks(fadeZoomBar);
        zoomWrap.animate().alpha(1f).setDuration(150).start();
        fadeZoomBar = () -> zoomWrap.animate().alpha(0.35f).setDuration(600).start();
        handler.postDelayed(fadeZoomBar, 3500);
    }

    private void updateZoomLabel() {
        zoomLabel.setText(Math.round(zoomFactor * 100) + "%");
        desktopButton.setTextColor(desktopMode
                ? Color.parseColor("#E8A15C") : Color.WHITE);
    }

    private void setZoom(float factor) {
        zoomFactor = Math.max(0.5f, Math.min(2.0f, Math.round(factor * 20) / 20f));
        getSharedPreferences(PollService.PREFS, MODE_PRIVATE).edit()
                .putFloat("zoom_factor", zoomFactor).apply();
        updateZoomLabel();
        pushZoomState();
        scheduleFade();
    }

    private void setDesktop(boolean desktop) {
        desktopMode = desktop;
        getSharedPreferences(PollService.PREFS, MODE_PRIVATE).edit()
                .putBoolean("desktop_mode", desktop).apply();
        session.getSettings().setUserAgentMode(desktop
                ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
        updateZoomLabel();
        pushZoomState();
        scheduleFade();
        // UA mode only takes effect on the next load.
        session.reload();
    }

    private void pushZoomState() {
        JSONObject msg = new JSONObject();
        try {
            msg.put("type", "zoom-set");
            msg.put("factor", zoomFactor);
            msg.put("desktop", desktopMode);
        } catch (Exception ignored) {
        }
        for (WebExtension.Port port : new ArrayList<>(zoomPorts)) {
            try {
                port.postMessage(msg);
            } catch (Exception ignored) {
            }
        }
    }

    private WebExtension zoomExtension;

    private final WebExtension.MessageDelegate zoomDelegate =
            new WebExtension.MessageDelegate() {
                @Override
                public void onConnect(WebExtension.Port port) {
                    zoomPorts.add(port);
                    port.setDelegate(new WebExtension.PortDelegate() {
                        @Override
                        public void onDisconnect(WebExtension.Port p) {
                            zoomPorts.remove(p);
                        }
                    });
                    pushZoomState();
                }
            };

    private void installZoomExtension(Runnable onReady) {
        runtime.getWebExtensionController()
                .installBuiltIn("resource://android/assets/zoom/")
                .accept(extension -> {
                    if (extension == null) {
                        onReady.run();
                        return;
                    }
                    zoomExtension = extension;
                    // Register BEFORE loading the page: in v0.1.0 the
                    // page loaded first and the content script's
                    // connectNative found no delegate, so zoom and
                    // desktop mode never worked. Content-script
                    // messages arrive through the session controller,
                    // background ones through the extension itself;
                    // register both.
                    extension.setMessageDelegate(zoomDelegate, "neconyan_zoom");
                    extension.setMessageDelegate(selectDelegate, "neconyan_select");
                    registerZoomDelegate(session);
                    onReady.run();
                }, e -> onReady.run());
    }

    private void registerZoomDelegate(GeckoSession s) {
        if (s == null || zoomExtension == null) return;
        try {
            s.getWebExtensionController()
                    .setMessageDelegate(zoomExtension, zoomDelegate, "neconyan_zoom");
            s.getWebExtensionController()
                    .setMessageDelegate(zoomExtension, selectDelegate, "neconyan_select");
        } catch (Exception ignored) {
        }
    }

    // ---- Delegates -------------------------------------------------------

    private class NavigationDelegateImpl implements GeckoSession.NavigationDelegate {
        @Override
        public void onCanGoBack(GeckoSession s, boolean value) {
            canGoBack = value;
        }

        @Override
        public GeckoResult<String> onLoadError(GeckoSession s, String uri,
                                               WebRequestError error) {
            if (uri != null && uri.startsWith("http://127.0.0.1:4444")) {
                runOnUiThread(() -> errorView.setVisibility(View.VISIBLE));
            }
            return null;
        }

        @Override
        public GeckoResult<GeckoSession> onNewSession(GeckoSession s, String uri) {
            GeckoSession popup = createSession();
            popupStack.push(session);
            session = popup;
            geckoView.setSession(popup);
            return GeckoResult.fromValue(popup);
        }
    }

    private class ContentDelegateImpl implements GeckoSession.ContentDelegate {
        @Override
        public void onExternalResponse(GeckoSession s, WebResponse response) {
            download(response);
        }

        @Override
        public void onCrash(GeckoSession s) {
            // Content-process crash (memory pressure) used to
            // leave a dead page: images blank, send disabled.
            // Reload the home page instead of stranding it.
            runOnUiThread(() -> {
                if (s == session) session.loadUri(HOME_URL);
            });
        }
    }

    private void download(WebResponse response) {
        new Thread(() -> {
            String filename = "neconyan-download";
            try {
                String disposition = response.headers.get("Content-Disposition");
                if (disposition != null && disposition.contains("filename=")) {
                    filename = disposition.split("filename=", 2)[1]
                            .replace("\"", "").trim();
                } else if (response.uri != null) {
                    String last = Uri.parse(response.uri).getLastPathSegment();
                    if (last != null && !last.isEmpty()) filename = last;
                }
                String mime = response.headers.get("Content-Type");
                if (mime != null) mime = mime.split(";", 2)[0].trim();
                if (!filename.contains(".") && mime != null) {
                    String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                    if (ext != null) filename = filename + "." + ext;
                }
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                if (mime != null) values.put(MediaStore.Downloads.MIME_TYPE, mime);
                values.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS);
                Uri target = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (target == null || response.body == null) return;
                try (InputStream in = response.body;
                     OutputStream out = getContentResolver().openOutputStream(target)) {
                    if (out == null) return;
                    byte[] buf = new byte[8192];
                    int read;
                    while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
                }
                String saved = filename;
                runOnUiThread(() -> Toast.makeText(this,
                        "انحفظ بالتنزيلات: " + saved, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "فشل التنزيل", Toast.LENGTH_LONG).show());
            }
        }, "neconyan-download").start();
    }

    private class PermissionDelegateImpl implements GeckoSession.PermissionDelegate {
        @Override
        public GeckoResult<Integer> onContentPermissionRequest(
                GeckoSession s, ContentPermission permission) {
            if (permission.permission == PERMISSION_DESKTOP_NOTIFICATION) {
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    pendingContentResult = new GeckoResult<>();
                    pendingNotificationPermission = true;
                    requestPermissions(
                            new String[]{Manifest.permission.POST_NOTIFICATIONS},
                            REQ_NOTIFICATIONS);
                    return pendingContentResult;
                }
                PollService.setEnabled(MainActivity.this, true);
                requestBatteryExemptionOnce(getSharedPreferences(PollService.PREFS, MODE_PRIVATE));
                return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
            }
            if (permission.permission == PERMISSION_PERSISTENT_STORAGE
                    || permission.permission == PERMISSION_STORAGE_ACCESS
                    || permission.permission == PERMISSION_AUTOPLAY_INAUDIBLE
                    || permission.permission == PERMISSION_AUTOPLAY_AUDIBLE) {
                return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
            }
            return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
        }

        @Override
        public void onAndroidPermissionsRequest(GeckoSession s, String[] permissions,
                                                Callback callback) {
            if (permissions == null || permissions.length == 0) {
                callback.grant();
                return;
            }
            pendingAndroidCallback = callback;
            requestPermissions(permissions, REQ_MEDIA);
        }

        @Override
        public void onMediaPermissionRequest(GeckoSession s, String uri,
                                             MediaSource[] video, MediaSource[] audio,
                                             MediaCallback callback) {
            callback.grant(video != null && video.length > 0 ? video[0] : null,
                    audio != null && audio.length > 0 ? audio[0] : null);
        }
    }

    /**
     * Subscription handshake for Neconyan's push toggle. The server
     * validates that the endpoint is a trusted HTTPS push host, so
     * the endpoint uses Mozilla's push host with a locally generated
     * key pair; delivery itself is local (PollService), because the
     * server and the phone are the same device.
     */
    private class PushDelegate implements WebPushDelegate {
        @Override
        public GeckoResult<WebPushSubscription> onSubscribe(String scope, byte[] appServerKey) {
            try {
                SharedPreferences prefs = getSharedPreferences(PollService.PREFS, MODE_PRIVATE);
                String saved = prefs.getString("push_sub_" + scope.hashCode(), null);
                WebPushSubscription sub;
                if (saved != null) {
                    JSONObject json = new JSONObject(saved);
                    sub = new WebPushSubscription(scope,
                            json.getString("endpoint"),
                            appServerKey,
                            Base64.decode(json.getString("publicKey"), Base64.NO_WRAP),
                            Base64.decode(json.getString("auth"), Base64.NO_WRAP));
                } else {
                    KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
                    gen.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
                    KeyPair pair = gen.generateKeyPair();
                    ECPublicKey pub = (ECPublicKey) pair.getPublic();
                    byte[] publicKey = new byte[65];
                    publicKey[0] = 4;
                    byte[] x = pub.getW().getAffineX().toByteArray();
                    byte[] y = pub.getW().getAffineY().toByteArray();
                    System.arraycopy(x, Math.max(0, x.length - 32), publicKey,
                            1 + Math.max(0, 32 - x.length), Math.min(32, x.length));
                    System.arraycopy(y, Math.max(0, y.length - 32), publicKey,
                            33 + Math.max(0, 32 - y.length), Math.min(32, y.length));
                    byte[] auth = new byte[16];
                    new SecureRandom().nextBytes(auth);
                    byte[] token = new byte[24];
                    new SecureRandom().nextBytes(token);
                    String endpoint = "https://updates.push.services.mozilla.com/wpush/v2/"
                            + Base64.encodeToString(token,
                            Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
                    sub = new WebPushSubscription(scope, endpoint, appServerKey,
                            publicKey, auth);
                    JSONObject json = new JSONObject();
                    json.put("endpoint", endpoint);
                    json.put("publicKey", Base64.encodeToString(publicKey, Base64.NO_WRAP));
                    json.put("auth", Base64.encodeToString(auth, Base64.NO_WRAP));
                    prefs.edit().putString("push_sub_" + scope.hashCode(),
                            json.toString()).apply();
                }
                PollService.setEnabled(MainActivity.this, true);
                requestBatteryExemptionOnce(getSharedPreferences(PollService.PREFS, MODE_PRIVATE));
                return GeckoResult.fromValue(sub);
            } catch (Exception e) {
                GeckoResult<WebPushSubscription> result = new GeckoResult<>();
                result.completeExceptionally(e);
                return result;
            }
        }

        @Override
        public GeckoResult<WebPushSubscription> onGetSubscription(String scope) {
            SharedPreferences prefs = getSharedPreferences(PollService.PREFS, MODE_PRIVATE);
            String saved = prefs.getString("push_sub_" + scope.hashCode(), null);
            if (saved == null) return GeckoResult.fromValue(null);
            try {
                JSONObject json = new JSONObject(saved);
                return GeckoResult.fromValue(new WebPushSubscription(scope,
                        json.getString("endpoint"), null,
                        Base64.decode(json.getString("publicKey"), Base64.NO_WRAP),
                        Base64.decode(json.getString("auth"), Base64.NO_WRAP)));
            } catch (Exception e) {
                return GeckoResult.fromValue(null);
            }
        }

        @Override
        public GeckoResult<Void> onUnsubscribe(String scope) {
            getSharedPreferences(PollService.PREFS, MODE_PRIVATE).edit()
                    .remove("push_sub_" + scope.hashCode()).apply();
            PollService.setEnabled(MainActivity.this, false);
            return GeckoResult.fromValue(null);
        }
    }

    // ---- Activity plumbing ----------------------------------------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (prompt != null && requestCode == prompt.filePickerRequestCode) {
            prompt.onFileCallbackResult(resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQ_NOTIFICATIONS && pendingNotificationPermission) {
            pendingNotificationPermission = false;
            if (granted) { PollService.setEnabled(this, true); requestBatteryExemptionOnce(getSharedPreferences(PollService.PREFS, MODE_PRIVATE)); }
            if (pendingContentResult != null) {
                pendingContentResult.complete(granted
                        ? GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                        : GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY);
                pendingContentResult = null;
            }
        } else if (requestCode == REQ_MEDIA && pendingAndroidCallback != null) {
            if (granted) pendingAndroidCallback.grant();
            else pendingAndroidCallback.reject();
            pendingAndroidCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (errorView.getVisibility() == View.VISIBLE) {
            errorView.setVisibility(View.GONE);
            session.loadUri(HOME_URL);
            return;
        }
        if (canGoBack) {
            session.goBack();
            return;
        }
        if (!popupStack.isEmpty()) {
            GeckoSession previous = popupStack.pop();
            session.close();
            session = previous;
            geckoView.setSession(session);
            return;
        }
        super.onBackPressed();
    }


    // ---- Select bridge (Lotus Hub solution) ---------------------------
    private boolean selectDialogOpen = false;
    private final WebExtension.MessageDelegate selectDelegate =
            new WebExtension.MessageDelegate() {
                @Override
                public void onConnect(WebExtension.Port port) {
                    port.setDelegate(new WebExtension.PortDelegate() {
                        @Override
                        public void onPortMessage(Object message,
                                                  WebExtension.Port p) {
                            if (message instanceof JSONObject) {
                                JSONObject json = (JSONObject) message;
                                if ("select-open".equals(json.optString("type"))) {
                                    runOnUiThread(() -> showSelectDialog(json, p));
                                }
                            }
                        }
                    });
                }
            };

    private void showSelectDialog(JSONObject json, WebExtension.Port port) {
        if (selectDialogOpen) return;
        int id = json.optInt("id", -1);
        JSONArray options = json.optJSONArray("options");
        if (options == null || options.length() == 0) return;
        boolean multiple = json.optBoolean("multiple", false);
        List<String> labels = new ArrayList<>();
        List<Boolean> disabled = new ArrayList<>();
        Set<Integer> selected = new HashSet<>();
        for (int i = 0; i < options.length(); i++) {
            JSONObject o = options.optJSONObject(i);
            String text = o == null ? "" : o.optString("text");
            String value = o == null ? "" : o.optString("value");
            String group = o == null ? "" : o.optString("group");
            String base = !text.isEmpty() ? text
                    : (!value.isEmpty() ? value : "خيار " + (i + 1));
            labels.add(group.isEmpty() || "null".equals(group)
                    ? base : group + " — " + base);
            disabled.add(o != null && o.optBoolean("disabled"));
            if (o != null && o.optBoolean("selected")) selected.add(i);
        }
        if (!multiple && selected.isEmpty()) {
            int idx = json.optInt("selectedIndex", -1);
            if (idx >= 0 && idx < labels.size()) selected.add(idx);
        }
        String title = json.optString("label");
        if (title.isEmpty()) title = "اختر من القائمة";

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundColor(Color.parseColor("#161616"));
        container.setPadding(32, 16, 32, 16);
        ListView listView = new ListView(this);
        listView.setBackgroundColor(Color.parseColor("#161616"));
        listView.setDivider(new ColorDrawable(Color.parseColor("#2A2A2A")));
        listView.setDividerHeight(1);
        listView.setChoiceMode(multiple
                ? ListView.CHOICE_MODE_MULTIPLE : ListView.CHOICE_MODE_SINGLE);
        final List<Integer> visible = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) visible.add(i);
        Runnable render = () -> {
            // The adapter MUST report the visible count: an
            // ArrayAdapter built without items has count 0, so
            // ListView rendered nothing and every list dialog
            // was empty (v0.2.3 phone verdict) even though the
            // options had arrived from the page.
            ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                    android.R.layout.simple_list_item_checked) {
                @Override public int getCount() { return visible.size(); }
                @Override public String getItem(int pos) {
                    return labels.get(visible.get(pos));
                }
                @Override public long getItemId(int pos) {
                    return visible.get(pos);
                }
                @Override public boolean isEnabled(int pos) {
                    return !disabled.get(visible.get(pos));
                }
                @Override public android.view.View getView(int pos,
                        android.view.View convert, ViewGroup parent) {
                    TextView view = (TextView) super.getView(pos, convert, parent);
                    int original = visible.get(pos);
                    view.setText(labels.get(original));
                    view.setTextSize(17);
                    view.setPadding(24, 28, 24, 28);
                    view.setBackgroundColor(selected.contains(original)
                            ? Color.parseColor("#2B2118")
                            : Color.parseColor("#161616"));
                    view.setTextColor(disabled.get(original)
                            ? Color.parseColor("#666666")
                            : selected.contains(original)
                            ? Color.parseColor("#FFB74D") : Color.WHITE);
                    return view;
                }
            };
            listView.setAdapter(adapter);
            for (int pos = 0; pos < visible.size(); pos++) {
                listView.setItemChecked(pos, selected.contains(visible.get(pos)));
            }
        };
        if (labels.size() > 8) {
            EditText search = new EditText(this);
            search.setHint("ابحث…");
            search.setSingleLine(true);
            search.setTextColor(Color.WHITE);
            search.setHintTextColor(Color.parseColor("#888888"));
            GradientDrawable searchBg = new GradientDrawable();
            searchBg.setColor(Color.parseColor("#222222"));
            searchBg.setCornerRadius(28);
            search.setBackground(searchBg);
            search.setPadding(36, 28, 36, 28);
            search.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence t, int a, int b, int c) {}
                public void onTextChanged(CharSequence t, int a, int b, int c) {
                    String q = t.toString().trim().toLowerCase();
                    visible.clear();
                    for (int i = 0; i < labels.size(); i++) {
                        if (q.isEmpty() || labels.get(i).toLowerCase().contains(q)) {
                            visible.add(i);
                        }
                    }
                    render.run();
                }
                public void afterTextChanged(Editable e) {}
            });
            container.addView(search);
        }
        container.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 840));
        render.run();
        selectDialogOpen = true;
        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(20);
        titleView.setPadding(48, 40, 48, 8);
        titleView.setBackgroundColor(Color.parseColor("#161616"));
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setCustomTitle(titleView)
                .setView(container)
                .setNegativeButton("إلغاء", (d, w) -> selectDialogOpen = false)
                .setOnCancelListener(d -> selectDialogOpen = false);
        if (multiple) {
            builder.setPositiveButton("تم", (d, w) -> {
                selectDialogOpen = false;
                try {
                    JSONObject reply = new JSONObject();
                    reply.put("type", "select-choice");
                    reply.put("id", id);
                    JSONArray indices = new JSONArray();
                    List<Integer> sorted = new ArrayList<>(selected);
                    java.util.Collections.sort(sorted);
                    for (int i : sorted) indices.put(i);
                    reply.put("indices", indices);
                    port.postMessage(reply);
                } catch (Exception ignored) {}
            });
        }
        AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            GradientDrawable windowBg = new GradientDrawable();
            windowBg.setColor(Color.parseColor("#161616"));
            windowBg.setCornerRadius(36);
            dialog.getWindow().setBackgroundDrawable(windowBg);
        }
        listView.setOnItemClickListener((parent, view, pos, rowId) -> {
            int original = visible.get(pos);
            if (disabled.get(original)) { render.run(); return; }
            if (multiple) {
                if (!selected.remove(original)) selected.add(original);
                render.run();
            } else {
                selectDialogOpen = false;
                try {
                    JSONObject reply = new JSONObject();
                    reply.put("type", "select-choice");
                    reply.put("id", id);
                    reply.put("index", original);
                    port.postMessage(reply);
                } catch (Exception ignored) {}
                dialog.dismiss();
            }
        });
        dialog.show();
        android.widget.Button cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (cancel != null) cancel.setTextColor(Color.parseColor("#FFB74D"));
        android.widget.Button done = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (done != null) done.setTextColor(Color.parseColor("#FFB74D"));
    }

    private boolean batteryExemptionAskedThisSession = false;
    private void requestBatteryExemptionOnce(SharedPreferences prefs) {
        // OEM battery managers kill even foreground services;
        // Pocket-style persistence needs the exemption. Asked
        // whenever notifications are enabled and the exemption
        // is still missing (once per app session, so declining
        // does not nag, but enabling later asks again).
        if (batteryExemptionAskedThisSession) return;
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        batteryExemptionAskedThisSession = true;
        try {
            startActivity(new Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(closeAppReceiver); } catch (Exception ignored) {}
        // Close page sessions so an exited app leaves no live
        // page behind competing with the next open. The poll
        // service is separate and keeps notifications alive.
        try { geckoView.setSession(null); } catch (Exception ignored) {}
        for (GeckoSession popup : popupStack) {
            try { popup.close(); } catch (Exception ignored) {}
        }
        popupStack.clear();
        if (session != null) {
            try { session.close(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        scheduleFade();
    }
}
