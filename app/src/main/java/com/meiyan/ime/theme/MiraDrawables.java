package com.meiyan.ime.theme;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;

/** Creates fresh native drawables; never share a mutable drawable between views. */
public final class MiraDrawables {
    private MiraDrawables() {
    }

    public static GradientDrawable solid(int color, float radiusPx) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radiusPx);
        return drawable;
    }

    public static GradientDrawable outlined(int color, int strokeColor, int strokeWidthPx, float radiusPx) {
        GradientDrawable drawable = solid(color, radiusPx);
        drawable.setStroke(Math.max(1, strokeWidthPx), strokeColor);
        return drawable;
    }

    public static GradientDrawable vertical(int top, int bottom, int edge, float radiusPx) {
        GradientDrawable drawable = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, bottom});
        drawable.setCornerRadius(radiusPx);
        if (Color.alpha(edge) != 0) drawable.setStroke(1, edge);
        return drawable;
    }

    public static Drawable deck() {
        int top = MiraTheme.DECK_TOP;
        int bottom = MiraTheme.DECK_BOTTOM;
        if (MiraTheme.index == MiraTheme.MIRA) {
            return new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{top, bottom});
        }
        return vertical(top, bottom, Color.TRANSPARENT, 0);
    }

    public static Drawable panel(float radiusPx, boolean decorate) {
        int surface = MiraTheme.SETTINGS_CARD;
        Drawable base;
        if (usesFlatSurfaces()) {
            base = outlined(surface, MiraTheme.SETTINGS_LINE, 1, radiusPx);
        } else {
            int light = MiraTheme.blend(surface, Color.WHITE, MiraTheme.dark ? 0.035 : 0.44);
            int shade = MiraTheme.blend(surface, MiraTheme.DECK_BOTTOM,
                    MiraTheme.index == MiraTheme.MIRA ? 0.19 : 0.11);
            base = vertical(light, shade, MiraTheme.SETTINGS_LINE, radiusPx);
        }
        return decorate ? withOrnament(base, radiusPx) : base;
    }

    public static Drawable selection(float radiusPx, boolean decorate) {
        int color = MiraTheme.SELECTION;
        Drawable base = usesFlatSurfaces()
                ? outlined(color, MiraTheme.SELECTION_LINE, 1, radiusPx)
                : vertical(MiraTheme.blend(color, MiraTheme.SETTINGS_CARD, 0.22),
                        color, MiraTheme.SELECTION_LINE, radiusPx);
        return decorate ? withOrnament(base, radiusPx) : base;
    }

    public static Drawable keySurface(int color, float radiusPx) {
        boolean action = color == MiraTheme.ACTION;
        int edge = action ? MiraTheme.SELECTION_LINE : MiraTheme.SETTINGS_LINE;
        if (usesFlatSurfaces()) return outlined(color, edge, 1, radiusPx);
        double lift = action ? 0.05 : MiraTheme.index == MiraTheme.MIRA ? 0.22 : 0.09;
        int top = MiraTheme.blend(color, Color.WHITE, MiraTheme.dark ? lift * 0.25 : lift);
        int bottom = MiraTheme.blend(color, MiraTheme.DECK_BOTTOM, action ? 0.025 : 0.10);
        Drawable base = vertical(top, bottom, edge, radiusPx);
        return action ? withOrnament(base, radiusPx) : base;
    }

    private static boolean usesFlatSurfaces() {
        return MiraTheme.index == MiraTheme.MORANDI || MiraTheme.index == MiraTheme.CLASSIC_WHITE;
    }

    private static Drawable withOrnament(Drawable base, float radiusPx) {
        if (MiraTheme.index == MiraTheme.CLASSIC_WHITE) return base;
        return new LayerDrawable(new Drawable[]{base, new Ornament(radiusPx)});
    }

    public static RippleDrawable ripple(Drawable content, int rippleColor, float radiusPx) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, solid(Color.WHITE, radiusPx));
    }

    public static RippleDrawable ripple(int color, int rippleColor, float radiusPx) {
        return ripple(solid(color, radiusPx), rippleColor, radiusPx);
    }

    public static StateListDrawable selected(Drawable normal, Drawable active) {
        StateListDrawable drawable = new StateListDrawable();
        drawable.addState(new int[]{android.R.attr.state_selected}, active);
        drawable.addState(new int[]{}, normal);
        return drawable;
    }

    private static final class Ornament extends Drawable {
        private final int theme = MiraTheme.index;
        private final int primary = MiraTheme.ORNAMENT_PRIMARY;
        private final int secondary = MiraTheme.ORNAMENT_SECONDARY;
        private final int opacity = MiraTheme.dark ? 153 : 112;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path line = new Path();
        private final float radius;
        private int alpha = 255;

        Ornament(float radius) {
            this.radius = radius;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            float height = Math.min(bounds.height(), radius * 2.6f);
            float span = Math.min(bounds.width() * 0.28f, height * 2.3f);
            float x = bounds.right - Math.max(radius * 0.7f, height * 0.18f) - span;
            float y = bounds.top + height * 0.15f;
            float step = height * 0.06f;
            paint.setStrokeWidth(Math.max(1f, Math.min(2.2f, height * 0.028f)));
            line.reset();
            if (theme == MiraTheme.MIRA) {
                wave(canvas, x, y, span, step, primary);
                wave(canvas, x + span * 0.13f, y + step, span * 0.87f, step, secondary);
            } else if (theme == MiraTheme.DUNHUANG) {
                line.moveTo(x, y + step * 2);
                line.cubicTo(x + span * 0.29f, y + step * 2, x + span * 0.56f, y - step, x + span, y);
                stroke(canvas, primary);
                line.reset();
                line.moveTo(x + span * 0.28f, y + step * 2.2f);
                line.quadTo(x + span * 0.70f, y - step * 0.2f, x + span * 0.95f, y + step);
                stroke(canvas, secondary);
            } else {
                line.moveTo(x + span * 0.13f, y + step);
                line.lineTo(x + span, y + step);
                stroke(canvas, primary);
                line.reset();
                line.moveTo(x + span * 0.61f, y + step * 1.65f);
                line.lineTo(x + span, y + step * 1.65f);
                stroke(canvas, secondary);
            }
        }

        private void wave(Canvas canvas, float x, float y, float span, float step, int color) {
            line.reset();
            line.moveTo(x, y + step);
            line.cubicTo(x + span * 0.25f, y - step, x + span * 0.38f, y - step * 0.7f,
                    x + span * 0.56f, y + step * 0.5f);
            line.quadTo(x + span * 0.79f, y + step * 1.9f, x + span, y);
            stroke(canvas, color);
        }

        private void stroke(Canvas canvas, int color) {
            paint.setColor(color);
            paint.setAlpha(alpha * opacity / 255);
            canvas.drawPath(line, paint);
        }

        @Override public void setAlpha(int value) { alpha = value; invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    public static Drawable chevron(int color, int sizePx, boolean pointsLeft) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path path = new Path();

            {
                paint.setColor(color);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
            }

            @Override
            public void draw(Canvas canvas) {
                Rect bounds = getBounds();
                float size = Math.min(bounds.width(), bounds.height());
                float x = bounds.exactCenterX();
                float y = bounds.exactCenterY();
                float dx = size * (pointsLeft ? -0.15f : 0.15f);
                float dy = size * 0.29f;
                paint.setStrokeWidth(size * 0.115f);
                path.reset();
                path.moveTo(x - dx, y - dy);
                path.lineTo(x + dx, y);
                path.lineTo(x - dx, y + dy);
                canvas.drawPath(path, paint);
            }

            @Override public int getIntrinsicWidth() { return sizePx; }
            @Override public int getIntrinsicHeight() { return sizePx; }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

            @Override
            public void setAlpha(int alpha) {
                paint.setAlpha(alpha);
                invalidateSelf();
            }

            @Override
            public void setColorFilter(ColorFilter filter) {
                paint.setColorFilter(filter);
                invalidateSelf();
            }
        };
    }
}
