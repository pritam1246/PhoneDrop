package app.phonedrop;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLDecoder;
import java.util.concurrent.FutureTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds the Mac, pairs once with a 6-digit code, then shows the PhoneDrop page. */
public class MainActivity extends Activity {
    private static final int PICK_FILES = 1;

    private WebView web;
    private ScrollView statusView;
    private LinearLayout statusBox;
    private String base;      // e.g. http://192.168.1.5:8765 — where the Mac is right now
    private ValueCallback<Uri[]> fileCallback;
    private boolean searching;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        FrameLayout root = new FrameLayout(this);
        root.setOnApplyWindowInsetsListener((v, insets) -> {  // keep clear of status / nav bars and keyboard
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });

        web = new WebView(this);
        setUpWebView();
        web.setVisibility(View.GONE);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));

        statusView = new ScrollView(this);
        statusView.setFillViewport(true);
        statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setGravity(Gravity.CENTER);
        int p = dp(28);
        statusBox.setPadding(p, p, p, p);
        statusView.addView(statusBox, new ViewGroup.LayoutParams(-1, -1));
        root.addView(statusView, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
        connect();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back after a while: the Mac may have moved to another network address.
        if (base != null && web.getVisibility() == View.VISIBLE && !searching) {
            final String current = base;
            new Thread(() -> {
                if (Mac.ping(current, Mac.token(this), 1500) == null) runOnUiThread(this::connect);
            }).start();
        }
    }

    // ---------- connecting ----------
    private void connect() {
        if (searching) return;
        searching = true;
        showStatus("Looking for your Mac…", true);
        new Thread(() -> {
            final Mac.Found mac = Mac.find(this, 7000);
            runOnUiThread(() -> {
                searching = false;
                if (mac == null) showNotFound();
                else if (Mac.token(this) == null || !mac.paired) { Mac.forget(this); showPairing(mac); }
                else openPage(mac.base);
            });
        }).start();
    }

    private void openPage(String b) {
        base = b;
        statusView.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        web.loadUrl(base + "/?t=" + Mac.token(this));
    }

    private void showPairing(final Mac.Found mac) {
        showStatus("Found " + mac.name + ".\n\nEnter the 6-digit pairing code shown on the PhoneDrop page on your Mac. You only need to do this once.", false);
        final EditText code = input("123456", InputType.TYPE_CLASS_NUMBER);
        code.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        code.setGravity(Gravity.CENTER);
        code.setLetterSpacing(0.2f);
        button("Pair", true, () -> {
            final String c = code.getText().toString().trim();
            if (c.length() != 6) { toast("The code has 6 digits"); return; }
            showStatus("Pairing…", true);
            new Thread(() -> {
                String token = null;
                String err = null;
                try { token = Mac.pair(this, mac.base, c); } catch (Exception e) { err = e.getMessage(); }
                final boolean ok = token != null;
                final String error = err;
                runOnUiThread(() -> {
                    if (ok) { toast("Paired with " + mac.name); openPage(mac.base); }
                    else {
                        toast(error != null ? "Couldn't reach the Mac" : "Wrong code — check the Mac page (it may have changed)");
                        showPairing(mac);
                    }
                });
            }).start();
        });
        code.requestFocus();
    }

    private void showNotFound() {
        showStatus("Couldn't find your Mac.\n\n• Start PhoneDrop on the Mac\n• Put the phone on the same Wi-Fi, or connect the Mac to this phone's hotspot", false);
        button("Try again", true, this::connect);
        final EditText addr = input("Or type the Mac's address, e.g. 192.168.1.5", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        button("Connect to this address", false, () -> {
            String a = addr.getText().toString().trim().replaceFirst("^https?://", "");
            int slash = a.indexOf('/');
            if (slash >= 0) a = a.substring(0, slash);
            if (a.isEmpty()) { toast("Type the address shown on the Mac page"); return; }
            if (!a.contains(":")) a += ":" + Mac.DEFAULT_PORT;
            Mac.remember(this, "http://" + a);
            connect();
        });
    }

    // ---------- web page ----------
    private void setUpWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.addJavascriptInterface(new Bridge(), "PhoneDropApp");

        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (base != null && u.toString().startsWith(base)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { toast("Can't open that link"); }
                return true;  // links shared from the Mac open in the phone's browser / apps
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) { web.setVisibility(View.GONE); connect(); }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(Intent.createChooser(i, "Send to Mac"), PICK_FILES); }
                catch (Exception e) { fileCallback = null; return false; }
                return true;
            }
        });

        web.setDownloadListener((url, ua, disposition, mime, length) -> {
            String name = fileName(url, disposition, mime);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.addRequestHeader("X-PhoneDrop-Token", Mac.token(this));
            req.setTitle(name);
            req.setMimeType(mime);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "PhoneDrop/" + name);
            ((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(req);
            toast("Downloading " + name + " to Downloads/PhoneDrop");
        });
    }

    private static String fileName(String url, String disposition, String mime) {
        if (disposition != null) {
            Matcher m = Pattern.compile("filename\\*=UTF-8''([^;]+)", Pattern.CASE_INSENSITIVE).matcher(disposition);
            if (m.find()) {
                try { return URLDecoder.decode(m.group(1).replace("+", "%2B"), "UTF-8").replace('/', '_'); }
                catch (Exception ignored) { }
            }
        }
        return URLUtil.guessFileName(url, disposition, mime);
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != PICK_FILES || fileCallback == null) return;
        Uri[] uris = null;
        if (result == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                uris = new Uri[clip.getItemCount()];
                for (int i = 0; i < uris.length; i++) uris[i] = clip.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                uris = new Uri[]{data.getData()};
            }
        }
        fileCallback.onReceiveValue(uris);
        fileCallback = null;
    }

    @Override
    public void onBackPressed() { moveTaskToBack(true); }

    /** Lets the page use the phone clipboard (browsers block this on local pages). */
    final class Bridge {
        @JavascriptInterface public String readClipboard() {
            FutureTask<String> t = new FutureTask<>(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                ClipData c = cm.getPrimaryClip();
                if (c == null || c.getItemCount() == 0) return "";
                CharSequence s = c.getItemAt(0).coerceToText(MainActivity.this);
                return s == null ? "" : s.toString();
            });
            runOnUiThread(t);
            try { return t.get(); } catch (Exception e) { return ""; }
        }

        @JavascriptInterface public void copy(final String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("PhoneDrop", text));
            });
        }
    }

    // ---------- tiny UI helpers ----------
    private void showStatus(String message, boolean busy) {
        web.setVisibility(View.GONE);
        statusView.setVisibility(View.VISIBLE);
        statusBox.removeAllViews();
        TextView title = new TextView(this);
        title.setText("PhoneDrop");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        statusBox.addView(title);
        TextView msg = new TextView(this);
        msg.setText(message);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        msg.setPadding(0, dp(16), 0, dp(16));
        statusBox.addView(msg);
        if (busy) statusBox.addView(new ProgressBar(this));
    }

    private EditText input(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(type);
        e.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        statusBox.addView(e, lp);
        return e;
    }

    private void button(String label, boolean primary, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        if (primary) { b.setTypeface(Typeface.DEFAULT_BOLD); }
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        statusBox.addView(b, lp);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
