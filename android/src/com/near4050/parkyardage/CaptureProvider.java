package com.near4050.parkyardage;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 카메라 앱이 찍은 사진을 담을 자리 — 앱 안에서만 쓰는 작은 ContentProvider.
 *
 * 왜 필요한가:
 *   MediaStore 에 빈 사진 자리(IS_PENDING=1)를 만들어 그 content:// 주소를 카메라에 넘기면,
 *   삼성 등 일부 기기의 카메라 앱이 그 자리에 쓰기를 거부하거나 빈 파일로 돌아오는 일이 있다.
 *   (안드로이드 10+ 의 MediaStore 잠금과 카메라 앱의 저장 방식이 맞물리지 않는 경우)
 *   대신 앱 캐시 폴더의 빈 .jpg 파일을 이 Provider 를 통해 content:// 로 내주면,
 *   저장 권한(WRITE_EXTERNAL_STORAGE)도, MediaStore 잠금도 거치지 않고
 *   안드로이드 9~15 어느 기기·카메라 앱에서나 사진이 그대로 기록된다.
 *
 * 구조: content://com.near4050.parkyardage.capture/cap_<시각>.jpg
 *   → 파일: <앱 캐시>/captures/cap_<시각>.jpg
 *   exported="false" 이므로 다른 앱은 이 주소를 스스로 열 수 없고,
 *   카메라 앱에는 Intent 에 실린 임시 허가(FLAG_GRANT_WRITE/READ_URI_PERMISSION)로만 열린다.
 */
public class CaptureProvider extends ContentProvider {

    public static final String AUTHORITY = "com.near4050.parkyardage.capture";
    /** 찍은 사진이 잠시 머무는 폴더 이름 (앱 캐시 아래) */
    public static final String DIR = "captures";

    /** 이 Provider 가 내주는 주소 — 파일 이름만 쓴다. */
    public static Uri uriFor(File file) {
        return Uri.parse("content://" + AUTHORITY + "/" + Uri.encode(file.getName()));
    }

    /** 그 주소가 가리키는 캐시 파일. 주소가 이상하면 null. */
    public static File fileFor(Context context, Uri uri) {
        if (context == null || uri == null) {
            return null;
        }
        String name = uri.getLastPathSegment();
        if (name == null) {
            return null;
        }
        name = name.trim();
        if (name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.contains("..") || name.startsWith(".")) {
            return null;
        }
        File dir = new File(context.getCacheDir(), DIR);
        return new File(dir, name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = fileFor(getContext(), uri);
        if (file == null) {
            throw new FileNotFoundException("bad capture uri: " + uri);
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new FileNotFoundException("no capture dir");
        }
        int flags;
        if ("r".equals(mode)) {
            flags = ParcelFileDescriptor.MODE_READ_ONLY;
        } else if ("w".equals(mode) || "wt".equals(mode)) {
            /* 카메라는 대개 "w" 로 연다 — 빈 파일에 처음부터 쓰도록 잘라 준다 */
            flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        } else {
            flags = ParcelFileDescriptor.MODE_READ_WRITE
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        }
        return ParcelFileDescriptor.open(file, flags);
    }

    /**
     * 카메라 앱이 파일 이름·크기를 물어볼 때 답한다.
     * (EXTRA_OUTPUT 을 content:// 로 받은 카메라 앱 중에는 query 부터 하는 경우가 있다)
     */
    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File file = fileFor(getContext(), uri);
        if (file == null) {
            return null;
        }
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String col = cols[i];
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(col)) {
                row[i] = file.exists() ? file.length() : 0L;
            } else {
                row[i] = null;
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "image/jpeg";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        File file = fileFor(getContext(), uri);
        if (file == null) {
            return 0;
        }
        return file.delete() ? 1 : 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
