package com.sonyericsson.cameracommon.contentsview;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import com.sonyericsson.android.camera.util.CamLog;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class ThumbnailFactory {
    private static final int MAX_NUM_PIXELS_MICRO_THUMBNAIL = 19200;
    public static final String TAG = "ThumbnailFactory";
    public static final int TARGET_SIZE_MICRO_THUMBNAIL = 96;
    private static final int UNCONSTRAINED = -1;

    // 優化（非原版行為）：存檔時就在背景把 JPEG 縮小解碼，和寫檔、寫 MediaStore 同時進行。
    // 縮圖仍然等存檔完成、DataLoader 來要時才顯示，只是不必再從檔案重新解碼。
    private static final int PREFETCH_MAX_ENTRIES = 4;
    private static final long PREFETCH_WAIT_MS = 1000;
    private static final Map<String, Future<Bitmap>> sPrefetched = new LinkedHashMap<>();
    private static ExecutorService sPrefetchExecutor;

    // 優化（非原版行為）：在存檔執行緒呼叫。複製一份 JPEG（來源 ByteBuffer 存完就會關閉），
    // 再交給背景執行緒解碼。不改動來源 buffer 的 position。
    public static void prefetchPhotoThumbnail(String path, ByteBuffer buffer, byte[] data) {
        if (path == null) {
            return;
        }
        final byte[] jpeg;
        try {
            if (data != null) {
                jpeg = data;
            } else if (buffer != null) {
                ByteBuffer dup = buffer.duplicate();
                jpeg = new byte[dup.remaining()];
                dup.get(jpeg);
            } else {
                return;
            }
        } catch (OutOfMemoryError | RuntimeException e) {
            CamLog.w("prefetchPhotoThumbnail() copy failed: " + e);
            return;
        }
        synchronized (sPrefetched) {
            if (sPrefetchExecutor == null) {
                sPrefetchExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "ThumbPrefetch");
                    t.setPriority(Thread.NORM_PRIORITY);
                    return t;
                });
            }
            Future<Bitmap> future = sPrefetchExecutor.submit(() -> decodeMicroSource(jpeg));
            sPrefetched.remove(path);
            sPrefetched.put(path, future);
            while (sPrefetched.size() > PREFETCH_MAX_ENTRIES) {
                String oldest = sPrefetched.keySet().iterator().next();
                sPrefetched.remove(oldest).cancel(false);
            }
        }
    }

    // 優化（非原版行為）：存檔失敗時丟掉預先解碼的結果
    public static void discardPrefetchedThumbnail(String path) {
        if (path == null) {
            return;
        }
        synchronized (sPrefetched) {
            Future<Bitmap> future = sPrefetched.remove(path);
            if (future != null) {
                future.cancel(false);
            }
        }
    }

    // 優化（非原版行為）：取出預先解碼的結果；沒有、逾時或失敗時回傳 null，改走原本從檔案解碼的路徑
    private static Bitmap takePrefetchedThumbnail(String path) {
        if (path == null) {
            return null;
        }
        Future<Bitmap> future;
        synchronized (sPrefetched) {
            future = sPrefetched.remove(path);
        }
        if (future == null) {
            return null;
        }
        try {
            Bitmap bitmap = future.get(PREFETCH_WAIT_MS, TimeUnit.MILLISECONDS);
            if (CamLog.DEBUG) {
                CamLog.d("createMicroThumbnail() use prefetched thumbnail: " + path);
            }
            return bitmap;
        } catch (Exception e) {
            future.cancel(false);
            CamLog.w("createMicroThumbnail() prefetched thumbnail unavailable: " + e);
            return null;
        }
    }

    // 優化（非原版行為）：與 decodeBitmapFromUri() 相同的取樣規則，只是來源改成記憶體中的 JPEG
    private static Bitmap decodeMicroSource(byte[] jpeg) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            return null;
        }
        options.inSampleSize = computeSampleSize(options, TARGET_SIZE_MICRO_THUMBNAIL, MAX_NUM_PIXELS_MICRO_THUMBNAIL);
        options.inJustDecodeBounds = false;
        options.inDither = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
    }

    public static Bitmap createMicroThumbnail(Context context, com.sonyericsson.cameracommon.contentsview.contents.Content.ContentInfo contentInfo) {
        Bitmap bitmap;
        if (CamLog.VERBOSE) {
            CamLog.d("createMicroThumbnail(type:" + contentInfo.mType + ",id;" + contentInfo.mId + ",data:" + contentInfo.mOriginalPath + ")");
        }
        Bitmap bitmap2 = null;
        try {
            int i = contentInfo.mType;
            if (i == 1 || i == 3) {
                // 優化（非原版行為）：先用存檔時預先解碼的結果
                bitmap = takePrefetchedThumbnail(contentInfo.mOriginalPath);
                if (bitmap == null) {
                    bitmap = decodeBitmapFromUri(context, contentInfo.mOriginalUri);
                }
                if (bitmap == null) {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = 1;
                    options.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(contentInfo.mOriginalPath, options);
                    if (options.mCancel || options.outWidth == -1 || options.outHeight == -1) {
                        return null;
                    }
                    options.inSampleSize = computeSampleSize(options, TARGET_SIZE_MICRO_THUMBNAIL, MAX_NUM_PIXELS_MICRO_THUMBNAIL);
                    options.inJustDecodeBounds = false;
                    options.inDither = false;
                    options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    bitmap = BitmapFactory.decodeFile(contentInfo.mOriginalPath, options);
                }
            } else if (i == 2) {
                bitmap = (context == null || contentInfo.mOriginalUri == null) ? null : createVideoThumbnail(context, contentInfo.mOriginalUri);
                if (bitmap == null) {
                    bitmap = createVideoThumbnail(contentInfo.mOriginalPath);
                }
            } else {
                CamLog.e("createMicroThumbnail() wrong type:" + contentInfo.mType);
                bitmap = null;
            }
            if (bitmap != null) {
                bitmap2 = android.media.ThumbnailUtils.extractThumbnail(bitmap, TARGET_SIZE_MICRO_THUMBNAIL, TARGET_SIZE_MICRO_THUMBNAIL);
                bitmap.recycle();
            }
        } catch (Exception e) {
            CamLog.e("createMicroThumbnail() got exception ex :" + e);
        } catch (OutOfMemoryError e2) {
            CamLog.e(e2.toString());
        }
        if (bitmap2 == null) {
            CamLog.e("createMicroThumbnail() can't create a Micro thumbnail.");
            return null;
        }
        return rotateThumbnail(bitmap2, contentInfo.mOrientation);
    }

    private static Bitmap decodeBitmapFromUri(Context context, Uri uri) {
        if (context == null || uri == null) {
            return null;
        }
        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) {
                return null;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor(), null, options);
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                return null;
            }
            options.inSampleSize = computeSampleSize(options, TARGET_SIZE_MICRO_THUMBNAIL, MAX_NUM_PIXELS_MICRO_THUMBNAIL);
            options.inJustDecodeBounds = false;
            options.inDither = false;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor(), null, options);
        } catch (Exception e) {
            CamLog.e("decodeBitmapFromUri() decode failed for uri:" + uri + ", ex:" + e);
            return null;
        }
    }

    public static boolean tryCreateThumbnail(String str) {
        if (CamLog.VERBOSE) {
            CamLog.d("tryCreateThumbnail(" + str + ")");
        }
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 1;
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(str, options);
            if (!options.mCancel && options.outWidth != -1) {
                if (options.outHeight != -1) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            CamLog.e("createMicroThumbnail() : ", e);
            return false;
        }
    }

    private static Bitmap rotateThumbnail(Bitmap bitmap, int i) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (i == 0) {
            return bitmap;
        }
        try {
            Matrix matrix = new Matrix();
            matrix.setRotate(i, width / 2.0f, height / 2.0f);
            Bitmap bitmapCreateBitmap = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, false);
            bitmap.recycle();
            return bitmapCreateBitmap;
        } catch (IllegalArgumentException unused) {
            CamLog.e("IllegalArgumentException : width = " + width + ", height = " + height);
            return bitmap;
        } catch (Exception unused2) {
            CamLog.e("Exception : width = " + width + ", height = " + height);
            return bitmap;
        }
    }

    public static Bitmap createVideoThumbnail(String str) {
        MediaMetadataRetriever mediaMetadataRetriever = new MediaMetadataRetriever();
        try {
            try {
                mediaMetadataRetriever.setDataSource(str);
                Bitmap frameAtTime = mediaMetadataRetriever.getFrameAtTime(-1L);
                try {
                    mediaMetadataRetriever.release();
                    return frameAtTime;
                } catch (Exception unused) {
                    CamLog.e("Ignore failures while cleaning up.");
                    return frameAtTime;
                }
            } catch (IllegalArgumentException unused2) {
                CamLog.e("Assume this is a corrupt video file.");
                return null;
            } catch (RuntimeException unused3) {
                CamLog.e("Assume this is a corrupt video file.");
                return null;
            }
        } finally {
            try {
                mediaMetadataRetriever.release();
            } catch (Exception unused4) {
                CamLog.e("Ignore failures while cleaning up.");
            }
        }
    }

    public static Bitmap createVideoThumbnail(Context context, Uri uri) {
        MediaMetadataRetriever mediaMetadataRetriever = new MediaMetadataRetriever();
        try {
            try {
                mediaMetadataRetriever.setDataSource(context, uri);
                Bitmap frameAtTime = mediaMetadataRetriever.getFrameAtTime(-1L);
                try {
                    mediaMetadataRetriever.release();
                    return frameAtTime;
                } catch (Exception unused) {
                    CamLog.e("Ignore failures while cleaning up.");
                    return frameAtTime;
                }
            } catch (IllegalArgumentException unused2) {
                CamLog.e("Assume this is a corrupt video file.");
                return null;
            } catch (RuntimeException unused3) {
                CamLog.e("Assume this is a corrupt video file.");
                return null;
            }
        } finally {
            try {
                mediaMetadataRetriever.release();
            } catch (Exception unused4) {
                CamLog.e("Ignore failures while cleaning up.");
            }
        }
    }

    public static Bitmap createVideoThumbnail(Context context, Uri uri, int i) {
        return rotateThumbnail(createVideoThumbnail(context, uri), i);
    }

    private static int computeSampleSize(BitmapFactory.Options options, int i, int i2) {
        int iComputeInitialSampleSize = computeInitialSampleSize(options, i, i2);
        if (iComputeInitialSampleSize > 8) {
            return 8 * ((iComputeInitialSampleSize + 7) / 8);
        }
        int i3 = 1;
        while (i3 < iComputeInitialSampleSize) {
            i3 <<= 1;
        }
        return i3;
    }

    private static int computeInitialSampleSize(BitmapFactory.Options options, int i, int i2) {
        int iMin;
        double d = options.outWidth;
        double d2 = options.outHeight;
        int iCeil = i2 == -1 ? 1 : (int) Math.ceil(Math.sqrt((d * d2) / i2));
        if (i == -1) {
            iMin = 128;
        } else {
            double d3 = i;
            iMin = (int) Math.min(Math.floor(d / d3), Math.floor(d2 / d3));
        }
        if (iMin < iCeil) {
            return iCeil;
        }
        if (i2 == -1 && i == -1) {
            return 1;
        }
        return i == -1 ? iCeil : iMin;
    }
}
