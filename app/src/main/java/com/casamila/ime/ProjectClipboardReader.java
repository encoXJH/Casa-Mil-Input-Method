package com.casamila.ime;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Looper;
import android.text.Html;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Reads a captured clipboard snapshot. Content providers are accessed only on a worker thread. */
public final class ProjectClipboardReader {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_DEPTH = 2;
    private static final int MAX_ITEMS = 256;

    private ProjectClipboardReader() {}

    public static final class Result {
        public final String text, error, source, details;
        /** Counts refer to the top-level clipboard, including on whole-import failure. */
        public final int itemCount, readItems;

        private Result(String text, String error, String source, String details, int itemCount, int readItems) {
            this.text = text; this.error = error; this.source = source; this.details = details;
            this.itemCount = itemCount; this.readItems = readItems;
        }

        public boolean success() { return error.isEmpty() && !text.isEmpty(); }
    }

    private static final class Part {
        final String text, source;
        Part(String text, String source) throws ReadFailure {
            String value = text == null ? "" : text;
            if (value.startsWith("\uFEFF")) value = value.substring(1);
            value = value.trim();
            if (value.isEmpty()) throw new ReadFailure("EMPTY", "未提供可读取的文字");
            if (value.length() > ProjectStore.MAX_TEXT_CHARS)
                throw new ReadFailure("LIMIT", "文字超过单次 20000 字，请分批复制；未截断导入");
            this.text = value; this.source = source;
        }
    }

    private static final class ReadFailure extends Exception {
        final String code;
        ReadFailure(String code, String message) { super(message); this.code = code; }
    }

    private static final class Reader {
        final ContentResolver resolver;
        final StringBuilder details = new StringBuilder();
        final IdentityHashMap<ClipData, Boolean> seen = new IdentityHashMap<>();
        final Set<String> sources = new LinkedHashSet<>();
        int visitedItems;
        Reader(Context context) { resolver = context.getContentResolver(); }

        Part item(ClipData.Item item, int depth, String label) throws ReadFailure {
            if (depth > MAX_DEPTH) throw new ReadFailure("DEPTH", "分享内容嵌套过深，未导入");
            if (++visitedItems > MAX_ITEMS) throw new ReadFailure("ITEM_LIMIT", "剪贴板条目过多，请分批复制");
            if (item == null) throw new ReadFailure("EMPTY_ITEM", "存在空的剪贴板条目");
            CharSequence raw;
            String html;
            Uri uri;
            Intent intent;
            try {
                raw = item.getText(); html = item.getHtmlText(); uri = item.getUri(); intent = item.getIntent();
            } catch (RuntimeException e) { throw new ReadFailure("ITEM_ACCESS", "无法读取剪贴板条目"); }
            details.append(label).append("：文字=").append(raw != null)
                    .append("，HTML=").append(html != null).append("，URI类型=").append(scheme(uri))
                    .append("，Intent=").append(intent != null);
            if (raw != null) details.append("，直接文字长度=").append(raw.length());
            details.append('\n');
            Part part;
            if (raw != null && !raw.toString().trim().isEmpty()) part = new Part(raw.toString(), "direct");
            else if (html != null && !html.trim().isEmpty()) part = html(html, "html");
            else if (uri != null) part = provider(uri);
            else if (intent != null) part = intent(intent, depth + 1, label + "/分享");
            else throw new ReadFailure("NO_TEXT", "此条目没有可读取文字；可能只提供了其他应用内部使用的数据");
            sources.add(part.source);
            details.append(label).append("：读取来源=").append(part.source)
                    .append("，文字长度=").append(part.text.length()).append('\n');
            return part;
        }

        Part clip(ClipData clip, int depth, String label) throws ReadFailure {
            if (clip == null || clip.getItemCount() == 0) throw new ReadFailure("EMPTY", "剪贴板中没有条目");
            if (depth > MAX_DEPTH || seen.put(clip, Boolean.TRUE) != null)
                throw new ReadFailure("DEPTH", "分享内容循环或嵌套过深，未导入");
            StringBuilder out = new StringBuilder();
            try {
                for (int i = 0; i < clip.getItemCount(); i++) append(out, item(clip.getItemAt(i), depth, label + (i + 1)).text);
                return new Part(out.toString(), "intent-clip");
            } finally { seen.remove(clip); }
        }

        Part intent(Intent intent, int depth, String label) throws ReadFailure {
            if (depth > MAX_DEPTH) throw new ReadFailure("DEPTH", "分享内容嵌套过深，未导入");
            try {
                String action = intent.getAction();
                String type = intent.getType();
                boolean shared = Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)
                        || (type != null && type.toLowerCase(Locale.ROOT).startsWith("text/"));
                if (!shared) throw new ReadFailure("INTENT_NOT_TEXT", "此项是应用内部操作信息，未提供共享聊天文字");
                CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (text != null && !text.toString().trim().isEmpty()) return new Part(text.toString(), "intent-text");
                ArrayList<CharSequence> texts = intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT);
                if (texts != null && !texts.isEmpty()) {
                    StringBuilder out = new StringBuilder();
                    for (CharSequence entry : texts) append(out, new Part(entry == null ? null : entry.toString(), "intent-text").text);
                    return new Part(out.toString(), "intent-text-list");
                }
                String html = intent.getStringExtra(Intent.EXTRA_HTML_TEXT);
                if (html != null && !html.trim().isEmpty()) return html(html, "intent-html");
                if (intent.getClipData() != null) return clip(intent.getClipData(), depth, label);
                if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
                    ArrayList<Uri> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                    if (streams != null && !streams.isEmpty()) {
                        StringBuilder out = new StringBuilder();
                        for (Uri stream : streams) append(out, provider(stream).text);
                        return new Part(out.toString(), "intent-provider-list");
                    }
                } else {
                    Object stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                    if (stream instanceof Uri) return provider((Uri) stream);
                }
            } catch (SecurityException e) { throw new ReadFailure("DENIED", "分享内容未授予读取权限，请重新复制后重试"); }
            catch (RuntimeException e) { throw new ReadFailure("INTENT_ACCESS", "无法读取分享内容，未导入不完整文字"); }
            throw new ReadFailure("NO_TEXT", "分享条目没有提供可读取的文字内容");
        }

        Part provider(Uri uri) throws ReadFailure {
            if (uri == null || !"content".equalsIgnoreCase(uri.getScheme()))
                throw new ReadFailure("NOT_CONTENT", "剪贴板只提供地址，未提供可读取的聊天正文");
            LinkedHashSet<String> types = new LinkedHashSet<>();
            types.add("text/plain");
            String directType = null;
            try {
                directType = resolver.getType(uri);
                String[] advertised = resolver.getStreamTypes(uri, "text/*");
                if (advertised != null) for (String type : advertised) if (isText(type)) types.add(type);
                if (isText(directType)) types.add(directType);
            } catch (SecurityException e) { throw new ReadFailure("DENIED", "内容地址未授予文字读取权限，请重新复制后重试"); }
            catch (RuntimeException ignored) { /* Some providers implement only typed reads. */ }
            ReadFailure contentFailure = null;
            for (String type : types) {
                try (AssetFileDescriptor descriptor = resolver.openTypedAssetFileDescriptor(uri, type, null)) {
                    if (descriptor == null) continue;
                    try (InputStream in = descriptor.createInputStream()) {
                        String text = readText(in);
                        return isHtml(type) ? html(text, "provider-html") : new Part(text, "provider-text");
                    }
                } catch (SecurityException e) { throw new ReadFailure("DENIED", "内容地址未授予文字读取权限，请重新复制后重试"); }
                catch (ReadFailure e) {
                    if ("LIMIT".equals(e.code)) throw e;
                    contentFailure = e;
                } catch (IOException | RuntimeException ignored) { /* Try the provider's other advertised text representations. */ }
            }
            // Open raw streams only when the provider explicitly declares text. Never consume arbitrary binary files.
            if (isText(directType)) {
                try (InputStream in = resolver.openInputStream(uri)) {
                    if (in != null) {
                        String text = readText(in);
                        return isHtml(directType) ? html(text, "provider-html") : new Part(text, "provider-text");
                    }
                } catch (SecurityException e) { throw new ReadFailure("DENIED", "内容地址未授予文字读取权限，请重新复制后重试"); }
                catch (ReadFailure e) { throw e; }
                catch (IOException | RuntimeException ignored) {}
            }
            if (contentFailure != null) throw contentFailure;
            throw new ReadFailure("PROVIDER_NO_TEXT", "内容地址没有提供可读取的文字版本；未把地址或转发标记当成聊天正文");
        }
    }

    /** Returns no partial text on failure. No URI, Intent or exception details are exposed or logged. */
    public static Result read(Context context, ClipData clip) {
        int count = clip == null ? 0 : clip.getItemCount();
        if (Looper.myLooper() == Looper.getMainLooper())
            return new Result("", "剪贴板文字需要在后台读取", "", "读取未开始：主线程保护", count, 0);
        if (context == null || count == 0)
            return new Result("", "当前剪贴板没有可读取的条目", "", "条目数=" + count, count, 0);
        Reader reader = new Reader(context);
        reader.details.append("条目数=").append(count).append("，类型=").append(mimes(clip.getDescription())).append('\n');
        if (count > MAX_ITEMS) return new Result("", "剪贴板条目过多，请分批复制", "", reader.details.toString(), count, 0);
        reader.seen.put(clip, Boolean.TRUE);
        StringBuilder out = new StringBuilder();
        int read = 0;
        String failure = "";
        for (int i = 0; i < count; i++) {
            try {
                Part part = reader.item(clip.getItemAt(i), 0, "条目" + (i + 1));
                read++;
                append(out, part.text);
            } catch (ReadFailure e) {
                if (failure.isEmpty()) failure = "第 " + (i + 1) + " 项：" + e.getMessage();
                reader.details.append("条目").append(i + 1).append("：读取状态=").append(e.code).append('\n');
            } catch (RuntimeException e) {
                if (failure.isEmpty()) failure = "无法完整读取剪贴板内容，请重新复制后重试";
                reader.details.append("条目").append(i + 1).append("：读取状态=ACCESS_FAILED\n");
            }
        }
        reader.details.append("成功读取条目=").append(read).append('/').append(count);
        String source = String.join("+", reader.sources);
        if (!failure.isEmpty()) return new Result("", failure + "。本次未导入不完整文字。", source, reader.details.toString(), count, read);
        return new Result(out.toString(), "", source, reader.details.toString(), count, read);
    }

    private static void append(StringBuilder out, String text) throws ReadFailure {
        int total = out.length() + (out.length() == 0 ? 0 : 1) + text.length();
        if (total > ProjectStore.MAX_TEXT_CHARS)
            throw new ReadFailure("LIMIT", "合计文字超过单次 20000 字，请分批复制；未截断导入");
        if (out.length() > 0) out.append('\n');
        out.append(text);
    }

    private static Part html(String text, String source) throws ReadFailure {
        if (text.length() > MAX_BYTES) throw new ReadFailure("LIMIT", "HTML内容过大，请分批复制");
        return new Part(Html.fromHtml(text, Html.FROM_HTML_MODE_COMPACT).toString(), source);
    }

    private static String readText(InputStream in) throws IOException, ReadFailure {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (out.size() + n > MAX_BYTES) throw new ReadFailure("LIMIT", "共享文字流超过8MB，请分批复制");
            out.write(buffer, 0, n);
        }
        byte[] bytes = out.toByteArray();
        try {
            if (bytes.length >= 2 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE)
                return StandardCharsets.UTF_16LE.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, 2, bytes.length - 2)).toString();
            if (bytes.length >= 2 && bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF)
                return StandardCharsets.UTF_16BE.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, 2, bytes.length - 2)).toString();
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) { throw new ReadFailure("ENCODING", "共享内容不是可识别的文字编码，未导入乱码"); }
    }

    private static boolean isText(String type) { return type != null && type.toLowerCase(Locale.ROOT).startsWith("text/"); }
    private static boolean isHtml(String type) {
        return type != null && type.toLowerCase(Locale.ROOT).split(";", 2)[0].trim().equals("text/html");
    }

    private static String scheme(Uri uri) {
        if (uri == null) return "无";
        String scheme = uri.getScheme();
        if (scheme == null) return "其他";
        String lower = scheme.toLowerCase(Locale.ROOT);
        return lower.equals("content") || lower.equals("file") || lower.equals("https") || lower.equals("http") ? lower : "其他";
    }

    private static String mimes(ClipDescription description) {
        if (description == null) return "未知";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(description.getMimeTypeCount(), 8); i++) {
            String value = description.getMimeType(i);
            String base = value == null ? "" : value.toLowerCase(Locale.ROOT).split(";", 2)[0].trim();
            boolean safe = base.length() <= 80 && base.matches("[a-z0-9.+*_-]+/[a-z0-9.+*_-]+");
            if (i > 0) out.append(',');
            out.append(safe ? base : "未知");
        }
        return out.toString();
    }
}
