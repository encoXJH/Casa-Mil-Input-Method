package com.casamila.ime;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * M6.19 资料文件解析：TXT / MD / DOCX / PDF 转纯文本，全部本地完成。
 * - TXT/MD：按 UTF-8 读，兼容 BOM 与 GBK。
 * - DOCX：本质是 zip，读 word/document.xml，去标签、还原段落与实体。
 * - PDF：尽力解析（解压流 + ToUnicode 映射）；扫描版或特殊编码读不出时，
 *   note 会明确提示用户改用「复制文字 → 粘贴资料」，绝不返回乱码糊弄人。
 */
public final class DocParser {
    private static final int MAX_BYTES = 8 * 1024 * 1024;   // 单文件最多读 8MB

    public static final class Result {
        public String text = "";
        public String note = "";
    }

    private DocParser() {}

    /** 取文件显示名 */
    public static String nameOf(Context c, Uri uri) {
        String name = "";
        try {
            Cursor cur = c.getContentResolver().query(uri, null, null, null, null);
            if (cur != null) {
                int i = cur.getColumnIndex("display_name");
                if (i < 0) i = cur.getColumnIndex("_display_name");
                if (i >= 0 && cur.moveToFirst()) name = cur.getString(i);
                cur.close();
            }
        } catch (Throwable ignored) {}
        if (name == null || name.isEmpty()) {
            String s = uri.getLastPathSegment();
            name = s == null ? "资料" : s;
        }
        return name;
    }

    /** 主入口：按文件名后缀分流 */
    public static Result parse(Context c, Uri uri) {
        Result r = new Result();
        String name = nameOf(c, uri);
        String lower = name.toLowerCase();
        try {
            byte[] bytes = readAll(c, uri);
            if (bytes == null || bytes.length == 0) {
                r.note = "文件是空的，没读到内容";
                return r;
            }
            if (lower.endsWith(".docx")) {
                r.text = parseDocx(bytes);
                if (r.text.trim().isEmpty()) r.note = "这份 Word 里没找到可读取的文字";
            } else if (lower.endsWith(".doc")) {
                r.note = "老版 .doc 不支持，请先另存为 .docx 再导入";
            } else if (lower.endsWith(".pdf")) {
                r.text = parsePdf(bytes);
                if (r.text.trim().length() < 20) {
                    r.note = "这份 PDF 可能是扫描版或特殊编码，本地读不出文字。"
                           + "请在 PDF 里全选复制文字，再用「粘贴资料」添加。";
                    r.text = "";
                }
            } else {
                r.text = parsePlain(bytes);
                if (r.text.trim().isEmpty()) r.note = "没读到文字内容";
            }
        } catch (Throwable t) {
            r.note = "读取失败：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        }
        return r;
    }

    private static byte[] readAll(Context c, Uri uri) throws Exception {
        InputStream in = c.getContentResolver().openInputStream(uri);
        if (in == null) return null;
        try (InputStream is = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = is.read(buf)) != -1) {
                if (total + n > MAX_BYTES) throw new IOException("文件超过 8MB，请拆分后导入");
                bos.write(buf, 0, n);
                total += n;
            }
            return bos.toByteArray();
        }
    }

    // ---------------- 纯文本 ----------------
    private static String parsePlain(byte[] bytes) {
        String s = new String(bytes, StandardCharsets.UTF_8);
        // UTF-8 解出大量替换符 → 尝试 GBK
        int bad = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\uFFFD') bad++;
        if (bad > s.length() / 50 && bad > 3) {
            try { s = new String(bytes, "GBK"); } catch (Throwable ignored) {}
        }
        if (s.length() > 0 && s.charAt(0) == '\uFEFF') s = s.substring(1);
        return s;
    }

    // ---------------- DOCX ----------------
    private static String parseDocx(byte[] bytes) {
        ByteArrayOutputStream xml = new ByteArrayOutputStream();
        try (ZipInputStream zis = new ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zis.getNextEntry()) != null) {
                if ("word/document.xml".equals(e.getName())) {
                    int n;
                    while ((n = zis.read(buf)) != -1) {
                        if (xml.size() + n > MAX_BYTES) throw new IOException("Word 正文超过 8MB，请拆分后导入");
                        xml.write(buf, 0, n);
                    }
                    break;
                }
            }
        } catch (Throwable t) {
            return "";
        }
        if (xml.size() == 0) return "";
        // Decode once: a Chinese UTF-8 character may span two read buffers.
        String s = new String(xml.toByteArray(), StandardCharsets.UTF_8);
        // 段落 / 换行 / 制表先转成占位，再去标签
        s = s.replace("</w:p>", "\n")
             .replace("<w:p/>", "\n")
             .replace("<w:br/>", "\n")
             .replace("<w:tab/>", " ");
        StringBuilder out = new StringBuilder();
        boolean inTag = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '<') { inTag = true; continue; }
            if (ch == '>') { inTag = false; continue; }
            if (!inTag) out.append(ch);
        }
        return unescapeXml(out.toString());
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        String t = s.replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&");
        // 数字实体 &#123; / &#x4E2D;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < t.length()) {
            if (i + 2 < t.length() && t.charAt(i) == '&' && t.charAt(i + 1) == '#') {
                int j = t.indexOf(';', i + 2);
                if (j > i && j - i <= 12) {
                    String num = t.substring(i + 2, j);
                    try {
                        int code = num.startsWith("x") || num.startsWith("X")
                                ? Integer.parseInt(num.substring(1), 16)
                                : Integer.parseInt(num);
                        out.append((char) code);
                        i = j + 1;
                        continue;
                    } catch (Throwable ignored) {}
                }
            }
            out.append(t.charAt(i));
            i++;
        }
        return out.toString();
    }

    // ---------------- PDF（尽力而为） ----------------
    /** 把字节按 ISO-8859-1 当字符串，保住每个字节 */
    private static String latin(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    /** 解压 PDF 流：FlateDecode（zlib），失败就原样返回 */
    private static byte[] inflate(byte[] raw) {
        try {
            Inflater inf = new Inflater();
            inf.setInput(raw);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n <= 0) break;
                bos.write(buf, 0, n);
            }
            inf.end();
            return bos.toByteArray();
        } catch (Throwable t) {
            return raw;
        }
    }

    /** 解析 ToUnicode CMap：字符码 -> Unicode */
    private static void parseCMap(String cmap, Map<Integer, String> map) {
        try {
            // beginbfchar ... endbfchar
            int p = 0;
            while ((p = cmap.indexOf("beginbfchar", p)) >= 0) {
                int end = cmap.indexOf("endbfchar", p);
                if (end < 0) break;
                String body = cmap.substring(p + 11, end);
                int q = 0;
                while (true) {
                    int a = body.indexOf('<', q);
                    if (a < 0) break;
                    int b = body.indexOf('>', a);
                    int c = body.indexOf('<', b + 1);
                    int d = body.indexOf('>', c + 1);
                    if (b < 0 || c < 0 || d < 0) break;
                    try {
                        int code = Integer.parseInt(body.substring(a + 1, b), 16);
                        String uni = hexToUnicode(body.substring(c + 1, d));
                        if (uni != null) map.put(code, uni);
                    } catch (Throwable ignored) {}
                    q = d + 1;
                }
                p = end + 9;
            }
            // beginbfrange ... endbfrange（只处理 lo hi <start> 连续段）
            p = 0;
            while ((p = cmap.indexOf("beginbfrange", p)) >= 0) {
                int end = cmap.indexOf("endbfrange", p);
                if (end < 0) break;
                String body = cmap.substring(p + 12, end);
                String[] lines = body.split("[\\r\\n]+");
                for (String line : lines) {
                    int a = line.indexOf('<'), b = line.indexOf('>', a);
                    int c = b < 0 ? -1 : line.indexOf('<', b + 1);
                    int d = c < 0 ? -1 : line.indexOf('>', c + 1);
                    int e = d < 0 ? -1 : line.indexOf('<', d + 1);
                    int f = e < 0 ? -1 : line.indexOf('>', e + 1);
                    if (a < 0 || b < 0 || c < 0 || d < 0 || e < 0 || f < 0) continue;
                    try {
                        int lo = Integer.parseInt(line.substring(a + 1, b), 16);
                        int hi = Integer.parseInt(line.substring(c + 1, d), 16);
                        int start = Integer.parseInt(line.substring(e + 1, f), 16);
                        for (int code = lo; code <= hi && code - lo < 65536; code++) {
                            map.put(code, String.valueOf((char) (start + code - lo)));
                        }
                    } catch (Throwable ignored) {}
                }
                p = end + 9;
            }
        } catch (Throwable ignored) {}
    }

    private static String hexToUnicode(String hex) {
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i + 3 < hex.length() + 1; i += 4) {
                String part = hex.substring(i, Math.min(i + 4, hex.length()));
                sb.append((char) Integer.parseInt(part, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 收集所有 stream：返回 (是否CMap, 内容字节) */
    private static List<byte[]> streams(byte[] bytes, boolean cmapOnly) {
        List<byte[]> out = new ArrayList<>();
        String s = latin(bytes);
        int p = 0;
        while (true) {
            int st = s.indexOf("stream", p);
            if (st < 0) break;
            int eol = st + 6;
            if (eol < s.length() && s.charAt(eol) == '\r') eol++;
            if (eol < s.length() && s.charAt(eol) == '\n') eol++;
            int en = s.indexOf("endstream", eol);
            if (en < 0) break;
            byte[] raw = new byte[en - eol];
            System.arraycopy(bytes, eol, raw, 0, raw.length);
            byte[] data = inflate(raw);
            String head = latin(data);
            boolean isCmap = head.contains("beginbfchar") || head.contains("beginbfrange");
            if (!cmapOnly || isCmap) out.add(data);
            p = en + 9;
        }
        return out;
    }

    /** 把 PDF 字符串字面量 (...) 里的字节按映射解成文本 */
    private static String decodePdfString(byte[] content, Map<Integer, String> cmap) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        boolean twoByte = !cmap.isEmpty();
        while (i < content.length) {
            int code;
            if (twoByte && i + 1 < content.length) {
                code = ((content[i] & 0xFF) << 8) | (content[i + 1] & 0xFF);
                i += 2;
            } else {
                code = content[i] & 0xFF;
                i += 1;
            }
            String uni = cmap.get(code);
            if (uni != null) out.append(uni);
            else if (code >= 32 && code < 127) out.append((char) code);
        }
        return out.toString();
    }

    private static String parsePdf(byte[] bytes) {
        // 1) 先收 CMap
        Map<Integer, String> cmap = new HashMap<>();
        for (byte[] data : streams(bytes, true)) {
            parseCMap(latin(data), cmap);
        }
        // 2) 收内容流，抓 (...)Tj 与 [...]TJ
        StringBuilder out = new StringBuilder();
        for (byte[] data : streams(bytes, false)) {
            String s = latin(data);
            if (!s.contains(" BT") && !s.startsWith("BT") && !s.contains("Tj") && !s.contains("TJ")) continue;
            int p = 0;
            while (p < s.length()) {
                int par = s.indexOf('(', p);
                if (par < 0) break;
                ByteArrayOutputStream lit = new ByteArrayOutputStream();
                int i = par + 1;
                int depth = 1;
                while (i < s.length() && depth > 0) {
                    char ch = s.charAt(i);
                    if (ch == '\\' && i + 1 < s.length()) {
                        char nx = s.charAt(i + 1);
                        if (nx == 'n') lit.write('\n');
                        else if (nx == 'r') lit.write('\r');
                        else if (nx == 't') lit.write('\t');
                        else if (nx >= '0' && nx <= '7') {
                            int oct = nx - '0';
                            if (i + 2 < s.length() && s.charAt(i + 2) >= '0' && s.charAt(i + 2) <= '7') {
                                oct = oct * 8 + (s.charAt(i + 2) - '0'); i++;
                            }
                            lit.write(oct);
                        } else lit.write(nx);
                        i += 2;
                        continue;
                    }
                    if (ch == '(') depth++;
                    else if (ch == ')') { depth--; if (depth == 0) { i++; break; } }
                    if (depth > 0) lit.write((byte) ch);
                    i++;
                }
                String txt = decodePdfString(lit.toByteArray(), cmap);
                out.append(txt);
                // 看后面紧跟 Td/TD/T*/' 之类，粗略断行
                String tail = s.substring(Math.min(i, s.length()), Math.min(i + 12, s.length()));
                if (tail.contains("T*") || tail.contains("Td") || tail.contains("TD") || tail.startsWith("'")) {
                    out.append('\n');
                }
                p = i;
            }
            out.append('\n');
        }
        return out.toString();
    }
}
