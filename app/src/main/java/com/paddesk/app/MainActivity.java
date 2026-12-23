package com.paddesk.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;

import java.util.ArrayList;
import java.util.List;

/**
 * PadDesk: offline-first shell that renders local web modules with Mozilla GeckoView
 * (Firefox 131 engine), independent of the tablet's old system WebView.
 */
public class MainActivity extends Activity {
    private static final String TAG = "PadDesk";
    private static final int REQ_STORAGE = 1001;
    private static final int REQ_RUNTIME = 1002;

    private static GeckoRuntime sRuntime;

    private GeckoSession session;
    private GeckoView geckoView;
    private LocalServer server;
    private boolean canGoBack = false;
    private String homeUrl = "";
    private boolean permissionsRequested = false;
    private boolean recovering = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private java.util.concurrent.CountDownLatch runtimeLatch;
    private int[] runtimeResults;
    private String[] runtimePerms;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LogService.init(this);
        LogService.i(TAG, "onCreate");
        DisplayService.attachActivity(this);
        applyImmersive();

        if (!hasStoragePermission()) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE);
            permissionsRequested = true;
        } else {
            ModuleStore.ensureDirs();
        }

        try {
            server = new LocalServer(this);
            server.start();
            server.getDisplayService().applyInitial(this);
        } catch (Exception e) {
            LogService.e(TAG, "Failed to start local server: " + e.getMessage());
        }

        if (sRuntime == null) {
            sRuntime = GeckoRuntime.create(this);
        }

        createAndAttachSession();
    }

    private void createAndAttachSession() {
        session = new GeckoSession();
        geckoView = new GeckoView(this);
        // Reserve the system navigation bar area: the vendor nav bar stays visible on this
        // tablet, and immersive layout would otherwise draw page content underneath it.
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        int navId = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
        int navHeight = navId > 0 ? getResources().getDimensionPixelSize(navId) : 0;
        root.setPadding(0, 0, 0, navHeight);
        root.addView(geckoView, new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onCanGoBack(GeckoSession s, boolean value) {
                canGoBack = value;
            }
        });
        session.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onCrash(GeckoSession s) {
                recoverSession("content process crash");
            }

            @Override
            public void onKill(GeckoSession s) {
                recoverSession("content process killed");
            }
        });
        session.setPromptDelegate(new GeckoSession.PromptDelegate() {
            @Override
            public GeckoResult<PromptResponse> onChoicePrompt(GeckoSession s, ChoicePrompt prompt) {
                GeckoResult<PromptResponse> result = new GeckoResult<>();
                runOnUiThread(() -> {
                    if (prompt == null || prompt.choices == null || prompt.choices.length == 0) {
                        result.complete(prompt != null ? prompt.dismiss() : null);
                        return;
                    }
                    final int n = prompt.choices.length;
                    final String[] labels = new String[n];
                    final boolean[] checked = new boolean[n];
                    for (int i = 0; i < n; i++) {
                        labels[i] = prompt.choices[i].label == null ? "" : prompt.choices[i].label;
                        checked[i] = prompt.choices[i].selected;
                    }
                    AlertDialog.Builder b = new AlertDialog.Builder(MainActivity.this);
                    if (prompt.title != null && !prompt.title.isEmpty()) b.setTitle(prompt.title);
                    if (prompt.type == ChoicePrompt.Type.MULTIPLE) {
                        b.setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked);
                        b.setPositiveButton("确定", (d, w) -> {
                            List<ChoicePrompt.Choice> selected = new ArrayList<>();
                            for (int i = 0; i < n; i++) {
                                if (checked[i]) selected.add(prompt.choices[i]);
                            }
                            result.complete(prompt.confirm(selected.toArray(new ChoicePrompt.Choice[0])));
                        });
                        b.setNegativeButton("取消", (d, w) -> result.complete(prompt.dismiss()));
                    } else {
                        b.setItems(labels, (d, which) -> result.complete(prompt.confirm(prompt.choices[which])));
                        b.setNegativeButton("取消", (d, w) -> result.complete(prompt.dismiss()));
                    }
                    b.setOnCancelListener(d -> {
                        if (!prompt.isComplete()) result.complete(prompt.dismiss());
                    });
                    b.show();
                });
                return result;
            }
        });

        session.open(sRuntime);
        geckoView.setSession(session);

        if (server != null) {
            homeUrl = "http://127.0.0.1:" + server.getPort() + "/";
            session.loadUri(homeUrl);
        }
    }

    private void recoverSession(String reason) {
        if (recovering) return;
        recovering = true;
        LogService.e(TAG, "recovering Gecko session: " + reason);
        mainHandler.postDelayed(() -> {
            try {
                if (geckoView != null) geckoView.releaseSession();
                if (session != null) session.close();
            } catch (Exception e) {
                LogService.w(TAG, "close failed session: " + e.getMessage());
            }
            session = null;
            geckoView = null;
            try {
                if (sRuntime == null) sRuntime = GeckoRuntime.create(this);
                createAndAttachSession();
                LogService.i(TAG, "Gecko session recovered");
            } catch (Exception e) {
                LogService.e(TAG, "session recovery failed: " + e.getMessage());
            } finally {
                recovering = false;
            }
        }, 800);
    }

    private void applyImmersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RUNTIME) {
            synchronized (this) {
                runtimeResults = grantResults;
                if (runtimeLatch != null) runtimeLatch.countDown();
            }
            return;
        }
        if (requestCode == REQ_STORAGE) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                ModuleStore.ensureDirs();
            }
            if (session != null && !homeUrl.isEmpty()) {
                session.loadUri(homeUrl);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (server != null) server.getDisplayService().onActivityResult(requestCode, resultCode, data);
    }

    public void setWindowBrightness(float value) {
        try {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            params.screenBrightness = value < 0f
                    ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    : Math.max(0f, Math.min(1f, value));
            getWindow().setAttributes(params);
        } catch (Exception e) {
            LogService.w(TAG, "setWindowBrightness failed: " + e.getMessage());
        }
    }

    public void setKeepScreenOn(boolean keep) {
        try {
            if (keep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Exception e) {
            LogService.w(TAG, "setKeepScreenOn failed: " + e.getMessage());
        }
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (server != null && ev != null) {
            int action = ev.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN || action == android.view.MotionEvent.ACTION_MOVE) {
                server.getDisplayService().noteInteraction();
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    /** Request Android runtime permissions from the foreground activity and wait for the result. */
    public int[] requestRuntimePermissionsBlocking(String[] perms) {
        final java.util.concurrent.CountDownLatch latch;
        synchronized (this) {
            runtimeLatch = new java.util.concurrent.CountDownLatch(1);
            runtimeResults = null;
            runtimePerms = perms;
            latch = runtimeLatch;
        }
        mainHandler.post(() -> {
            try {
                requestPermissions(perms, REQ_RUNTIME);
            } catch (Exception e) {
                LogService.w(TAG, "requestPermissions failed: " + e.getMessage());
                synchronized (MainActivity.this) {
                    runtimeResults = new int[0];
                    if (runtimeLatch != null) runtimeLatch.countDown();
                }
            }
        });
        try {
            latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        synchronized (this) {
            int[] res = runtimeResults;
            runtimeLatch = null;
            runtimePerms = null;
            return res == null ? new int[0] : res;
        }
    }

    @Override
    public void onBackPressed() {
        if (session != null && canGoBack) {
            session.goBack();
        } else if (session != null && !homeUrl.isEmpty()) {
            session.loadUri(homeUrl);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
        if (!permissionsRequested && !hasStoragePermission()) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE);
            permissionsRequested = true;
        }
    }

    @Override
    protected void onDestroy() {
        LogService.i(TAG, "onDestroy");
        DisplayService.detachActivity();
        if (server != null) server.stop();
        try {
            if (geckoView != null) geckoView.releaseSession();
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
