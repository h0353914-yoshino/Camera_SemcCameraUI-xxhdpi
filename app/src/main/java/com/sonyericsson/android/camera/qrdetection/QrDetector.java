package com.sonyericsson.android.camera.qrdetection;

import android.graphics.Rect;
import android.os.Handler;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.ResultPoint;
import com.google.zxing.ResultPointCallback;
import com.google.zxing.common.HybridBinarizer;
import com.sonyericsson.android.camera.device.ImageRetriever;
import com.sonyericsson.android.camera.util.BackgroundWorker;
import com.sonyericsson.android.camera.util.CamLog;
import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;

public class QrDetector {
    private static final long GET_FRAME_INTERVAL_MILLIS = 500;
    public static final String TAG = "QrDetector";
    // 優化（非原版行為）：解碼改在鎖外進行，旗標改為 volatile
    private volatile boolean mIsStarted = false;
    // 優化（非原版行為）：每次開始/停止偵測遞增，用來丟棄過期的解碼結果
    private volatile int mGeneration = 0;
    // 優化（非原版行為）：解碼器只在工作執行緒使用，建立一次後重複使用
    private MultiFormatReader mReader;
    private ImageRetriever mImageRetriever;
    private int mImageWidth;
    private int mImageHeight;
    private byte[] mYuvBytes;
    private Result mScanResult;
    private final Object mBytesLock = new Object();
    private final QrDetectionController.QrDetectResultListener mListener;
    private final Handler mResultScheduler;
    private final BackgroundWorker mWorker;

    private final Runnable mGetFrameTask = new Runnable() { // from class: com.sonyericsson.android.camera.qrdetection.QrDetector.1
        @Override // java.lang.Runnable
        public void run() {
            synchronized (QrDetector.this.mBytesLock) {
                if (QrDetector.this.mIsStarted) {
                    QrDetector.this.mImageRetriever.registerPreviewStreamingCallback(
                            QrDetector.this.mImageCallback, QrDetector.this.mWorker.getHandler());
                    if (CamLog.VERBOSE) {
                        CamLog.d("Get frame requested");
                    }
                }
            }
        }
    };

    private final ImageRetriever.OnImageRetrieverCallback mImageCallback = new ImageRetriever.OnImageRetrieverCallback() { // from class: com.sonyericsson.android.camera.qrdetection.QrDetector.2
        @Override // com.sonyericsson.android.camera.device.ImageRetriever.OnImageRetrieverCallback
        public void onRetrieved(ByteBuffer byteBuffer, int i, Rect rect) {
            synchronized (QrDetector.this.mBytesLock) {
                if (QrDetector.this.mIsStarted) {
                    if (byteBuffer != null && i == 17) {
                        QrDetector.this.mImageRetriever.unregisterPreviewStreamingCallback(this);
                        QrDetector.this.postDetect(rect.width(), rect.height(), byteBuffer);
                    }
                }
            }
        }
    };

    private final ResultPointCallback mResultPointCallback = new ResultPointCallback() { // from class: com.sonyericsson.android.camera.qrdetection.QrDetector.3
        @Override // com.google.zxing.ResultPointCallback
        public void foundPossibleResultPoint(ResultPoint resultPoint) {
        }
    };

    public QrDetector(QrDetectionController.QrDetectResultListener qrDetectResultListener, Handler handler) {
        this.mListener = qrDetectResultListener;
        this.mResultScheduler = handler;
        try {
            this.mWorker = new BackgroundWorker(TAG);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Failed to start qr detector worker", e);
        }
    }

    public void startDetect(ImageRetriever imageRetriever) {
        synchronized (this.mBytesLock) {
            this.mImageRetriever = imageRetriever;
            this.mScanResult = null;
            this.mIsStarted = true;
            this.mGeneration++;
        }
        postGetFrame();
    }

    public void stopDetect() {
        this.mWorker.getHandler().removeCallbacks(this.mGetFrameTask);
        synchronized (this.mBytesLock) {
            if (this.mImageRetriever != null) {
                this.mImageRetriever.unregisterPreviewStreamingCallback(this.mImageCallback);
            }
            this.mImageRetriever = null;
            this.mIsStarted = false;
            this.mGeneration++;
        }
    }

    public boolean isStarted() {
        return this.mIsStarted;
    }

    public void release() {
        // 優化（非原版行為）：不在呼叫端等待進行中的解碼結束
        this.mWorker.quitWithoutWait();
    }

    /* JADX INFO: Access modifiers changed from: private */
    private void postGetFrame() {
        if (this.mScanResult == null) {
            // 優化（非原版行為）：偵測器會重複使用，先移除舊排程避免出現兩條取像迴圈
            this.mWorker.getHandler().removeCallbacks(this.mGetFrameTask);
            this.mWorker.getHandler().postDelayed(this.mGetFrameTask, GET_FRAME_INTERVAL_MILLIS);
            if (CamLog.VERBOSE) {
                CamLog.d("Get frame posted with delay: " + GET_FRAME_INTERVAL_MILLIS);
            }
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    private void postDetect(int i, int i2, ByteBuffer byteBuffer) {
        this.mWorker.getHandler().post(new DetectRunnable(i, i2, byteBuffer));
        if (CamLog.VERBOSE) {
            CamLog.d("detection posted");
        }
    }

    private Result Detect(byte[] bArr) {
        PlanarYUVLuminanceSource planarYUVLuminanceSource = new PlanarYUVLuminanceSource(bArr, this.mImageWidth,
                this.mImageHeight, 0, 0, this.mImageWidth, this.mImageHeight, false);
        try {
            return detectResultFromSource(planarYUVLuminanceSource);
        } catch (Exception unused) {
            try {
                return detectResultFromSource(planarYUVLuminanceSource.invert());
            } catch (Exception unused2) {
                return null;
            }
        }
    }

    private Result detectResultFromSource(com.google.zxing.LuminanceSource luminanceSource) throws NotFoundException {
        if (this.mReader == null) {
            Map<DecodeHintType, Object> enumMap = new EnumMap<>(DecodeHintType.class);
            enumMap.put(DecodeHintType.POSSIBLE_FORMATS, EnumSet.of(BarcodeFormat.QR_CODE));
            enumMap.put(DecodeHintType.NEED_RESULT_POINT_CALLBACK, this.mResultPointCallback);
            this.mReader = new MultiFormatReader();
            this.mReader.setHints(enumMap);
        }
        try {
            return this.mReader.decodeWithState(new BinaryBitmap(new HybridBinarizer(luminanceSource)));
        } finally {
            this.mReader.reset();
        }
    }

    private class DetectRunnable implements Runnable {
        private final int height;
        private final ByteBuffer mYuvBuffer;
        private final int width;

        DetectRunnable(int i, int i2, ByteBuffer byteBuffer) {
            this.width = i;
            this.height = i2;
            this.mYuvBuffer = byteBuffer;
        }

        @Override // java.lang.Runnable
        public void run() {
            if (!QrDetector.this.mIsStarted) {
                return;
            }
            if (CamLog.VERBOSE) {
                CamLog.d("Starting QR detection");
            }
            // 優化（非原版行為）：鎖內只複製影格，解碼在鎖外，避免 stopDetect() 被解碼時間卡住
            final int generation;
            byte[] frame = null;
            synchronized (QrDetector.this.mBytesLock) {
                generation = QrDetector.this.mGeneration;
                if (QrDetector.this.mImageWidth != this.width || QrDetector.this.mImageHeight != this.height
                        || QrDetector.this.mYuvBytes == null) {
                    QrDetector.this.mImageWidth = this.width;
                    QrDetector.this.mImageHeight = this.height;
                    QrDetector.this.mYuvBytes = new byte[(this.width * this.height * 3) / 2];
                }
                if (QrDetector.this.mYuvBytes.length == this.mYuvBuffer.remaining()) {
                    this.mYuvBuffer.get(QrDetector.this.mYuvBytes);
                    frame = QrDetector.this.mYuvBytes;
                } else if (CamLog.VERBOSE) {
                    CamLog.d("Frame size mismatch: expected=" + QrDetector.this.mYuvBytes.length
                            + " actual=" + this.mYuvBuffer.remaining());
                }
            }
            if (frame != null) {
                final Result resultDetect = QrDetector.this.Detect(frame);
                synchronized (QrDetector.this.mBytesLock) {
                    if (generation != QrDetector.this.mGeneration) {
                        // 解碼期間已停止或重新開始，丟棄結果（新的取像迴圈由 startDetect() 排程）
                        return;
                    }
                    if (resultDetect != null) {
                        QrDetector.this.mScanResult = resultDetect;
                    }
                }
                if (resultDetect != null) {
                    deliverResult(resultDetect, generation);
                }
            }
            QrDetector.this.postGetFrame();
        }

        private void deliverResult(final Result result, final int generation) {
            if (QrDetector.this.mListener == null) {
                return;
            }
            if (QrDetector.this.mResultScheduler == null) {
                QrDetector.this.mListener.onDetectResult(result);
                return;
            }
            QrDetector.this.mResultScheduler.post(new Runnable() {
                @Override // java.lang.Runnable
                public void run() {
                    if (generation == QrDetector.this.mGeneration) {
                        QrDetector.this.mListener.onDetectResult(result);
                    }
                }
            });
        }
    }
}
