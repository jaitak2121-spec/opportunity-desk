package app.opportunitydesk;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Consumer;

final class ImageScan {
    private static final int MAX_EDGE = 3000;

    static void start(Context context, Uri uri, boolean hindi, Consumer<String> success, Runnable failure) {
        new Thread(() -> {
            try {
                var input = decode(context, uri);
                var options = hindi ? new DevanagariTextRecognizerOptions.Builder().build() : TextRecognizerOptions.DEFAULT_OPTIONS;
                var reader = TextRecognition.getClient(options);
                try {
                    reader.process(input).addOnSuccessListener(result -> success.accept(result.getText().trim()))
                        .addOnFailureListener(error -> failure.run())
                        .addOnCompleteListener(result -> reader.close());
                } catch (RuntimeException error) {
                    reader.close();
                    failure.run();
                }
            } catch (IOException | RuntimeException error) {
                failure.run();
            }
        }, "desk-image-scan").start();
    }

    private static InputImage decode(Context context, Uri uri) throws IOException {
        var resolver = context.getContentResolver();
        if (Build.VERSION.SDK_INT >= 28) {
            Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri), (decoder, data, source) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                int edge = Math.max(data.getSize().getWidth(), data.getSize().getHeight());
                int sample = (int) Math.ceil(edge / (double) MAX_EDGE);
                if (sample > 1) decoder.setTargetSampleSize(sample);
            });
            return InputImage.fromBitmap(bitmap, 0);
        }
        var sizing = new BitmapFactory.Options();
        sizing.inJustDecodeBounds = true;
        try (var image = open(context, uri)) { BitmapFactory.decodeStream(image, null, sizing); }
        int edge = Math.max(sizing.outWidth, sizing.outHeight);
        if (edge <= 0) throw new IOException("Unreadable image");
        var options = new BitmapFactory.Options();
        int sample = 1;
        while (edge / sample > MAX_EDGE) sample *= 2;
        options.inSampleSize = sample;
        Bitmap bitmap;
        try (var image = open(context, uri)) { bitmap = BitmapFactory.decodeStream(image, null, options); }
        if (bitmap == null) throw new IOException("Unreadable image");
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        if ("image/jpeg".equals(sizing.outMimeType)) {
            try (var image = open(context, uri)) {
                orientation = new ExifInterface(image).getAttributeInt(ExifInterface.TAG_ORIENTATION, orientation);
            } catch (IOException ignored) {
                // An image can still be readable without its metadata.
            }
        }
        int rotation = switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSVERSE -> 90;
            case ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180;
            case ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSPOSE -> 270;
            default -> 0;
        };
        if (orientation == ExifInterface.ORIENTATION_FLIP_HORIZONTAL || orientation == ExifInterface.ORIENTATION_FLIP_VERTICAL
            || orientation == ExifInterface.ORIENTATION_TRANSPOSE || orientation == ExifInterface.ORIENTATION_TRANSVERSE) {
            var flip = new Matrix();
            flip.setScale(-1, 1);
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), flip, false);
        }
        return InputImage.fromBitmap(bitmap, rotation);
    }

    private static InputStream open(Context context, Uri uri) throws IOException {
        var stream = context.getContentResolver().openInputStream(uri);
        if (stream == null) throw new IOException("Cannot open image");
        return stream;
    }
}
