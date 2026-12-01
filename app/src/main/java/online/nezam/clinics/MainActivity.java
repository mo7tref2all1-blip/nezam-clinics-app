package online.nezam.clinics;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.core.splashscreen.SplashScreen;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * نظام العيادات — WebView wrapper for https://clinics.nezam.online/
 * - Keeps the login session (cookies), works with uploads (files + camera), downloads (exports/backups),
 *   prescription printing (window.print → Android print / Save as PDF), WhatsApp / phone links,
 *   pull-to-refresh, back navigation and an offline screen.
 */
public class MainActivity extends AppCompatActivity {

    private static final String APP_URL = BuildConfig.APP_URL;
    private static final String APP_HOST = Uri.parse(APP_URL).getHost();
    /** The app always opens on the login screen (an already signed-in user is sent straight to the dashboard). */
    private static final String START_URL = APP_URL + "index.php?p=login";
    private static final String OFFLINE_URL = "file:///android_asset/offline.html";

    /** Hosts always opened outside the app (WhatsApp, social, stores, maps). */
    private static final String[] EXTERNAL_HOSTS = {
            "wa.me", "api.whatsapp.com", "chat.whatsapp.com", "web.whatsapp.com",
            "facebook.com", "m.facebook.com", "www.facebook.com", "instagram.com", "www.instagram.com",
            "play.google.com", "maps.google.com", "goo.gl", "maps.app.goo.gl",
            "youtube.com", "www.youtube.com", "youtu.be", "t.me", "x.com", "twitter.com", "tiktok.com", "www.tiktok.com"
    };

    private WebView web;
    private SwipeRefreshLayout swipe;
    private ProgressBar progress;

    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private String lastFailedUrl;
    private long lastBackPress;
    private WebChromeClient.FileChooserParams pendingChooserParams;
    private Updater updater;

    private final ActivityResultLauncher<Intent> fileChooser =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (fileCallback == null) return;
                Uri[] uris = null;
                Intent data = result.getData();
                if (result.getResultCode() == RESULT_OK) {
                    if (data != null && data.getClipData() != null) {
                        int n = data.getClipData().getItemCount();
                        uris = new Uri[n];
                        for (int i = 0; i < n; i++) uris[i] = data.getClipData().getItemAt(i).getUri();
                    } else if (data != null && data.getData() != null) {
                        uris = new Uri[]{data.getData()};
                    } else if (cameraUri != null) {
                        uris = new Uri[]{cameraUri}; // photo taken with the camera
                    }
                }
                fileCallback.onReceiveValue(uris);
                fileCallback = null;
                cameraUri = null;
            });

    private final ActivityResultLauncher<String> cameraPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> openChooser(granted));

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SplashScreen.installSplashScreen(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applyWindowInsets();

        web = findViewById(R.id.web);
        swipe = findViewById(R.id.swipe);
        progress = findViewById(R.id.progress);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " NezamClinicsApp/" + BuildConfig.VERSION_NAME);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.addJavascriptInterface(new AppBridge(), "NezamApp");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        web.setDownloadListener(this::download);

        swipe.setColorSchemeResources(R.color.teal, R.color.teal_light);
        swipe.setOnRefreshListener(() -> {
            if (OFFLINE_URL.equals(web.getUrl()) && lastFailedUrl != null) web.loadUrl(lastFailedUrl);
            else web.reload();
        });
        // Pull-to-refresh only when the page itself is scrolled to the top
        swipe.setOnChildScrollUpCallback((parent, child) -> web.getScrollY() > 0);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (web.canGoBack() && !OFFLINE_URL.equals(web.getUrl())) {
                    web.goBack();
                    return;
                }
                long now = System.currentTimeMillis();
                if (now - lastBackPress < 2000) {
                    finish();
                } else {
                    lastBackPress = now;
                    Toast.makeText(MainActivity.this, R.string.press_back_again, Toast.LENGTH_SHORT).show();
                }
            }
        });

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState);
        } else {
            Uri deep = getIntent() != null ? getIntent().getData() : null;
            web.loadUrl(deep != null && isAppHost(deep) ? deep.toString() : START_URL);
        }

        updater = new Updater(this);
        updater.check(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (updater != null) updater.onResume();
    }

    /**
     * Android 15 draws apps edge-to-edge (behind the status / navigation bars).
     * Keep the page inside the safe area on every version: pad the root by the system bars, display cutout and keyboard.
     */
    private void applyWindowInsets() {
        View root = findViewById(R.id.root);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), root);
        bars.setAppearanceLightStatusBars(false);     // white icons on the teal bar
        bars.setAppearanceLightNavigationBars(false);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(sys.left, sys.top, sys.right, Math.max(sys.bottom, ime.bottom));
            return WindowInsetsCompat.CONSUMED;
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Uri deep = intent.getData();
        if (deep != null && isAppHost(deep)) web.loadUrl(deep.toString());
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        web.saveState(outState);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush(); // keep the user logged in
    }

    // ---------------------------------------------------------------- navigation

    private boolean isAppHost(Uri u) {
        return u.getHost() != null && u.getHost().equalsIgnoreCase(APP_HOST);
    }

    private boolean isExternalHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase();
        for (String h : EXTERNAL_HOSTS) if (host.equals(h) || host.endsWith("." + h)) return true;
        return false;
    }

    private void openExternal(Uri uri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show();
        }
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
            if (scheme.equals("tel") || scheme.equals("mailto") || scheme.equals("sms") || scheme.equals("whatsapp") || scheme.equals("geo") || scheme.equals("market")) {
                openExternal(u);
                return true;
            }
            if (scheme.equals("intent")) {
                try {
                    Intent i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME);
                    startActivity(i);
                } catch (Exception e) {
                    String fallback = u.getQueryParameter("browser_fallback_url");
                    if (fallback != null) view.loadUrl(fallback);
                }
                return true;
            }
            if (scheme.equals("http") || scheme.equals("https")) {
                if (isExternalHost(u.getHost())) {
                    openExternal(u);
                    return true;
                }
                // Our site and payment gateways (EasyKash / Paymob) stay inside the app so the session survives the redirect back.
                return false;
            }
            openExternal(u);
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            progress.setVisibility(View.VISIBLE);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            swipe.setRefreshing(false);
            progress.setVisibility(View.GONE);
            // window.print() does nothing inside a WebView → route it to Android printing (printer or Save as PDF)
            view.evaluateJavascript("window.print=function(){NezamApp.print(document.title||'')};", null);
            CookieManager.getInstance().flush();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                lastFailedUrl = request.getUrl().toString();
                view.loadUrl(OFFLINE_URL);
            }
        }
    }

    // ---------------------------------------------------------------- uploads

    private class Chrome extends WebChromeClient {
        @Override
        public void onProgressChanged(WebView view, int newProgress) {
            progress.setProgress(newProgress);
            if (newProgress >= 100) progress.setVisibility(View.GONE);
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            pendingChooserParams = params;
            if (acceptsImages(params)
                    && ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                cameraPermission.launch(Manifest.permission.CAMERA);
            } else {
                openChooser(true);
            }
            return true;
        }
    }

    private boolean acceptsImages(WebChromeClient.FileChooserParams params) {
        String[] types = params.getAcceptTypes();
        if (types == null || types.length == 0) return true;
        for (String t : types) {
            if (t == null || t.trim().isEmpty() || t.contains("image") || t.contains("*/*")) return true;
            if (t.contains(".jpg") || t.contains(".jpeg") || t.contains(".png")) return true;
        }
        return false;
    }

    private void openChooser(boolean cameraAllowed) {
        WebChromeClient.FileChooserParams params = pendingChooserParams;
        if (fileCallback == null || params == null) return;
        Intent content;
        try {
            content = params.createIntent();
        } catch (Exception e) {
            content = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        }
        content.setAction(Intent.ACTION_GET_CONTENT);
        content.addCategory(Intent.CATEGORY_OPENABLE);
        if (content.getType() == null || content.getType().isEmpty() || content.getType().contains(",")) content.setType("*/*");
        if (params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            content.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }

        List<Intent> extras = new ArrayList<>();
        cameraUri = null;
        if (cameraAllowed && acceptsImages(params)) {
            try {
                File dir = new File(getCacheDir(), "camera");
                if (!dir.exists()) dir.mkdirs();
                File photo = new File(dir, "photo_" + System.currentTimeMillis() + ".jpg");
                cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".files", photo);
                Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
                cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                extras.add(cam);
            } catch (Exception ignored) {
                cameraUri = null;
            }
        }

        Intent chooser = Intent.createChooser(content, getString(R.string.choose_file));
        if (!extras.isEmpty()) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extras.toArray(new Intent[0]));
        try {
            fileChooser.launch(chooser);
        } catch (ActivityNotFoundException e) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
    }

    // ---------------------------------------------------------------- downloads

    private void download(String url, String userAgent, String contentDisposition, String mimeType, long length) {
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            r.setMimeType(mimeType);
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) r.addRequestHeader("Cookie", cookies); // exports need the logged-in session
            r.addRequestHeader("User-Agent", userAgent);
            r.setTitle(name);
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            dm.enqueue(r);
            Toast.makeText(this, getString(R.string.downloading) + " " + name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            openExternal(Uri.parse(url));
        }
    }

    // ---------------------------------------------------------------- JS bridge

    /** Exposed to pages as window.NezamApp */
    class AppBridge {
        @JavascriptInterface
        public void print(String title) {
            new Handler(Looper.getMainLooper()).post(() -> {
                PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                String job = (title == null || title.isEmpty()) ? getString(R.string.app_name) : title;
                PrintDocumentAdapter adapter = web.createPrintDocumentAdapter(job);
                pm.print(job, adapter, new PrintAttributes.Builder().build());
            });
        }

        @JavascriptInterface
        public void retry() {
            new Handler(Looper.getMainLooper()).post(() -> web.loadUrl(lastFailedUrl != null ? lastFailedUrl : START_URL));
        }

        @JavascriptInterface
        public boolean isOnline() {
            ConnectivityManager c = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (c == null || c.getActiveNetwork() == null) return false;
            NetworkCapabilities nc = c.getNetworkCapabilities(c.getActiveNetwork());
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }
    }
}
