package app.pixelnav;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;

/**
 * Pixel Android 16 navigation bar button: solid geometric glyph (◀ / ▼, ●, ■, or IME keyboard),
 * wide-oval KeyButtonRipple, subtle press scale, adaptive light/dark tinting, and haptics.
 */
final class NavButton extends View {
    enum Kind {
        BACK, HOME, RECENTS, IME_SWITCHER
    }

    private static final PathInterpolator FAST_OUT_SLOW_IN = new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    private static final DecelerateInterpolator RIPPLE_OUT = new DecelerateInterpolator(1.6f);

    private static final int LIGHT_COLOR = 0xF2FFFFFF; // Crisp white on dark backgrounds
    private static final int DARK_COLOR = 0xA6000000;  // Pixel dark tone on light backgrounds
    private static final int LIGHT_RIPPLE = 0x38FFFFFF;
    private static final int DARK_RIPPLE = 0x24000000;

    private final Kind kind;
    private final float density;
    private final Vibrator vibrator;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coverPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path backPath = new Path();
    private final RectF tmpRect = new RectF();

    private Runnable onTap;
    private Runnable onLongPress;
    private boolean hapticsEnabled = true;
    private boolean verticalBar;
    private float darkIntensity; // 0 = white icons, 1 = dark icons
    private float iconRotation;  // 0 = normal ◀, +30 = equilateral tilt to ▼ (dismiss IME)
    private float pressScale = 1f;
    private float rippleRadiusFrac;
    private float rippleAlpha;
    private int imeCoverColor; // Small circular cover behind ▼ only (0 = transparent/off)
    private boolean pressedDown;
    private boolean longPressFired;

    private ValueAnimator rotAnim;
    private ValueAnimator scaleAnim;
    private ValueAnimator rippleExpandAnim;
    private ValueAnimator rippleFadeAnim;

    private final Runnable longPressRunnable = () -> {
        if (pressedDown && onLongPress != null) {
            longPressFired = true;
            vibrate(true);
            onLongPress.run();
            animatePress(false);
        }
    };

    NavButton(Context context, Kind kind) {
        super(context);
        this.kind = kind;
        this.density = context.getResources().getDisplayMetrics().density;
        this.vibrator = context.getSystemService(Vibrator.class);
        setClickable(true);
        setFocusable(false);
        setWillNotDraw(false);
        iconPaint.setStyle(Paint.Style.FILL);
        shadowPaint.setStyle(Paint.Style.FILL);
        ripplePaint.setStyle(Paint.Style.FILL);
        coverPaint.setStyle(Paint.Style.FILL);
        buildBackTrianglePath();
        updateColors();
    }

    /** Sets a tiny circular cover directly behind ▼ while IME is open (0 = off). */
    void setImeCoverColor(int argb) {
        if (this.imeCoverColor != argb) {
            this.imeCoverColor = argb;
            coverPaint.setColor(argb);
            invalidate();
        }
    }

    private float dp(float v) {
        return v * density;
    }

    void setOnTap(Runnable r) {
        this.onTap = r;
    }

    void setOnLongPress(Runnable r) {
        this.onLongPress = r;
    }

    void setHapticsEnabled(boolean enabled) {
        this.hapticsEnabled = enabled;
    }

    void setVerticalBar(boolean vertical) {
        if (this.verticalBar != vertical) {
            this.verticalBar = vertical;
            invalidate();
        }
    }

    void setDarkIntensity(float intensity) {
        if (Math.abs(this.darkIntensity - intensity) > 0.002f) {
            this.darkIntensity = intensity;
            updateColors();
            invalidate();
        }
    }

    /** Smoothly tilts the equilateral Back triangle between ◀ (0°) and ▼ (+30° when IME is visible). */
    void setBackDown(boolean down, boolean animate) {
        if (kind != Kind.BACK) {
            return;
        }
        float target = down ? 30f : 0f;
        if (rotAnim != null) {
            rotAnim.cancel();
        }
        if (!animate || Math.abs(iconRotation - target) < 0.5f) {
            iconRotation = target;
            invalidate();
            return;
        }
        rotAnim = ValueAnimator.ofFloat(iconRotation, target);
        rotAnim.setDuration(150);
        rotAnim.setInterpolator(FAST_OUT_SLOW_IN);
        rotAnim.addUpdateListener(a -> {
            iconRotation = (float) a.getAnimatedValue();
            invalidate();
        });
        rotAnim.start();
    }

    private void updateColors() {
        int col = blendArgb(LIGHT_COLOR, DARK_COLOR, darkIntensity);
        iconPaint.setColor(col);
        // Subtle shadow only on light icons (over wallpapers/transparent bars), fades away on light bars.
        int shadowA = Math.round(0x28 * (1f - darkIntensity));
        shadowPaint.setColor(Color.argb(shadowA, 0, 0, 0));
    }

    private void buildBackTrianglePath() {
        // Exact equilateral left-pointing triangle centered at its geometric centroid (0, 0),
        // so rotating +30° maps it directly onto a centered downward ▼ with zero wobble.
        float h = dp(17.5f);
        float w = h * 0.8660254f; // sqrt(3)/2
        float r = dp(2.0f);
        float x0 = -w * (2f / 3f);
        float x1 = w * (1f / 3f);
        float yTop = -h * 0.5f;
        float yBot = h * 0.5f;

        // Unit edge vectors for rounded corners
        float dx = x1 - x0;
        float dy = yBot; // = h/2
        float sideLen = (float) Math.hypot(dx, dy);
        float ux = dx / sideLen;
        float uy = dy / sideLen;

        backPath.reset();
        // Start just past top-right vertex going down the vertical right edge
        backPath.moveTo(x1, yTop + r);
        // Vertical right edge to just above bottom-right vertex
        backPath.lineTo(x1, yBot - r);
        // Rounded bottom-right corner
        backPath.quadTo(x1, yBot, x1 - ux * r, yBot - uy * r);
        // Bottom-left slanted edge toward tip
        backPath.lineTo(x0 + ux * r, uy * r);
        // Rounded left tip
        backPath.quadTo(x0, 0f, x0 + ux * r, -uy * r);
        // Top-left slanted edge toward top-right vertex
        backPath.lineTo(x1 - ux * r, yTop + uy * r);
        // Rounded top-right corner
        backPath.quadTo(x1, yTop, x1, yTop + r);
        backPath.close();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressedDown = true;
                longPressFired = false;
                vibrate(false);
                animatePress(true);
                if (onLongPress != null) {
                    h.removeCallbacks(longPressRunnable);
                    h.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout());
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (pressedDown) {
                    float slop = dp(16);
                    if (e.getX() < -slop || e.getX() > getWidth() + slop
                            || e.getY() < -slop || e.getY() > getHeight() + slop) {
                        cancelPress();
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
                h.removeCallbacks(longPressRunnable);
                if (pressedDown) {
                    pressedDown = false;
                    animatePress(false);
                    if (!longPressFired && onTap != null) {
                        onTap.run();
                    }
                }
                return true;

            case MotionEvent.ACTION_CANCEL:
                cancelPress();
                return true;

            default:
                return super.onTouchEvent(e);
        }
    }

    private void cancelPress() {
        h.removeCallbacks(longPressRunnable);
        if (pressedDown) {
            pressedDown = false;
            animatePress(false);
        }
    }

    private void animatePress(boolean down) {
        if (scaleAnim != null) {
            scaleAnim.cancel();
        }
        scaleAnim = ValueAnimator.ofFloat(pressScale, down ? 0.90f : 1f);
        scaleAnim.setDuration(down ? 90 : 180);
        scaleAnim.setInterpolator(FAST_OUT_SLOW_IN);
        scaleAnim.addUpdateListener(a -> {
            pressScale = (float) a.getAnimatedValue();
            invalidate();
        });
        scaleAnim.start();

        if (down) {
            if (rippleFadeAnim != null) {
                rippleFadeAnim.cancel();
            }
            if (rippleExpandAnim != null) {
                rippleExpandAnim.cancel();
            }
            rippleAlpha = 1f;
            rippleExpandAnim = ValueAnimator.ofFloat(0.25f, 1f);
            rippleExpandAnim.setDuration(220);
            rippleExpandAnim.setInterpolator(RIPPLE_OUT);
            rippleExpandAnim.addUpdateListener(a -> {
                rippleRadiusFrac = (float) a.getAnimatedValue();
                invalidate();
            });
            rippleExpandAnim.start();
        } else {
            if (rippleFadeAnim != null) {
                rippleFadeAnim.cancel();
            }
            rippleFadeAnim = ValueAnimator.ofFloat(rippleAlpha, 0f);
            rippleFadeAnim.setDuration(170);
            rippleFadeAnim.setInterpolator(FAST_OUT_SLOW_IN);
            rippleFadeAnim.addUpdateListener(a -> {
                rippleAlpha = (float) a.getAnimatedValue();
                invalidate();
            });
            rippleFadeAnim.start();
        }
    }

    private void vibrate(boolean heavy) {
        if (!hapticsEnabled || vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        try {
            if (Settings.System.getInt(getContext().getContentResolver(),
                    Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) {
                return;
            }
            int effect = heavy ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_CLICK;
            vibrator.vibrate(VibrationEffect.createPredefined(effect));
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() * 0.5f;
        float cy = getHeight() * 0.5f;

        // 0. Tiny circular cover directly behind ▼ while IME is open (hides ColorOS's 35x36px ▽
        // without painting a full-height rectangle that cuts across animations).
        if (kind == Kind.BACK && Color.alpha(imeCoverColor) > 0) {
            c.drawCircle(cx, cy, dp(11.5f), coverPaint);
        }

        // 1. Pixel wide-oval KeyButtonRipple
        if (rippleAlpha > 0.005f && rippleRadiusFrac > 0.01f) {
            int baseRipple = blendArgb(LIGHT_RIPPLE, DARK_RIPPLE, darkIntensity);
            int a = Math.round(Color.alpha(baseRipple) * rippleAlpha);
            ripplePaint.setColor(Color.argb(a, Color.red(baseRipple), Color.green(baseRipple), Color.blue(baseRipple)));
            float maxRx = kind == Kind.IME_SWITCHER ? dp(22f) : (verticalBar ? dp(23f) : dp(42f));
            float maxRy = kind == Kind.IME_SWITCHER ? dp(22f) : (verticalBar ? dp(42f) : dp(23f));
            float rx = maxRx * rippleRadiusFrac;
            float ry = maxRy * rippleRadiusFrac;
            tmpRect.set(cx - rx, cy - ry, cx + rx, cy + ry);
            c.drawRoundRect(tmpRect, Math.min(rx, ry), Math.min(rx, ry), ripplePaint);
        }

        // 2. Icon glyph
        c.save();
        c.translate(cx, cy);
        c.scale(pressScale, pressScale);
        if (kind == Kind.BACK && iconRotation != 0f) {
            c.rotate(iconRotation);
        }

        boolean drawShadow = Color.alpha(shadowPaint.getColor()) > 2;
        switch (kind) {
            case BACK:
                if (drawShadow) {
                    c.save();
                    c.translate(0f, dp(0.7f));
                    c.drawPath(backPath, shadowPaint);
                    c.restore();
                }
                c.drawPath(backPath, iconPaint);
                break;

            case HOME: {
                float r = dp(8.1f);
                if (drawShadow) {
                    c.drawCircle(0f, dp(0.7f), r, shadowPaint);
                }
                c.drawCircle(0f, 0f, r, iconPaint);
                break;
            }

            case RECENTS: {
                float half = dp(7.6f);
                float cr = dp(2.5f);
                if (drawShadow) {
                    tmpRect.set(-half, -half + dp(0.7f), half, half + dp(0.7f));
                    c.drawRoundRect(tmpRect, cr, cr, shadowPaint);
                }
                tmpRect.set(-half, -half, half, half);
                c.drawRoundRect(tmpRect, cr, cr, iconPaint);
                break;
            }

            case IME_SWITCHER:
                drawKeyboardIcon(c);
                break;
        }
        c.restore();
    }

    private void drawKeyboardIcon(Canvas c) {
        float w = dp(20f);
        float h = dp(13.5f);
        float stroke = dp(1.7f);
        float cr = dp(2.2f);
        Paint.Style prevStyle = iconPaint.getStyle();
        float prevStroke = iconPaint.getStrokeWidth();

        // Outer rounded keyboard frame
        iconPaint.setStyle(Paint.Style.STROKE);
        iconPaint.setStrokeWidth(stroke);
        tmpRect.set(-w / 2f, -h / 2f, w / 2f, h / 2f);
        c.drawRoundRect(tmpRect, cr, cr, iconPaint);

        // Key dots + spacebar inside
        iconPaint.setStyle(Paint.Style.FILL);
        float dot = dp(1.9f);
        float row1Y = -dp(2.6f);
        float row2Y = dp(0.2f);
        float[] xs = {-dp(5.6f), -dp(2.8f), 0f, dp(2.8f), dp(5.6f)};
        for (float x : xs) {
            c.drawRect(x - dot / 2f, row1Y - dot / 2f, x + dot / 2f, row1Y + dot / 2f, iconPaint);
        }
        float[] xs2 = {-dp(4.2f), -dp(1.4f), dp(1.4f), dp(4.2f)};
        for (float x : xs2) {
            c.drawRect(x - dot / 2f, row2Y - dot / 2f, x + dot / 2f, row2Y + dot / 2f, iconPaint);
        }
        // Spacebar
        float sbW = dp(8.4f);
        float sbH = dp(1.7f);
        float sbY = dp(3.4f);
        c.drawRect(-sbW / 2f, sbY - sbH / 2f, sbW / 2f, sbY + sbH / 2f, iconPaint);

        iconPaint.setStyle(prevStyle);
        iconPaint.setStrokeWidth(prevStroke);
    }

    private static int blendArgb(int c0, int c1, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = Math.round(Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * t);
        int r = Math.round(Color.red(c0) + (Color.red(c1) - Color.red(c0)) * t);
        int g = Math.round(Color.green(c0) + (Color.green(c1) - Color.green(c0)) * t);
        int b = Math.round(Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * t);
        return Color.argb(a, r, g, b);
    }
}
