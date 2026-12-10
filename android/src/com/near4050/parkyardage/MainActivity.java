package com.near4050.parkyardage;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 니어4050 「파크 야디지북」 — 앱 안에 들어 있는 index.html 을 WebView 로 띄우는 껍데기.
 *
 * · 화면은 번들 자산(app/src … assets)에서 https://appassets.androidplatform.net/ 로 제공한다.
 *   (file:// 대신 https 출처를 쓰면 localStorage 가 안정적으로 유지된다)
 * · 사진 선택·JSON 불러오기는 WebChromeClient.onShowFileChooser 로 연결한다.
 * · PNG/JSON 내보내기는 페이지가 blob: <a download> 로 처리하므로,
 *   주입한 스크립트가 blob 을 base64 로 바꿔 AndroidBridge.saveFile 로 넘긴다.
 *   안드로이드 쪽에서는 다운로드 폴더에 실제 파일로 저장한다.
 * · 사진 고르기에서 「사진 찍기」(<input type="file" accept="image/*" capture="environment">)를
 *   고르면 파일 선택 창 대신 카메라(MediaStore.ACTION_IMAGE_CAPTURE)를 바로 연다.
 *   찍은 사진은 우리 앱이 만든 content:// 자리에 저장되고 그 주소가 WebView 로 돌아간다.
 * · 1.11 부터 이 앱은 「파크 야디지북」 하나만 담는다(스코어표는 별도 앱).
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/index.html";
    private static final int REQ_FILE = 1001;
    private static final int REQ_LEGACY_WRITE = 1002;
    private static final int REQ_CAPTURE = 1003;
    private static final int REQ_CAPTURE_PERM = 1004;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    /* 카메라로 찍은 사진이 저장될 자리 (content://) */
    private Uri cameraOutputUri;
    /* 권한을 기다리는 동안 「찍기」 요청을 기억한다 */
    private boolean captureWanted;

    /* Android 9 이하에서 저장 권한을 기다리는 동안 보관하는 값 */
    private String pendingName;
    private String pendingMime;
    private byte[] pendingData;

    /* 페이지의 blob:/data: 다운로드를 안드로이드 저장으로 넘기는 스크립트 */
    private static final String SHIM =
            "(function(){"
            + "if(window.__yardageApk)return;"
            + "if(!window.AndroidBridge)return;"
            + "window.__yardageApk=1;"
            + "function toB64(blob){return new Promise(function(res,rej){"
            + "var fr=new FileReader();"
            + "fr.onload=function(){var s=String(fr.result||'');var i=s.indexOf(',');res(i<0?'':s.slice(i+1));};"
            + "fr.onerror=function(){rej(fr.error||new Error('read'));};"
            + "fr.readAsDataURL(blob);});}"
            + "function save(url,name,type){"
            + "if(url.indexOf('blob:')===0){"
            + "fetch(url).then(function(r){return r.blob();}).then(function(b){"
            + "return toB64(b).then(function(d){AndroidBridge.saveFile(name,type||b.type||'',d);});"
            + "}).catch(function(){try{AndroidBridge.toast('파일을 저장하지 못했어요');}catch(e){}});"
            + "return true;}"
            + "if(url.indexOf('data:')===0){"
            + "var i=url.indexOf(',');"
            + "if(i<0)return false;"
            + "var head=url.slice(5,i);"
            + "var body=url.slice(i+1);"
            + "var m=head.split(';')[0]||type||'';"
            + "if(head.indexOf('base64')<0)return false;"
            + "AndroidBridge.saveFile(name,m,body);"
            + "return true;}"
            + "return false;}"
            + "var click=HTMLAnchorElement.prototype.click;"
            + "HTMLAnchorElement.prototype.click=function(){"
            + "try{var href=this.href||'';var dl=this.getAttribute('download');"
            + "if(dl&&(href.indexOf('blob:')===0||href.indexOf('data:')===0)&&save(href,dl,''))return;"
            + "}catch(e){}"
            + "return click.apply(this,arguments);};"
            + "})();";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        /* 구장에서 화면이 꺼지지 않도록 */
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(0xFFEFEBD8);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        /* 기기 설정의 글씨 크기(글꼴 확대)를 따라가지 않는다.
           따라가면 화면 배율과 어긋나 표·도면이 틀어지므로 100% 로 고정한다. */
        s.setTextZoom(100);
        /* 페이지의 viewport(폭=기기 폭)를 그대로 쓰고, 처음부터 화면 폭에 맞춰 띄운다. */
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && HOST.equals(uri.getHost())) {
                    return serveAsset(uri);
                }
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && HOST.equals(uri.getHost())) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript(SHIM, null);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                /* 「사진 찍기」(capture) 로 부른 것이면 카메라를 바로 연다 */
                if (params.isCaptureEnabled()) {
                    if (launchCamera()) {
                        return true;
                    }
                    /* 카메라가 없거나 열지 못하면 아래의 파일 선택으로 물러난다 */
                }
                try {
                    Intent intent = params.createIntent();
                    if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    startActivityForResult(Intent.createChooser(intent, "파일 선택"), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.loadUrl(START_URL);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    /** 카메라를 연다. 사진이 저장될 빈 자리를 먼저 만들어 두고 그 주소를 카메라에 넘긴다. */
    private boolean launchCamera() {
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        /* 안드로이드 9 이하에서는 사진 자리를 만들려면 저장 권한이 필요하다 */
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            captureWanted = true;
            requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_CAPTURE_PERM);
            return true;
        }
        try {
            cameraOutputUri = createImageUri();
            if (cameraOutputUri == null) {
                return false;
            }
            intent.putExtra(MediaStore.EXTRA_OUTPUT, cameraOutputUri);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, REQ_CAPTURE);
            return true;
        } catch (android.content.ActivityNotFoundException e) {
            /* 카메라 앱이 없는 폰 — 파일 선택으로 물러난다 */
            cameraOutputUri = null;
            return false;
        } catch (Exception e) {
            cameraOutputUri = null;
            return false;
        }
    }

    /** 카메라가 채워 넣을 빈 사진 자리 — 갤러리(Pictures/파크야디지북)에 남는다. */
    private Uri createImageUri() {
        String name = "yardage_" + System.currentTimeMillis() + ".jpg";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/파크야디지북");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
        }
        return getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAPTURE) {
            Uri shot = cameraOutputUri;
            cameraOutputUri = null;
            if (resultCode == Activity.RESULT_OK && shot != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.Images.Media.IS_PENDING, 0);
                        getContentResolver().update(shot, done, null, null);
                    } catch (Exception ignored) {
                    }
                }
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(new Uri[]{shot});
                    fileCallback = null;
                }
            } else {
                if (shot != null) {
                    try {
                        getContentResolver().delete(shot, null, null);
                    } catch (Exception ignored) {
                    }
                }
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                    fileCallback = null;
                }
            }
            return;
        }
        if (requestCode == REQ_FILE) {
            if (fileCallback == null) {
                return;
            }
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_CAPTURE_PERM) {
            boolean granted = captureWanted && results.length > 0
                    && results[0] == PackageManager.PERMISSION_GRANTED;
            captureWanted = false;
            if (granted && launchCamera()) {
                return;
            }
            if (fileCallback != null) {
                fileCallback.onReceiveValue(null);
                fileCallback = null;
            }
            showToast("카메라를 열지 못했어요 · 앨범에서 골라 주세요");
            return;
        }
        if (requestCode == REQ_LEGACY_WRITE) {
            String name = pendingName;
            String mime = pendingMime;
            byte[] data = pendingData;
            pendingName = null;
            pendingMime = null;
            pendingData = null;
            if (data != null && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                saveToDownloads(name, mime, data);
            } else {
                showToast("저장 권한이 없어 파일을 저장하지 못했어요");
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /* ---------------- 앱 번들 자산 → https 응답 ---------------- */

    private WebResourceResponse serveAsset(Uri uri) {
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            path = "/index.html";
        }
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.contains("..")) {
            path = "index.html";
        }
        String mime = mimeOf(path);
        try {
            InputStream in = getAssets().open(path);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache");
            String encoding = isText(mime) ? "utf-8" : null;
            return new WebResourceResponse(mime, encoding, 200, "OK", headers, in);
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                    new ByteArrayInputStream(new byte[0]));
        }
    }

    private static boolean isText(String mime) {
        return mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript");
    }

    private static String mimeOf(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".js")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".webmanifest")) return "application/manifest+json";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    /* ---------------- 페이지 ↔ 안드로이드 ---------------- */

    public class Bridge {
        /**
         * 스코어표 키패드를 누를 때의 짧은 진동.
         * 페이지의 navigator.vibrate 는 VIBRATE 권한이 있어야 하므로, 둘을 함께 두어
         * 어느 쪽이 막혀도 손끝에 타격감이 남게 한다. (페이지의 진동 설정이 꺼져 있으면 부르지 않는다)
         */
        @JavascriptInterface
        public void haptic() {
            final View target = web;
            if (target == null) {
                return;
            }
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            /* 키보드 두드리는 느낌, 기기 설정의 터치 진동이 꺼져 있어도 울린다 */
                            target.performHapticFeedback(
                                    HapticFeedbackConstants.KEYBOARD_TAP,
                                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
                        } else {
                            target.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void saveFile(String name, String mime, String base64) {
            byte[] data;
            try {
                data = Base64.decode(base64, Base64.DEFAULT);
            } catch (Exception e) {
                showToast("파일을 저장하지 못했어요");
                return;
            }
            final String fileName = (name == null || name.trim().isEmpty())
                    ? "park-yardage.png" : name.trim();
            final String kind = (mime == null || mime.trim().isEmpty())
                    ? "application/octet-stream" : mime.trim();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    saveToDownloads(fileName, kind, data);
                }
            });
        }

        @JavascriptInterface
        public void toast(final String message) {
            if (message != null) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        showToast(message);
                    }
                });
            }
        }
    }

    private void saveToDownloads(String name, String mime, byte[] data) {
        final String fileName = safeName(name);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                values.put(MediaStore.Downloads.MIME_TYPE, mime);
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri item = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (item == null) {
                    throw new IOException("insert failed");
                }
                OutputStream out = getContentResolver().openOutputStream(item);
                if (out == null) {
                    throw new IOException("no stream");
                }
                try {
                    out.write(data);
                    out.flush();
                } finally {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(item, done, null, null);
                showToast("다운로드 폴더에 저장했어요 · " + fileName);
            } catch (Exception e) {
                showToast("파일을 저장하지 못했어요");
            }
            return;
        }

        if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingName = fileName;
            pendingMime = mime;
            pendingData = data;
            requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_LEGACY_WRITE);
            return;
        }

        try {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("no dir");
            }
            File target = uniqueFile(dir, fileName);
            FileOutputStream out = new FileOutputStream(target);
            try {
                out.write(data);
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            showToast("다운로드 폴더에 저장했어요 · " + target.getName());
        } catch (Exception e) {
            showToast("파일을 저장하지 못했어요");
        }
    }

    private static File uniqueFile(File dir, String fileName) {
        File candidate = new File(dir, fileName);
        if (!candidate.exists()) {
            return candidate;
        }
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            candidate = new File(dir, base + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(dir, fileName);
    }

    private static String safeName(String name) {
        String n = name == null ? "" : name.trim();
        n = n.replace('/', '_').replace('\\', '_').replace(':', '_').replace('\u0000', '_');
        if (n.isEmpty()) {
            n = "park-yardage.png";
        }
        return n;
    }

    private void showToast(final String message) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
    }
}
