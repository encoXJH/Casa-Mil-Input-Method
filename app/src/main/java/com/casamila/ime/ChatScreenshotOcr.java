package com.casamila.ime;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bundled on-device Chinese OCR. Reads selected images; never saves text or sends a request to AI. */
public final class ChatScreenshotOcr {
    public static final int MAX_IMAGES = 30;
    private static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final int MAX_TEXT_CHARS = 200000;
    private static final long IMAGE_TIMEOUT_MS = 120000;
    private static final long TILE_TIMEOUT_MS = 25000;

    public interface Progress { void update(int current, int total, String note); }

    public static final class Page {
        /** Zero-based position in the user's selection. No sorting or cross-image deduplication is applied. */
        public final int index;
        public final String name, text, error, note;
        public Page(int index, String name, String text, String error) {
            this(index, name, text, error, "");
        }
        public Page(int index, String name, String text, String error, String note) {
            this.index = index; this.name = name == null ? "" : name;
            this.text = text == null ? "" : text; this.error = error == null ? "" : error;
            this.note = note == null ? "" : note;
        }
    }

    private ChatScreenshotOcr() {}

    /** Worker thread only. A failure remains in its original image slot with a readable cause. */
    public static List<Page> recognize(Context context, List<Uri> images, Progress progress) {
        return recognize(context, images, progress, true);
    }

    /** trimChrome can be disabled by the review UI; no OCR text is deleted by keyword matching. */
    public static List<Page> recognize(Context context, List<Uri> images, Progress progress, boolean trimChrome) {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("请在后台线程识别聊天截图");
        List<Page> out = new ArrayList<>();
        if (images == null || images.isEmpty()) return out;
        List<Uri> selected = new ArrayList<>(images);
        Context app = context.getApplicationContext();
        TextRecognizer recognizer = null;
        String unavailable = "";
        try {
            try { recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build()); }
            catch (RuntimeException e) { unavailable = "本地文字识别组件未能启动，请重新打开应用后重试"; }
            for (int i = 0; i < selected.size(); i++) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("截图识别已取消");
                String name = nameOf(app, selected.get(i), i);
                if (i >= MAX_IMAGES) {
                    out.add(new Page(i, name, "", "一次最多处理 " + MAX_IMAGES + " 张图片，这张尚未识别，请分批导入"));
                    continue;
                }
                if (!unavailable.isEmpty()) {
                    out.add(new Page(i, name, "", unavailable));
                    continue;
                }
                notify(progress, i + 1, selected.size(), "正在读取截图");
                List<ChatOcrLayout.Line> lines = new ArrayList<>();
                String error = "";
                String note = "";
                OcrStats statistics = new OcrStats();
                BitmapRegionDecoder decoder = null;
                try {
                    byte[] bytes = readImage(app, selected.get(i));
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                    if (bounds.outWidth < 1 || bounds.outHeight < 1)
                        throw new IOException("图片无法解码，请重新保存为 PNG 或 JPEG 后导入");
                    int orientation = orientation(bytes, bounds.outMimeType);
                    ChatOcrLayout.Plan plan = ChatOcrLayout.plan(bounds.outWidth, bounds.outHeight, orientation, trimChrome);
                    note = "原图 " + bounds.outWidth + "×" + bounds.outHeight + "，方向 " + orientation
                            + "，识别宽度采样 1/" + plan.sample + "，共 " + plan.tiles.size() + " 段。"
                            + ((plan.cropTop > 0 || plan.cropBottom < plan.height)
                            ? "已按屏幕宽度去除顶部 " + plan.cropTop + " 像素、底部 " + (plan.height - plan.cropBottom)
                                    + " 像素；这是保守边缘裁剪，贴近边缘的正文可能未纳入。"
                            : (trimChrome ? "图片较短或为横图，未自动裁剪边缘。" : "已保留完整图片边缘。"));
                    if (plan.tiles.size() > 1) note += "长图按分段识别，只合并同一位置的重叠文字；不会按相同词句删除其他消息。";
                    if (plan.width < 32 || plan.height < 32)
                        throw new IOException("图片尺寸过小，无法识别文字，请使用清晰的聊天截图");
                    decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.length, false);
                    if (decoder == null) throw new IOException("此图片不支持分段读取，请重新保存为 PNG 或 JPEG");
                    long deadline = SystemClock.elapsedRealtime() + IMAGE_TIMEOUT_MS;
                    for (ChatOcrLayout.Tile tile : plan.tiles) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        long remaining = deadline - SystemClock.elapsedRealtime();
                        if (remaining <= 0) throw new TimeoutException();
                        notify(progress, i + 1, selected.size(), "本地识别第 " + (tile.index + 1) + "/" + plan.tiles.size() + " 段");
                        Bitmap bitmap = decodeTile(decoder, plan, tile);
                        final Bitmap inputBitmap = bitmap;
                        final int bitmapWidth = bitmap.getWidth(), bitmapHeight = bitmap.getHeight();
                        Task<Text> task = null;
                        try {
                            task = recognizer.process(InputImage.fromBitmap(inputBitmap, 0));
                            // Await may time out while native OCR still references this bitmap. Recycle only on completion.
                            task.addOnCompleteListener(Runnable::run, complete -> {
                                if (!inputBitmap.isRecycled()) inputBitmap.recycle();
                            });
                            Text text = Tasks.await(task, Math.min(remaining, TILE_TIMEOUT_MS), TimeUnit.MILLISECONDS);
                            collect(text, plan, tile, bitmapWidth, bitmapHeight, lines, statistics);
                            if (characterCount(lines) > MAX_TEXT_CHARS)
                                throw new IOException("识别文字超过 200000 字，请将这张长图拆分后导入");
                        } finally {
                            if (task == null && !inputBitmap.isRecycled()) inputBitmap.recycle();
                        }
                    }
                    if (lines.isEmpty()) error = "OCR 已处理截图，但返回 0 个可用文字行。"
                            + "请查看实际截图预览和读取详情，确认截到了聊天画面；可运行本地识别自检排查。";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("截图识别已取消");
                } catch (CancellationException e) {
                    throw e;
                } catch (TimeoutException e) {
                    error = "本地识别超时，已识别部分保留；请拆分长图后重试";
                    // Do not accumulate more native tasks/bitmaps after an earlier timed-out task is still running.
                    unavailable = "前一张图片识别超时，这张尚未处理，请重新分批导入";
                } catch (OutOfMemoryError e) {
                    error = "图片占用内存过大，已识别部分保留；请拆分长图或分批导入";
                    unavailable = "设备内存不足，这张尚未处理，请分批导入";
                } catch (Exception e) { error = friendly(e); }
                finally { if (decoder != null && !decoder.isRecycled()) decoder.recycle(); }
                note += statistics.summary();
                out.add(new Page(i, name, ChatOcrLayout.text(lines), error, note));
                notify(progress, i + 1, selected.size(), error.isEmpty() ? "这一张识别完成，请稍后核对文字" : error);
            }
        } finally {
            if (recognizer != null) { try { recognizer.close(); } catch (RuntimeException ignored) {} }
        }
        return out;
    }

    /** A local model check with fixed, opaque pixels. It never accesses screenshots, files, network or AI. */
    public static String selfTest() {
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("请在后台线程运行识别自检");
        Bitmap bitmap = null;
        TextRecognizer recognizer = null;
        Task<Text> task = null;
        try {
            bitmap = Bitmap.createBitmap(1100, 420, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.BLACK); paint.setTypeface(Typeface.DEFAULT); paint.setTextSize(64);
            canvas.drawText("聊天识别测试", 48, 110, paint);
            canvas.drawText("峰值人数 500", 48, 220, paint);
            canvas.drawText("交付时间待确认 12345", 48, 330, paint);
            recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
            final Bitmap input = bitmap;
            task = recognizer.process(InputImage.fromBitmap(input, 0));
            task.addOnCompleteListener(Runnable::run, complete -> {
                if (!input.isRecycled()) input.recycle();
            });
            Text result = Tasks.await(task, 30, TimeUnit.SECONDS);
            String recognized = result == null || result.getText() == null ? "" : result.getText().trim();
            int chinese = 0;
            for (int i = 0; i < recognized.length(); i++) {
                char ch = recognized.charAt(i);
                if (ch >= '\u3400' && ch <= '\u9fff') chinese++;
            }
            boolean digits = recognized.contains("500") || recognized.contains("12345");
            String prefix = chinese >= 3 && digits ? "本地识别自检通过：已识别固定中文和数字。"
                    : recognized.isEmpty() ? "本地识别自检未通过：固定测试图也返回了空文字。"
                    : "本地识别自检未完整通过：返回了文字，但未同时识别出测试中文和数字。";
            return prefix + "\n测试图：1100×420，白底黑字，不含聊天内容。\n实际识别："
                    + (recognized.isEmpty() ? "（空）" : recognized.substring(0, Math.min(recognized.length(), 1200)))
                    + "\n这个结果只检查本机识别链路，不能证明真实截图内容正确。";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); return "本地识别自检已取消。";
        } catch (TimeoutException e) {
            return "本地识别自检未完成：固定测试图在 30 秒内未返回结果。";
        } catch (Exception | OutOfMemoryError e) {
            String type = e.getClass().getSimpleName();
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            String message = cause.getMessage() == null ? "" : cause.getMessage().replace('\n', ' ').replace('\r', ' ');
            return "本地识别自检失败：" + type + (message.isEmpty() ? "" : " · " + message.substring(0, Math.min(message.length(), 300)));
        } finally {
            if (task == null && bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
            if (recognizer != null) { try { recognizer.close(); } catch (RuntimeException ignored) {} }
        }
    }

    private static byte[] readImage(Context context, Uri uri) throws IOException {
        if (uri == null) throw new IOException("图片地址已失效，请重新选择");
        try (InputStream in = context.getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IOException("无法打开图片，请重新选择");
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("截图识别已取消");
                if (out.size() + count > MAX_BYTES) throw new IOException("单张图片超过 20MB，请拆分或另存后导入");
                out.write(buffer, 0, count);
            }
            if (out.size() == 0) throw new IOException("图片文件为空，请重新选择");
            return out.toByteArray();
        }
    }

    private static int orientation(byte[] bytes, String mime) throws IOException {
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            int value = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            return value == ExifInterface.ORIENTATION_UNDEFINED ? ExifInterface.ORIENTATION_NORMAL : value;
        } catch (IOException e) {
            // Older Android's platform ExifInterface cannot inspect PNG/WebP. Accept plain
            // screenshots only; if EXIF is present, require a correctly saved orientation instead of guessing.
            if ("image/gif".equals(mime)) return 1;
            if (("image/png".equals(mime) || "image/webp".equals(mime)) && !hasExifChunk(bytes, mime)) return 1;
            throw new IOException("图片方向信息无法读取，请在相册旋转为正向并另存后导入");
        }
    }

    private static boolean hasExifChunk(byte[] bytes, String mime) {
        if ("image/png".equals(mime)) {
            int position = 8;
            while (position + 12 <= bytes.length) {
                long length = ((long) (bytes[position] & 255) << 24) | ((long) (bytes[position + 1] & 255) << 16)
                        | ((long) (bytes[position + 2] & 255) << 8) | (bytes[position + 3] & 255);
                if (bytes[position + 4] == 'e' && bytes[position + 5] == 'X'
                        && bytes[position + 6] == 'I' && bytes[position + 7] == 'f') return true;
                long next = position + length + 12;
                if (next > bytes.length || next <= position) break;
                position = (int) next;
            }
        } else if ("image/webp".equals(mime)) {
            int position = 12;
            while (position + 8 <= bytes.length) {
                if (bytes[position] == 'E' && bytes[position + 1] == 'X'
                        && bytes[position + 2] == 'I' && bytes[position + 3] == 'F') return true;
                long length = (bytes[position + 4] & 255) | ((long) (bytes[position + 5] & 255) << 8)
                        | ((long) (bytes[position + 6] & 255) << 16) | ((long) (bytes[position + 7] & 255) << 24);
                long next = position + 8 + length + (length & 1);
                if (next > bytes.length || next <= position) break;
                position = (int) next;
            }
        }
        return false;
    }

    private static Bitmap decodeTile(BitmapRegionDecoder decoder, ChatOcrLayout.Plan plan, ChatOcrLayout.Tile tile) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = plan.sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        ChatOcrLayout.Region region = tile.raw;
        Bitmap raw = decoder.decodeRegion(new Rect(region.left, region.top, region.right, region.bottom), options);
        if (raw == null) throw new IOException("长图分段读取失败，请拆分后重新选择");
        if (plan.orientation == 1) return raw;
        Matrix matrix = new Matrix();
        switch (plan.orientation) {
            case 2: matrix.setValues(new float[]{-1,0,0, 0,1,0, 0,0,1}); break;
            case 3: matrix.setValues(new float[]{-1,0,0, 0,-1,0, 0,0,1}); break;
            case 4: matrix.setValues(new float[]{1,0,0, 0,-1,0, 0,0,1}); break;
            case 5: matrix.setValues(new float[]{0,1,0, 1,0,0, 0,0,1}); break;
            case 6: matrix.setValues(new float[]{0,-1,0, 1,0,0, 0,0,1}); break;
            case 7: matrix.setValues(new float[]{0,-1,0, -1,0,0, 0,0,1}); break;
            case 8: matrix.setValues(new float[]{0,1,0, -1,0,0, 0,0,1}); break;
            default: raw.recycle(); throw new IOException("图片方向不受支持，请旋转后另存");
        }
        try {
            Bitmap rotated = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), matrix, true);
            if (rotated != raw) raw.recycle();
            return rotated;
        } catch (RuntimeException | OutOfMemoryError e) { if (!raw.isRecycled()) raw.recycle(); throw e; }
    }

    private static final class OcrStats {
        int tiles, nativeChars, blocks, lines, retained, blockFallbacks, tileFallbacks;
        String summary() {
            String value = "\n识别诊断：已处理 " + tiles + " 段；分段累计原生文字 " + nativeChars
                    + " 字、" + blocks + " 块、" + lines + " 行；保留 " + retained + " 行或文字块。";
            if (blockFallbacks > 0) value += "已保留 " + blockFallbacks + " 个无逐行结果的原生文字块。";
            if (tileFallbacks > 0) value += "有 " + tileFallbacks
                    + " 个原生文字结果缺少精确位置，已保留正文；其中的阅读顺序和分段位置需核对。";
            return value;
        }
    }

    private static void collect(Text recognized, ChatOcrLayout.Plan plan, ChatOcrLayout.Tile tile,
                                int bitmapWidth, int bitmapHeight, List<ChatOcrLayout.Line> out,
                                OcrStats statistics) throws IOException {
        statistics.tiles++;
        if (recognized == null) return;
        String nativeText = safeText(recognized.getText());
        statistics.nativeChars += nativeText.length();
        int before = out.size();
        double scaleX = (double) plan.width / bitmapWidth;
        double scaleY = (double) (tile.bottom - tile.top) / bitmapHeight;
        for (Text.TextBlock block : recognized.getTextBlocks()) {
            statistics.blocks++;
            int blockStart = out.size();
            for (Text.Line line : block.getLines()) {
                statistics.lines++;
                String lineText = safeText(line.getText());
                if (lineText.isEmpty()) continue;
                Rect box = line.getBoundingBox();
                if (box == null || box.width() <= 0 || box.height() <= 0) {
                    appendUnpositioned(lineText, plan, tile, out);
                    statistics.tileFallbacks++;
                } else appendPositioned(lineText, box, plan, tile, bitmapWidth, bitmapHeight, scaleX, scaleY, out);
            }
            String blockText = safeText(block.getText());
            if (out.size() == blockStart && !blockText.isEmpty()) {
                statistics.blockFallbacks++;
                Rect box = block.getBoundingBox();
                if (box != null && box.width() > 0 && box.height() > 0)
                    appendPositioned(blockText, box, plan, tile, bitmapWidth, bitmapHeight, scaleX, scaleY, out);
                else {
                    appendUnpositioned(blockText, plan, tile, out);
                    statistics.tileFallbacks++;
                }
            }
        }
        if (out.size() == before && !nativeText.isEmpty()) {
            appendUnpositioned(nativeText, plan, tile, out);
            statistics.tileFallbacks++;
        }
        statistics.retained += out.size() - before;
    }

    private static String safeText(String value) { return value == null ? "" : value.trim(); }

    private static void appendPositioned(String text, Rect box, ChatOcrLayout.Plan plan, ChatOcrLayout.Tile tile,
                                         int width, int height, double scaleX, double scaleY,
                                         List<ChatOcrLayout.Line> out) {
        double left = Math.max(0, Math.min(width, box.left)) * scaleX;
        double right = Math.max(0, Math.min(width, box.right)) * scaleX;
        double top = tile.top + Math.max(0, Math.min(height, box.top)) * scaleY;
        double bottom = tile.top + Math.max(0, Math.min(height, box.bottom)) * scaleY;
        out.add(new ChatOcrLayout.Line(text, left, top, right, bottom, tile.index, tile.top, tile.bottom));
    }

    private static void appendUnpositioned(String text, ChatOcrLayout.Plan plan, ChatOcrLayout.Tile tile,
                                           List<ChatOcrLayout.Line> out) {
        // The only known region is the full input tile. Do not invent individual line positions.
        out.add(new ChatOcrLayout.Line(text, 0, tile.top, plan.width, tile.bottom,
                tile.index, tile.top, tile.bottom));
    }

    private static int characterCount(List<ChatOcrLayout.Line> lines) {
        int count = 0;
        for (ChatOcrLayout.Line line : lines) count += line.text.length();
        return count;
    }

    private static String nameOf(Context context, Uri uri, int index) {
        if (uri != null) {
            try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (name != null && !name.trim().isEmpty()) return name.length() > 100 ? name.substring(0, 100) : name;
                }
            } catch (RuntimeException ignored) {}
        }
        return "截图 " + (index + 1);
    }

    private static String friendly(Exception error) {
        if (error instanceof SecurityException) return "没有读取这张图片的权限，请从相册重新选择";
        if (error instanceof IOException || error instanceof IllegalArgumentException) {
            String message = error.getMessage();
            return message == null || message.isEmpty() ? "图片读取失败，请重新选择" : message;
        }
        if (error instanceof ExecutionException) return "本地文字识别失败，已识别部分保留；请重新选择清晰截图后重试";
        return "截图识别未完成，已识别部分保留；请稍后重试";
    }

    private static void notify(Progress callback, int current, int total, String note) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("截图识别已取消");
        if (callback != null) {
            try { callback.update(current, total, note); }
            catch (CancellationException e) { throw e; }
            catch (RuntimeException ignored) {}
        }
    }
}
