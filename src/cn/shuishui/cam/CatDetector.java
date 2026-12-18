package cn.shuishui.cam;

import android.content.Context;
import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/** On-device cat detector: EfficientDet-Lite0 (COCO 90 classes, int8) via TensorFlow Lite.
 * One instance is used from a single thread. */
final class CatDetector {
    static final String ASSET = "cat_model.tflite";
    private static final int CAT_LABEL = 16;   // COCO zero-based: bird=15, cat=16, dog=17

    private final Interpreter interpreter;
    private final int width, height, maxDetections;
    private final ByteBuffer input;
    private final float[][][] boxes;
    private final float[][] classes, scores;
    private final float[] count;
    private final Map<Integer, Object> outputs = new HashMap<>();
    private final Object[] inputs = new Object[1];

    private CatDetector(Interpreter interpreter) throws IOException {
        this.interpreter = interpreter;
        Tensor in = interpreter.getInputTensor(0);
        int[] shape = in.shape();
        if (shape == null || shape.length != 4 || shape[0] != 1 || shape[3] != 3)
            throw new IOException("unexpected input shape");
        height = shape[1];
        width = shape[2];
        if (in.dataType() != DataType.UINT8)
            throw new IOException("unexpected input type " + in.dataType());
        input = ByteBuffer.allocateDirect(width * height * 3);
        if (interpreter.getOutputTensorCount() != 4)
            throw new IOException("unexpected output count " + interpreter.getOutputTensorCount());
        int[] boxesShape = interpreter.getOutputTensor(0).shape();
        int[] classesShape = interpreter.getOutputTensor(1).shape();
        int[] scoresShape = interpreter.getOutputTensor(2).shape();
        int[] countShape = interpreter.getOutputTensor(3).shape();
        if (boxesShape == null || boxesShape.length != 3 || boxesShape[0] != 1 || boxesShape[2] != 4
                || classesShape == null || classesShape.length != 2 || classesShape[0] != 1
                || classesShape[1] != boxesShape[1]
                || scoresShape == null || scoresShape.length != 2 || scoresShape[0] != 1
                || scoresShape[1] != boxesShape[1]
                || countShape == null || countShape.length != 1)
            throw new IOException("unexpected output shapes");
        maxDetections = boxesShape[1];
        if (maxDetections <= 0) throw new IOException("empty detection list");
        boxes = new float[1][maxDetections][4];
        classes = new float[1][maxDetections];
        scores = new float[1][maxDetections];
        count = new float[1];
        outputs.put(0, boxes);
        outputs.put(1, classes);
        outputs.put(2, scores);
        outputs.put(3, count);
        inputs[0] = input;
    }

    /** Loads the bundled model. Throws on missing asset, missing native runtime or bad model. */
    static CatDetector open(Context context) throws IOException {
        byte[] model;
        InputStream stream = context.getAssets().open(ASSET);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = stream.read(buffer)) > 0) out.write(buffer, 0, n);
            model = out.toByteArray();
        } finally {
            stream.close();
        }
        ByteBuffer buffer = ByteBuffer.allocateDirect(model.length);
        buffer.put(model);
        buffer.rewind();
        Interpreter.Options options = new Interpreter.Options()
                .setNumThreads(2)
                .setUseXNNPACK(true);
        Interpreter interpreter = new Interpreter(buffer, options);
        try {
            return new CatDetector(interpreter);
        } catch (IOException | RuntimeException e) {
            interpreter.close();
            throw e;
        }
    }

    int width() { return width; }
    int height() { return height; }
    int maxDetections() { return maxDetections; }

    /** rgb holds width*height*3 RGB bytes. Returns the highest cat confidence (0..1). */
    float detect(byte[] rgb) {
        if (rgb.length != width * height * 3) throw new IllegalArgumentException("bad frame size");
        input.rewind();
        input.put(rgb);
        input.rewind();
        interpreter.runForMultipleInputsOutputs(inputs, outputs);
        int n = Math.min(maxDetections, Math.max(0, (int) count[0]));
        float best = 0f;
        for (int i = 0; i < n; i++) {
            if (Math.round(classes[0][i]) == CAT_LABEL) {
                float s = scores[0][i];
                if (s > best) best = s;
            }
        }
        return Math.max(0f, Math.min(1f, best));
    }

    void close() { interpreter.close(); }
}
