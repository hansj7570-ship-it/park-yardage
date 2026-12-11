package com.near4050.parkyardage;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
import java.util.HashMap;
import java.util.Map;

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
 * · 사진 고르기에서 「사진 찍기」(<input type="file" accept="image/*" capture="environment">)를
 *   고르면 파일 선택 창 대신 카메라(MediaStore.ACTION_IMAGE_CAPTURE)를 바로 연다.
 *   찍은 사진은 우리 앱이 만든 content:// 자리에 저장되고(갤러리 Pictures/파크야디지북),
 *   1.13 부터는 그 파일을 Java 가 직접 읽어 EXIF 회전을 맞추고 긴 변 960px JPEG 로 줄여
 *   window.__apkReceivePhoto(dataUrl) 로 페이지에 넣는다. 파일 선택 콜백이 사진을 싣지
 *   못하는 기기·카메라 앱에서도 사진이 반드시 들어가게 하려는 길이다(콜백도 함께 닫는다).
 * · 1.11 부터 이 앱은 「파크 야디지북」 하나만 담는다(스코어표는 별도 앱).
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/index.html";
    private static final int REQ_FILE = 1001;
    private static final int REQ_LEGACY_WRITE = 1002;
    private static final int REQ_CAPTURE = 1003;
    private static final int REQ_CAPTURE_PERM = 1004;

    /* 카메라로 찍은 사진을 페이지에 넣을 때의 크기 */
    private static final int PHOTO_MAX_SIDE = 960;
    private static final int PHOTO_SMALL_SIDE = 720;
    /* evaluateJavascript 로 넘기기 좋은 data URL 길이(넘으면 한 단계 더 줄인다) */
    private static final int PHOTO_URL_LIMIT = 600000;

    private static final String PREFS = "yardage_capture";
    private static final String PREF_CAPTURE_URI = "capture_uri";
    private static final String STATE_CAPTURE_URI = "cameraOutputUri";
    private static final String PENDING_PHOTO_FILE = "yardage_pending_photo.txt";

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    /* 카메라로 찍은 사진이 저장될 자리 (content://) */
    private Uri cameraOutputUri;
    /* 권한을 기다리는 동안 「찍기」 요청을 기억한다 */
    private boolean captureWanted;
    /* Java 가 만들어 둔 사진 data URL — 페이지가 준비되면 __apkReceivePhoto 로 넘긴다 */
    private String pendingPhotoDataUrl;
    private boolean pageReady;
    private int deliverTries;   /* 페이지가 아직 준비되지 않았을 때 다시 시도한 횟수 */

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

        /* 카메라 앱을 다녀오는 사이 이 화면이 다시 만들어져도 찍던 자리를 잊지 않는다 */
        if (savedInstanceState != null) {
            String kept = savedInstanceState.getString(STATE_CAPTURE_URI);
            if (kept != null && !kept.isEmpty()) {
                try {
                    cameraOutputUri = Uri.parse(kept);
                } catch (Exception ignored) {
                }
            }
        }
        if (cameraOutputUri == null) {
            String kept = prefs().getString(PREF_CAPTURE_URI, null);
            if (kept != null && !kept.isEmpty()) {
                try {
                    cameraOutputUri = Uri.parse(kept);
                } catch (Exception ignored) {
                }
            }
        }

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
            /* 화면이 다시 만들어져도 카메라가 채울 자리를 잃지 않게 저장해 둔다 */
            prefs().edit().putString(PREF_CAPTURE_URI, cameraOutputUri.toString()).apply();
            intent.putExtra(MediaStore.EXTRA_OUTPUT, cameraOutputUri);
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, REQ_CAPTURE);
            return true;
        } catch (android.content.ActivityNotFoundException e) {
            /* 카메라 앱이 없는 폰 — 파일 선택으로 물러난다 */
            cameraOutputUri = null;
            prefs().edit().remove(PREF_CAPTURE_URI).apply();
            return false;
        } catch (Exception e) {
            cameraOutputUri = null;
            prefs().edit().remove(PREF_CAPTURE_URI).apply();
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
            prefs().edit().remove(PREF_CAPTURE_URI).apply();
            if (resultCode == Activity.RESULT_OK && shot != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.Images.Media.IS_PENDING, 0);
                        getContentResolver().update(shot, done, null, null);
                    } catch (Exception ignored) {
                    }
                }
                /* 파일 콜백에 기대지 않고, 찍은 사진을 Java 가 직접 읽어 페이지에 넣는다 */
                String dataUrl = null;
                try {
                    dataUrl = shotDataUrl(shot);
                } catch (Exception e) {
                    dataUrl = null;
                }
                if (dataUrl != null) {
                    if (fileCallback != null) {
                        fileCallback.onReceiveValue(null);
                        fileCallback = null;
                    }
                    writePendingPhoto(dataUrl);
                    deliverTries = 0;
                    deliverPendingPhoto();
                    return;
                }
                /* Java 가 사진을 읽지 못하면 예전처럼 주소를 그대로 넘긴다 */
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(new Uri[]{shot});
                    fileCallback = null;
                    return;
                }
                showToast("사진을 받지 못했어요 · 앨범에서 골라 주세요");
                return;
            }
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
     * 찍은 사진을 읽어 EXIF 회전을 바로잡고 긴 변을 줄인 JPEG data URL 로 만든다.
     * 페이지는 이 값을 받아 지금 보고 있는 사진 칸에 넣는다(압축·저장은 페이지가 그대로 한다).
     */
    private String shotDataUrl(Uri uri) throws IOException {
        byte[] raw = readAll(uri);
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

    private byte[] readAll(Uri uri) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("no stream");
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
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
    private void writePendingPhoto(String dataUrl) {
        pendingPhotoDataUrl = dataUrl;
        File f = pendingPhotoFile();
        if (dataUrl == null) {
            try {
                f.delete();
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

    /** 페이지의 window.__apkReceivePhoto(dataUrl) 로 사진을 넣는다. 페이지가 늦으면 조금 있다 다시. */
    private void deliverPendingPhoto() {
        final WebView view = web;
        if (view == null || !pageReady) {
            return;
        }
        if (pendingPhotoDataUrl == null) {
            pendingPhotoDataUrl = readPendingPhotoFile();
        }
        if (pendingPhotoDataUrl == null) {
            return;
        }
        final String dataUrl = pendingPhotoDataUrl;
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
                    if (dataUrl.equals(pendingPhotoDataUrl)) {
                        writePendingPhoto(null);
                    }
                    return;
                }
                /* 페이지가 아직 준비되지 않았거나 받지 못했다 — 잠시 뒤 다시 */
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
        });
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
