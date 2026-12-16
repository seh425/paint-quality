package com.paintshop.quality.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.paintshop.quality.R;
import com.paintshop.quality.util.HmiParser;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class HmiScanActivity extends AppCompatActivity {

    public static final String RESULT_VEHICLE_NUMBERS = "hmiVehicleNumbers";
    public static final String RESULT_MODEL_VALUES = "hmiModelValues";
    public static final String EXTRA_MODEL_CODES = "hmiKnownModelCodes";

    private ImageView imageView;
    private CropOverlayView cropOverlay;
    private TextView statusText;
    private Button recognizeButton;
    private Button applyButton;
    private Bitmap bitmap;
    /** 原分辨率下的选区条带，逐格识别时从它裁剪，避免先缩小再放大导致字迹糊 */
    private Bitmap bandSource;
    private TextRecognizer latinRecognizer;
    private TextRecognizer chineseRecognizer;
    private boolean recognitionStarted;
    private List<HmiParser.Row> recognizedRows = new ArrayList<>();
    private final Set<String> knownModelCodes = new HashSet<>();
    private ActivityResultLauncher<String> pickImageLauncher;
    private ActivityResultLauncher<Uri> takePictureLauncher;
    private ActivityResultLauncher<String> cameraPermissionLauncher;
    private Uri cameraUri;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_hmi_scan);
        applyWindowInsets();
        imageView = findViewById(R.id.hmiImageView);
        cropOverlay = findViewById(R.id.hmiCropOverlay);
        statusText = findViewById(R.id.hmiStatusText);
        statusText.setMovementMethod(new ScrollingMovementMethod());
        recognizeButton = findViewById(R.id.recognizeHmiButton);
        applyButton = findViewById(R.id.applyHmiButton);

        // 图片区域尺寸变化（如状态文字换行、旋转）时重新对齐选择框，
        // 保证已调好的框不会跑位。
        imageView.addOnLayoutChangeListener((view, left, top, right, bottom,
                                             oldLeft, oldTop, oldRight, oldBottom) -> {
            if (bitmap != null
                    && (right - left != oldRight - oldLeft
                    || bottom - top != oldBottom - oldTop)) {
                updateOverlayRect();
            }
        });

        ArrayList<String> codes = getIntent().getStringArrayListExtra(EXTRA_MODEL_CODES);
        if (codes != null) {
            knownModelCodes.addAll(codes);
        }

        pickImageLauncher = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri != null) {
                loadImage(uri);
            }
        });
        takePictureLauncher = registerForActivityResult(new ActivityResultContracts.TakePicture(), success -> {
            if (success && cameraUri != null) {
                loadImage(cameraUri);
            }
        });
        cameraPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (granted) {
                        launchCamera();
                    } else {
                        Toast.makeText(this, "需要相机权限才能拍照识别", Toast.LENGTH_LONG).show();
                    }
                });

        findViewById(R.id.captureHmiButton).setOnClickListener(view -> ensureCameraPermission());
        findViewById(R.id.chooseHmiImageButton).setOnClickListener(view ->
                pickImageLauncher.launch("image/*"));
        recognizeButton.setOnClickListener(view -> recognize());
        applyButton.setOnClickListener(view -> applyResult());
    }

    private void applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content), (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
    }

    private void ensureCameraPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            launchCamera();
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA);
        }
    }

    private void launchCamera() {
        try {
            File dir = new File(getCacheDir(), "hmi");
            if (!dir.exists() && !dir.mkdirs()) {
                Toast.makeText(this, "无法创建拍照临时目录", Toast.LENGTH_LONG).show();
                return;
            }
            File file = new File(dir, "hmi_" + System.currentTimeMillis() + ".jpg");
            cameraUri = FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", file);
            takePictureLauncher.launch(cameraUri);
        } catch (Exception error) {
            Toast.makeText(this, "打开相机失败：" + error.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void loadImage(Uri uri) {
        try {
            bitmap = decodeSampledBitmap(uri, 3600);
            if (bitmap == null) {
                Toast.makeText(this, "无法读取照片", Toast.LENGTH_LONG).show();
                return;
            }
            imageView.setImageBitmap(bitmap);
            cropOverlay.resetSelection();
            recognitionStarted = false;
            recognizedRows.clear();
            applyButton.setEnabled(false);
            statusText.setText("正在自动定位5行车号…");
            imageView.post(() -> {
                updateOverlayRect();
                autoLocateRows();
            });
            recognizeButton.setEnabled(true);
        } catch (Throwable error) {
            Toast.makeText(this, "读取照片失败：" + error.getClass().getSimpleName(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void updateOverlayRect() {
        if (bitmap == null || imageView.getWidth() == 0 || imageView.getHeight() == 0) {
            return;
        }
        float scale = Math.min(
                imageView.getWidth() / (float) bitmap.getWidth(),
                imageView.getHeight() / (float) bitmap.getHeight());
        float width = bitmap.getWidth() * scale;
        float height = bitmap.getHeight() * scale;
        float left = (imageView.getWidth() - width) / 2f;
        float top = (imageView.getHeight() - height) / 2f;
        cropOverlay.setImageRect(new RectF(left, top, left + width, top + height));
    }

    /**
     * Detects the 5 car-number rows right after a photo is loaded and moves the
     * crop box onto them, so the inspector usually does not need to adjust it.
     */
    private void autoLocateRows() {
        if (bitmap == null) {
            return;
        }
        try {
            Bitmap small = prepareAutoBitmap(bitmap);
            processText(latin(), small, latinText ->
                            processText(chinese(), small,
                                    chineseText -> applyAutoRegion(small,
                                            HmiParser.detectRegion(latinText, chineseText,
                                                    knownModelCodes)),
                                    () -> applyAutoRegion(small,
                                            HmiParser.detectRegion(latinText, knownModelCodes))),
                    () -> processText(chinese(), small,
                            text -> applyAutoRegion(small,
                                    HmiParser.detectRegion(text, knownModelCodes)),
                            () -> statusText.setText(
                                    "自动定位失败，请手动调整选择框后点识别")));
        } catch (Throwable error) {
            failRecognition(error);
        }
    }

    private void applyAutoRegion(Bitmap small, Rect region) {
        if (recognitionStarted || cropOverlay.hasUserAdjusted()) {
            return;
        }
        RectF imageRect = cropOverlay.getImageRect();
        if (region == null || imageRect.isEmpty()) {
            statusText.setText("未自动定位到车号，请手动调整选择框后点识别");
            return;
        }
        float scaleX = bitmap.getWidth() / (float) small.getWidth();
        float scaleY = bitmap.getHeight() / (float) small.getHeight();
        float left = region.left * scaleX;
        float top = region.top * scaleY;
        float right = region.right * scaleX;
        float bottom = region.bottom * scaleY;
        float padX = (right - left) * 0.04f;
        float padY = (bottom - top) * 0.02f;
        left = Math.max(0, left - padX);
        top = Math.max(0, top - padY);
        right = Math.min(bitmap.getWidth(), right + padX);
        bottom = Math.min(bitmap.getHeight(), bottom + padY);
        float viewLeft = imageRect.left + left / bitmap.getWidth() * imageRect.width();
        float viewTop = imageRect.top + top / bitmap.getHeight() * imageRect.height();
        float viewRight = imageRect.left + right / bitmap.getWidth() * imageRect.width();
        float viewBottom = imageRect.top + bottom / bitmap.getHeight() * imageRect.height();
        cropOverlay.setCropRect(new RectF(viewLeft, viewTop, viewRight, viewBottom));
        statusText.setText("已自动锁定5行车号，可直接点“识别”；也可拖动四角微调");
    }

    private Bitmap prepareAutoBitmap(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        int largest = Math.max(width, height);
        // 自动定位用更高分辨率，避免小字号车号只识别出2~3行
        if (largest <= 2200) {
            return source;
        }
        float scale = 2200f / largest;
        return Bitmap.createScaledBitmap(source,
                Math.round(width * scale), Math.round(height * scale), true);
    }

    private void recognize() {
        try {
            startRecognize();
        } catch (Throwable error) {
            // 内存不足等异常不能让应用闪退
            recognizeButton.setEnabled(true);
            applyButton.setEnabled(!recognizedRows.isEmpty());
            statusText.setText("识别失败：" + error.getClass().getSimpleName()
                    + "，请重新导入照片或缩小选择框后重试。");
        }
    }

    private void startRecognize() {
        if (bitmap == null) {
            Toast.makeText(this, "请先拍照或导入HMI照片", Toast.LENGTH_SHORT).show();
            return;
        }
        recognitionStarted = true;
        RectF crop = cropOverlay.getCropRect();
        RectF imageRect = cropOverlay.getImageRect();
        if (crop.isEmpty() || imageRect.isEmpty()) {
            Toast.makeText(this, "请先调整选择框", Toast.LENGTH_SHORT).show();
            return;
        }
        Rect region = toBitmapRect(crop, imageRect);
        if (region.height() < 50) {
            Toast.makeText(this, "选择框太扁，请框住5行车号和车型", Toast.LENGTH_SHORT).show();
            return;
        }
        // Keep the selection width plus a pad to the right so the model column
        // is never cut off, but drop the unrelated columns that confuse OCR.
        // Rows come only from the selected vertical band, so the result cannot
        // drift above or below the framed rows.
        // 向右多留余量：车型列通常比车号列更靠右，留窄了会切掉车型列，
        // 也会让“行定位”缺少参考列而出现跨行识别。
        int padRight = Math.round(region.width() * 0.65f);
        int left = Math.max(0, region.left);
        int right = Math.min(bitmap.getWidth(), region.right + padRight);
        int top = Math.max(0, region.top);
        int bottom = Math.min(bitmap.getHeight(), region.bottom);
        Bitmap cropped;
        try {
            cropped = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top);
        } catch (IllegalArgumentException error) {
            Toast.makeText(this, "选择框超出图片范围，请重新调整", Toast.LENGTH_SHORT).show();
            return;
        }
        // Enlarge the band so each row is tall enough for ML Kit; small digits
        // are the main reason rows are missed on full-size photos.
        Bitmap scaled = upscaleBand(cropped);
        if (bandSource != null && bandSource != cropped && !bandSource.isRecycled()) {
            bandSource.recycle();
        }
        bandSource = cropped;
        Rect filter = new Rect(0, 0, scaled.getWidth(), scaled.getHeight());

        recognizeButton.setEnabled(false);
        applyButton.setEnabled(false);
        statusText.setText("正在识别HMI屏幕…");
        runDualRecognize(scaled, filter);
    }

    private Rect toBitmapRect(RectF crop, RectF imageRect) {
        float scaleX = bitmap.getWidth() / imageRect.width();
        float scaleY = bitmap.getHeight() / imageRect.height();
        int left = Math.round((crop.left - imageRect.left) * scaleX);
        int top = Math.round((crop.top - imageRect.top) * scaleY);
        int right = Math.round((crop.right - imageRect.left) * scaleX);
        int bottom = Math.round((crop.bottom - imageRect.top) * scaleY);
        left = Math.max(0, left);
        top = Math.max(0, top);
        right = Math.min(bitmap.getWidth(), right);
        bottom = Math.min(bitmap.getHeight(), bottom);
        return new Rect(left, top, right, bottom);
    }

    private Bitmap upscaleBand(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        // Target a band height around 1200px so each of the five rows is tall
        // enough for ML Kit, while capping the width to keep memory low.
        float scale = 1200f / height;
        scale = Math.max(1f, Math.min(3f, scale));
        int newWidth = Math.round(width * scale);
        int newHeight = Math.round(height * scale);
        if (newWidth > 6000) {
            float shrink = 6000f / newWidth;
            newWidth = 6000;
            newHeight = Math.round(newHeight * shrink);
        }
        if (newWidth == width && newHeight == height) {
            return source;
        }
        return Bitmap.createScaledBitmap(source, newWidth, newHeight, true);
    }

    /**
     * 从原分辨率条带裁剪单元格，并放大到约160px高。
     * 原来是从已缩小/放大的条带上裁剪，字高只有十几个像素，ML Kit 很难读准。
     */
    private Bitmap cropCell(Bitmap scaled, int left, int top, int right, int bottom) {
        Bitmap source = bandSource != null && !bandSource.isRecycled()
                ? bandSource : scaled;
        float k = source == scaled ? 1f
                : source.getWidth() / (float) Math.max(1, scaled.getWidth());
        int l = Math.max(0, Math.round(left * k));
        int t = Math.max(0, Math.round(top * k));
        int r = Math.min(source.getWidth(), Math.round(right * k));
        int b = Math.min(source.getHeight(), Math.round(bottom * k));
        if (r - l < 2 || b - t < 2) {
            return null;
        }
        Bitmap cell;
        try {
            cell = Bitmap.createBitmap(source, l, t, r - l, b - t);
        } catch (IllegalArgumentException error) {
            return null;
        }
        float factor = Math.max(1f, Math.min(4f, 160f / Math.max(1, cell.getHeight())));
        if (factor <= 1.05f) {
            return cell;
        }
        Bitmap upscaled = Bitmap.createScaledBitmap(cell,
                Math.round(cell.getWidth() * factor),
                Math.round(cell.getHeight() * factor), true);
        cell.recycle();
        return upscaled;
    }

    private interface OcrSuccess {
        void accept(Text text);
    }

    private TextRecognizer latin() {
        if (latinRecognizer == null) {
            latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        }
        return latinRecognizer;
    }

    private TextRecognizer chinese() {
        if (chineseRecognizer == null) {
            chineseRecognizer = TextRecognition.getClient(
                    new ChineseTextRecognizerOptions.Builder().build());
        }
        return chineseRecognizer;
    }

    /** 所有异步OCR统一走这里，回调异常不会直接导致Activity退出。 */
    private void processText(TextRecognizer engine, Bitmap input,
                             OcrSuccess onSuccess, Runnable onFailure) {
        try {
            engine.process(InputImage.fromBitmap(input, 0))
                    .addOnSuccessListener(text -> runSafely(() -> onSuccess.accept(text)))
                    .addOnFailureListener(error -> runSafely(onFailure));
        } catch (Throwable error) {
            failRecognition(error);
        }
    }

    private void runSafely(Runnable action) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        try {
            action.run();
        } catch (Throwable error) {
            failRecognition(error);
        }
    }

    private void failRecognition(Throwable error) {
        if (isFinishing() || isDestroyed() || statusText == null) {
            return;
        }
        recognizeButton.setEnabled(true);
        applyButton.setEnabled(!recognizedRows.isEmpty());
        statusText.setText("识别失败：" + error.getClass().getSimpleName()
                + "，请重新导入照片或缩小选择框后重试。");
    }

    @Override
    protected void onDestroy() {
        if (latinRecognizer != null) {
            latinRecognizer.close();
            latinRecognizer = null;
        }
        if (chineseRecognizer != null) {
            chineseRecognizer.close();
            chineseRecognizer = null;
        }
        super.onDestroy();
    }

    private void runDualRecognize(Bitmap scaled, Rect filter) {
        processText(latin(), scaled,
                latinText -> runChinesePass(scaled, filter, latinText),
                () -> runChinesePass(scaled, filter, null));
    }

    private void runChinesePass(Bitmap scaled, Rect filter, Text latinText) {
        statusText.setText("正在用中英文双引擎识别…");
        processText(chinese(), scaled, chineseText -> {
            List<HmiParser.Row> rows = HmiParser.parse(
                    latinText, chineseText, knownModelCodes, filter);
            HmiParser.Layout layout = HmiParser.detectLayout(
                    latinText, chineseText, knownModelCodes, filter);
            finalizeRecognition(scaled, rows, layout, filter, false);
        }, () -> {
            List<HmiParser.Row> rows = HmiParser.parse(
                    latinText, knownModelCodes, filter);
            HmiParser.Layout layout = HmiParser.detectLayout(
                    latinText, knownModelCodes, filter);
            finalizeRecognition(scaled, rows, layout, filter, false);
        });
    }

    private void finalizeRecognition(Bitmap scaled, List<HmiParser.Row> rows,
                                     HmiParser.Layout layout, Rect filter,
                                     boolean enhancedDone) {
        try {
            finalizeRecognitionInner(scaled, rows, layout, filter, enhancedDone);
        } catch (Throwable error) {
            failRecognition(error);
        }
    }

    private void finalizeRecognitionInner(Bitmap scaled, List<HmiParser.Row> rows,
                                          HmiParser.Layout layout, Rect filter,
                                          boolean enhancedDone) {
        int nonEmpty = 0;
        for (HmiParser.Row row : rows) {
            if (!row.carNumber.isEmpty()) {
                nonEmpty++;
            }
        }
        if (!enhancedDone && nonEmpty < 4) {
            statusText.setText("正在增强对比度再次识别…");
            Bitmap enhanced = enhanceForOcr(scaled);
            processText(latin(), enhanced, latinText ->
                            processText(chinese(), enhanced, chineseText -> {
                                List<HmiParser.Row> extra = HmiParser.parse(
                                        latinText, chineseText, knownModelCodes, filter);
                                refineEachRow(scaled, mergeByPosition(rows, extra),
                                        layout, filter);
                            }, () -> refineEachRow(scaled, rows, layout, filter)),
                    () -> refineEachRow(scaled, rows, layout, filter));
            return;
        }
        refineEachRow(scaled, rows, layout, filter);
    }

    private boolean isComplete(List<HmiParser.Row> rows) {
        if (rows.size() < 5) {
            return false;
        }
        for (HmiParser.Row row : rows) {
            if (row.modelValue.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private List<HmiParser.Row> mergeByPosition(List<HmiParser.Row> first,
                                                List<HmiParser.Row> second) {
        List<HmiParser.Row> merged = new ArrayList<>(first);
        for (HmiParser.Row row : second) {
            int index = -1;
            int bestDistance = Integer.MAX_VALUE;
            for (int i = 0; i < merged.size(); i++) {
                HmiParser.Row existing = merged.get(i);
                int tolerance = Math.max(8, Math.max(existing.height, row.height));
                int distance = Math.abs(existing.centerY - row.centerY);
                if (distance <= tolerance && distance < bestDistance) {
                    bestDistance = distance;
                    index = i;
                }
            }
            if (index < 0) {
                merged.add(row);
            } else {
                merged.set(index, combineRows(merged.get(index), row));
            }
        }
        merged.sort(Comparator.comparingInt(row -> row.centerY));
        return merged;
    }

    private HmiParser.Row combineRows(HmiParser.Row first, HmiParser.Row second) {
        String car = first.carNumber.isEmpty() ? second.carNumber : first.carNumber;
        String model = chooseModel(first.modelValue, second.modelValue);
        int center = (first.centerY + second.centerY) / 2;
        int height = Math.max(first.height, second.height);
        return new HmiParser.Row(car, model, Math.min(first.top, second.top), center, height);
    }

    private String chooseModel(String first, String second) {
        if (isKnownModel(first)) {
            return first;
        }
        if (isKnownModel(second)) {
            return second;
        }
        if (first != null && !first.isEmpty()) {
            return first;
        }
        return second == null ? "" : second;
    }

    private boolean isKnownModel(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (String code : knownModelCodes) {
            if (code.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * OCRs every row band separately at a higher resolution. Whole-image reads
     * that missed or misread small digits are replaced by the focused result.
     */
    private void refineEachRow(Bitmap scaled, List<HmiParser.Row> rows,
                               HmiParser.Layout layout, Rect filter) {
        statusText.setText("正在逐行精识别…");
        List<HmiParser.Row> slots = new ArrayList<>();
        if (rows.isEmpty()) {
            // 极端兜底：完全没有行信息时才按选区均分
            float fallbackSpacing = filter.height() / 5f;
            for (int i = 0; i < 5; i++) {
                int center = Math.round(filter.top + (i + 0.5f) * fallbackSpacing);
                slots.add(new HmiParser.Row("", "", center, center,
                        Math.round(fallbackSpacing * 0.6f)));
            }
        } else {
            slots.addAll(rows);
        }
        slots.sort(Comparator.comparingInt(row -> row.centerY));
        if (slots.size() > 5) {
            int middle = (filter.top + filter.bottom) / 2;
            slots.sort(Comparator.comparingInt(
                    row -> Math.abs(row.centerY - middle)));
            slots = new ArrayList<>(slots.subList(0, 5));
            slots.sort(Comparator.comparingInt(row -> row.centerY));
        }
        List<Float> centers = new ArrayList<>();
        for (HmiParser.Row row : slots) {
            centers.add((float) row.centerY);
        }
        float spacing = medianCenterGap(centers);
        if (spacing <= 1f) {
            spacing = filter.height() / Math.max(1, centers.size());
        }
        refineSlot(scaled, slots, centers, layout, 0, spacing);
    }

    /** 车型列缺失时，按车号列的宽度向右推算一个车型区域，避免车型全部未识别 */
    private Rect modelColumnOf(HmiParser.Layout layout, int width) {
        if (layout.modelColumn != null) {
            return layout.modelColumn;
        }
        if (layout.carColumn == null) {
            return null;
        }
        int carWidth = Math.max(8, layout.carColumn.width());
        int left = layout.carColumn.right + Math.max(2, carWidth / 10);
        if (left >= width) {
            return null;
        }
        int right = Math.min(width, layout.carColumn.right + carWidth * 3);
        return new Rect(left, 0, right, 0);
    }

    private float medianCenterGap(List<Float> centers) {
        if (centers.size() < 2) {
            return 0;
        }
        List<Float> diffs = new ArrayList<>();
        for (int i = 1; i < centers.size(); i++) {
            float diff = centers.get(i) - centers.get(i - 1);
            if (diff > 2) {
                diffs.add(diff);
            }
        }
        if (diffs.isEmpty()) {
            return 0;
        }
        diffs.sort(Float::compareTo);
        return diffs.get(diffs.size() / 2);
    }

    private void refineSlot(Bitmap scaled, List<HmiParser.Row> slots, List<Float> centers,
                            HmiParser.Layout layout, int index, float spacing) {
        if (index >= slots.size()) {
            List<HmiParser.Row> result = new ArrayList<>();
            for (HmiParser.Row row : slots) {
                if (!row.carNumber.isEmpty()) {
                    result.add(row);
                }
            }
            result.sort(Comparator.comparingInt(row -> row.centerY));
            showRows(result);
            return;
        }
        if (layout.carColumn != null) {
            ocrCarCell(scaled, layout, slots, centers, index, spacing);
        } else {
            ocrBand(scaled, slots, centers, layout, index, spacing);
        }
    }

    private void ocrCarCell(Bitmap scaled, HmiParser.Layout layout, List<HmiParser.Row> slots,
                            List<Float> centers, int index, float spacing) {
        float centerY = centers.get(index);
        int half = Math.max(9, Math.round(spacing * 0.45f));
        int top = clamp(Math.round(centerY) - half, 0, scaled.getHeight() - 1);
        int bottom = clamp(Math.round(centerY) + half, top + 1, scaled.getHeight());
        int left = clamp(layout.carColumn.left, 0, scaled.getWidth() - 1);
        int right = clamp(layout.carColumn.right, left + 1, scaled.getWidth());
        Bitmap upscaled = cropCell(scaled, left, top, right, bottom);
        if (upscaled == null) {
            ocrBand(scaled, slots, centers, layout, index, spacing);
            return;
        }
        retryCar(scaled, layout, slots, centers, index, spacing, centerY, upscaled, 0);
    }

    /**
     * 车号单格逐级重试：原图 → 灰度增强 → 二值化，再分别用中英文引擎复核。
     * 二值化用于去除拍屏时产生的网点/摩尔纹，避免整行车号被漏掉。
     */
    private void retryCar(Bitmap scaled, HmiParser.Layout layout, List<HmiParser.Row> slots,
                          List<Float> centers, int index, float spacing, float centerY,
                          Bitmap base, int attempt) {
        if (attempt >= 5) {
            ocrBand(scaled, slots, centers, layout, index, spacing);
            return;
        }
        Bitmap input;
        if (attempt == 0) {
            input = base;
        } else if (attempt == 2 || attempt == 4) {
            input = binarizeForOcr(base);
        } else {
            input = enhanceForOcr(base);
        }
        processText(attempt >= 3 ? chinese() : latin(), input, text -> {
            String car = HmiParser.parseCarCell(text);
            if (car.isEmpty()) {
                retryCar(scaled, layout, slots, centers, index, spacing, centerY,
                        base, attempt + 1);
                return;
            }
            continueAfterCar(scaled, layout, slots, centers, index, spacing,
                    new HmiParser.Row(car, "", 0, Math.round(centerY), 0));
        }, () -> retryCar(scaled, layout, slots, centers, index,
                spacing, centerY, base, attempt + 1));
    }

    private void continueAfterCar(Bitmap scaled, HmiParser.Layout layout,
                                  List<HmiParser.Row> slots, List<Float> centers,
                                  int index, float spacing, HmiParser.Row carRow) {
        HmiParser.Row merged = mergeRowAt(slots.get(index), carRow);
        slots.set(index, merged);
        if (merged.modelValue.isEmpty()
                && modelColumnOf(layout, scaled.getWidth()) != null) {
            ocrModelCell(scaled, layout, slots, centers, index, spacing);
        } else {
            refineSlot(scaled, slots, centers, layout, index + 1, spacing);
        }
    }

    private void ocrModelCell(Bitmap scaled, HmiParser.Layout layout,
                              List<HmiParser.Row> slots, List<Float> centers,
                              int index, float spacing) {
        float centerY = centers.get(index);
        int half = Math.max(9, Math.round(spacing * 0.45f));
        int top = clamp(Math.round(centerY) - half, 0, scaled.getHeight() - 1);
        int bottom = clamp(Math.round(centerY) + half, top + 1, scaled.getHeight());
        int left = clamp(modelColumnOf(layout, scaled.getWidth()).left, 0, scaled.getWidth() - 1);
        int right = clamp(modelColumnOf(layout, scaled.getWidth()).right,
                left + 1, scaled.getWidth());
        Bitmap cell = cropCell(scaled, left, top, right, bottom);
        if (cell == null) {
            refineSlot(scaled, slots, centers, layout, index + 1, spacing);
            return;
        }
        retryModel(scaled, layout, slots, centers, index, spacing, cell, 0);
    }

    /** 车型单格识别：中英文原图、增强图和二值化图逐级复核。 */
    private void retryModel(Bitmap scaled, HmiParser.Layout layout,
                            List<HmiParser.Row> slots, List<Float> centers,
                            int index, float spacing, Bitmap base, int attempt) {
        if (attempt >= 6) {
            refineSlot(scaled, slots, centers, layout, index + 1, spacing);
            return;
        }
        Bitmap input;
        if (attempt <= 1) {
            input = base;
        } else if (attempt == 2 || attempt == 4) {
            input = enhanceForOcr(base);
        } else {
            input = binarizeForOcr(base);
        }
        processText(attempt == 0 || attempt >= 4 ? chinese() : latin(), input, text -> {
            String model = HmiParser.parseModelCell(text, knownModelCodes);
            if (model.isEmpty()) {
                retryModel(scaled, layout, slots, centers, index, spacing,
                        base, attempt + 1);
                return;
            }
            HmiParser.Row row = slots.get(index);
            slots.set(index, new HmiParser.Row(row.carNumber, model,
                    row.top, row.centerY, row.height));
            refineSlot(scaled, slots, centers, layout, index + 1, spacing);
        }, () -> retryModel(scaled, layout, slots, centers,
                index, spacing, base, attempt + 1));
    }

    private void ocrBand(Bitmap scaled, List<HmiParser.Row> slots, List<Float> centers,
                         HmiParser.Layout layout, int index, float spacing) {
        float centerY = centers.get(index);
        int half = Math.max(12, Math.round(spacing * 0.55f));
        int top = clamp(Math.round(centerY) - half, 0, scaled.getHeight() - 1);
        int bottom = clamp(Math.round(centerY) + half, top + 1, scaled.getHeight());
        Bitmap band = cropCell(scaled, 0, top, scaled.getWidth(), bottom);
        if (band == null) {
            refineSlot(scaled, slots, centers, layout, index + 1, spacing);
            return;
        }
        final Bitmap upscaled = band;
        float expected = upscaled.getHeight() / 2f;
        processText(chinese(), upscaled, text -> {
            HmiParser.Row found = HmiParser.parseRow(text, knownModelCodes, expected);
            if (!found.carNumber.isEmpty() && isKnownModel(found.modelValue)) {
                slots.set(index, mergeRowAt(slots.get(index), found));
                refineSlot(scaled, slots, centers, layout, index + 1, spacing);
                return;
            }
            processText(latin(), upscaled, latinText -> {
                HmiParser.Row latinRow = HmiParser.parseRow(
                        latinText, knownModelCodes, expected);
                slots.set(index, mergeRowAt(slots.get(index),
                        mergeRowPair(found, latinRow)));
                refineSlot(scaled, slots, centers, layout, index + 1, spacing);
            }, () -> {
                slots.set(index, mergeRowAt(slots.get(index), found));
                refineSlot(scaled, slots, centers, layout, index + 1, spacing);
            });
        }, () -> refineSlot(scaled, slots, centers, layout,
                index + 1, spacing));
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private HmiParser.Row mergeRowPair(HmiParser.Row primary, HmiParser.Row secondary) {
        String car = primary.carNumber.isEmpty() ? secondary.carNumber : primary.carNumber;
        String model = chooseModel(primary.modelValue, secondary.modelValue);
        return new HmiParser.Row(car, model, primary.top, primary.centerY,
                Math.max(primary.height, secondary.height));
    }

    private HmiParser.Row mergeRowAt(HmiParser.Row existing, HmiParser.Row found) {
        String car = found.carNumber.isEmpty() ? existing.carNumber : found.carNumber;
        String model = chooseModel(found.modelValue, existing.modelValue);
        int center = existing.centerY != 0 ? existing.centerY : found.centerY;
        int height = existing.height != 0 ? existing.height : found.height;
        int top = existing.top != 0 ? existing.top : found.top;
        return new HmiParser.Row(car, model, top, center, height);
    }

    private float rowSpacing(List<HmiParser.Row> rows, int imageHeight) {
        if (rows.size() >= 2) {
            List<Integer> diffs = new ArrayList<>();
            for (int i = 1; i < rows.size(); i++) {
                int diff = rows.get(i).centerY - rows.get(i - 1).centerY;
                if (diff > 4) {
                    diffs.add(diff);
                }
            }
            if (!diffs.isEmpty()) {
                diffs.sort(Integer::compareTo);
                return diffs.get(diffs.size() / 2);
            }
        }
        if (rows.size() == 1 && rows.get(0).height > 0) {
            return rows.get(0).height * 1.8f;
        }
        return imageHeight / 5f;
    }

    private List<Float> rowCenters(List<HmiParser.Row> rows, float spacing, int imageHeight) {
        List<Float> centers = new ArrayList<>();
        if (rows.isEmpty()) {
            for (int i = 0; i < 5; i++) {
                centers.add((i + 0.5f) * imageHeight / 5f);
            }
            return centers;
        }
        for (HmiParser.Row row : rows) {
            centers.add((float) row.centerY);
        }
        while (centers.size() < 5) {
            float top = centers.get(0);
            float bottom = centers.get(centers.size() - 1);
            boolean added = false;
            if (top - spacing >= 0) {
                centers.add(0, top - spacing);
                added = true;
            }
            if (centers.size() >= 5) {
                break;
            }
            if (bottom + spacing <= imageHeight) {
                centers.add(bottom + spacing);
                added = true;
            }
            if (!added) {
                break;
            }
        }
        if (centers.size() > 5) {
            float middle = imageHeight / 2f;
            centers.sort(Comparator.comparingDouble(value -> Math.abs(value - middle)));
            centers = new ArrayList<>(centers.subList(0, 5));
            centers.sort(Float::compareTo);
        }
        return centers;
    }

    private HmiParser.Row nearestRow(List<HmiParser.Row> rows, float centerY, float tolerance) {
        HmiParser.Row best = null;
        float bestDistance = Float.MAX_VALUE;
        for (HmiParser.Row row : rows) {
            float distance = Math.abs(row.centerY - centerY);
            if (distance <= tolerance && distance < bestDistance) {
                bestDistance = distance;
                best = row;
            }
        }
        return best;
    }

    private void showRows(List<HmiParser.Row> rows) {
        recognizedRows = rows;
        recognizeButton.setEnabled(true);
        if (rows.isEmpty()) {
            statusText.setText("没有识别到车号。请调整选择框到包含5行车号的位置后重试。");
            return;
        }
        if (rows.size() > 5) {
            statusText.setText("选择框内识别到 " + rows.size()
                    + " 行，请把选择框缩小到正好5行后重新识别，以免错行。");
            applyButton.setEnabled(false);
            return;
        }
        StringBuilder builder = new StringBuilder("识别到 ")
                .append(rows.size()).append(" 辆（填入时按从下到上对应1-5车位）：");
        for (int i = 0; i < rows.size(); i++) {
            HmiParser.Row row = rows.get(i);
            if (i > 0) {
                builder.append("；");
            }
            builder.append(row.carNumber).append(" / ")
                    .append(row.modelValue.isEmpty() ? "未识别" : row.modelValue);
        }
        if (rows.size() < 5) {
            builder.append("。不足5辆，可调整框后重试，或先填入再手工补。");
        }
        statusText.setText(builder.toString());
        applyButton.setEnabled(true);
    }

    /**
     * Downscale very large photos to keep OCR fast while keeping digits large
     * enough for ML Kit.
     */
    /**
     * Grayscale + contrast boost helps digits that sit on coloured HMI rows.
     * Keeps the original dimensions so OCR boxes stay mergeable.
     */
    private Bitmap enhanceForOcr(Bitmap source) {
        Bitmap output = Bitmap.createBitmap(source.getWidth(), source.getHeight(),
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        ColorMatrix grayscale = new ColorMatrix();
        grayscale.setSaturation(0f);
        ColorMatrix contrast = new ColorMatrix(new float[]{
                1.7f, 0f, 0f, 0f, -70f,
                0f, 1.7f, 0f, 0f, -70f,
                0f, 0f, 1.7f, 0f, -70f,
                0f, 0f, 0f, 1f, 0f
        });
        grayscale.postConcat(contrast);
        paint.setColorFilter(new ColorMatrixColorFilter(grayscale));
        canvas.drawBitmap(source, 0f, 0f, paint);
        return output;
    }

    /**
     * 对单格文字做轻量模糊和Otsu二值化，去掉拍屏网点、彩底和明暗条纹。
     * 输出始终是白底黑字；原图为深底白字时会自动反色。
     */
    private Bitmap binarizeForOcr(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        int size = width * height;
        int[] pixels = new int[size];
        int[] horizontal = new int[size];
        int[] gray = new int[size];
        source.getPixels(pixels, 0, width, 0, 0, width, height);
        for (int i = 0; i < size; i++) {
            int color = pixels[i];
            gray[i] = (((color >> 16) & 0xff) * 299
                    + ((color >> 8) & 0xff) * 587
                    + (color & 0xff) * 114) / 1000;
        }
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int sum = 0;
                int count = 0;
                for (int dx = -1; dx <= 1; dx++) {
                    int xx = x + dx;
                    if (xx >= 0 && xx < width) {
                        sum += gray[y * width + xx];
                        count++;
                    }
                }
                horizontal[y * width + x] = sum / count;
            }
        }
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int sum = 0;
                int count = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = y + dy;
                    if (yy >= 0 && yy < height) {
                        sum += horizontal[yy * width + x];
                        count++;
                    }
                }
                gray[y * width + x] = sum / count;
            }
        }
        int[] histogram = new int[256];
        long sum = 0;
        for (int value : gray) {
            histogram[value]++;
            sum += value;
        }
        long backgroundSum = 0;
        int backgroundCount = 0;
        double bestVariance = -1;
        int threshold = 127;
        for (int value = 0; value < 256; value++) {
            backgroundCount += histogram[value];
            if (backgroundCount == 0) {
                continue;
            }
            int foregroundCount = size - backgroundCount;
            if (foregroundCount == 0) {
                break;
            }
            backgroundSum += (long) value * histogram[value];
            double backgroundMean = backgroundSum / (double) backgroundCount;
            double foregroundMean = (sum - backgroundSum) / (double) foregroundCount;
            double difference = backgroundMean - foregroundMean;
            double variance = (double) backgroundCount * foregroundCount
                    * difference * difference;
            if (variance > bestVariance) {
                bestVariance = variance;
                threshold = value;
            }
        }
        int darkCount = 0;
        for (int value = 0; value <= threshold; value++) {
            darkCount += histogram[value];
        }
        boolean darkBackground = darkCount * 2 > size;
        int[] outputPixels = new int[size];
        for (int i = 0; i < size; i++) {
            boolean darkPixel = gray[i] <= threshold;
            boolean textPixel = darkBackground ? !darkPixel : darkPixel;
            outputPixels[i] = textPixel ? 0xff000000 : 0xffffffff;
        }
        Bitmap output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        output.setPixels(outputPixels, 0, width, 0, 0, width, height);
        return output;
    }

    private Bitmap prepareOcrBitmap(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        int largest = Math.max(width, height);
        if (largest <= 2600) {
            return source;
        }
        float scale = 2600f / largest;
        return Bitmap.createScaledBitmap(source,
                Math.round(width * scale), Math.round(height * scale), true);
    }

    private void applyResult() {
        if (recognizedRows.isEmpty()) {
            Toast.makeText(this, "请先识别", Toast.LENGTH_SHORT).show();
            return;
        }
        ArrayList<String> numbers = new ArrayList<>();
        ArrayList<String> models = new ArrayList<>();
        // Stored top-to-bottom; vehicle 1 is the bottom row on the HMI screen.
        for (int i = recognizedRows.size() - 1; i >= 0; i--) {
            HmiParser.Row row = recognizedRows.get(i);
            numbers.add(row.carNumber);
            models.add(row.modelValue);
        }
        Intent result = new Intent();
        result.putStringArrayListExtra(RESULT_VEHICLE_NUMBERS, numbers);
        result.putStringArrayListExtra(RESULT_MODEL_VALUES, models);
        setResult(RESULT_OK, result);
        finish();
    }

    private Bitmap decodeSampledBitmap(Uri uri, int maxDimension) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(input, null, bounds);
        }
        int sample = 1;
        int largest = Math.max(bounds.outWidth, bounds.outHeight);
        while (largest / sample > maxDimension) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap decoded;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            decoded = BitmapFactory.decodeStream(input, null, options);
        }
        if (decoded == null) {
            return null;
        }
        return applyExifRotation(uri, decoded);
    }

    private Bitmap applyExifRotation(Uri uri, Bitmap source) {
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input != null) {
                ExifInterface exif = new ExifInterface(input);
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL);
            }
        } catch (Exception ignored) {
            return source;
        }
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.postRotate(90);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.postRotate(180);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.postRotate(270);
                break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.postScale(1f, -1f);
                break;
            default:
                return source;
        }
        try {
            Bitmap rotated = Bitmap.createBitmap(source, 0, 0,
                    source.getWidth(), source.getHeight(), matrix, true);
            if (rotated != source) {
                source.recycle();
            }
            return rotated;
        } catch (Exception ignored) {
            return source;
        }
    }
}
