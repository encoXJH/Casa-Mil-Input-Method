package com.casamila.ime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Pure geometry shared by the screenshot decoder and host regression checks. */
final class ChatOcrLayout {
    static final int MAX_DIMENSION = 100000;
    static final int MAX_WIDTH = 1600;
    static final int TILE_HEIGHT = 2000;
    static final int OVERLAP = 120;
    static final int MAX_TILES = 80;

    private ChatOcrLayout() {}

    static final class Region {
        final int left, top, right, bottom;
        Region(int left, int top, int right, int bottom) {
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
        }
        int width() { return right - left; }
        int height() { return bottom - top; }
    }

    static final class Tile {
        final int index, top, bottom;
        final Region raw;
        Tile(int index, int top, int bottom, Region raw) {
            this.index = index; this.top = top; this.bottom = bottom; this.raw = raw;
        }
    }

    static final class Plan {
        final int width, height, orientation, sample, cropTop, cropBottom;
        final List<Tile> tiles;
        Plan(int width, int height, int orientation, int sample, int cropTop, int cropBottom, List<Tile> tiles) {
            this.width = width; this.height = height; this.orientation = orientation;
            this.sample = sample; this.cropTop = cropTop; this.cropBottom = cropBottom; this.tiles = tiles;
        }
    }

    static Plan plan(int rawWidth, int rawHeight, int orientation) {
        return plan(rawWidth, rawHeight, orientation, false);
    }

    static Plan plan(int rawWidth, int rawHeight, int orientation, boolean trimChrome) {
        if (rawWidth < 1 || rawHeight < 1 || rawWidth > MAX_DIMENSION || rawHeight > MAX_DIMENSION)
            throw new IllegalArgumentException("图片尺寸无效或任一边超过 100000 像素，请拆分后导入");
        if (orientation < 1 || orientation > 8)
            throw new IllegalArgumentException("图片方向信息无法识别，请旋转为正向后另存");
        boolean swapped = orientation >= 5;
        int width = swapped ? rawHeight : rawWidth;
        int height = swapped ? rawWidth : rawHeight;
        int sample = 1;
        while ((width + sample - 1) / sample > MAX_WIDTH) sample *= 2;
        int tileHeight = TILE_HEIGHT * sample;
        int overlap = OVERLAP * sample;
        Region crop = crop(width, height, trimChrome);
        List<Tile> tiles = new ArrayList<>();
        int top = crop.top;
        while (top < crop.bottom) {
            if (tiles.size() >= MAX_TILES)
                throw new IllegalArgumentException("长图分段超过 80 段，请拆成多张截图");
            int bottom = (int) Math.min((long) crop.bottom, (long) top + tileHeight);
            tiles.add(new Tile(tiles.size(), top, bottom,
                    rawRegion(rawWidth, rawHeight, orientation, 0, top, width, bottom)));
            if (bottom == crop.bottom) break;
            top = bottom - overlap;
        }
        return new Plan(width, height, orientation, sample, crop.top, crop.bottom, tiles);
    }

    /** Conservative edge strips are based on screen WIDTH, so a long image never loses a height percentage. */
    static Region crop(int width, int height, boolean trimChrome) {
        if (!trimChrome || height < width || width < 32 || height < 64) return new Region(0, 0, width, height);
        int top = (int) Math.round(width * .14);
        int bottom = (int) Math.round(width * .16);
        // A very short portrait snippet is not assumed to contain a full phone header/footer.
        top = Math.min(top, height / 12);
        bottom = Math.min(bottom, height / 12);
        if (height - top - bottom < 32) return new Region(0, 0, width, height);
        return new Region(0, top, width, height - bottom);
    }

    /** Invert EXIF's visual coordinates; all crop bounds use pixel edges rather than pixel centers. */
    static Region rawRegion(int width, int height, int orientation, int left, int top, int right, int bottom) {
        switch (orientation) {
            case 1: return new Region(left, top, right, bottom);
            case 2: return new Region(width - right, top, width - left, bottom);
            case 3: return new Region(width - right, height - bottom, width - left, height - top);
            case 4: return new Region(left, height - bottom, right, height - top);
            case 5: return new Region(top, left, bottom, right);
            case 6: return new Region(top, height - right, bottom, height - left);
            case 7: return new Region(width - bottom, height - right, width - top, height - left);
            case 8: return new Region(width - bottom, left, width - top, right);
            default: throw new IllegalArgumentException("无法识别图片方向");
        }
    }

    static final class Line {
        final String text;
        final double left, top, right, bottom;
        final int tileIndex, tileTop, tileBottom;
        final double edgeMargin;

        Line(String text, double left, double top, double right, double bottom,
             int tileIndex, int tileTop, int tileBottom) {
            this.text = text == null ? "" : text.trim();
            this.left = left; this.top = top; this.right = right; this.bottom = bottom;
            this.tileIndex = tileIndex; this.tileTop = tileTop; this.tileBottom = tileBottom;
            this.edgeMargin = Math.min(top - tileTop, tileBottom - bottom);
        }
    }

    /** Never deduplicate phrases globally: identical text at another physical position is another line. */
    static List<Line> merge(List<Line> source) {
        List<Line> result = new ArrayList<>();
        for (Line next : source) {
            if (next == null || next.text.isEmpty()) continue;
            int duplicate = -1;
            for (int i = result.size() - 1; i >= 0; i--) {
                Line old = result.get(i);
                if (samePhysicalLine(old, next)) { duplicate = i; break; }
            }
            if (duplicate < 0) result.add(next);
            else if (next.edgeMargin > result.get(duplicate).edgeMargin) result.set(duplicate, next);
        }
        result.sort(Comparator.comparingDouble((Line line) -> line.top)
                .thenComparingDouble(line -> line.left)
                .thenComparingDouble(line -> line.bottom)
                .thenComparingInt(line -> line.tileIndex));
        return result;
    }

    private static boolean samePhysicalLine(Line a, Line b) {
        if (a.tileIndex == b.tileIndex || Math.abs(a.tileIndex - b.tileIndex) > 1
                || !comparisonText(a.text).equals(comparisonText(b.text))) return false;
        int overlapTop = Math.max(a.tileTop, b.tileTop);
        int overlapBottom = Math.min(a.tileBottom, b.tileBottom);
        if (overlapBottom <= overlapTop
                || Math.min(a.bottom, overlapBottom) <= Math.max(a.top, overlapTop)
                || Math.min(b.bottom, overlapBottom) <= Math.max(b.top, overlapTop)) return false;
        double intersectionX = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        double intersectionY = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
        double minWidth = Math.min(a.right - a.left, b.right - b.left);
        double minHeight = Math.min(a.bottom - a.top, b.bottom - b.top);
        return minWidth > 0 && minHeight > 0
                && intersectionX >= minWidth * .65 && intersectionY >= minHeight * .65;
    }

    private static String comparisonText(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch)) out.append(ch);
        }
        return out.toString();
    }

    static String text(List<Line> lines) {
        StringBuilder out = new StringBuilder();
        for (Line line : merge(lines)) {
            if (out.length() > 0) out.append('\n');
            out.append(line.text);
        }
        return out.toString();
    }
}
