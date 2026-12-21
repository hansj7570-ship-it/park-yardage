package com.near4050.parkyardage;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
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
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;

/**
 * 니어4050 「파크 야디지북」 — 앱 안에 들어 있는 index.html 을 WebView 로 띄우는 껍데기.
 *
 * · 화면은 번들 자산(app/src … assets)에서 https://appassets.androidplatform.net/ 로 제공한다.
 *   (file:// 대신 https 출처를 쓰면 localStorage 가 안정적으로 유지된다)
 * · 사진 선택·JSON 불러오기는 WebChromeClient.onShowFileChooser 로 연결한다.
 * · PNG/JSON 내보내기는 페이지가 blob: <a download> 로 처리하므로,
 *   주입한 스크립트가 blob 을 base64 로 바꿔 AndroidBridge.saveFile 로 넘긴다.
 *   안드로이드 쪽에서는 다운로드 폴더에 실제 파일로 저장한다.
 * · 사진 찍기는 두 길로 연다. 페이지가 「사진 찍기」를 누르면 AndroidBridge.openCamera() 를
 *   직접 부르고(1.16), 그것이 없거나 실패할 때만 <input capture> 의 파일 선택 길로 물러난다.
 *   1.16 부터 카메라가 채울 자리는 MediaStore 대신 앱 캐시 파일 + CaptureProvider 의
 *   content:// 주소다 — 갤러리 잠금(IS_PENDING)·저장 권한 없이 어느 기기·카메라 앱에서나 쓰인다.
 *   찍은 사진은 Java 가 직접 읽어 EXIF 회전을 맞추고 긴 변 960px JPEG 로 줄여
 *   (1)페이지가 가져갈 수 있게 보류로 두고 짧은 신호만 보내며(consumePendingPhoto),
 *   (2)갤러리(Pictures/파크야디지북)에도 사본을 남긴다.
 * · 1.11 부터 이 앱은 「파크 야디지북」 하나만 담는다(스코어표는 별도 앱).
 * · 1.23 부터 이 화면은 잠금 화면 위에 뜬다 — 라운드 중 폰을 껐다 켜도 지문·패턴 없이 바로 야디지북이 보인다.
 * · 1.24 부터 대저2구장 A~D 36홀을 seed_daejeo2.json 으로 실어 보낸다(없는 폰에만 페이지가 병합).
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/index.html";
    private static final int REQ_FILE = 1001;
    private static final int REQ_LEGACY_WRITE = 1002;
    private static final int REQ_CAPTURE = 1003;

    /* 카메라로 찍은 사진을 페이지에 넣을 때의 크기 */
    private static final int PHOTO_MAX_SIDE = 960;
    private static final int PHOTO_SMALL_SIDE = 720;
    /* evaluateJavascript 로 넘기기 좋은 data URL 길이(넘으면 한 단계 더 줄인다) */
    private static final int PHOTO_URL_LIMIT = 600000;

    private static final String PREFS = "yardage_capture";
    private static final String PREF_CAPTURE_URI = "capture_uri";
    private static final String PREF_CAPTURE_PATH = "capture_path";
    private static final String STATE_CAPTURE_URI = "cameraOutputUri";
    private static final String STATE_CAPTURE_PATH = "cameraOutputPath";
    private static final String PENDING_PHOTO_FILE = "yardage_pending_photo.txt";
    /* 하루가 지난 찍기 임시 파일은 지운다 */
    private static final long CAPTURE_KEEP_MS = 24L * 60 * 60 * 1000;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    /* 카메라로 찍은 사진이 저장될 자리 — CaptureProvider 의 content:// 주소와 그 실제 파일 */
    private Uri cameraOutputUri;
    private String cameraOutputPath;
    /* 보류 사진(data URL)은 화면(UI) 스레드와 페이지(JS) 스레드가 함께 만진다 */
    private final Object photoLock = new Object();
    /* Java 가 만들어 둔 사진 data URL — 페이지가 준비되면 가져가거나 __apkReceivePhoto 로 넘긴다 */
    private String pendingPhotoDataUrl;
    private boolean pageReady;
    private int deliverTries;   /* 페이지가 아직 준비되지 않았을 때 다시 시도한 횟수 */

    /* Android 9 이하에서 저장 권한을 기다리는 동안 보관하는 값 */
    private String pendingName;
    private String pendingMime;
    private byte[] pendingData;

    /** 페이지의 블롭 다운로드를 안드로이드 저장으로 넘기는 스크립트와, 사진 신호 스크립트 */
    private static final String NOTIFY_JS =
            "(function(){try{return (window.__apkNotifyPendingPhoto"
                    + "&&window.__apkNotifyPendingPhoto())?2:0;}catch(e){return 0;}})()";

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
        /* 라운드 중 화면을 껐다 켜도 잠금(지문·패턴)을 풀지 않고 야디지북이 바로 보이게 한다.
           홈·다른 앱으로 나가면 잠금 화면은 평소대로다(1.23). */
        showWhenLocked();

        /* 카메라 앱을 다녀오는 사이 이 화면이 다시 만들어져도 찍던 자리를 잊지 않는다 */
        if (savedInstanceState != null) {
            restoreCapture(savedInstanceState.getString(STATE_CAPTURE_URI),
                    savedInstanceState.getString(STATE_CAPTURE_PATH));
        }
        if (cameraOutputPath == null && cameraOutputUri == null) {
            restoreCapture(prefs().getString(PREF_CAPTURE_URI, null),
                    prefs().getString(PREF_CAPTURE_PATH, null));
        }
        pruneCaptures();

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
        /* 두 손가락 확대·축소 — 표든 어디든 앱 전체 화면을 손가락으로 키우고 줄일 수 있다.
           내장 확대 단추(+/−)는 숨기고(setDisplayZoomControls(false)) 핀치만 쓴다.
           도면·사진 칸만은 페이지가 직접 핀치(1~4배)를 받으므로 그 칸에서만 화면 확대가 멈춘다
           (.diagram 의 touch-action:pan-y — 그 칸은 사진 확대·좌우 넘기기를 앱이 맡는다). */
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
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
                pageReady = true;
                deliverTries = 0;
                view.evaluateJavascript(SHIM, null);
                /* 화면이 다시 열려도 보류 중인 사진이 있으면 준다 */
                deliverPendingPhoto();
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

    /**
     * 잠금 화면 위에 이 화면(야디지북)을 띄운다 — 라운드 중 폰 화면을 껐다 켜면
     * 지문·패턴을 풀지 않고 바로 야디지북이 보인다. 앱을 홈·다른 앱으로 내보내면
     * 이 화면이 앞에 없으므로 잠금 화면은 예전 그대로다.
     *
     * 안드로이드 8.1(API 27) 부터는 Activity.setShowWhenLocked(true),
     * 그 아래(7.0~8.0)는 창 플래그 FLAG_SHOW_WHEN_LOCKED 로 같은 일을 한다.
     */
    private void showWhenLocked() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true);
            } else {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
            }
        } catch (Exception ignored) {
            /* 기기가 이 기능을 막아 두어도 앱은 그대로 연다 */
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (cameraOutputUri != null) {
            outState.putString(STATE_CAPTURE_URI, cameraOutputUri.toString());
        }
        if (cameraOutputPath != null) {
            outState.putString(STATE_CAPTURE_PATH, cameraOutputPath);
        }
    }

    /** 다시 만들어진 화면에서 「찍던 자리」를 되살린다. */
    private void restoreCapture(String uriText, String path) {
        if (path != null && !path.isEmpty()) {
            File f = new File(path);
            if (f.isAbsolute() && f.getParentFile() != null) {
                cameraOutputPath = path;
            }
        }
        if (uriText != null && !uriText.isEmpty()) {
            try {
                cameraOutputUri = Uri.parse(uriText);
            } catch (Exception ignored) {
            }
        }
    }

    /** 찍기 자리를 잊는다(결과를 받았거나 카메라를 열지 못했을 때). */
    private void forgetCapture() {
        cameraOutputUri = null;
        cameraOutputPath = null;
        try {
            prefs().edit().remove(PREF_CAPTURE_URI).remove(PREF_CAPTURE_PATH).apply();
        } catch (Exception ignored) {
        }
    }

    /** 하루 넘게 남은 찍기 임시 파일을 정리한다(디스크를 잡아먹지 않게). */
    private void pruneCaptures() {
        try {
            File dir = new File(getCacheDir(), CaptureProvider.DIR);
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long now = System.currentTimeMillis();
            for (File f : files) {
                if (cameraOutputPath != null && cameraOutputPath.equals(f.getAbsolutePath())) {
                    continue;
                }
                if (now - f.lastModified() > CAPTURE_KEEP_MS) {
                    deleteQuietly(f);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void deleteQuietly(File f) {
        if (f == null) {
            return;
        }
        try {
            if (f.exists()) {
                f.delete();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 카메라를 연다. 앱 캐시에 빈 사진 파일을 만들고 CaptureProvider 의 content:// 주소를
     * 카메라에 넘긴다 — MediaStore 잠금도, 저장 권한도 필요 없어 어느 기기에서나 기록된다.
     */
    private boolean launchCamera() {
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        File target;
        try {
            target = newCaptureFile();
        } catch (Exception e) {
            return false;
        }
        try {
            cameraOutputUri = CaptureProvider.uriFor(target);
            cameraOutputPath = target.getAbsolutePath();
            /* 화면이 다시 만들어져도 카메라가 채울 자리를 잊지 않게 저장해 둔다 */
            prefs().edit()
                    .putString(PREF_CAPTURE_URI, cameraOutputUri.toString())
                    .putString(PREF_CAPTURE_PATH, cameraOutputPath)
                    .apply();
            intent.putExtra(MediaStore.EXTRA_OUTPUT, cameraOutputUri);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            grantCaptureUri(cameraOutputUri);
            startActivityForResult(intent, REQ_CAPTURE);
            return true;
        } catch (Exception e) {
            /* 카메라 앱이 없는 폰 — 파일 선택으로 물러난다 */
            forgetCapture();
            deleteQuietly(target);
            return false;
        }
    }

    /** 앱 캐시에 카메라가 채울 빈 사진 파일을 만든다. */
    private File newCaptureFile() throws IOException {
        File dir = new File(getCacheDir(), CaptureProvider.DIR);
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw new IOException("no capture dir");
        }
        File f = new File(dir, "cap_" + System.currentTimeMillis() + ".jpg");
        if (!f.exists() && !f.createNewFile() && !f.exists()) {
            throw new IOException("no capture file");
        }
        return f;
    }

    /** 카메라 앱(과 그 패키지)에 이 주소를 읽고 쓸 수 있는 임시 허가를 준다. */
    private void grantCaptureUri(Uri uri) {
        if (uri == null) {
            return;
        }
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            List<ResolveInfo> list = getPackageManager().queryIntentActivities(
                    new Intent(MediaStore.ACTION_IMAGE_CAPTURE), PackageManager.MATCH_DEFAULT_ONLY);
            for (ResolveInfo info : list) {
                if (info != null && info.activityInfo != null && info.activityInfo.packageName != null) {
                    try {
                        grantUriPermission(info.activityInfo.packageName, uri, flags);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAPTURE) {
            Uri shotUri = cameraOutputUri;
            String shotPath = cameraOutputPath;
            forgetCapture();
            File shotFile = null;
            if (shotPath != null) {
                shotFile = new File(shotPath);
            }
            if (shotFile == null && shotUri != null) {
                shotFile = CaptureProvider.fileFor(this, shotUri);
            }
            if (resultCode == Activity.RESULT_OK) {
                /* 캐시 파일에서 직접 읽는다 — 파일 선택 콜백(카메라 앱에 따라 사진을 싣지 못함)에 기대지 않는다 */
                byte[] raw = null;
                try {
                    raw = readFile(shotFile);
                } catch (Exception e) {
                    raw = null;
                }
                String dataUrl = null;
                if (raw != null && raw.length > 0) {
                    try {
                        dataUrl = shotDataUrl(raw);
                    } catch (Exception e) {
                        dataUrl = null;
                    }
                    /* 갤러리(Pictures/파크야디지북)에도 사본을 남긴다 — 실패해도 앱 저장은 계속 */
                    copyToGallery(raw);
                }
                if (dataUrl != null) {
                    if (fileCallback != null) {
                        fileCallback.onReceiveValue(null);
                        fileCallback = null;
                    }
                    setPendingPhoto(dataUrl);
                    deliverTries = 0;
                    deliverPendingPhoto();
                    deleteQuietly(shotFile);
                    return;
                }
                /* Java 가 사진을 읽지 못하면 예전처럼 주소를 그대로 넘긴다 */
                if (fileCallback != null && shotUri != null) {
                    fileCallback.onReceiveValue(new Uri[]{shotUri});
                    fileCallback = null;
                    return;
                }
                showToast("사진을 받지 못했어요 · 앨범에서 골라 주세요");
                deleteQuietly(shotFile);
                return;
            }
            /* 찍지 않고 돌아옴 */
            if (fileCallback != null) {
                fileCallback.onReceiveValue(null);
                fileCallback = null;
            }
            deleteQuietly(shotFile);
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
        pageReady = false;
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

    /* ---------------- 찍은 사진 → 페이지 (사진이 반드시 들어가게) ---------------- */

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /**
     * 찍은 사진(바이트)을 읽어 EXIF 회전을 바로잡고 긴 변을 줄인 JPEG data URL 로 만든다.
     * 페이지는 이 값을 받아 지금 보고 있는 사진 칸에 넣는다(압축·저장은 페이지가 그대로 한다).
     */
    private String shotDataUrl(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0) {
            throw new IOException("empty image");
        }
        int rot = exifRotation(raw);
        Bitmap decoded = decodeBounded(raw, PHOTO_MAX_SIDE);
        if (decoded == null) {
            throw new IOException("decode failed");
        }
        Bitmap big = null;
        Bitmap small = null;
        try {
            big = orientAndScale(decoded, rot, PHOTO_MAX_SIDE);
            String url = toJpegDataUrl(big, 82);
            if (url.length() > PHOTO_URL_LIMIT) {
                /* 아주 복잡한 사진 — 한 단계 더 줄여 WebView 로 넘기기 좋은 크기로 */
                small = orientAndScale(big, 0, PHOTO_SMALL_SIDE);
                String smaller = toJpegDataUrl(small, 78);
                if (smaller.length() < url.length()) {
                    url = smaller;
                }
            }
            return url;
        } finally {
            if (small != null && small != big) {
                small.recycle();
            }
            if (big != null && big != decoded) {
                big.recycle();
            }
            decoded.recycle();
        }
    }

    /** 카메라가 채운 캐시 파일을 통째로 읽는다. */
    private static byte[] readFile(File file) throws IOException {
        if (file == null || !file.exists() || file.length() <= 0) {
            throw new IOException("no capture file");
        }
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 4L * 1024 * 1024));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 찍은 사진을 갤러리(Pictures/파크야디지북)에도 사본으로 남긴다.
     * 실패해도 앱 쪽 저장은 그대로 진행한다(사진은 이미 페이지로 건네진다).
     * 안드로이드 9 이하는 저장 권한이 있어야 공개 폴더에 쓸 수 있다 — 없으면 조용히 건너뛴다.
     */
    private void copyToGallery(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return;
        }
        String name = "파크야디지북_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.KOREA).format(new Date())
                + ".jpg";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/파크야디지북");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri item = getContentResolver().insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (item == null) {
                    return;
                }
                OutputStream out = null;
                try {
                    out = getContentResolver().openOutputStream(item);
                    if (out == null) {
                        throw new IOException("no stream");
                    }
                    out.write(raw);
                    out.flush();
                } catch (Exception e) {
                    try {
                        getContentResolver().delete(item, null, null);
                    } catch (Exception ignored) {
                    }
                    return;
                } finally {
                    if (out != null) {
                        try {
                            out.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(item, done, null, null);
                return;
            }
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "파크야디지북");
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                return;
            }
            FileOutputStream out = new FileOutputStream(uniqueFile(dir, name));
            try {
                out.write(raw);
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static int exifRotation(byte[] raw) {
        try {
            ExifInterface ex = new ExifInterface(new ByteArrayInputStream(raw));
            int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Exception ignored) {
        }
        return 0;
    }

    /** 메모리를 아끼며 원본을 읽는다 — 긴 변이 목표의 두 배를 넘지 않게 샘플링 */
    private static Bitmap decodeBounded(byte[] raw, int maxSide) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        int sample = 1;
        int longSide = Math.max(bounds.outWidth, bounds.outHeight);
        while (longSide > 0 && longSide / sample > maxSide * 2) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
    }

    /** 회전을 바로잡고 긴 변을 maxSide 로 줄인다. 바꿀 것이 없으면 원본을 그대로 돌려준다. */
    private static Bitmap orientAndScale(Bitmap src, int rot, int maxSide) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= 0 || h <= 0) {
            return src;
        }
        int longSide = Math.max(w, h);
        float scale = longSide > maxSide ? (float) maxSide / longSide : 1f;
        if (rot == 0 && Math.abs(scale - 1f) < 0.001f) {
            return src;
        }
        Matrix m = new Matrix();
        m.postScale(scale, scale);
        if (rot != 0) {
            m.postRotate(rot);
        }
        try {
            Bitmap out = Bitmap.createBitmap(src, 0, 0, w, h, m, true);
            return out == null ? src : out;
        } catch (Exception e) {
            return src;
        }
    }

    private static String toJpegDataUrl(Bitmap bmp, int quality) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw new IOException("compress failed");
            }
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        String b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        return "data:image/jpeg;base64," + b64;
    }

    /** 다음에 열 페이지에도 건네도록 사진을 캐시 파일에 남긴다(화면이 다시 열려도 잃지 않게) */
    private void setPendingPhoto(String dataUrl) {
        synchronized (photoLock) {
            pendingPhotoDataUrl = dataUrl;
            File f = pendingPhotoFile();
            if (dataUrl == null) {
                try {
                    if (f.exists()) {
                        f.delete();
                    }
                } catch (Exception ignored) {
                }
                return;
            }
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(f);
                out.write(dataUrl.getBytes("UTF-8"));
                out.flush();
            } catch (Exception ignored) {
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    /** 보류 사진을 비운다(페이지가 가져갔거나 넘겼을 때). */
    private void clearPendingPhoto() {
        synchronized (photoLock) {
            pendingPhotoDataUrl = null;
            try {
                File f = pendingPhotoFile();
                if (f.exists()) {
                    f.delete();
                }
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 페이지가 사진을 가져간다(AndroidBridge.consumePendingPhoto).
     * 값은 한 번만 나간다 — 신호와 폴링이 겹쳐도 같은 사진이 두 칸에 들어가지 않는다.
     */
    private String consumePendingPhoto() {
        synchronized (photoLock) {
            String url = pendingPhotoDataUrl;
            if (url == null) {
                url = readPendingPhotoFile();
            }
            pendingPhotoDataUrl = null;
            try {
                File f = pendingPhotoFile();
                if (f.exists()) {
                    f.delete();
                }
            } catch (Exception ignored) {
            }
            if (url != null && !url.startsWith("data:image/")) {
                return null;
            }
            return url;
        }
    }

    private File pendingPhotoFile() {
        return new File(getCacheDir(), PENDING_PHOTO_FILE);
    }

    private String readPendingPhotoFile() {
        File f = pendingPhotoFile();
        if (f == null || !f.exists()) {
            return null;
        }
        FileInputStream in = null;
        try {
            long len = f.length();
            if (len <= 0 || len > 4L * 1024 * 1024) {
                return null;
            }
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) len];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) {
                off += n;
            }
            String s = new String(buf, 0, off, "UTF-8");
            return s.startsWith("data:image/") ? s : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * 찍은 사진을 페이지에 건넨다. 먼저 「준비됐다」는 짧은 신호만 보내고
     * (페이지가 AndroidBridge.consumePendingPhoto 로 직접 가져간다 — 큰 data URL 을
     * evaluateJavascript 로 밀어 넣지 않아도 된다), 신호를 받을 페이지가 아니면
     * 예전처럼 __apkReceivePhoto(dataUrl) 로 직접 넣는다. 페이지가 늦으면 조금 있다 다시.
     */
    private void deliverPendingPhoto() {
        final WebView view = web;
        if (view == null || !pageReady) {
            return;
        }
        final String dataUrl;
        synchronized (photoLock) {
            if (pendingPhotoDataUrl == null) {
                pendingPhotoDataUrl = readPendingPhotoFile();
            }
            dataUrl = pendingPhotoDataUrl;
        }
        if (dataUrl == null) {
            return;
        }
        view.evaluateJavascript(NOTIFY_JS, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if ("2".equals(value)) {
                    /* 페이지가 직접 가져갔다 */
                    synchronized (photoLock) {
                        if (dataUrl.equals(pendingPhotoDataUrl)) {
                            clearPendingPhoto();
                        }
                    }
                    deliverTries = 0;
                    return;
                }
                /* 신호가 0 이어도 페이지가 그사이 직접 가져갔을 수 있다(화면이 다시 보인 때).
                   보류가 이미 비었으면 직접 전달하지 않는다 — 같은 사진이 두 번 들어가는 것을 막는다. */
                synchronized (photoLock) {
                    if (pendingPhotoDataUrl == null || !dataUrl.equals(pendingPhotoDataUrl)) {
                        deliverTries = 0;
                        return;
                    }
                }
                pushPendingPhoto(dataUrl);
            }
        });
    }

    /** 신호를 이해하는 페이지가 아닐 때 — data URL 을 직접 넣는 예전 길. */
    private void pushPendingPhoto(final String dataUrl) {
        final WebView view = web;
        if (view == null || !pageReady || dataUrl == null) {
            return;
        }
        String js;
        try {
            js = "(window.__apkReceivePhoto&&window.__apkReceivePhoto("
                    + JSONObject.quote(dataUrl) + "))?1:0";
        } catch (Exception e) {
            return;
        }
        view.evaluateJavascript(js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                if ("1".equals(value)) {
                    /* 페이지가 받았다 — 보류분과 캐시 파일을 비운다 */
                    synchronized (photoLock) {
                        if (dataUrl.equals(pendingPhotoDataUrl)) {
                            clearPendingPhoto();
                        }
                    }
                    deliverTries = 0;
                    return;
                }
                retryDeliverLater();
            }
        });
    }

    /** 페이지가 아직 준비되지 않았거나 받지 못했다 — 잠시 뒤 다시. */
    private void retryDeliverLater() {
        if (deliverTries < 12) {
            deliverTries++;
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    deliverPendingPhoto();
                }
            }, 400);
        }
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
         * 「사진 찍기」 — 페이지가 곤바로 카메라를 열게 한다.
         * input(capture) 만으로는 기기·WebView 에 따라 capture 가 무시되어 앨범이 열리거나,
         * 카메라가 사진을 돌려주지 못하는 경우가 있어 페이지가 이 길을 먼저 부른다.
         * 열지 못하면 false — 페이지는 예전처럼 input 을 누른다.
         */
        @JavascriptInterface
        public boolean openCamera() {
            final boolean[] result = new boolean[]{false};
            Runnable job = new Runnable() {
                @Override
                public void run() {
                    try {
                        /* 이 길로 들어왔으면 파일 선택 콜백은 더 쓰지 않는다 */
                        if (fileCallback != null) {
                            fileCallback.onReceiveValue(null);
                            fileCallback = null;
                        }
                        result[0] = launchCamera();
                    } catch (Exception e) {
                        result[0] = false;
                    }
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                job.run();
                return result[0];
            }
            /* JS 스레드에서 불렸다 — 화면 스레드에서 열고 답이 올 때까지 잠깐 기다린다 */
            final CountDownLatch latch = new CountDownLatch(1);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        job.run();
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return result[0];
        }

        /**
         * 찍은 사진을 가져간다(pull). Java 가 만들어 둔 JPEG data URL 을 돌려주고
         * 준비된 값을 비운다 — 같은 사진이 두 번 들어가지 않는다. 없으면 null.
         */
        @JavascriptInterface
        public String consumePendingPhoto() {
            try {
                return MainActivity.this.consumePendingPhoto();
            } catch (Exception e) {
                return null;
            }
        }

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

        /**
         * v1.25 — 스코어표로 바로 전환한다.
         * · 스코어표 앱이 설치돼 있으면 그 앱의 실행 화면을 앞으로 꺼낸다
         *   (getLaunchIntentForPackage + FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_REORDER_TO_FRONT).
         * · 없으면 fallbackUrl(스코어표 웹앱 주소)을 브라우저로 연다.
         * · 안드로이드 11+ 에서는 매니페스트의 <queries><package android:name="…"/></queries> 가
         *   있어야 설치된 다른 앱을 찾을 수 있다.
         * · 화면이 없을 때만 false — 그때는 안내 토스트가 이미 떠 있다.
         */
        @JavascriptInterface
        public boolean openApp(final String pkg, final String fallbackUrl) {
            final boolean[] result = new boolean[]{false};
            Runnable job = new Runnable() {
                @Override
                public void run() {
                    try {
                        String p = pkg == null ? "" : pkg.trim();
                        if (!p.isEmpty()) {
                            Intent launch = getPackageManager().getLaunchIntentForPackage(p);
                            if (launch != null) {
                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                                startActivity(launch);
                                result[0] = true;
                                return;
                            }
                        }
                        result[0] = openWebFallback(fallbackUrl,
                                "스코어표 앱이 없어서 웹으로 열어요", "스코어표를 열지 못했어요");
                    } catch (Exception e) {
                        result[0] = openWebFallback(fallbackUrl,
                                "스코어표 앱이 없어서 웹으로 열어요", "스코어표를 열지 못했어요");
                    }
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                job.run();
                return result[0];
            }
            /* JS 스레드에서 불렸다 — 화면 스레드에서 열고 답이 올 때까지 잠깐 기다린다 */
            final CountDownLatch latch = new CountDownLatch(1);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        job.run();
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                latch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            return result[0];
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

    /**
     * 상대 앱이 없을 때 — fallbackUrl(웹앱 주소)을 브라우저로 연다.
     * 열었으면 okToast 를, 못 열면 failToast 를 띄우고 그 결과를 돌려준다.
     */
    private boolean openWebFallback(String url, String okToast, String failToast) {
        try {
            String u = url == null ? "" : url.trim();
            if (!u.isEmpty()) {
                Intent web = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(web);
                if (okToast != null && !okToast.isEmpty()) {
                    showToast(okToast);
                }
                return true;
            }
        } catch (Exception ignored) {
        }
        if (failToast != null && !failToast.isEmpty()) {
            showToast(failToast);
        }
        return false;
    }

    private void showToast(final String message) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
    }
}
